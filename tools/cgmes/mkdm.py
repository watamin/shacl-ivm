"""Stream of IEC 61970-552 difference models applied to a base model.
usage: mkdm.py outdir cycles base1.nt[,base2.nt] step...   step = fwd:PREFIX | rev:PREFIX
fwd applies (G minus PREFIX.rev.nt) plus PREFIX.fwd.nt; rev applies the inverse. Each step is one batch,
written as the effective difference between consecutive states. The step list is replayed `cycles` times."""
import sys, os
out, cycles, bases, steps = sys.argv[1], int(sys.argv[2]), sys.argv[3].split(','), sys.argv[4:]
rd = lambda f: set(l.rstrip('\n') for l in open(f) if l.strip())
G = set().union(*[rd(b) for b in bases])
with open(os.path.join(out, 'data.nt'), 'w') as w:
    for l in sorted(G): w.write(l + '\n')
base = set(G); sizes = []
with open(os.path.join(out, 'stream-dm.patch'), 'w') as w:
    w.write('PRELUDE\nEND\n')
    for c in range(cycles):
        for st in steps:
            op, pre = st.split(':', 1)
            fwd, rev = rd(pre + '.fwd.nt'), rd(pre + '.rev.nt')
            D, A = (rev, fwd) if op == 'fwd' else (fwd, rev)
            if op == 'fwd':
                missing = len(D - G)
                if missing: print('warning:', st, missing, 'reverse-difference triples not in G')
            H = (G - D) | A
            d, a = sorted(G - H), sorted(H - G)
            w.write('TX\n')
            for l in d: w.write('D ' + l + '\n')
            for l in a: w.write('A ' + l + '\n')
            w.write('TC\n'); sizes.append(len(d) + len(a)); G = H
        if c == 0: print('one cycle: batch sizes', sizes, '; back at base:', G == base)
print('data', len(base), 'batches', len(sizes))
