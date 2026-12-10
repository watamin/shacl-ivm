#!/usr/bin/env python3
"""Level-0 frontier of the context: items referenced by a focus node through a reference predicate of the top shape
that targets it, and never a subject in data.nt or the stream (untouched items).
Focus classes come from rdf:type in data.nt and in the stream (any time); P8024 subjects are E126 focus nodes.
Usage: frontier.py data.nt stream.patch out-level0.txt out-touched.txt"""
import sys
data, stream, out, touched_out = sys.argv[1:5]
W = "<http://www.wikidata.org/prop/direct/"
E = "<http://www.wikidata.org/entity/"
TYPE = "<http://www.w3.org/1999/02/22-rdf-syntax-ns#type>"
H_REL = "P27 P22 P25 P3373 P26 P40 P1038 P103 P1412 P6886"
REFS = {   # target class -> reference predicates of its top shapes (E10, E257, E21 for Q5; ...)
    "Q5": H_REL + " P106",
    "Q7889": "P136 P123 P178 P400 P495 P408 P404 P57 P86 P943 P162 P287 P179 P8345 P852 P908 P853 P914",
    "Q11424": "P57 P344 P58 P1040",
    "Q47461344": "P50 P179", "Q3331189": "P629 P123 P2679 P2680 P407 P655",
    "Q16521": "P105 P171", "Q486972": "P17",
    "Q3624078": "P30 P910 P5125 P1151 P1792 P1464 P1465 P1791 P1740 P2633 P2184 P85 P163 P237 P36 P122 P209",
}
REFS = {E + c + ">": {W + p + ">" for p in v.split()} for c, v in REFS.items()}
POLITICIAN = {W + p + ">" for p in "P735 P734 P39 P102 P3448".split()}   # E257, only on humans with P106 = Q82955
P8024, P166, P106, Q82955 = W + "P8024>", W + "P166>", W + "P106>", E + "Q82955>"
subj, types, edges, nobel, politicians = set(), {}, [], set(), set()

def scan(line, off):
    parts = line[off:].split(" ", 2)
    if len(parts) < 3: return
    s, p, o = parts
    o = o.rsplit(" .", 1)[0].strip()
    subj.add(s)
    if p == TYPE: types.setdefault(s, set()).add(o)
    elif p == P8024: nobel.add(s)
    elif p.startswith(W) and o.startswith(E):
        edges.append((s, p, o))
        if p == P106 and o == Q82955: politicians.add(s)

for l in open(data, encoding="utf-8"): scan(l, 0)
for l in open(stream, encoding="utf-8"):
    if l[:2] in ("A ", "D "): scan(l, 2)
front = set()
for s, p, o in edges:
    if p == P166 and s in nobel: front.add(o)
    if p in POLITICIAN and s in politicians: front.add(o)
    for c in types.get(s, ()):
        if c in REFS and p in REFS[c]: front.add(o)
front = sorted(front - subj)
open(out, "w").write("\n".join(front) + "\n")
open(touched_out, "w").write("\n".join(sorted(subj)) + "\n")
print("touched subjects", len(subj), "level-0 untouched referenced items", len(front))
