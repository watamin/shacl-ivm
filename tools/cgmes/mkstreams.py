"""Builds data.nt and the real / sub-batch streams from a sequence of snapshot N-Triples files.
usage: mkstreams.py outdir static.nt subclass.nt snap0.nt snap1.nt ... ; writes data.nt, stream-real.patch, stream-b{1,10,100}.patch"""
import sys, random, os
out, static, sub, snaps = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4:]
rd = lambda f: set(l.rstrip('\n') for l in open(f) if l.strip())
base = rd(static) | rd(sub)
states = [base | rd(s) for s in snaps]
with open(os.path.join(out, 'data.nt'), 'w') as w:
    for l in sorted(states[0]): w.write(l + '\n')
diffs = [(sorted(a - b), sorted(b - a)) for a, b in zip(states, states[1:])]
with open(os.path.join(out, 'stream-real.patch'), 'w') as w:
    w.write('PRELUDE\nEND\n')
    for d, a in diffs:
        w.write('TX\n')
        for l in d: w.write('D ' + l + '\n')
        for l in a: w.write('A ' + l + '\n')
        w.write('TC\n')
print('data triples', len(states[0]), 'real batches', len(diffs), 'sizes', [len(d) + len(a) for d, a in diffs])
for b in (1, 10, 100):
    r = random.Random(42)
    nb = 0; sizes = []
    with open(os.path.join(out, f'stream-b{b}.patch'), 'w') as w:
        w.write('PRELUDE\nEND\n')
        for d, a in diffs:   # chunks never cross a snapshot boundary, so applying all chunks of a step yields exactly the next snapshot
            ops = [('D', l) for l in d] + [('A', l) for l in a]
            r.shuffle(ops)
            for i in range(0, len(ops), b):
                w.write('TX\n')
                for op, l in ops[i:i + b]: w.write(op + ' ' + l + '\n')
                w.write('TC\n'); nb += 1; sizes.append(len(ops[i:i + b]))
    print(f'b={b}: {nb} batches, {sum(1 for s in sizes if s < b)} short tail batches')
