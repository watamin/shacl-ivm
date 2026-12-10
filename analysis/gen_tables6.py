"""Tables and number macros for the TKDE revision, from the final6 campaign (results/final6-*.jsonl, harness v22).

Every number the paper quotes comes from here. Missing results render as '--', so the script can be
run while the campaign is still in progress. Outputs: paper/tables/f6-*.tex and paper/tables/numbers6.tex. Feldera/DBSP rows come from final4 (independent of our jar).
Usage: python3 paper/gen_tables5.py
"""
import collections
import json
import math
import os
import statistics as st

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES = os.path.join(ROOT, "results")
TAB = os.path.join(ROOT, "paper", "tables")
os.makedirs(TAB, exist_ok=True)
MACROS = {}


def jsonl(name):
    f = os.path.join(RES, name)
    out = []
    if os.path.exists(f):
        for line in open(f, encoding="utf-8"):
            line = line.strip()
            if line.startswith("{"):
                try:
                    out.append(json.loads(line))
                except json.JSONDecodeError:
                    pass
    return out


def macro(name, value):
    MACROS[name] = value


def write(name, body):
    with open(os.path.join(TAB, name), "w", encoding="utf-8") as fh:
        fh.write(body)


def num(n):
    if n is None:
        return "--"
    if isinstance(n, float) and not n.is_integer():
        return f"{n:.1f}"
    return f"{int(n):,}".replace(",", "{,}")


def ms(v):
    """Milliseconds with 3 significant digits; microseconds below 0.1 ms are written in ms with 4 decimals."""
    if v is None:
        return "--"
    if v < 0.01:
        return f"{v:.4f}"
    if v < 0.1:
        return f"{v:.3f}"
    if v < 10:
        return f"{v:.2f}"
    if v < 1000:
        return f"{v:.1f}"
    return num(round(v))


def us(v_ms):
    return "--" if v_ms is None else (f"{v_ms*1e3:.1f}" if v_ms < 0.1 else f"{v_ms*1e3:.0f}")


def cnt(x):
    """Mean count: one decimal below 10."""
    return "--" if x is None else (f"{x:.1f}" if x < 10 else num(round(x)))


def ratio(a, b):
    if a is None or b is None or b == 0:
        return "--"
    r = a / b
    if r >= 100:
        return num(round(r)) + r"$\times$"
    return (f"{r:.2f}" if r < 0.1 else f"{r:.1f}") + r"$\times$"


def pct(x, digits=1):
    return "--" if x is None else f"{100*x:.{digits}f}\\%"


def lab(r):
    """label 'w|b=..|s=..|rep=..' -> dict."""
    parts = r.get("label", "").split("|")
    d = {"w": parts[0]}
    for p in parts[1:]:
        if "=" in p:
            k, v = p.split("=", 1)
            d[k] = v
        else:
            d[p] = True
    return d


class Index:
    """(system, workload, b, seed, rep) -> row; the last row wins (reruns append)."""

    def __init__(self, *files):
        self.rows = {}
        for f in files:
            for r in jsonl(f):
                d = lab(r)
                if "ablate" in d:
                    continue
                sysk = r["system"] + ("+fb" if "fallback" in d else "")
                k = (sysk, d["w"], str(d.get("b")), d.get("s", "42"), d.get("rep", "1"))
                self.rows[k] = r

    def get(self, sys, w, b, s="42", rep="1"):
        return self.rows.get((sys, w, str(b), str(s), str(rep)))

    def field(self, sys, w, b, f, s="42", rep="1"):
        r = self.get(sys, w, b, s, rep)
        return None if r is None else r.get(f)

    def reps(self, sys, w, b, f, s="42"):
        v = [self.field(sys, w, b, f, s, rep) for rep in ("1", "2", "3")]
        v = [x for x in v if x is not None]
        return st.median(v) if v else None

    def medrep(self, sys, w, b, s="42", f="mean_ms"):
        """Row of the repetition whose value of f is the median (lower median for an even count)."""
        v = sorted((r[f], r) for r in (self.get(sys, w, b, s, rep) for rep in ("1", "2", "3")) if r is not None and r.get(f) is not None)
        return v[(len(v) - 1) // 2][1] if v else None

    def seeds(self, sys, w, b, f):
        """Per-seed values (seed 42: median of its repetitions)."""
        v = [self.reps(sys, w, b, f, s) for s in ("42", "1", "2", "3", "4")]
        return [x for x in v if x is not None]


def ci95(v):
    """Half-width of the 95% t-interval of the mean (n<=5)."""
    t = {2: 12.71, 3: 4.30, 4: 3.18, 5: 2.78}
    if len(v) < 2:
        return None
    return t.get(len(v), 2.0) * st.stdev(v) / math.sqrt(len(v))


NAMES = {"lubm-skg1": "LUBM-S", "lubm-mkg1": "LUBM-M", "dbpedia1000": "DBpedia", "era-es": "ERA",
         "wikidata-s": "Wikidata", "cgmes-realgrid": "CGMES RG"}
MW = {"lubm-skg1": "LubmS", "lubm-mkg1": "LubmM", "dbpedia1000": "Dbpedia", "era-es": "Era", "wikidata-s": "Wikidata",
      "cgmes-realgrid": "Cgmes"}
BW = {1: "One", 10: "Ten", 100: "Hundred", 1000: "Thousand", 10000: "TenThousand"}
RQ3W = ["lubm-skg1", "lubm-mkg1", "dbpedia1000", "era-es", "cgmes-realgrid"]
BS = [1, 10, 100, 1000, 10000]

ours = Index("final6-rq3-ours.jsonl", "final6-wikidata-live.jsonl", "p1-wikidata-es.jsonl", "p5-reps.jsonl", "p5-es.jsonl",
             *(["p5-wikidata.jsonl"] if os.path.exists(os.path.join(RES, "p5-wikidata.jsonl")) else []))
base = Index("final6-rq3-base.jsonl", "p5-reps.jsonl")

# ------------------------------------------------------------------ platform
macro("CPU", "AMD Ryzen 9 9950X3D")
macro("BenchCores", "8 cores (16 hardware threads) of one core complex die")

P9 = os.path.exists(os.path.join(RES, "p9.done"))   # P9: RQ3 random streams in one campaign, equal windows
rq = Index("p9-rq3.jsonl", "p9-variants.jsonl") if P9 else ours
bq = Index("p9-base.jsonl") if P9 else base
P11 = os.path.exists(os.path.join(RES, "p11.done"))   # P11: equal windows for stress, real streams, hierarchy, large batches
rl = Index("p11-real.jsonl") if P11 else ours
# ------------------------------------------------------------------ RQ3 (a): distribution of our method
rows = []
check_ok = check_all = 0
for r in rq.rows.values():
    if "checkEqualsFull" in r:
        check_all += 1
        check_ok += bool(r["checkEqualsFull"])
for w in RQ3W:
    first = True
    for b in BS:
        if w == "cgmes-realgrid" and b > 100:
            continue
        g = lambda f, s="shivm": rq.reps(s, w, b, f)
        means = rq.seeds("shivm", w, b, "mean_ms")
        if not means:
            continue
        h = ci95(means)
        m = st.mean(means)
        rows.append(" & ".join([
            NAMES[w] if first else "", num(b), ms(g("p50_ms")), ms(m) + ("" if h is None else r"\,$\pm$\," + ms(h)),
            ms(g("p99_ms")), pct(g("fracNonEmptyCover"), 0), ms(g("mean_nonEmpty_ms")),
            cnt(g("meanCover")),
            ms(st.mean(rq.seeds("shivm-norouter", w, b, "mean_ms")) if rq.seeds("shivm-norouter", w, b, "mean_ms") else None),
            ms(g("mean_ms", "shivm-shape")), ms(g("mean_ms", "filter-full")),
        ]) + r"\\")
        first = False
    if not first:
        rows.append(r"\midrule")
if rows and rows[-1] == r"\midrule":
    rows.pop()
write("f6-rq3-rq.tex", r"""\begin{table*}[t]
\centering
\caption{Time per batch of our method (ms; random streams, $b$ changed triples per batch). p50 and p99: one stream, median of 3 runs over the batches of \cref{sup:evaldetails} (p99 is the maximum for $b\ge10^3$); mean: five streams, with 95\% confidence interval. Non-empty: share of batches with a non-empty cover, and their mean time. Cover: mean owners per batch. Last three columns: means of the variants no router, shape-level and filter of \cref{M-sec:eval:setup} of the paper (one run).}
\label{tab:rq3ours}
\footnotesize
\begin{tabular}{@{}lrrrrrrrrrr@{}}
\toprule
 & & \multicolumn{6}{c}{Ours} & no router & shape-level & filter\\
\cmidrule(lr){3-8}
Data & $b$ & p50 & mean & p99 & non-empty & mean non-empty & cover & mean & mean & mean\\
\midrule
""" + "\n".join(rows) + r"""
\bottomrule
\end{tabular}
\end{table*}
""")
macro("NumChecksFinalFour", f"{num(check_ok)}/{num(check_all)}")

# ------------------------------------------------------------------ RQ3 (b): comparison with recomputation (seed 42 means)
rows = []
speed_rec = []
for w in RQ3W:
    first = True
    for b in BS:
        if w == "cgmes-realgrid" and b > 100:
            continue
        os_ = rq.seeds("shivm", w, b, "mean_ms")
        if not os_:
            continue
        o = st.mean(os_)
        recs = rq.seeds("full-ours", w, b, "mean_ms")
        rec = st.mean(recs) if recs else None
        if rec is not None:
            speed_rec.append((rec / o, w, b))
        cells = [NAMES[w] if first else "", num(b), ms(o), ms(rec), ratio(rec, o), "\\PSixCI" + MW[w] + BW[b]]   # bootstrap interval, macro from gen_p6.py
        for s in ("jena-full", "topbraid-full", "rdf4j-shaclsail", "pyshacl-full"):
            cells.append(ms(bq.reps(s, w, b, "mean_ms")))
        rows.append(" & ".join(cells) + r"\\")
        first = False
    if not first:
        rows.append(r"\midrule")
if rows and rows[-1] == r"\midrule":
    rows.pop()
write("f6-rq3-base.tex", r"""\begin{table*}[t]
\centering
\caption{Mean time per batch (ms) on the batches of \cref{sup:evaldetails}. Ours and Recompute (ours): five streams, median of three runs each; other systems: one stream, median of three runs. Ratio: Recompute (ours) over Ours, with a 95\% nested percentile bootstrap interval (streams resampled, then runs within each stream; 10{,}000 resamples). ShaclSail decides whether the batch may commit and does not produce the report of an invalid graph. --: not run. ShaclSail rejects the CGMES shapes graph (a shape typed both \texttt{sh:NodeShape} and \texttt{sh:PropertyShape}) and was not run on DBpedia; pySHACL, at about 7~s per validation, was run on LUBM-S and ERA at $b=1$ and $1000$ (two batches each).}
\label{tab:rq3base}\label{tab:ci}
\footnotesize
\begin{tabular}{@{}lrrrrrrrrr@{}}
\toprule
Data & $b$ & Ours & Recompute (ours) & ratio & 95\% interval & Jena & TopBraid & ShaclSail & pySHACL\\
\midrule
""" + "\n".join(rows) + r"""
\bottomrule
\end{tabular}
\end{table*}
""")
if speed_rec:
    lo, hi = min(speed_rec), max(speed_rec)
    macro("RangeGainRecompute", f"{ratio(lo[0], 1)}--{ratio(hi[0], 1)}")
    for x, w, b in speed_rec:
        macro("Gain" + MW[w] + BW[b], ratio(x, 1))

# time split of the cover (search vs owner evaluation), seed 42 rep 1
rows = []
for w in RQ3W:
    for b in (1, 100, 10000):
        r = rq.get("shivm", w, b)
        if r is None:
            continue
        parts = [r.get(k) or 0 for k in ("meanSplitApplyDelta_ms", "meanSplitCoverSearch_ms", "meanSplitOwnerEval_ms")]
        tot = r.get("mean_ms") or 0
        other = max(0.0, tot - sum(parts))
        rows.append(" & ".join([NAMES[w], num(b)] + [ms(p) for p in parts] + [ms(other), ms(tot)]) + r"\\")
write("f6-split.tex", r"""\begin{table}[t]
\centering
\caption{Where the time of a batch goes (mean ms): applying the delta to the indexes, computing covers, re-evaluating covered owners (including recomputed shapes), and the rest (target deltas, router, report update).}
\label{tab:split}
\footnotesize
\setlength{\tabcolsep}{3pt}
\begin{tabular}{@{}lrrrrrr@{}}
\toprule
Data & $b$ & delta & cover & owners & other & total\\
\midrule
""" + "\n".join(rows) + r"""
\bottomrule
\end{tabular}
\end{table}
""")

# ------------------------------------------------------------------ real change streams (CGMES, BEAR-B)
REAL = [("cgmes", "real", "CGMES MicroGrid, hourly"), ("cgmes-dm-microgrid", "dm", "CGMES MicroGrid, diff.\\ models"),
        ("cgmes-dm-fullgrid", "dm", "CGMES FullGrid, diff.\\ models"), ("cgmes", "1", "CGMES MicroGrid, $b=1$"),
        ("cgmes", "100", "CGMES MicroGrid, $b=100$"), ("bearb-day", None, "BEAR-B, daily"), ("bearb-hour", None, "BEAR-B, hourly"),
        ("wikidata-live-hour", None, "Wikidata (QSE), hourly"), ("wikidata-live-10min", None, "Wikidata (QSE), 10 min"),
        ("wikidata-live-es-hour", None, "Wikidata (ES), hourly"), ("wikidata-live-es-10min", None, "Wikidata (ES), 10 min")]
rows = []
for w, b, name in REAL:
    o = rl.reps("shivm", w, b, "mean_ms")
    if o is None:
        continue
    g = lambda s, f="mean_ms": rl.reps(s, w, b, f)
    r = rl.medrep("shivm", w, b) or {}   # batches, |Δ| and cover from the run whose time is the median
    rows.append(" & ".join([name, num(r.get("measuredBatches")), num(round(r.get("meanEffective") or 0)), cnt(r.get("meanCover")),
                            ms(o), ms(g("shivm-norouter")), ms(g("shivm-shape")), ms(g("filter-full")), ms(g("full-ours")), ratio(g("full-ours"), o),
                            ms(g("jena-full"))]) + r"\\")
write("f6-real.tex", r"""\begin{table*}[t]
\centering
\caption{Real change streams: mean time per batch (ms) over whole streams after the same warm-up (Ours, no router and Recompute (ours): median of three runs; shape-level, filter and Jena: one run). $|\Delta|$: mean effective changed triples per batch; cover: mean owners re-evaluated per batch, including all targets of shapes the router recomputes. MicroGrid $b=1$, $b=100$: the hourly changes cut into shuffled batches of $b$ triples. Ratio: Recompute (ours) over Ours (below 1: recomputation faster). Jena (--) did not finish three Wikidata batches in 3~hours.}
\label{tab:real}
\footnotesize
\setlength{\tabcolsep}{5.6pt}
\begin{tabular}{@{}lrrrrrrrrrr@{}}
\toprule
Stream & batches & $|\Delta|$ & cover & Ours & no router & shape-level & filter & Recompute (ours) & ratio & Jena\\
\midrule
""" + "\n".join(rows) + r"""
\bottomrule
\end{tabular}
\end{table*}
""")

# ------------------------------------------------------------------ RQ4 stress + sweep
rq4 = Index("p11-stress.jsonl") if P11 else Index("final6-rq4.jsonl")
r4 = (lambda sy, s, f="mean_ms": rq4.reps(sy, s, 10, f)) if P11 else (lambda sy, s, f="mean_ms": rq4.field(sy, s, 10, f))
rows = []
for s in ["chain-k1", "chain-k2", "chain-k4", "chain-k8", "chain-k16", "chain-k32", "chain-k64", "hub-k1", "hub-k4",
          "hub-k16", "star-k1", "star-k2", "taxonomy-d5"]:
    r = rq4.get("shivm", s, 10)
    if r is None:
        continue
    o = rq4.reps("shivm", s, 10, "mean_ms")
    g = lambda sy: r4(sy, s)
    rn = rq4.get("shivm-norouter", s, 10) or r   # cover statistics without router recomputations
    rows.append(" & ".join([s, num(r.get("triples")), num(r.get("targetsAfterInit")), cnt(rn.get("meanCover")), cnt(rn.get("meanChangedOwners")),
                            pct(rn.get("coverPrecision"), 0), ms(o), ms(g("shivm-norouter")), ms(g("shivm-shape")),
                            ms(g("full-ours")), ratio(g("full-ours"), o), ms(g("jena-full"))]) + r"\\")
if P11:
    _ch = [s for s in ["chain-k1", "chain-k2", "chain-k4", "chain-k8", "chain-k16", "chain-k32", "chain-k64", "hub-k1", "hub-k4", "hub-k16"]]
    _pr = [100 * (rq4.get("shivm-norouter", s, 10) or {}).get("coverPrecision", 0) for s in _ch]
    macro("PElevStressPrecLo", f"{min(_pr):.0f}"); macro("PElevStressPrecHi", f"{max(_pr):.0f}")
    _ra = [r4("full-ours", s) / rq4.reps("shivm", s, 10, "mean_ms") for s in _ch + ["star-k1", "taxonomy-d5"]]
    macro("PElevStressRatioLo", f"{min(_ra):.1f}"); macro("PElevStressRatioHi", f"{max(_ra):.0f}")
write("f6-rq4.tex", r"""\begin{table*}[t]
\centering
\caption{Stress scenarios ($b=10$), all variants: mean cover, owners whose result changed and precision (changed/covered), measured without the router so that no shape is recomputed wholesale, and mean time per batch in milliseconds. Every system runs on the same batches; Ours and Recompute (ours): median of three runs, the others one run. --: not run.}
\label{tab:rq4full}
\footnotesize
\resizebox{\textwidth}{!}{\begin{tabular}{@{}lrrrrrrrrrrr@{}}
\toprule
Scenario & triples & targets & cover & changed & precision & Ours & no router & shape-level & Recompute (ours) & ratio & Jena\\
\midrule
""" + "\n".join(rows) + r"""
\bottomrule
\end{tabular}}
\end{table*}
""")

# compact stress table for the paper (sizes included); the full one goes to the supplement
rows = []
for s_ in ["chain-k1", "chain-k16", "chain-k64", "hub-k4", "hub-k16", "star-k1", "star-k2", "taxonomy-d5"]:
    r = rq4.get("shivm", s_, 10)
    if r is None:
        continue
    o = rq4.reps("shivm", s_, 10, "mean_ms")
    rec = r4("full-ours", s_)
    rn = rq4.get("shivm-norouter", s_, 10) or r   # cover statistics without router recomputations
    rows.append(" & ".join([s_, num(r.get("triples")), num(r.get("targetsAfterInit")), cnt(rn.get("meanCover")),
                            pct(rn.get("coverPrecision"), 0), ms(o), ms(rec), ratio(rec, o)]) + r"\\")
write("f6-rq4c.tex", r"""\begin{table}[t]
\centering
\caption{Stress scenarios ($b=10$; same batches for all systems): graph size, targets, mean cover (owners re-evaluated per batch) and precision (share of covered owners whose results changed), both under no router, and mean time per batch (ms), Ours with the router; ratio: Recompute (ours) over Ours. All 13 scenarios in Table~\ref{S-tab:rq4full}.}
\label{tab:rq4}
\scriptsize
\setlength{\tabcolsep}{2.5pt}
\begin{tabular}{@{}lrrrrrrr@{}}
\toprule
Scenario & triples & targets & cover & prec. & Ours & Recompute (ours) & ratio\\
\midrule
""" + "\n".join(rows) + r"""
\bottomrule
\end{tabular}
\end{table}
""")

# ------------------------------------------------------------------ RQ7 scale (LUBM + nested real samples)
rq7 = Index("final6-rq7.jsonl", "final6-scale.jsonl")
RQ7NAME = lambda w: w.replace("era-", "ERA-").replace("lubm-u", "LUBM-")   # as in tables/p5-memory.tex
rows = []
seen = sorted({k[1] for k in rq7.rows}, key=lambda w: (w.split("-")[0], rq7.field("shivm", w, 1, "triples") or 0))
for w in seen:
    for b in (1, 100):
        r = rq7.get("shivm", w, b)
        if r is None:
            continue
        o = rq7.reps("shivm", w, b, "mean_ms")
        bpt = None
        r1 = rq7.get("shivm", w, 1) or r
        if r1.get("heapMB_afterLoad") and r1.get("triples"):
            bpt = (r1["heapMB_afterLoad"] - (r1.get("heapMB_base") or 0)) * 2**20 / r1["triples"]
        rows.append(" & ".join([RQ7NAME(w), num(r.get("triples")), num(b), ms(rq7.field("shivm", w, b, "p50_ms")), ms(o),
                                ms(rq7.field("shivm", w, b, "p99_ms")), ms(rq7.field("full-ours", w, b, "mean_ms")),
                                ms(rq7.field("jena-full", w, b, "mean_ms"))]) + r"\\")
write("f6-rq7.tex", r"""\begin{table}[t]
\centering
\caption{Scalability (data of \cref{M-fig:perf}c of the paper): time per batch (ms) of Ours (p50, mean, p99), Recompute (ours) and Jena (means); Table~\ref{tab:memory} gives memory. ERA-1m holds the same distinct triples as ERA in Table~\ref{M-tab:workloads} of the paper; its loaded size differs by 23 triples because the held-out sample differs (the Spanish ERA source file contains duplicate lines). Measured in a separate session from Table~\ref{tab:rq3base}.}
\label{tab:rq7}
\footnotesize
\setlength{\tabcolsep}{3pt}
\begin{tabular}{@{}lrrrrrrr@{}}
\toprule
Data & triples & $b$ & p50 & mean & p99 & Recomp. & Jena\\
\midrule
""" + "\n".join(rows) + r"""
\bottomrule
\end{tabular}
\end{table}
""")
bpts = []
for k, r in rq7.rows.items():
    if k[2] == "1" and r.get("heapMB_afterLoad") and r.get("triples", 0) > 1e6:
        bpts.append((r["heapMB_afterLoad"] - (r.get("heapMB_base") or 0)) * 2**20 / r["triples"])
macro("BytesPerTriple", f"{round(st.median(bpts))}" if bpts else "--")

# ------------------------------------------------------------------ generic IVM: Feldera/DBSP
fel = Index("final4-feldera.jsonl", "p5-feldera.jsonl")
fel8 = Index("final4-feldera-w8.jsonl")
rows = []
BEX = Index("final6-breakeven.jsonl")
for w, bs, src in [("lubm-skg1", BS + [30000, 100000], ours), ("era-es", BS + [30000, 100000], ours), ("dbpedia1000", BS + [30000, 100000], ours),
                   ("chain-k1", [10], rq4), ("chain-k4", [10], rq4), ("chain-k16", [10], rq4), ("hub-k4", [10], rq4), ("star-k1", [10], rq4),
                   ("star-k2", [10], rq4), ("taxonomy-d5", [10], rq4)]:
    first = True
    for b in bs:
        f = fel.reps("feldera-dbsp", w, b, "mean_ms", s="42") if fel.get("feldera-dbsp", w, b) else None
        r = fel.get("feldera-dbsp", w, b)
        s2 = BEX if b >= 30000 else src
        o = s2.reps("shivm", w, b, "mean_ms")
        if r is None and o is None:
            continue
        orow = s2.get("shivm", w, b) or {}
        rows.append(" & ".join([NAMES.get(w, w) if first else "", num(b), ms(o), ms(f), ratio(f, o),
                                ms(None if r is None else r.get("emptyStep_p50_ms")),
                                ms(orow.get("init_ms")), ms(None if r is None else r.get("init_ms")),
                                num(orow.get("heapMB_afterInit")), num(orow.get("peakRssMB_afterInit")), num(None if r is None else r.get("rssAfterInitMB")),
                                num(None if r is None else r.get("peakRssMB"))]) + r"\\")
        first = False
write("f6-feldera.tex", r"""\begin{table*}[t]
\centering
\caption{Generic IVM: the shapes translated to SQL with recursive views and maintained by DBSP (Feldera, one worker), against our method. Mean time per batch (ms); empty: DBSP time of a step without changes; init (ms); memory after initialization (MB; ours: JVM heap and process peak RSS, DBSP: process RSS) and DBSP peak RSS. One-off circuit compilation is not included. Rows with $b\le10^4$: DBSP from an earlier campaign on the same machine, streams and pinning (three runs, median); $b\ge3\cdot10^4$: separate runs (DBSP three runs, Ours one run of Table~\ref{tab:breakeven}).}
\label{tab:feldera}
\footnotesize
\begin{tabular}{@{}lrrrrrrrrrrr@{}}
\toprule
 & & \multicolumn{3}{c}{time per batch} & & \multicolumn{2}{c}{init} & \multicolumn{4}{c}{memory}\\
\cmidrule(lr){3-5}\cmidrule(lr){7-8}\cmidrule(lr){9-12}
Data & $b$ & Ours & DBSP & ratio & empty & Ours & DBSP & Ours heap & Ours RSS & DBSP & DBSP peak\\
\midrule
""" + "\n".join(rows) + r"""
\bottomrule
\end{tabular}
\end{table*}
""")

# ------------------------------------------------------------------ mixed routing (full ERA)
hy = jsonl("final6-hybrid.jsonl")
rows = []
for b in (1, 10, 100, 1000):
    on = next((r for r in hy if r["label"] == f"era-es-full|b={b}|filter=on"), None)
    off = next((r for r in hy if r["label"] == f"era-es-full|b={b}|filter=off"), None)
    jf = next((r for r in hy if r["label"] == f"era-es-full|b={b}" and r["system"] == "jena-full"), None)
    if not (on or off):
        continue
    g = lambda r, f: None if r is None else r.get(f)
    ok = all(bool(g(r, "checkEqualsFull")) and bool(g(r, "checkDelegatedEqualsFresh") if g(r, "checkDelegatedEqualsFresh") is not None else True)
             for r in (on, off) if r)
    rows.append(" & ".join([num(b), ms(g(off, "p50_ms")), ms(g(off, "mean_ms")), ms(g(on, "p50_ms")), ms(g(on, "mean_ms")),
                            ms(g(on, "mean_ivm_ms")), ms(g(on, "mean_delegate_ms")),
                            "--" if g(on, "meanPartsRevalidated") is None else f"{g(on, 'meanPartsRevalidated'):.1f}/{g(on, 'delegateParts')}",
                            ms(g(jf, "mean_ms")), r"\checkmark" if ok else "\\texttimes"]) + r"\\")
write("f6-hybrid.tex", r"""\begin{table}[t]
\centering
\caption{Complete ERA shapes graph (maintained and delegated top shapes), time per batch in ms. Delegated shapes are revalidated by Jena after every batch (predicate filter off) or only when the batch touches a predicate they may read (predicate filter on, per top shape; unrelated to the filter variant). maint., deleg.: mean time of the maintained and of the delegated part; parts: delegated top shapes revalidated per batch; Jena: Jena alone validating the complete shapes graph. Check: final report equals recomputation.}
\label{tab:hybrid}
\footnotesize
\setlength{\tabcolsep}{2pt}
\begin{tabular}{@{}rrrrrrrrrc@{}}
\toprule
 & \multicolumn{2}{c}{pred.\ filter off} & \multicolumn{4}{c}{pred.\ filter on} & & & \\
\cmidrule(lr){2-3}\cmidrule(lr){4-7}
$b$ & p50 & mean & p50 & mean & maint. & deleg. & parts & Jena & check\\
\midrule
""" + "\n".join(rows) + r"""
\bottomrule
\end{tabular}
\end{table}
""")

# ------------------------------------------------------------------ break-even and the router
be = Index("final6-breakeven.jsonl")
rows = []
for w in ("lubm-skg1", "era-es", "dbpedia1000"):
    first = True
    for b in (1000, 10000, 30000, 100000):
        r = be.get("shivm", w, b)
        if r is None:
            continue
        o = r.get("mean_ms")
        nr = be.field("shivm-norouter", w, b, "mean_ms")
        rec = be.field("full-ours", w, b, "mean_ms")
        best = None if nr is None or rec is None else min(nr, rec)
        rows.append(" & ".join([NAMES[w] if first else "", num(b), ms(o), ms(nr), ms(rec), ratio(rec, o),
                                "--" if best is None else f"{o / best:.2f}",
                                f"{r.get('meanRecomputedShapes', 0):.1f}/{r.get('ivmTopShapes')}"]) + r"\\")
        first = False
    if not first:
        rows.append(r"\midrule")
if rows and rows[-1] == r"\midrule":
    rows.pop()
write("f6-breakeven.tex", r"""\begin{table*}[t]
\centering
\caption{Large batches: mean time per batch (ms). Ours routes each touched shape to owner replacement or recomputation (router of Section~\ref{M-sec:maint:router} of the paper); no router always replaces owners. Ratio: Recompute (ours) over Ours. vs best: Ours over the better of the two pure strategies. Recomp.: shapes recomputed per batch / maintained top shapes.}
\label{tab:breakeven}
\footnotesize
\setlength{\tabcolsep}{3pt}
\begin{tabular}{@{}lrrrrrrr@{}}
\toprule
Data & $b$ & Ours & no router & Recomp. & ratio & vs best & recomp.\\
\midrule
""" + "\n".join(rows) + r"""
\bottomrule
\end{tabular}
\end{table*}
""")

# ------------------------------------------------------------------ long streams (cache growth, budget)
ls = jsonl("final6-longstream.jsonl")
rows = []
for r in ls:
    d = r["label"].split("|")
    VAR = {"shivm": "Ours", "shivm-norouter": "no router", "shivm-cache": "persistent caches"}
    rows.append(" & ".join([NAMES.get(d[0], d[0]), VAR.get(d[2], d[2]), num(r.get("measuredBatches")), ms(r.get("p50_ms")), ms(r.get("mean_ms")),
                            ms(r.get("p99_ms")), num(r.get("cacheEntries")) if d[2] == "shivm-cache" else "--",
                            num(r.get("heapMB_end")), r"\checkmark" if r.get("checkEqualsFull") else "\\texttimes"]) + r"\\")
write("f6-longstream.tex", r"""\begin{table}[t]
\centering
\caption{Long streams ($b=2$, 200{,}000 batches): time per batch (ms); cache: entries of the persistent conformance caches (\cref{sup:evaldetails}; router off) at the end; heap at the end (MB); check: final report equals recomputation.}
\label{tab:longstream}
\footnotesize
\setlength{\tabcolsep}{2.5pt}
\resizebox{\columnwidth}{!}{\begin{tabular}{@{}llrrrrrrc@{}}
\toprule
Data & variant & batches & p50 & mean & p99 & cache & heap & check\\
\midrule
""" + "\n".join(rows) + r"""
\bottomrule
\end{tabular}}
\end{table}
""")


# ------------------------------------------------------------------ UpSHACL taxonomy (20 batches per stream, v15 baselines run)
agg = collections.OrderedDict()
for r in jsonl("upshacl-v15-taxonomy.jsonl"):
    a = agg.setdefault(r["label"], collections.Counter())
    for k, v in r.items():
        if isinstance(v, (int, float)) and k != "batch":
            a[k] += v
UPN = {"lubm-skg1|lubm5": "LUBM-S, LUBM shapes", "lubm-skg1|upshacl-schema1": "LUBM-S, Re-SHACL shapes", "era-es|era-ivm": "ERA"}
rows = []
prev = None
for k, a in agg.items():
    w, sh, b = k.split("|")
    name = UPN.get(w + "|" + sh, k)
    if int(b[2:]) < 100:
        continue
    rows.append(" & ".join([name if name != prev else "", num(int(b[2:])), num(a["new"]), num(a["reported_new"]), num(a["missed_notRevalidated_ref"]),
                            num(a["resolved"]), num(a["resolved_notRevalidated"] + a["resolved_stillReported"]),
                            num(a["spurious_reducedArtifact"] + a["spurious_staleResolved"]), num(a["fullEngine_onlyEngine"] + a["fullEngine_onlyOurs"])]) + r"\\")
    prev = name
write("f6-upshacl.tex", r"""\begin{table}[t]
\centering
\caption{UpSHACL on its published code ($b\ge100$; 20 batches per stream, totals; at $b\le10$ no violation is missed and 4 to 95 spurious results are reported). Shapes: the five LUBM shapes of Table~\ref{M-tab:workloads} of the paper; the LUBM shapes of the Re-SHACL and UpSHACL evaluations (three node shapes, six \sh{node} references); the maintained ERA shapes. New: violations introduced by the batches (from our maintained reports, which equal recomputation by pySHACL: last column, differences). Reported/missed: new violations in/absent from UpSHACL's report (all misses propagate through \sh{node} or qualified references). Resolved: violations removed by the batches; not identified: still reported or not revalidated. Spurious: reported results that do not hold in the updated graph.}
\label{tab:upshacl}
\footnotesize
\setlength{\tabcolsep}{2.5pt}
\resizebox{\columnwidth}{!}{\begin{tabular}{@{}lrrrrrrrr@{}}
\toprule
Stream & $b$ & new & reported & missed & resolved & not ident. & spurious & diff.\\
\midrule
""" + "\n".join(rows) + r"""
\bottomrule
\end{tabular}}
\end{table}
""")

# ------------------------------------------------------------------ ShaclSail: follow mode (rejections) and valid-store mode vs our guard
ssf = {r["label"]: r for r in jsonl("final6-baselines2-shaclsail.jsonl")}
val = {r["label"]: r for r in jsonl("p8-valid.jsonl")}   # P8: valid store and guard (no caches) in one campaign
rows, gr = [], []
for w in ("lubm-skg1", "lubm-mkg1", "era-es"):
    first = True
    for b in (1, 10, 100, 1000):
        f = ssf.get(f"{w}|b={b}|follow") or {}
        acc, rej = f.get("acceptedCommits"), f.get("rejectedCommits")
        rr = None if acc is None else rej / max(1, acc + rej)
        v = val.get(f"{w}|b={b}|valid") or {}
        g = val.get(f"{w}|b={b}|valid|ours-guard|nocache|jdk21") or {}
        g25 = val.get(f"{w}|b={b}|valid|ours-guard|nocache|jdk25") or {}
        if v.get("mean_ms") and g25.get("mean_ms"): gr.append(v["mean_ms"] / g25["mean_ms"])
        dis = None if not g else (g.get("disagreements", 0) + g25.get("disagreements", 0))
        rows.append(" & ".join([NAMES[w] if first else "", num(b), ms(f.get("mean_ms")), "--" if rr is None else pct(rr, 0),
                                ms(v.get("mean_ms")), ms(g.get("mean_ms")), ms(g25.get("mean_ms")), ratio(v.get("mean_ms"), g25.get("mean_ms")), num(dis)]) + r"\\")
        first = False
MACROS["PEightGuardLo"] = f"{min(gr):.1f}" if gr else "--"
MACROS["PEightGuardHi"] = num(round(max(gr))) if gr else "--"
write("f6-shaclsail.tex", r"""\begin{table}[t]
\centering
\caption{RDF4J ShaclSail (mean ms per batch). Follow: the store follows the stream (rejected batches re-applied without validation); rejected: share of batches ShaclSail rejects. Valid store: the store starts from a conforming graph and every batch is submitted; ShaclSail commits it or rejects and drops it (at $b=1$ it rejects 8 to 21 of 300, at $b\ge100$ nearly all); guard: our maintained report used as the commit check (reject iff a batch adds a result), on OpenJDK 21 (guard$_{21}$) and on ShaclSail's OpenJDK 25 (guard$_{25}$); ratio: ShaclSail over the guard on JDK 25. Disagree: batches on which a guard decision differs from ShaclSail's. Valid store and guard were measured on the same batches; all columns come from a separate session from Table~\ref{tab:rq3base}.}
\label{tab:shaclsail}
\footnotesize
\setlength{\tabcolsep}{3pt}
\resizebox{\columnwidth}{!}{\begin{tabular}{@{}lrrrrrrrr@{}}
\toprule
 & & \multicolumn{2}{c}{follow} & \multicolumn{5}{c}{valid store}\\
\cmidrule(lr){3-4}\cmidrule(lr){5-9}
Data & $b$ & ShaclSail & rejected & ShaclSail & guard$_{21}$ & guard$_{25}$ & ratio & disagree\\
\midrule
""" + "\n".join(rows) + r"""
\bottomrule
\end{tabular}}
\end{table}
""")

# ------------------------------------------------------------------ macros
with open(os.path.join(TAB, "numbers6.tex"), "w", encoding="utf-8") as fh:
    for k in sorted(MACROS):
        fh.write(f"\\providecommand{{\\{k}}}{{{MACROS[k]}}}\n")
print(f"{len(MACROS)} macros; rq3 rows: ours={len(ours.rows)} base={len(base.rows)}")
