"""Charts for the TKDE revision (pgfplots), from the same result files as gen_tables6.py.

Outputs paper/tables/fig-perf.tex (the performance figure) and prints the plotted values.
Usage: python3 paper/gen_figs.py
"""
import os
import statistics as st

SRC = open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "gen_tables6.py"), encoding="utf-8").read()
exec(SRC.split("# ------------------------------------------------------------------ platform")[0])

ours = Index("p9-rq3.jsonl") if os.path.exists(os.path.join(RES, "p9.done")) else Index("final6-rq3-ours.jsonl", "p5-reps.jsonl", "p6-seeds.jsonl")   # five seeds, three runs each
be = Index("p11-large.jsonl") if os.path.exists(os.path.join(RES, "p11.done")) else Index("p6-large.jsonl")                                              # long streams, three runs
fo = Index("p7-dbspopt-ours.jsonl")                                       # Ours in the DBSP campaign (all b)
fel = Index("p7-dbspopt.jsonl", "p7-dbspopt-long.jsonl")                  # DBSP (optimized translation), one worker
fel8 = Index("p7-dbspopt-w8.jsonl", "p7-dbspopt-long-w8.jsonl")           # DBSP, eight workers
rq7 = Index("final6-rq7.jsonl", "final6-scale.jsonl")


def mean_seeds(ix, sys, w, b):
    """Mean over seeds of the median of each seed's runs (as the text macros)."""
    v = []
    for s in ("42", "1", "2", "3", "4"):
        r = [ix.field(sys, w, b, "mean_ms", s, k) for k in "123"]
        r = [x for x in r if x is not None]
        if r:
            v.append(st.median(r))
    return st.mean(v) if v else None


def coords(pts):
    return " ".join(f"({x:g},{y:.6g})" for x, y in pts if y is not None)


STY = {"lubm-skg1": "s1", "lubm-mkg1": "s2", "dbpedia1000": "s3", "era-es": "s4", "cgmes-realgrid": "s5"}

# (a) gain of maintenance over recomputation with the same evaluator, by batch size
pa = []
for w in RQ3W:
    pts = []
    for b in BS:
        o, r = mean_seeds(ours, "shivm", w, b), mean_seeds(ours, "full-ours", w, b)
        if o and r:
            pts.append((b, r / o))
    for b in (30000, 100000):
        o, r = be.reps("shivm", w, b, "mean_ms"), be.reps("full-ours", w, b, "mean_ms")
        if o and r:
            pts.append((b, r / o))
    print("a", w, [(x, round(y, 2)) for x, y in pts])
    pa.append(rf"\addplot[{STY[w]}] coordinates {{{coords(pts)}}}; \addlegendentry{{{NAMES[w]}}}")

# (b) DBSP vs ours, time per batch
pb = []
for w in ("lubm-skg1", "era-es", "dbpedia1000"):
    o = [(b, fo.reps("shivm", w, b, "mean_ms")) for b in BS + [30000, 100000]]
    d = [(b, fel.reps("feldera-dbsp", w, b, "mean_ms")) for b in BS + [30000, 100000]]
    d8 = [(b, fel8.reps("feldera-dbsp", w, b, "mean_ms")) for b in (10000, 30000, 100000)]
    print("b", w, o, d, d8)
    pb.append(rf"\addplot[{STY[w]}] coordinates {{{coords(o)}}};")
    pb.append(rf"\addplot[{STY[w]},dashed,mark options={{solid,fill=white}}] coordinates {{{coords(d)}}};")
    pb.append(rf"\addplot[{STY[w]},dotted,mark options={{solid,fill=white}}] coordinates {{{coords(d8)}}};")

# (c) scalability: atomic update vs recomputation, by graph size
pc = []
for fam, sty in (("era", "s4"), ("lubm", "s1")):
    ws = sorted({k[1] for k in rq7.rows if k[1].startswith(fam + "-")}, key=lambda w: rq7.field("shivm", w, 1, "triples") or 0)
    o = [(rq7.field("shivm", w, 1, "triples") / 1e6, rq7.reps("shivm", w, 1, "mean_ms")) for w in ws if rq7.get("shivm", w, 1)]
    r = [(rq7.field("shivm", w, 1, "triples") / 1e6, rq7.field("full-ours", w, 1, "mean_ms")) for w in ws if rq7.get("shivm", w, 1)]
    j = [(rq7.field("shivm", w, 1, "triples") / 1e6, rq7.field("jena-full", w, 1, "mean_ms")) for w in ws if rq7.get("shivm", w, 1)]
    print("c", fam, o, r, j)
    pc.append(rf"\addplot[{sty}] coordinates {{{coords(o)}}};")
    pc.append(rf"\addplot[{sty},dashed,mark options={{solid,fill=white}}] coordinates {{{coords(r)}}};")
    pc.append(rf"\addplot[{sty},dotted,mark options={{solid}}] coordinates {{{coords(j)}}};")

def _key(rows, x0=0.04, y0=0.93, dy=0.08):
    """Line-style key drawn in axis coordinates (no legend entries, so the plot styles stay unchanged)."""
    out = []
    for i, (style, text) in enumerate(rows):
        y = y0 - i * dy
        out.append(rf"\draw[black,{style}] (rel axis cs:{x0},{y:.2f}) -- (rel axis cs:{x0 + 0.08:.2f},{y:.2f}) "
                   rf"node[right, font=\tiny, text=black, inner sep=1pt] {{{text}}};")
    return out


def _names(rows, x=0.97, y0=0.27, dy=0.08):
    """Workload names in their plot colors (markers as in panel (a)), right-aligned."""
    return [rf"\node[anchor=east, font=\tiny, text={col}, inner sep=1pt] at (rel axis cs:{x},{y0 - i * dy:.2f}) {{{text}}};"
            for i, (col, text) in enumerate(rows)]


KEYB = "\n".join(_key([("solid", "Ours"), ("dashed", "DBSP, 1 worker"), ("dotted", "DBSP, 8 workers")])
                 + _names([("black", "LUBM-S"), ("red!70!black", "ERA"), ("blue!70!black", "DBpedia")]))
KEYC = "\n".join(_key([("solid", "Ours"), ("dashed", "Recompute (ours)"), ("dotted", "Jena")], y0=0.44)
                 + _names([("red!70!black", "ERA"), ("black", "LUBM")], y0=0.44))

body = r"""\begin{figure*}[t]
\centering
\pgfplotsset{
  every axis/.append style={width=5.85cm, height=4.5cm, font=\scriptsize, grid=major, grid style={black!12},
    tick label style={font=\scriptsize}, label style={font=\scriptsize}, title style={font=\footnotesize}},
  s1/.style={black, mark=*, mark size=1.3pt},
  s2/.style={black!55, mark=square*, mark size=1.2pt},
  s3/.style={blue!70!black, mark=triangle*, mark size=1.6pt},
  s4/.style={red!70!black, mark=diamond*, mark size=1.7pt},
  s5/.style={green!45!black, mark=pentagon*, mark size=1.5pt}}
\begin{tikzpicture}
\begin{loglogaxis}[title={(a) Gain over recomputation (same evaluator)}, xlabel={batch size $b$ (triples)},
  ylabel={Recompute (ours) / Ours}, xmin=0.6, xmax=1.6e5, ymin=0.3, ymax=1e6, ytick={1,1e2,1e4},
  legend style={font=\tiny, at={(0.99,0.99)}, anchor=north east, row sep=-3pt, inner sep=0.5pt, legend columns=3, column sep=1pt, draw=none, fill=white, fill opacity=0.85, text opacity=1}, legend cell align=left, legend image post style={xscale=0.55}]
""" + "\n".join(pa) + r"""
\draw[black!60, thick, densely dashed] (axis cs:0.6,1) -- (axis cs:1.6e5,1);
\end{loglogaxis}
\end{tikzpicture}\hfill
\begin{tikzpicture}
\begin{loglogaxis}[title={(b) DBSP vs.\ Ours}, xlabel={batch size $b$ (triples)},
  ylabel={time per batch (ms)}, xmin=0.6, xmax=1.6e5, ymin=3e-3, ymax=3e3]
""" + "\n".join(pb) + "\n" + KEYB + r"""
\end{loglogaxis}
\end{tikzpicture}\hfill
\begin{tikzpicture}
\begin{loglogaxis}[title={(c) Atomic update vs.\ graph size}, xlabel={triples ($10^6$)},
  ylabel={time per update (ms)}, xmin=0.9, xmax=60, ymin=2e-3, ymax=2e4,
  xtick={1,2,5,10,20,50}, xticklabels={1,2,5,10,20,50}]
""" + "\n".join(pc) + "\n" + KEYC + r"""
\end{loglogaxis}
\end{tikzpicture}
\caption{Efficiency at a glance. (a)~Mean time of Recompute (ours) over that of Ours per batch size ($b\ge3\cdot10^4$: median of three runs on longer streams with a larger hold-out); below the dashed line recomputation is faster. (b)~Mean time per batch of Ours and of DBSP in Feldera (eight workers only for $b\ge10^4$); the flat start of each DBSP curve is its fixed cost per step. (c)~Mean time per atomic update on nested samples of ERA and on LUBM with 10 to 200 universities. Panels come from separate runs and streams, so absolute times differ.}
\label{fig:perf}
\end{figure*}
"""
write("fig-perf.tex", body)
