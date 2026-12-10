#!/usr/bin/env python3
"""Build context.nt: the triples that the referenced shapes of shapes.ttl read on items that are referenced from the
wikidata-live graph or stream but never edited in the window (never a subject of data.nt or of the stream).

Source: the Wikibase action API (wbgetentities, props=claims|labels, redirects=no), converted with the SAME code as
bench/workloads/wikidata-live/build/wd2events.py (best-rank truthy values, same datatypes, same wdtn: rules).
(WDQS was rate-limited to 1 request/min on 2026-12-03 during an outage, so it could not be used; for the same reason
 maxlag, which includes the WDQS update lag, is not sent: these are read-only requests, made serially.)

Kept per context item:
  * wdt: values of the predicates in READ (the predicates read by the referenced shapes, plus P31/P279);
  * one label (lexicographically smallest N-Triples form of its schema:name triples), enough to decide
    `rdfs:label rdf:langString+` of E10 (every label is an rdf:langString);
  * NO rdf:type / rdfs:subClassOf copies, so the context never adds focus nodes for sh:targetClass.

Frontier: level 0 = level0.txt (objects of reference predicates and of wdt:P106/wdt:P166 in data.nt and the stream);
level k+1 = objects of EXPAND predicates of level-k items (k < MAXLEVEL); plus the unbounded upward wdt:P279 closure of
the classes reached through wdt:P106 (E21) and through wdt:P31 of award items (values of wdt:P166, E126).

Usage: python3 -I fetch_context.py wd2events.py property-types.csv property-rdf-formatters.csv ref-preds.txt \
           level0.txt touched.txt p166-objects.txt out-context.nt log.txt
"""
import sys, time, json, gzip, urllib.request, urllib.parse
from concurrent.futures import ThreadPoolExecutor

wd2ev, ptypes, fmts, refs_f, level0_f, touched_f, p166_f, out_f, log_f = sys.argv[1:10]
# load the mapping functions of wd2events.py verbatim (everything before its main loop)
src = open(wd2ev, encoding="utf-8").read()
src = src[src.index("import sys"):src.index("stats = dict(")]
src = src.replace("ptypes_f, fmt_f, base_f, ev_f, stats_f = sys.argv[1:6]", "")
ns = {"ptypes_f": ptypes, "fmt_f": fmts}
exec(compile(src, wd2ev, "exec"), ns)
entity_triples = ns["entity_triples"]

API = "https://www.wikidata.org/w/api.php"
UA = "shacl-ivm-research-bot/0.1 (benchmark construction; python-urllib)"
WDT = "http://www.wikidata.org/prop/direct/"
E = "http://www.wikidata.org/entity/"
NAME = "<http://schema.org/name>"
MAXLEVEL = int(__import__("os").environ.get("MAXLEVEL", "3"))
BATCH = 50
WORKERS = 1   # serial read-only API requests (each about 2.5 s); 3 workers got HTTP 429
log = open(log_f, "a")

ref_preds = {l.strip()[len(WDT):] for l in open(refs_f) if l.strip()}
READ = ref_preds | {"P31", "P279", "P106", "P21", "P19", "P20", "P119", "P1442", "P569", "P570", "P1559",
                    "P135", "P144", "P921", "P941", "P136", "P209"}
READ_P = {"<%s%s>" % (WDT, p) for p in READ}
# references followed from context items: those of the shapes that context items are checked against
# (E10 human / human-d1: relatives, citizenship, languages; E35 written_work(-d1): author, series; E35 author: languages)
EXPAND = {"P27", "P22", "P25", "P3373", "P26", "P40", "P1038", "P103", "P1412", "P6886", "P50", "P179"}
touched = {l.strip()[len(E) + 1:-1] for l in open(touched_f) if l.strip()}
award_items = {l.strip()[len(E) + 1:-1] for l in open(p166_f) if l.strip()}

def get(ids):
    q = urllib.parse.urlencode({"action": "wbgetentities", "ids": "|".join(ids), "props": "claims|labels",
                                "redirects": "no", "format": "json"})
    for attempt in range(12):
        try:
            req = urllib.request.Request(API + "?" + q, headers={"User-Agent": UA, "Accept-Encoding": "gzip"})
            with urllib.request.urlopen(req, timeout=120) as r:
                body = r.read()
                if r.headers.get("Content-Encoding") == "gzip": body = gzip.decompress(body)
            d = json.loads(body)
            if "error" in d:
                if d["error"].get("code") == "maxlag": raise RuntimeError("maxlag")
                raise SystemExit("API error %s" % d["error"])
            time.sleep(0.3)
            return d.get("entities", {})
        except SystemExit: raise
        except Exception as e:
            log.write("retry %d %s\n" % (attempt, e)); log.flush()
            time.sleep(5 * (attempt + 1))
    raise SystemExit("request failed repeatedly")

out = open(out_f, "w", encoding="utf-8")
done, stats = set(), {"items": 0, "missing_or_redirect": 0, "triples": 0, "labels": 0}

def fetch(ids, level):
    nxt, cls = set(), set()
    batches = [ids[k:k + BATCH] for k in range(0, len(ids), BATCH)]
    with ThreadPoolExecutor(WORKERS) as pool:
        results = pool.map(get, batches)
        for bi, ents in enumerate(results):
            k = bi * BATCH
            for qid, doc in ents.items():
                if "missing" in doc or "redirect" in doc or "claims" not in doc:
                    stats["missing_or_redirect"] += 1; continue
                stats["items"] += 1
                trs = entity_triples(doc)
                keep, names = [], []
                for t in trs:
                    s, p, o = t.split(" ", 2)
                    if p in READ_P: keep.append(t)
                    elif p == NAME: names.append(t)
                if names: keep.append(min(names)); stats["labels"] += 1
                for t in sorted(keep):
                    out.write(t + "\n"); stats["triples"] += 1
                    s, p, o = t[:-2].split(" ", 2)
                    if o.startswith("<" + E + "Q"):
                        pid, oid = p[len(WDT) + 1:-1], o[len(E) + 1:-1]
                        if pid in EXPAND and level < MAXLEVEL: nxt.add(oid)
                        if pid in ("P279", "P106"): cls.add(oid)
                        if pid == "P31" and qid in award_items: cls.add(oid)
                        if pid == "P166": award_items.add(oid)
            out.flush()
            if (k // BATCH) % 20 == 0:
                log.write("level %s request %d/%d %s\n" % (level, k // BATCH + 1, (len(ids) + BATCH - 1) // BATCH, stats)); log.flush()
    return nxt, cls

frontier = [l.strip()[len(E) + 1:-1] for l in open(level0_f) if l.strip()]
level, closure = 0, set()
while frontier:
    frontier = sorted(set(frontier) - done - touched)
    done |= set(frontier)
    log.write("level %d: %d items\n" % (level, len(frontier))); log.flush()
    nxt, cls = fetch(frontier, level)
    closure |= cls
    level += 1
    frontier = list(nxt)
while True:
    todo = sorted(closure - done - touched)
    if not todo: break
    done |= set(todo)
    log.write("closure: %d items\n" % len(todo)); log.flush()
    _, cls = fetch(todo, MAXLEVEL)
    closure |= cls
log.write("done %s requested %d\n" % (stats, len(done))); log.close()
print(stats, "requested", len(done))
