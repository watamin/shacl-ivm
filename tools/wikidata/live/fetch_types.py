#!/usr/bin/env python3
"""Fetch the truthy P31 (instance of) and P279 (subclass of) values of entities from the Wikidata Query
Service, then close the class hierarchy upwards (P279 of every class reached), and write them as
rdf:type / rdfs:subClassOf triples (the Re-SHACL convention used by the shapes).
Usage: python3 -I fetch_types.py ids.txt out.nt log.txt      (ids.txt: one <http://www.wikidata.org/entity/Q..> per line)
"""
import sys, time, csv, io, urllib.request, urllib.parse

idsf, outf, logf = sys.argv[1:4]
EP = "https://query.wikidata.org/sparql"
UA = "shacl-ivm-research-bot/0.1 (benchmark construction; python-urllib)"
E = "http://www.wikidata.org/entity/"
TYPE = "<http://www.w3.org/1999/02/22-rdf-syntax-ns#type>"
SUB = "<http://www.w3.org/2000/01/rdf-schema#subClassOf>"
log = open(logf, "a")

def query(ids, props):
    vals = " ".join("wd:" + i for i in ids)
    pv = " ".join("wdt:" + p for p in props)
    q = "SELECT ?s ?p ?o WHERE { VALUES ?s { %s } VALUES ?p { %s } ?s ?p ?o . FILTER(isIRI(?o)) }" % (vals, pv)
    data = urllib.parse.urlencode({"query": q}).encode()
    for attempt in range(8):
        try:
            req = urllib.request.Request(EP, data=data, headers={"User-Agent": UA, "Accept": "text/csv",
                                                                  "Content-Type": "application/x-www-form-urlencoded"})
            with urllib.request.urlopen(req, timeout=120) as r:
                rows = list(csv.reader(io.StringIO(r.read().decode("utf-8"))))[1:]
            return rows
        except Exception as e:
            log.write("retry %d %s\n" % (attempt, e)); log.flush()
            time.sleep(10 * (attempt + 1))
    raise SystemExit("query failed repeatedly")

ids = [l.strip()[len(E) + 1:-1] for l in open(idsf) if l.strip()]
out = open(outf, "w")
seen_cls = set()
def run(batch_ids, props):
    new_cls = set()
    for k in range(0, len(batch_ids), 2000):
        rows = query(batch_ids[k:k + 2000], props)
        for s, p, o in rows:
            if not o.startswith(E): continue
            pred = TYPE if p.endswith("P31") else SUB
            out.write("<%s> %s <%s> .\n" % (s, pred, o))
            new_cls.add(o[len(E):])
        log.write("%s %d/%d rows=%d\n" % (",".join(props), k + 2000, len(batch_ids), len(rows))); log.flush()
        time.sleep(1)
    return new_cls

frontier = run(ids, ["P31", "P279"])
seen_cls |= set(ids)
level = 0
while True:
    frontier = sorted(c for c in frontier if c not in seen_cls)
    if not frontier: break
    level += 1
    log.write("closure level %d: %d classes\n" % (level, len(frontier))); log.flush()
    seen_cls |= set(frontier)
    frontier = run(frontier, ["P279"])
out.close()
