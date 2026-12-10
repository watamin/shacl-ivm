#!/usr/bin/env python3
"""Reach of class-hierarchy edits on the Wikidata stream with and without hierarchy.nt.
For every batch (TX..TC) of a stream: subclass edits, and the instance candidates they create =
instances (rdf:type) of the edited subclass and all its descendants, in the post-batch graph.
Also: how many rdf:type facts of data.nt gain superclasses through hierarchy.nt.
Usage: python3 -I reach.py data.nt hierarchy.nt stream.patch [max_batches]"""
import sys, collections
data_f, hier_f, stream_f = sys.argv[1:4]
TY = "<http://www.w3.org/1999/02/22-rdf-syntax-ns#type>"
SC = "<http://www.w3.org/2000/01/rdf-schema#subClassOf>"
inst = collections.defaultdict(set)   # class -> instances
sub = collections.defaultdict(set)    # superclass -> direct subclasses
def add(s, p, o, on):
    if p == TY: (inst[o].add if on else inst[o].discard)(s)
    elif p == SC: (sub[o].add if on else sub[o].discard)(s)
def load(f):
    for l in open(f, encoding="utf-8"):
        t = l.split(" ", 3)
        if len(t) >= 3: add(t[0], t[1], t[2], True)
load(data_f)
n_sub_data = sum(len(v) for v in sub.values())
if hier_f != "-": load(hier_f)
def desc(c):
    seen, st = {c}, [c]
    while st:
        x = st.pop()
        for y in sub.get(x, ()):
            if y not in seen: seen.add(y); st.append(y)
    return seen
print("subclass edges", sum(len(v) for v in sub.values()), "(data only %d)" % n_sub_data)
rows, batch, b = [], [], 0
for l in open(stream_f, encoding="utf-8"):
    if l.startswith("TX"): batch = []
    elif l.startswith("TC"):
        for op, s, p, o in batch: add(s, p, o, op == "A")
        edits = [(s, o) for op, s, p, o in batch if p == SC]
        cls = set()
        for s, o in edits: cls |= desc(s)
        ic = set()
        for c in cls: ic |= inst.get(c, set())
        rows.append((len(edits), len(cls), len(ic)))
        b += 1
    elif l[:2] in ("A ", "D "):
        t = l[2:].split(" ", 3); batch.append((l[0], t[0], t[1], t[2]))
for i, r in enumerate(rows): print("batch", i, "subclassEdits", r[0], "classesBelow", r[1], "instanceCandidates", r[2])
ics = sorted(r[2] for r in rows)
print("IC median", ics[len(ics)//2], "max", ics[-1], "batches", len(rows))
