#!/usr/bin/env python3
"""Turn BEAR-B (DBpedia Live) independent copies + derived exact diffs into initial graphs and
real update streams in the harness patch format (one TX..TC batch per version transition).
Checks that every deletion is present and every insertion absent when applied in order."""
import gzip, os, re, sys
ROOT = '/path/to/shacl-ivm'
B = f'{ROOT}/data/bear-b'
OUT = f'{ROOT}/bench/workloads/bearb'

def lines(path):
    with gzip.open(path, 'rt', encoding='utf-8') as f:
        for l in f:
            l = l.rstrip('\n')
            if l and not l.startswith('#'):
                yield l

def norm(l):  # one space before the final dot, as in N-Triples output
    return re.sub(r'\s*\.\s*$', ' .', l)

for gran in ('day', 'hour'):
    vs = sorted(int(f[:-6]) for f in os.listdir(f'{B}/ic/{gran}') if f.endswith('.nt.gz'))
    first = vs[0]
    g = set(norm(l) for l in lines(f'{B}/ic/{gran}/{first:06d}.nt.gz'))
    with open(f'{OUT}/{gran}-v1.nt', 'w', encoding='utf-8') as f:
        f.write('\n'.join(sorted(g)) + '\n')
    sizes, bad = [], 0
    with open(f'{OUT}/{gran}.patch', 'w', encoding='utf-8') as out:
        for i in range(first, vs[-1]):
            d = [norm(l) for l in lines(f'{B}/derived-ic-diffs/{gran}/data-deleted_{i}-{i+1}.nt.gz')]
            a = [norm(l) for l in lines(f'{B}/derived-ic-diffs/{gran}/data-added_{i}-{i+1}.nt.gz')]
            bad += sum(1 for t in d if t not in g) + sum(1 for t in a if t in g)
            g.difference_update(d); g.update(a)
            out.write('TX\n'); out.writelines(f'D {t}\n' for t in d); out.writelines(f'A {t}\n' for t in a); out.write('TC\n')
            sizes.append(len(d) + len(a))
    # final state must equal the last independent copy
    last = set(norm(l) for l in lines(f'{B}/ic/{gran}/{vs[-1]:06d}.nt.gz'))
    s = sorted(sizes)
    print(f'{gran}: versions {len(vs)} initial {len(set(open(f"{OUT}/{gran}-v1.nt").read().split(chr(10)))-{""})} '
          f'batches {len(sizes)} change median {s[len(s)//2]} min {s[0]} max {s[-1]} total {sum(s)} '
          f'inconsistent {bad} final==IC {g == last} final {len(g)}')
