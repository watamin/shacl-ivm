"""Analysis of the P5 campaign (results/p5-*.jsonl): run-to-run dispersion, bootstrap confidence intervals of the
speedup over Recompute (ours), router sensitivity, memory with the stable heap measurement, EntitySchema reference
propagation, and Wikidata ratio ranges. Writes paper/tables/p5-*.tex and paper/tables/numbers-p5.tex, and prints
every derived number.
Usage: python3 paper/gen_p5.py
"""
import os
import random
import statistics as st

SRC = open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "gen_tables6.py"), encoding="utf-8").read()
exec(SRC.split("# ------------------------------------------------------------------ platform")[0])

MAC = {}


def m(name, v):
    MAC[name] = v
    print(f"  \\{name} = {v}")


ours = Index("final6-rq3-ours.jsonl")
base = Index("final6-rq3-base.jsonl", "p5-reps.jsonl")       # Jena, TopBraid, ShaclSail rep 1 (final6) + reps 2-3 (p5)
rec = Index("final6-rq3-ours.jsonl", "p5-reps.jsonl")        # Recompute (ours): rep 1 per seed (final6) + seed-42 reps 2-3 (p5)


def spread(vals):
    vals = [v for v in vals if v is not None]
    return (max(vals) - min(vals)) / st.median(vals) if len(vals) >= 2 else None


# ------------------------------------------------------------------ 1. run-to-run dispersion (seed 42, three runs)
print("== dispersion (max-min)/median over three runs of seed 42")
disp = {}
for name, ix, sysk in [("Ours", ours, "shivm"), ("Recompute (ours)", rec, "full-ours"), ("Jena", base, "jena-full"),
                       ("TopBraid", base, "topbraid-full"), ("ShaclSail", base, "rdf4j-shaclsail")]:
    v = []
    for w in RQ3W:
        for b in BS:
            s = spread([ix.field(sysk, w, b, "mean_ms", "42", r) for r in ("1", "2", "3")])
            if s is not None:
                v.append((s, w, b))
    if v:
        v.sort()
        disp[name] = (st.median([x[0] for x in v]), v[-1])
        print(f"  {name}: n={len(v)} median {100*st.median([x[0] for x in v]):.1f}%  max {100*v[-1][0]:.1f}% ({v[-1][1]} b={v[-1][2]})"
              f"  share>10%: {sum(1 for x in v if x[0] > 0.10)}/{len(v)}")
allsp = sorted(x for k in disp for x in [disp[k][0]])
if disp:
    m("PFiveDispMedLo", f"{100*min(d[0] for d in disp.values()):.0f}")
    m("PFiveDispMedHi", f"{100*max(d[0] for d in disp.values()):.0f}")
    m("PFiveDispMax", f"{100*max(d[1][0] for d in disp.values()):.0f}")

# ------------------------------------------------------------------ 2. bootstrap CI of Recompute(ours)/Ours over seeds
print("== speedup over Recompute (ours), ratio of means over 5 seeds, 95% bootstrap CI (paired by seed)")
rng = random.Random(42)
rows = []
widths = []
for w in RQ3W:
    for b in BS:
        pairs = []
        for s in ("42", "1", "2", "3", "4"):
            o = ours.reps("shivm", w, b, "mean_ms", s)
            r = rec.reps("full-ours", w, b, "mean_ms", s)
            if o and r:
                pairs.append((o, r))
        if len(pairs) < 3:
            continue
        point = sum(r for _, r in pairs) / sum(o for o, _ in pairs)
        bs = []
        for _ in range(10000):
            smp = [pairs[rng.randrange(len(pairs))] for _ in pairs]
            bs.append(sum(r for _, r in smp) / sum(o for o, _ in smp))
        bs.sort()
        lo, hi = bs[249], bs[9749]
        widths.append(((hi - lo) / point, w, b))
        print(f"  {w} b={b}: {point:.1f} [{lo:.1f}, {hi:.1f}]  (n={len(pairs)})")
        rows.append(" & ".join([NAMES.get(w, w), num(b), str(len(pairs)), ratio(point, 1), ratio(lo, 1), ratio(hi, 1)]) + r"\\")
if widths:
    widths.sort()
    m("PFiveCIRelMed", f"{100*st.median([x[0] for x in widths]):.0f}")
    m("PFiveCIRelMax", f"{100*widths[-1][0]:.0f}")
write("p5-ci.tex", r"""\begin{table}[t]
\centering
\caption{Speedup over Recompute (ours) on the random streams: ratio of mean times over the five streams, with a 95\% percentile bootstrap interval over seeds, paired by seed (10{,}000 resamples).}
\label{tab:ci}
\footnotesize
\begin{tabular}{@{}lrrrrr@{}}
\toprule
Data & $b$ & seeds & ratio & 2.5\% & 97.5\%\\
\midrule
""" + "\n".join(rows) + r"""
\bottomrule
\end{tabular}
\end{table}
""")

# ------------------------------------------------------------------ 3. router sensitivity
print("== router sensitivity (mean time relative to the default; default and baselines: median of 3 runs)")

CONFS = ["cgmes-real", "bearb-hour", "bearb-day", "lubm-skg1-b10000", "lubm-skg1-b30000", "lubm-skg1-b100000",
         "era-es-b30000", "dbpedia1000-b30000", "wikidata-live-hour"]
CN = {"cgmes-real": "CGMES MicroGrid, hourly", "bearb-hour": "BEAR-B, hourly", "bearb-day": "BEAR-B, daily", "lubm-skg1-b10000": r"LUBM-S $10^4$",
      "lubm-skg1-b30000": r"LUBM-S $3{\cdot}10^4$", "lubm-skg1-b100000": r"LUBM-S $10^5$", "era-es-b30000": r"ERA $3{\cdot}10^4$",
      "dbpedia1000-b30000": r"DBpedia $3{\cdot}10^4$", "wikidata-live-hour": "Wikidata (QSE), hourly"}
VARS = ["ewma0.1", "ewma0.5", "pre8", "pre128", "factor2", "factor8", "period8", "period128", "noseedrule", "nocoverrule"]


R = {}   # (stream, variant) -> mean times of the runs (labels "stream|var=..|rep=..")
for r in jsonl("p5-router.jsonl"):
    d = lab(r)
    R.setdefault((d["w"], d.get("var")), []).append(r["mean_ms"])
rrows = []
varmax = []
for c in CONFS:
    dflt = R.get((c, "default"))
    if not dflt:
        continue
    d0 = st.median(dflt)
    nr = R.get((c, "norouter")); rc = R.get((c, "recompute"))
    cells = [CN[c], ms(d0)]
    rel = []
    for v in VARS:
        x = R.get((c, v))
        if x:
            rel.append(x[0] / d0)
            cells.append(f"{x[0]/d0:.2f}")
        else:
            cells.append("--")
    cells += [f"{st.median(nr)/d0:.2f}" if nr else "--", f"{st.median(rc)/d0:.2f}" if rc else "--",
              f"{100*spread(dflt):.0f}\\%" if len(dflt) > 1 else "--"]
    if rel:
        varmax.append((max(abs(x - 1) for x in rel[:8]), c))   # the eight constant settings, not the rule ablations
    print("  ", c, " ".join(cells[1:]))
    rrows.append(" & ".join(cells) + r"\\")
if varmax:
    m("PFiveRouterMaxDev", f"{100*max(v[0] for v in varmax):.0f}")
write("p5-router.tex", r"""\begin{table*}[t]
\centering
\caption{Router sensitivity: mean time per batch of each variant relative to the default router (default, no router and Recompute (ours): median of three runs; variants: one run), measured in a separate session, so absolute times differ from Tables~\ref{tab:breakeven} and~\ref{tab:oracle}. ewma: smoothing of the exponentially weighted averages (default 0.25); pre: period of searches while the seed rule recomputes (32); factor and period: exploration of the cover rule (4 and 32); no seed rule, no cover rule: one of the two rules disabled. Spread: (max$-$min)/median of the three default runs.}
\label{tab:router}
\footnotesize
\setlength{\tabcolsep}{3pt}
\begin{tabular}{@{}lrrrrrrrrrrrrrr@{}}
\toprule
 & default & \multicolumn{2}{c}{ewma} & \multicolumn{2}{c}{pre} & \multicolumn{2}{c}{factor} & \multicolumn{2}{c}{period} & no seed & no cover & no & Recompute & \\
Stream & ms & 0.1 & 0.5 & 8 & 128 & 2 & 8 & 8 & 128 & rule & rule & router & (ours) & spread\\
\midrule
""" + "\n".join(rrows) + r"""
\bottomrule
\end{tabular}
\end{table*}
""")

# ------------------------------------------------------------------ 4. memory with the stable heap measurement
print("== memory (heap after the last of three full GCs)")
mem = jsonl("p5-memory.jsonl")
by = {}
for r in mem:
    d = lab(r)
    by.setdefault(d["w"], []).append(r)
mrows = []
bpt = []
for w in ["lubm-u10", "lubm-u50", "lubm-u100", "lubm-u200", "era-1m", "era-6m", "era-16m", "era-26m", "era-49m",
          "wikidata-live-hour", "wikidata-live-es-hour"]:
    rs = by.get(w)
    if not rs:
        continue
    tr = rs[0]["triples"]
    vals = [(r["heapMB_afterLoad"] - r["heapMB_base"]) * 2**20 / r["triples"] for r in rs]
    base = [r["heapMB_base"] for r in rs]
    st_ = [(r["heapMB_afterInit"] - r["heapMB_afterLoad"]) for r in rs]
    v = st.median(vals)
    bpt.append((v, w))
    print(f"  {w}: triples {tr}  base {base}  B/triple {[round(x) for x in vals]}  maint state MB {st_}")
    mrows.append(" & ".join([{"wikidata-live-hour": "Wikidata (QSE)", "wikidata-live-es-hour": "Wikidata (ES)"}.get(w, w.replace("lubm-u", "LUBM-").replace("era-", "ERA-")), num(tr), num(st.median(base)), num(round(st.median([r['heapMB_afterLoad'] for r in rs]))),
                             num(round(v)), num(round(st.median(st_)))]) + r"\\")
if bpt:
    bpt.sort()
    m("PFiveBptLo", f"{bpt[0][0]:.0f}")
    m("PFiveBptHi", f"{bpt[-1][0]:.0f}")
write("p5-memory.tex", r"""\begin{table}[t]
\centering
\caption{Memory with the stable heap measurement (heap occupancy after the last of three full collections; median of three runs, $b=1$ streams or hourly Wikidata). Base: heap before loading (parsed stream and shapes); heap: heap after loading the graph, before initialization (state not included); B/triple: growth during loading per triple (dictionary, three indexes, statistics); state: growth during initialization (targets, owners, report).}
\label{tab:memory}
\footnotesize
\setlength{\tabcolsep}{3pt}
\begin{tabular}{@{}lrrrrr@{}}
\toprule
Data & triples & base MB & heap MB & B/triple & state MB\\
\midrule
""" + "\n".join(mrows) + r"""
\bottomrule
\end{tabular}
\end{table}
""")

# ------------------------------------------------------------------ 5. EntitySchema: reference propagation and direct targets
print("== EntitySchema")
es = Index("p1-wikidata-es.jsonl", "p5-es.jsonl")
for g in ("hour", "10min"):
    w = f"wikidata-live-es-{g}"
    full = es.get("shivm-norouter", w, None, rep="2") or es.get("shivm-norouter", w, None)
    abl = None
    for r in jsonl("p5-es.jsonl"):
        if r["label"] == f"{w}|ablate=DELTA_K":
            abl = r
    if full and abl:
        print(f"  {g}: cover {full['meanCover']:.1f} vs without dK {abl['meanCover']:.1f}; changed owners {full['meanChangedOwners']:.1f} vs {abl['meanChangedOwners']:.1f}")
        m(f"PFiveEsRefCover{'H' if g == 'hour' else 'T'}", f"{full['meanCover'] - abl['meanCover']:.0f}")
        m(f"PFiveEsRefShare{'H' if g == 'hour' else 'T'}", f"{100*(full['meanCover'] - abl['meanCover'])/full['meanCover']:.0f}")
        m(f"PFiveEsRefChanged{'H' if g == 'hour' else 'T'}", f"{full['meanChangedOwners'] - abl['meanChangedOwners']:.1f}")
    o = es.reps("shivm", w, None, "mean_ms")
    recs = [es.field(sx, w, None, "mean_ms", rep=rp) for sx in ("full-ours", "filter-full") for rp in ("1", "2", "3")]
    recs = [x for x in recs if x]
    ors = [es.field("shivm", w, None, "mean_ms", rep=rp) for rp in ("1", "2", "3")]
    ors = [x for x in ors if x]
    if recs and ors:
        print(f"  {g}: ratio over all run pairs {min(recs)/max(ors):.0f}-{max(recs)/min(ors):.0f}; median-based {st.median(recs)/st.median(ors):.0f}")
        m(f"PFiveEsRatio{'H' if g == 'hour' else 'T'}", f"{st.median(recs)/st.median(ors):.0f}")
        m(f"PFiveEsRatioLo{'H' if g == 'hour' else 'T'}", f"{min(recs)/max(ors):.0f}")
        m(f"PFiveEsRatioHi{'H' if g == 'hour' else 'T'}", f"{max(recs)/min(ors):.0f}")
    d = None
    for r in jsonl("p5-es.jsonl"):
        if r["label"] == f"wikidata-live-es-direct-{g}|rep=1" and r["system"] == "shivm":
            d = r
    if d:
        print(f"  direct {g}: {d['mean_ms']:.2f} ms, results {d['initialResults']}, check {d.get('checkEqualsFull')}")

# ------------------------------------------------------------------ 6. Wikidata (QSE): ratio over run pairs
print("== Wikidata (QSE)")
wq = Index("final6-wikidata-live.jsonl", "p5-wikidata.jsonl")
for g in ("hour", "10min"):
    w = f"wikidata-live-{g}"
    recs = [wq.field(sx, w, None, "mean_ms", rep=rp) for sx in ("full-ours", "filter-full") for rp in ("1", "2", "3")]
    recs = [x for x in recs if x]
    ors = [wq.field("shivm", w, None, "mean_ms", rep=rp) for rp in ("1", "2", "3")]
    ors = [x for x in ors if x]
    if recs and ors:
        print(f"  {g}: recompute runs {[round(x) for x in recs]}; ours {[round(x,1) for x in ors]}; ratio range {min(recs)/max(ors):.0f}-{max(recs)/min(ors):.0f}; median {st.median(recs)/st.median(ors):.0f}")
        m(f"PFiveWdRatio{'H' if g == 'hour' else 'T'}", f"{st.median(recs)/st.median(ors):.0f}")
        m(f"PFiveWdRatioLo{'H' if g == 'hour' else 'T'}", f"{min(recs)/max(ors):.0f}")
        m(f"PFiveWdRatioHi{'H' if g == 'hour' else 'T'}", f"{max(recs)/min(ors):.0f}")
        m(f"PFiveWdRecSpread{'H' if g == 'hour' else 'T'}", f"{100*spread(recs):.0f}")

with open(os.path.join(TAB, "numbers-p5.tex"), "w", encoding="utf-8") as fh:
    for k, v in MAC.items():
        fh.write(f"\\newcommand{{\\{k}}}{{{v}}}\n")
print(len(MAC), "macros")
