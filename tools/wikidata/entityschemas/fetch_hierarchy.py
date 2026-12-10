#!/usr/bin/env python3
"""Build hierarchy.nt (level-wise, one direct-parent query per batch): the upward wdt:P279 closure of every class used in the wikidata-live graph, context or stream,
restricted to edges whose subject is NOT edited in the window (edited items keep the state of data.nt/the stream).

Classes = objects of wdt:P31 and subjects/objects of wdt:P279 in data.nt, context.nt and the stream.
Every edge is written twice, as wdt:P279 and as rdfs:subClassOf (the copy the workload uses for SHACL instance
semantics), like wd2events.py does for edited items. Source: Wikidata Query Service (CC0), same client as
fetch_context.py (generic User-Agent, rate-limited batches).

Usage: python3 -I fetch_hierarchy.py data.nt context.nt stream.patch out-hierarchy.nt log.txt
"""
import sys, time, urllib.request, urllib.parse

data_f, ctx_f, stream_f, out_f, log_f = sys.argv[1:6]
EP = "https://query.wikidata.org/sparql"
UA = "shacl-ivm-research-bot/0.1 (benchmark construction; python-urllib)"
E = "http://www.wikidata.org/entity/"
P31 = "<http://www.wikidata.org/prop/direct/P31>"
P279 = "<http://www.wikidata.org/prop/direct/P279>"
SUB = "<http://www.w3.org/2000/01/rdf-schema#subClassOf>"
BATCH = 1500
log = open(log_f, "a")


def query(q):
    data = urllib.parse.urlencode({"query": q}).encode()
    for attempt in range(12):
        try:
            req = urllib.request.Request(EP, data=data, headers={"User-Agent": UA, "Accept": "text/tab-separated-values",
                                                                  "Content-Type": "application/x-www-form-urlencoded"})
            with urllib.request.urlopen(req, timeout=300) as r:
                lines = r.read().decode("utf-8").split("\n")
            if not lines or not lines[0].startswith("?"):
                raise RuntimeError("not a TSV result")
            time.sleep(5)
            return [l.split("\t") for l in lines[1:] if l]
        except Exception as e:
            log.write("retry %d %s\n" % (attempt, e)); log.flush()
            time.sleep(30 + 15 * attempt)
    raise SystemExit("query failed repeatedly")


classes, edited = set(), set()


def scan(line, subj_edited):
    t = line.split(" ", 3)
    if len(t) < 3:
        return
    s, p, o = t[0], t[1], t[2]
    if subj_edited:
        edited.add(s)
    if p == P31 and o.startswith("<" + E):
        classes.add(o)
    elif p == P279:
        if o.startswith("<" + E):
            classes.add(o)
        if s.startswith("<" + E):
            classes.add(s)


for l in open(data_f, encoding="utf-8"):
    scan(l, True)
for l in open(ctx_f, encoding="utf-8"):
    scan(l, False)
for l in open(stream_f, encoding="utf-8"):
    if l[:2] in ("A ", "D "):
        scan(l[2:], True)
ids = sorted(c[len(E) + 1:-1] for c in classes)
log.write("classes %d edited %d\n" % (len(ids), len(edited))); log.flush()

edges, seen, frontier, level = set(), set(), ids, 0
while frontier:
    nxt = set()
    for i in range(0, len(frontier), BATCH):
        vals = " ".join("wd:" + x for x in frontier[i:i + BATCH])
        rows = query("SELECT ?a ?b WHERE { VALUES ?a { %s } ?a wdt:P279 ?b . }" % vals)
        for a, b in rows:
            if a.startswith("<" + E) and b.startswith("<" + E):
                edges.add((a, b))
                nxt.add(b[len(E) + 1:-1])
    seen.update(frontier)
    frontier = sorted(nxt - seen)
    level += 1
    log.write("level %d edges %d next %d\n" % (level, len(edges), len(frontier))); log.flush()

kept = sorted(e for e in edges if e[0] not in edited)
with open(out_f, "w", encoding="utf-8") as out:
    for a, b in kept:
        out.write("%s %s %s .\n%s %s %s .\n" % (a, P279, b, a, SUB, b))
log.write("edges %d kept %d (subject not edited)\n" % (len(edges), len(kept))); log.flush()
print(len(ids), len(edges), len(kept))
