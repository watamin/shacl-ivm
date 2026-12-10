#!/usr/bin/env python3
"""Build context.nt: the triples that the referenced shapes of shapes.ttl read on items that are referenced from the
wikidata-live graph or stream but never edited in the window (never a subject of data.nt or of the stream).

Source: the Wikidata Query Service (truthy wdt: triples = best rank, value snaks; somevalue blank-node IRIs
(/.well-known/genid/) are dropped as in wd2events.py). Requests carry BATCH items each because WDQS was rate-limited
per request (1 request/min) on 2026-12-03. (A first attempt through the action API, fetch_context_api.py, was
throttled to about 4 requests/min with HTTP 429 and was abandoned.)
Differences to wd2events.py on these predicates: WDQS converts Julian-calendar dates to Gregorian (wd2events.py does
not); this changes date values only, never their datatype or count.

Kept per context item:
  * wdt: values of the predicates in READ (the predicates read by the referenced shapes, plus P31/P279);
  * one label (SAMPLE of its rdfs:label values, written as schema:name), enough to decide `rdfs:label rdf:langString+`
    of E10 (every label is an rdf:langString);
  * NO rdf:type / rdfs:subClassOf copies, so the context never adds focus nodes for sh:targetClass.

Frontier: level 0 = level0.txt (frontier.py); level k+1 = objects of EXPAND predicates of level-k items (k < MAXLEVEL);
plus the unbounded upward wdt:P279 closure of the classes reached through wdt:P106 (E21) and through wdt:P31 of the
award items (values of wdt:P166 of the E126 focus nodes).

Usage: python3 -I fetch_context.py ref-preds.txt level0.txt touched.txt p166-objects.txt out-context.nt log.txt
"""
import sys, time, urllib.request, urllib.parse

refs_f, level0_f, touched_f, p166_f, out_f, log_f = sys.argv[1:7]
EP = "https://query.wikidata.org/sparql"
UA = "shacl-ivm-research-bot/0.1 (benchmark construction; python-urllib)"
WDT = "http://www.wikidata.org/prop/direct/"
E = "http://www.wikidata.org/entity/"
MAXLEVEL = 3
BATCH = 3000
log = open(log_f, "a")

ref_preds = {l.strip()[len(WDT):] for l in open(refs_f) if l.strip()}
READ = sorted(ref_preds | {"P31", "P279", "P106", "P21", "P19", "P20", "P119", "P1442", "P569", "P570", "P1559",
                           "P135", "P144", "P921", "P941", "P136", "P209"})
# references followed from context items: those of the shapes that context items are checked against
# (E10 human / human-d1: relatives, citizenship, languages; E35 written_work(-d1): author, series; E35 author: languages)
EXPAND = {"P27", "P22", "P25", "P3373", "P26", "P40", "P1038", "P103", "P1412", "P6886", "P50", "P179"}
touched = {l.strip()[len(E) + 1:-1] for l in open(touched_f) if l.strip()}
award_items = {l.strip()[len(E) + 1:-1] for l in open(p166_f) if l.strip()}

def query(q):
    data = urllib.parse.urlencode({"query": q}).encode()
    for attempt in range(12):
        try:
            req = urllib.request.Request(EP, data=data, headers={"User-Agent": UA, "Accept": "text/tab-separated-values",
                                                                  "Content-Type": "application/x-www-form-urlencoded"})
            with urllib.request.urlopen(req, timeout=300) as r:
                lines = r.read().decode("utf-8").split("\n")
            if not lines or not lines[0].startswith("?"): raise RuntimeError("not a TSV result")
            time.sleep(2)
            return [l.split("\t") for l in lines[1:] if l]
        except Exception as e:
            log.write("retry %d %s\n" % (attempt, e)); log.flush()
            time.sleep(30 + 15 * attempt)
    raise SystemExit("query failed repeatedly")

out = open(out_f, "w", encoding="utf-8")
done, stats = set(), {"triples": 0, "labels": 0, "queries": 0}

def fetch(ids, level):
    nxt, cls = set(), set()
    for k in range(0, len(ids), BATCH):
        b = ids[k:k + BATCH]
        vals = " ".join("wd:" + i for i in b)
        pv = " ".join("wdt:" + p for p in READ)
        rows = query("SELECT ?s ?p ?o WHERE { VALUES ?s { %s } VALUES ?p { %s } ?s ?p ?o . }" % (vals, pv))
        trs = set()
        for r in rows:
            if len(r) != 3: continue
            s, p, o = r
            if "/.well-known/genid/" in o: continue
            trs.add("%s %s %s ." % (s, p, o))
            if o.startswith("<" + E + "Q"):
                sid, pid, oid = s[len(E) + 1:-1], p[len(WDT) + 1:-1], o[len(E) + 1:-1]
                if pid in EXPAND and level < MAXLEVEL: nxt.add(oid)
                if pid in ("P279", "P106"): cls.add(oid)
                if pid == "P31" and sid in award_items: cls.add(oid)
        rows = query("SELECT ?s (SAMPLE(?l) AS ?lab) WHERE { VALUES ?s { %s } ?s rdfs:label ?l } GROUP BY ?s" % vals)
        for r in rows:
            if len(r) == 2 and r[1]:
                trs.add("%s <http://schema.org/name> %s ." % (r[0], r[1])); stats["labels"] += 1
        for t in sorted(trs): out.write(t + "\n")
        stats["triples"] += len(trs); stats["queries"] += 2
        out.flush()
        log.write("level %s batch %d/%d %s\n" % (level, k // BATCH + 1, (len(ids) + BATCH - 1) // BATCH, stats)); log.flush()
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
