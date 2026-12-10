#!/usr/bin/env python3
"""Group chronologically sorted change events into fixed wall-clock windows and write a Bench patch.
Within a window the changes are netted per triple (an add later undone in the same window, or the
reverse, cancels), so every D line removes a present triple and every A line adds an absent one.
Usage: python3 -I make_patch.py events.sorted.tsv WINDOW_SECONDS out.patch out-stats.json shape-preds.txt T0
"""
import sys, json
from datetime import datetime, timezone

evf, win, outf, statf, predf = sys.argv[1], int(sys.argv[2]), sys.argv[3], sys.argv[4], sys.argv[5]
T0 = sys.argv[6]   # window origin, e.g. the first revision timestamp of the dump
shape_preds = set(l.strip() for l in open(predf) if l.strip())

def epoch(ts):
    return int(datetime.strptime(ts, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=timezone.utc).timestamp())

out = open(outf, "w", encoding="utf-8")
batches = []   # per batch: dict(start, revs, D, A, shapeD, shapeA, cancelled)
t0 = epoch(T0)
cur_w = None; first = {}; last = {}; order = []; revs = set()

def flush():
    if cur_w is None: return
    D = []; A = []; cancelled = 0
    for t in order:
        f, l = first[t], last[t]
        if f != l: cancelled += 1; continue
        (D if l == "D" else A).append(t)
    if not D and not A:
        batches.append(dict(window=cur_w, revisions=len(revs), D=0, A=0, shapeD=0, shapeA=0, cancelled=cancelled, empty=True))
        return
    out.write("TX\n")
    for t in D: out.write("D " + t + "\n")
    for t in A: out.write("A " + t + "\n")
    out.write("TC\n")
    pred = lambda t: t.split(" ", 2)[1]
    sD = sum(1 for t in D if pred(t) in shape_preds); sA = sum(1 for t in A if pred(t) in shape_preds)
    batches.append(dict(window=cur_w, revisions=len(revs), D=len(D), A=len(A), shapeD=sD, shapeA=sA, cancelled=cancelled, empty=False))

with open(evf, encoding="utf-8") as f:
    for line in f:
        ts, rid, op, t = line.rstrip("\n").split("\t", 3)
        w = (epoch(ts) - t0) // win * win + t0
        if w != cur_w:
            flush()
            cur_w = w; first = {}; last = {}; order = []; revs = set()
        revs.add(rid)
        if t not in first:
            first[t] = op; order.append(t)
            # a first op of D/A must alternate per triple; netting uses first and last only
        last[t] = op
flush()
out.close()
json.dump(dict(window_s=win, batches=batches), open(statf, "w"))
ne = [b for b in batches if not b["empty"]]
print("windows", len(batches), "nonempty", len(ne), "D", sum(b["D"] for b in ne), "A", sum(b["A"] for b in ne))
