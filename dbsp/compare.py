#!/usr/bin/env python3
"""Side-by-side table: Feldera/DBSP (prelim.jsonl) vs ours (results/final-rq3-v14.jsonl, results/final-rq4.jsonl).
Medians over repetitions; only rows present in both files. Usage: python3 -I compare.py [prelim.jsonl]"""
import json, statistics, sys, collections

R = '/path/to/shacl-ivm/results/'
ours_files = [R + 'final-rq3-v14.jsonl', R + 'final-rq4.jsonl']
fel_file = sys.argv[1] if len(sys.argv) > 1 else '/path/to/shacl-ivm/work/feldera/prelim.jsonl'

def key(label):
    p = label.split('|')
    return p[0], p[1]

def load(files, system, workers=None):
    acc = collections.defaultdict(list)
    for f in files:
        for line in open(f):
            r = json.loads(line)
            if r.get('system') != system or 'p50_ms' not in r: continue
            if workers is not None and r.get('workers') != workers: continue
            acc[key(r['label'])].append(r)
    return acc

def med(rows, k):
    xs = [r[k] for r in rows if k in r]
    return statistics.median(xs) if xs else float('nan')

ours = load(ours_files, 'shivm')
fel1 = load([fel_file], 'feldera-dbsp', 1)
fel8 = load([fel_file], 'feldera-dbsp', 8)
print('| workload | b | Ours p50 | Ours mean | Ours p99 | Ours init | Ours heap MB | DBSP p50 | DBSP mean | DBSP p99 | DBSP empty-step p50 | DBSP init | DBSP peak RSS MB | p50 ratio | DBSP-8w p50 | reps (ours/dbsp) |')
print('|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|')
order = lambda k: (k[0], int(k[1].split('=')[1]))
for k in sorted(fel1, key=order):
    o, f = ours.get(k, []), fel1[k]
    f8 = fel8.get(k, [])
    op50 = med(o, 'p50_ms') if o else float('nan')
    fp50 = med(f, 'p50_ms')
    print(f"| {k[0]} | {k[1][2:]} | {op50:.4g} | {med(o,'mean_ms') if o else float('nan'):.4g} | {med(o,'p99_ms') if o else float('nan'):.4g} | "
          f"{med(o,'init_ms') if o else float('nan'):.4g} | {med(o,'heapMB_afterInit') if o else float('nan'):.4g} | "
          f"{fp50:.4g} | {med(f,'mean_ms'):.4g} | {med(f,'p99_ms'):.4g} | {med(f,'emptyStep_p50_ms'):.4g} | {med(f,'init_ms'):.4g} | {med(f,'peakRssMB'):.4g} | "
          f"{fp50/op50 if o else float('nan'):.3g} | {med(f8,'p50_ms') if f8 else float('nan'):.4g} | {len(o)}/{len(f)} |")
