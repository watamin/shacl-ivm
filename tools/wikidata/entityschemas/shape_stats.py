#!/usr/bin/env python3
"""Counts of the translated shapes graph: node/property shapes, references, compound paths, longest reference chain."""
import sys, rdflib
from rdflib.collection import Collection
SH = rdflib.Namespace("http://www.w3.org/ns/shacl#")
g = rdflib.Graph(); g.parse(sys.argv[1])
ns = set(g.subjects(rdflib.RDF.type, SH.NodeShape)); ps = set(g.subjects(rdflib.RDF.type, SH.PropertyShape))
anon_ps = {s for s in g.subjects(SH.path, None)} - ps
print("named node shapes", len(ns), "named property shapes", len(ps), "anonymous property shapes", len(anon_ps))
print("schemas", len({str(s).split("Text/")[1].split("#")[0] for s in ns | ps}))
print("targets: targetClass", len(list(g.triples((None, SH.targetClass, None)))), "targetSubjectsOf", len(list(g.triples((None, SH.targetSubjectsOf, None)))))
for p in ("node", "qualifiedValueShape", "hasValue", "in", "or", "xone", "not", "pattern", "datatype", "nodeKind", "minCount", "maxCount", "qualifiedMinCount", "qualifiedMaxCount"):
    print("  sh:%s" % p, len(list(g.triples((None, SH[p], None)))))
comp = [s for s, o in g.subject_objects(SH.path) if not isinstance(o, rdflib.URIRef)]
for s in comp:
    print("  compound path:", s if isinstance(s, rdflib.URIRef) else "(anonymous property shape inside a guard)")
print("compound paths", len(comp))
# reference edges between named shapes: shape -> property -> sh:node / qualifiedValueShape(named)
def refs(sh):
    out = set()
    stack = [sh]; seen = set()
    while stack:
        x = stack.pop()
        if x in seen: continue
        seen.add(x)
        for p, o in g.predicate_objects(x):
            if p in (SH.node, SH.qualifiedValueShape) and o in ns: out.add(o)
            elif p == SH["not"] or p == SH.property or (p == SH.qualifiedValueShape): stack.append(o)
            elif p in (SH["or"], SH.xone, SH["and"]):
                for m in Collection(g, o):
                    if m in ns: out.add(m)
                    else: stack.append(m)
    return out
E = {s: refs(s) for s in ns}
nref = sum(len(v) for v in E.values())
print("reference edges (node shape -> referenced node shape)", nref)
def depth(s, path=()):
    nxt = [t for t in E[s] if t not in path]
    return 0 if not nxt else 1 + max(depth(t, path + (s,)) for t in nxt)
def chain(s, path=()):
    nxt = [t for t in E[s] if t not in path]
    if not nxt: return [s]
    best = max((chain(t, path + (s,)) for t in nxt), key=len)
    return [s] + best
tops = [s for s in ns if (s, SH.targetClass, None) in g or (s, SH.targetSubjectsOf, None) in g]
for t in sorted(tops, key=str):
    print("  chain depth %d  %s" % (depth(t), " -> ".join(str(x).split("Text/")[1] for x in chain(t))))
