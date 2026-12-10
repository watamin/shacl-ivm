"""Analysis of the P6 campaign (results/p6-*.jsonl, bench/run_p6.sh and run_p6b.sh):
  - DBSP and Ours in one campaign (b = 1 .. 10^5, DBSP with 1 and 8 workers)      -> tables/p6-feldera.tex
  - large batches on long streams, three runs each                                -> tables/p6-breakeven.tex
  - Wikidata with the real class hierarchy (QSE, EntitySchemas, direct targets)   -> tables/p6-hier.tex
  - speedup over Recompute (ours) with a nested bootstrap (seeds, then runs)       -> interval column of tables/f6-rq3-base.tex
and tables/numbers-p6.tex. Prints every derived number.
Usage: python3 paper/gen_p6.py
"""
import os
import random
import statistics as st

SRC = open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "gen_tables6.py"), encoding="utf-8").read()
exec(SRC.split("# ------------------------------------------------------------------ platform")[0])

MAC = {}
_write = write
WIDE = {"p6-breakeven.tex", "p7-knows.tex", "p8-onehop.tex", "p10-pshape.tex", "p11-oracle.tex"}


def write(name, body):   # single-column tables wider than a column are scaled to the column width
    if name in WIDE:
        body = body.replace("\\begin{tabular}", "\\resizebox{\\columnwidth}{!}{\\begin{tabular}", 1).replace("\\end{tabular}", "\\end{tabular}}", 1)
    _write(name, body)



def m(name, v):
    MAC[name] = v
    print(f"  \\{name} = {v}")


def med3(ix, sys, w, b, f="mean_ms"):
    return ix.reps(sys, w, b, f)


def medrep(ix, sys, w, b, f="mean_ms"):
    v = sorted(((r[f], k) for k, r in ((k, ix.get(sys, w, b, "42", k)) for k in "123") if r is not None), key=lambda x: x[0])
    return ix.get(sys, w, b, "42", v[(len(v) - 1) // 2][1]) if v else None


G3 = ["lubm-skg1", "era-es", "dbpedia1000"]
# DBSP with the optimized translation (P7b: shared path views, class-set joins) and Ours, one campaign, all b
fo = Index("p7-dbspopt-ours.jsonl")
fd = Index("p7-dbspopt.jsonl", "p7-dbspopt-long.jsonl")      # DBSP 1 worker
f8 = Index("p7-dbspopt-w8.jsonl", "p7-dbspopt-long-w8.jsonl")  # DBSP 8 workers
fold = Index("p6-feldera.jsonl", "p6-feldera-long.jsonl")    # DBSP, first translation (P6), for the comparison
P11 = os.path.exists(os.path.join(RES, "p11.done"))   # P11: equal windows, one build (final12)
lg = Index("p11-large.jsonl") if P11 else Index("p6-large.jsonl")                          # Ours / no router / Recompute (ours), b >= 10^4, long streams
fchk = jsonl("p7-dbspopt-long-check.jsonl") + jsonl("p7-dbspopt-check.jsonl")

# ------------------------------------------------------------------ 1. DBSP, same campaign
print("== DBSP vs Ours (same campaign; mean time per batch, median of three runs)")
rows, small, mid, large, large8, perTripleD, perTripleO, empties = [], [], [], [], [], [], [], []
for w in G3:
    first = True
    for b in BS + [30000, 100000]:
        o = med3(fo, "shivm", w, b)
        d = med3(fd, "feldera-dbsp", w, b)
        d8 = med3(f8, "feldera-dbsp", w, b)
        e = med3(fd, "feldera-dbsp", w, b, "emptyStep_p50_ms")
        ro = medrep(fo, "shivm", w, b)
        rd = medrep(fd, "feldera-dbsp", w, b)
        if o is None or d is None:
            continue
        empties.append(e)
        r = d / o
        if b <= 100:
            small.append(r)
        elif b == 10000:
            mid.append(r)
        elif b >= 30000:
            large.append(r)
            if d8:
                large8.append(d8 / o)
        if b >= 30000:
            perTripleD.append((d - e) / b * 1e3)
            perTripleO.append(o / b * 1e3)
        print(f"  {w} b={b}: ours {o:.4g} dbsp {d:.4g} ({r:.2f}x) w8 {d8} empty {e}")
        rows.append(" & ".join([NAMES[w] if first else "", num(b), ms(o), ms(d), ratio(d, o), ms(d8) if d8 else "--",
                                ratio(d8, o) if d8 else "--", ms(e),
                                num(round(ro["init_ms"], 1)) if ro else "--", num(round(rd["init_ms"], 1)) if rd else "--",
                                num(ro.get("heapMB_afterInit")) if ro else "--", num(ro.get("peakRssMB_afterInit")) if ro else "--",
                                num(rd.get("rssAfterInitMB")) if rd else "--", num(rd.get("peakRssMB")) if rd else "--"]) + r"\\")
        first = False
    rows.append(r"\midrule")
rows.pop()
m("PSixDbspEmptyLo", f"{min(empties):.2f}")
m("PSixDbspEmptyHi", f"{max(empties):.1f}")
m("PSixDbspSmallLo", f"{min(small):.0f}")
m("PSixDbspSmallHi", f"{max(small):.0f}")
m("PSixDbspSmallOneLo", f"{min(med3(fd,'feldera-dbsp',w,1)/med3(fo,'shivm',w,1) for w in G3):.0f}")
m("PSixDbspSmallOneHi", f"{max(med3(fd,'feldera-dbsp',w,1)/med3(fo,'shivm',w,1) for w in G3):,.0f}".replace(",", "{,}"))
m("PSixDbspMidLo", f"{min(mid):.1f}")
m("PSixDbspMidHi", f"{max(mid):.1f}")
m("PSixDbspLargeLo", f"{min(large):.1f}")
m("PSixDbspLargeHi", f"{max(large):.1f}")
m("PSixDbspEightLo", f"{min(large8):.1f}")
m("PSixDbspEightHi", f"{max(large8):.1f}")
mid8 = [med3(f8, "feldera-dbsp", w, 10000) / med3(fo, "shivm", w, 10000) for w in G3]
print("  w8/ours at 10^4:", [round(x, 2) for x in mid8])
m("PSixDbspEightMidLo", f"{min(mid8):.2f}")
m("PSixDbspEightMidHi", f"{max(mid8):.1f}")
m("PSixDbspPerTripleLo", f"{min(perTripleD):.2f}")
m("PSixDbspPerTripleHi", f"{max(perTripleD):.1f}")
m("PSixOursPerTripleLo", f"{min(perTripleO):.2f}")
m("PSixOursPerTripleHi", f"{max(perTripleO):.1f}")
ok = all(r.get("checkEqualsOurs") for r in fchk)
print("  DBSP checks equal to ours:", ok, len(fchk))
gain = [med3(fold, "feldera-dbsp", "dbpedia1000", b) / med3(fd, "feldera-dbsp", "dbpedia1000", b) for b in BS + [30000, 100000]]
print("  DBpedia: first translation / optimized:", [round(x, 2) for x in gain])
m("PSevDbpOptLo", f"{100*(1-1/min(gain)):.0f}"); m("PSevDbpOptHi", f"{100*(1-1/max(gain)):.0f}")
bj = {r["wl"].split("/")[0]: r for r in (__import__("json").loads(open(os.path.join(ROOT, "work/feldera/wl-opt", w, "build.json")).read().replace(":.", ":0.")) for w in G3 + ["star-k2"])}
for w, tag in (("lubm-skg1", "Lubm"), ("era-es", "Era"), ("dbpedia1000", "Dbp")):
    m(f"PSevViews{tag}", num(bj[w]["sql_views"])); m(f"PSevCompile{tag}", f"{bj[w]['sqlc_s'] + bj[w]['rustc_s']:.0f}")
# star-k2 with the optimized translation
if os.path.exists(os.path.join(RES, "p8b-stark2.jsonl")):   # P8b: star-k2 for both systems, 30 batches each
    sk = jsonl("p8b-stark2.jsonl"); sk8 = jsonl("p8b-stark2-w8.jsonl"); so = jsonl("p8b-stress-ours.jsonl")
else:
    sk = jsonl("p7-dbspopt.jsonl"); sk8 = jsonl("p7-dbspopt-w8.jsonl"); so = jsonl("p7-dbspopt-ours.jsonl")
skd = st.median(r["mean_ms"] for r in sk if r["label"].startswith("star-k2"))
skd8 = st.median(r["mean_ms"] for r in sk8 if r["label"].startswith("star-k2"))
sko = [r for r in so if r["label"].startswith("star-k2")][0]
skr = [r for r in sk if r["label"].startswith("star-k2")][0]
print(f"  star-k2: ours {sko['mean_ms']:.0f} dbsp {skd:.0f} w8 {skd8:.0f} init {skr['init_ms']:.0f} peak {skr['peakRssMB']}")
m("PSevStarOurs", f"{sko['mean_ms']/1000:.1f}"); m("PSevStarDbsp", f"{skd/1000:.2f}"); m("PSevStarRatio", f"{sko['mean_ms']/skd:.0f}")
m("PSevStarEight", f"{skd/skd8:.1f}"); m("PSevStarInit", f"{skr['init_ms']/1000:.0f}"); m("PSevStarPeak", f"{skr['peakRssMB']/1024:.1f}")
m("PSevStarOursInit", f"{sko['init_ms']/1000:.0f}"); m("PSevStarOursPeak", f"{sko.get('peakRssMB_end', sko.get('peakRssMB_afterInit', 0))/1024:.1f}")  # whole-run peak, like DBSP's peakRssMB
m("PSevStarOldDbsp", f"{st.median(r['mean_ms'] for r in jsonl('final4-feldera.jsonl') if r['label'].startswith('star-k2'))/1000:.1f}")
m("PSixDbspChecks", str(sum(len(r.get("checks", [])) for r in fchk)))
# memory: DBSP RSS after init vs our heap/RSS (b <= 10^4 runs)
drss = [medrep(fd, "feldera-dbsp", w, b)["rssAfterInitMB"] for w in G3 for b in BS]
oheap = [medrep(fo, "shivm", w, b)["heapMB_afterInit"] for w in G3 for b in BS]
orss = [medrep(fo, "shivm", w, b)["peakRssMB_afterInit"] for w in G3 for b in BS]
m("PSixDbspRssLo", num(min(drss)))
m("PSixDbspRssHi", f"{max(drss)/1000:.1f}")
m("PSixOursHeapLo", num(min(oheap)))
m("PSixOursHeapHi", num(max(oheap)))
m("PSixOursRssLo", f"{min(orss)/1000:.1f}")
m("PSixOursRssHi", f"{max(orss)/1000:.1f}")

# stress scenarios: P8 campaign (optimized translation; DBSP 1 worker x3 + 8 workers x1, Ours x3)
ps, ps8 = jsonl("p8-dbspstress.jsonl"), jsonl("p8-dbspstress-w8.jsonl")
pso = jsonl("p8b-stress-ours.jsonl") if os.path.exists(os.path.join(RES, "p8b.done")) else jsonl("p8-dbspstress-ours.jsonl")
def sel(rs, s): return [r for r in rs if r["label"].split("|")[0] == s and not r.get("failed")]
stress, sratio = [], []
for s_ in ("chain-k1", "chain-k4", "chain-k16", "hub-k4", "star-k1", "taxonomy-d5", "star-k2"):
    D, D8, O = sel(ps, s_), sel(ps8, s_), sel(pso, s_)
    if s_ == "star-k2" and not D:   # fall back to the P7 campaign
        D, D8, O = sel(sk, s_), sel(sk8, s_), sel(so, s_)
    if not (D and O):
        continue
    d, o = st.median(r["mean_ms"] for r in D), st.median(r["mean_ms"] for r in O)
    d8 = st.median(r["mean_ms"] for r in D8) if D8 else None
    rd = sorted(D, key=lambda r: r["mean_ms"])[len(D) // 2]; ro = sorted(O, key=lambda r: r["mean_ms"])[len(O) // 2]
    if s_ != "star-k2": sratio.append(d / o)
    print(f"  stress {s_}: ours {o:.3g} dbsp {d:.3g} ({d/o:.1f}x) w8 {d8}")
    stress.append(" & ".join([s_, "10", ms(o), ms(d), ratio(d, o), ms(d8) if d8 else "--", ratio(d8, o) if d8 else "--", ms(rd["emptyStep_p50_ms"]),
                              ms(ro["init_ms"]), ms(rd["init_ms"]), num(ro.get("heapMB_afterInit")),
                              num(ro.get("peakRssMB_afterInit")), num(rd.get("rssAfterInitMB")), num(rd.get("peakRssMB"))]) + r"\\")
sempty = [r["emptyStep_p50_ms"] for r in ps if not r.get("failed")]
m("PEightStressEmptyLo", f"{min(sempty):.2f}"); m("PEightStressEmptyHi", f"{max(sempty):.2f}")
m("PEightStressLo", f"{min(sratio):.1f}"); m("PEightStressHi", f"{max(sratio):.1f}")
pschk = jsonl("p8-dbspstress-check.jsonl")
print("  stress checks equal:", all(r.get("checkEqualsOurs") for r in pschk), len(pschk))
write("p6-feldera.tex", r"""\begin{table*}[t]
\centering
\caption{Generic incremental view maintenance (IVM): the shapes translated to SQL with recursive views and maintained by DBSP (Feldera), against our method, both measured on the same streams (median of three runs), with the optimized translation of \cref{sup:evaldetails}. Mean time per batch (ms) with one and eight DBSP workers (eight only for $b\ge10^4$ and the stress scenarios); ratio: DBSP over Ours; empty: DBSP time of a step without changes; init (ms); memory after initialization (MB; ours: JVM heap and process RSS, DBSP: process RSS) and DBSP peak RSS. One-off circuit compilation is not included. Stress scenarios ($b=10$): measured separately, both systems on the same batches (star-k2: one run each).}
\label{tab:feldera}
\footnotesize
\setlength{\tabcolsep}{3pt}
\begin{tabular}{@{}lrrrrrrrrrrrrr@{}}
\toprule
 & & \multicolumn{6}{c}{time per batch} & \multicolumn{2}{c}{init} & \multicolumn{4}{c}{memory}\\
\cmidrule(lr){3-8}\cmidrule(lr){9-10}\cmidrule(lr){11-14}
Data & $b$ & Ours & DBSP & ratio & DBSP$_8$ & ratio & empty & Ours & DBSP & Ours heap & Ours RSS & DBSP & DBSP peak\\
\midrule
""" + "\n".join(rows) + r"""
\midrule
""" + "\n".join(stress) + r"""
\bottomrule
\end{tabular}
\end{table*}
""")

# ------------------------------------------------------------------ 2. large batches, long streams
print("== large batches (long streams; median of three runs)")
rows, vsbest, rest = [], [], {}
for w in G3:
    first = True
    for b in (10000, 30000, 100000):
        o, n, r = med3(lg, "shivm", w, b), med3(lg, "shivm-norouter", w, b), med3(lg, "full-ours", w, b)
        rs = med3(lg, "shivm", w, b, "meanRecomputedShapes")
        top = lg.field("shivm", w, b, "ivmTopShapes")
        oo = [lg.field("shivm", w, b, "mean_ms", "42", k) for k in "123"]
        rr = [lg.field("full-ours", w, b, "mean_ms", "42", k) for k in "123"]
        vb = o / min(n, r)
        vsbest.append((vb, w, b))
        rest[(w, b)] = (o, n, r)
        print(f"  {w} b={b}: ours {o:.3g} [{min(oo):.3g}-{max(oo):.3g}] norouter {n:.3g} recompute {r:.3g} [{min(rr):.3g}-{max(rr):.3g}] vs best {vb:.2f} recomputed {rs:.1f}/{top}")
        rows.append(" & ".join([NAMES[w] if first else "", num(b), ms(o), ms(n), ms(r), ratio(r, o), f"{vb:.2f}",
                                f"{rs:.1f}/{top}"]) + r"\\")
        first = False
    rows.append(r"\midrule")
rows.pop()
checks = [lg.field("shivm", w, b, "checkEqualsFull") for w in G3 for b in (10000, 30000, 100000)]
print("  checks:", checks)
small_b = [x for x in vsbest if x[2] == 10000]
m("PSixBestLo", f"{min(x[0] for x in vsbest):.2f}")
m("PSixBestHi", f"{max(x[0] for x in vsbest):.2f}")
m("PSixBestTenKHi", f"{max(x[0] for x in small_b):.2f}")
o, n, r = rest[("lubm-skg1", 30000)]
m("PSixLubmThirtyOurs", ms(o)); m("PSixLubmThirtyNoR", ms(n)); m("PSixLubmThirtyRec", ms(r))
o, n, r = rest[("lubm-skg1", 100000)]
m("PSixLubmHundredOurs", ms(o)); m("PSixLubmHundredNoR", ms(n)); m("PSixLubmHundredRec", ms(r))
m("PSixLubmOverThirty", f"{100*(rest[('lubm-skg1',30000)][0]/rest[('lubm-skg1',30000)][2]-1):.0f}")
m("PSixLubmOverHundred", f"{100*(rest[('lubm-skg1',100000)][0]/rest[('lubm-skg1',100000)][2]-1):.0f}")
o, n, r = rest[("dbpedia1000", 100000)]
m("PSixDbpHundredOurs", ms(o)); m("PSixDbpHundredNoR", ms(n)); m("PSixDbpHundredRec", ms(r))
write("p6-breakeven.tex", r"""\begin{table}[t]
\centering
\caption{Large batches on long streams (400{,}000 held-out triples; 10 measured batches at $b=10^4$, 12 at $3\cdot10^4$ and $10^5$; three runs each, median of the mean time per batch in ms, every system on the same batches after the same warm-up; the end-of-stream check passed). Ours routes each touched shape to owner replacement or recomputation (router of \cref{M-sec:maint:router} of the paper); no router always replaces owners. Ratio: Recompute (ours) over Ours. vs best: Ours over the better of the two routes. Rec.\ shapes: shapes recomputed per batch / maintained top shapes.}
\label{tab:breakeven}
\footnotesize
\setlength{\tabcolsep}{3pt}
\begin{tabular}{@{}lrrrrrrr@{}}
\toprule
Data & $b$ & Ours & no router & Recomp. & ratio & vs best & rec.\ shapes\\
\midrule
""" + "\n".join(rows) + r"""
\bottomrule
\end{tabular}
\end{table}
""")

# ------------------------------------------------------------------ 3. Wikidata with the real class hierarchy
print("== Wikidata with the upward wdt:P279 closure")
hi = Index("p11-hier.jsonl") if P11 else Index("p6-hier.jsonl")
HN = [("qse", "QSE shapes"), ("es", "EntitySchemas"), ("esdirect", "EntitySchemas, direct targets"),
      ("esdirect-nohier", "same, no hierarchy")]
rows = []
for key, name in HN:
    for g in ("hour", "10min"):
        w = f"wikidata-{key}-{g}"
        if hi.get("shivm", w, None) is None:
            continue
        o = med3(hi, "shivm", w, None, "p50_ms")
        om = med3(hi, "shivm", w, None, "mean_ms")
        n = med3(hi, "shivm-norouter", w, None)
        r = med3(hi, "full-ours", w, None)
        r1 = hi.get("shivm", w, None)
        print(f"  {w}: ours mean {om:.4g} p50 {o:.4g} norouter {n:.4g} recompute {r:.4g} ratio {r/om:.0f} "
              f"init results {r1['initialResults']} cover {r1['meanCover']:.0f} changed {r1['meanChangedOwners']:.0f} "
              f"recomputed shapes {r1['meanRecomputedShapes']:.1f} subclass edits {r1['subclassEdits']} check {r1.get('checkEqualsFull')}")
        rows.append(" & ".join([name, "hourly" if g == "hour" else "10 min", num(r1["initialResults"]), ms(om), ms(n), ms(r),
                                ratio(r, om), cnt(r1["meanCover"]), cnt(r1["meanChangedOwners"]),
                                "yes" if r1.get("checkEqualsFull") else "no"]) + r"\\")
        tag = {"qse": "Qse", "es": "Es", "esdirect": "Esd", "esdirect-nohier": "Esdn"}[key] + ("H" if g == "hour" else "T")
        m(f"PSixHier{tag}Ratio", f"{r/om:.0f}")
        m(f"PSixHier{tag}Ours", ms(om))
        m(f"PSixHier{tag}NoR", ms(n))
        m(f"PSixHier{tag}Rec", ms(r))
m("PSixHierQseResults", f"{hi.get('shivm','wikidata-qse-hour',None)['initialResults']/1e6:.1f}")
m("PSixHierSubclassH", num(int(hi.get('shivm', 'wikidata-qse-hour', None)['subclassEdits'])))
m("PSixHierSubclassT", num(int(hi.get('shivm', 'wikidata-qse-10min', None)['subclassEdits'])))
pb = [r for r in jsonl("p6-hier-perbatch.jsonl")]
# per-batch rows: [latency_ns, cover, changed, subclassEdits, typeEdits]; compare batches with/without subclass edits
for r in pb:
    if r["system"] != "shivm-norouter":
        continue
    a = [x[0] / 1e6 for x in r["rows"] if x[3] > 0]
    z = [x[0] / 1e6 for x in r["rows"] if x[3] == 0]
    ca = [x[1] for x in r["rows"] if x[3] > 0]
    cz = [x[1] for x in r["rows"] if x[3] == 0]
    if a and z:
        print(f"  {r['label']} norouter: with subclass edits n={len(a)} median {st.median(a):.3g} ms cover {st.median(ca):.0f}; "
              f"without n={len(z)} median {st.median(z):.3g} ms cover {st.median(cz):.0f}")
        if r["label"].startswith("wikidata-qse-10min"):
            m("PSixHierSubN", str(len(a)))
            m("PSixHierSubMs", ms(st.median(a)))
            m("PSixHierNoSubMs", ms(st.median(z)))
            m("PSixHierSubCover", num(round(st.median(ca))))
            m("PSixHierNoSubCover", num(round(st.median(cz))))
write("p6-hier.tex", r"""\begin{table*}[t]
\centering
\caption{Wikidata with the real class hierarchy: the graph of the day plus the upward \texttt{wdt:P279} closure of every class it uses (fetched from the Wikidata Query Service, edges of edited items excluded; each edge also as \texttt{rdfs:subClassOf}). QSE shapes with \sh{nodeKind} corrected. Mean time per batch (ms) on the whole stream after the same warm-up for every system (Ours and no router: median of three runs; Recompute (ours): median of three runs, one run for QSE); ratio: Recompute (ours) over Ours; cover and changed: mean owners per batch; check: report equal to recomputation at the end of the stream.}
\label{tab:hier}
\footnotesize
\setlength{\tabcolsep}{3pt}
\begin{tabular}{@{}llrrrrrrrl@{}}
\toprule
Shapes & stream & results & Ours & no router & Recomp. & ratio & cover & changed & check\\
\midrule
""" + "\n".join(rows) + r"""
\bottomrule
\end{tabular}
\end{table*}
""")

# ------------------------------------------------------------------ 4. nested bootstrap (seeds, then runs)
print("== speedup over Recompute (ours): nested bootstrap over seeds and runs")
P9 = os.path.exists(os.path.join(RES, "p9.done"))
nb = Index("p9-rq3.jsonl") if P9 else Index("final6-rq3-ours.jsonl", "p5-reps.jsonl", "p6-seeds.jsonl")
rng = random.Random(42)
rows, widths = [], []
for w in RQ3W:
    for b in BS:
        per = []
        for s in ("42", "1", "2", "3", "4"):
            o = [nb.field("shivm", w, b, "mean_ms", s, k) for k in "123"]
            r = [nb.field("full-ours", w, b, "mean_ms", s, k) for k in "123"]
            o, r = [x for x in o if x], [x for x in r if x]
            if o and r:
                per.append((o, r))
        if len(per) < 3:
            continue
        nruns = min(min(len(o), len(r)) for o, r in per)
        point = sum(st.median(r) for _, r in per) / sum(st.median(o) for o, _ in per)
        bs = []
        for _ in range(10000):
            so = sr = 0.0
            for _ in per:
                o, r = per[rng.randrange(len(per))]
                so += st.median([o[rng.randrange(len(o))] for _ in o])
                sr += st.median([r[rng.randrange(len(r))] for _ in r])
            bs.append(sr / so)
        bs.sort()
        lo, hi_ = bs[249], bs[9749]
        widths.append(((hi_ - lo) / point, w, b))
        print(f"  {w} b={b}: {point:.1f} [{lo:.1f}, {hi_:.1f}] seeds {len(per)} runs/seed >= {nruns}")
        rows.append(" & ".join([NAMES.get(w, w), num(b), str(len(per)), str(nruns), ratio(point, 1), ratio(lo, 1), ratio(hi_, 1)]) + r"\\")
        m("PSixCI" + MW[w] + BW[b], ratio(lo, 1).replace(r"$\times$", "") + "--" + ratio(hi_, 1).replace(r"$\times$", ""))   # interval column of tab:rq3base
widths.sort()
m("PSixCIRelMed", f"{100*st.median([x[0] for x in widths]):.0f}")
m("PSixCIRelMax", f"{100*widths[-1][0]:.0f}")
print("  widest:", widths[-1])
# the intervals appear as a column of tables/f6-rq3-base.tex (gen_tables6.py), labeled tab:ci as well

# ------------------------------------------------------------------ 5. b=1 steady state (per-batch latencies, seed 42 run 1)
print("== b=1: first quarter of the measured batches vs the rest (Ours)")
fq, drop = [], []
LATF = "p9-lat.jsonl" if P9 else "final6-lat.jsonl"
for r in jsonl(LATF):
    d = lab(r)
    if r["system"] != "shivm" or d.get("b") != "1" or not r["label"].endswith("s=42|rep=1"):
        continue
    x = r["lat_us"]; q = len(x) // 4
    a_, f_, rest_ = st.mean(x), st.mean(x[:q]), st.mean(x[q:])
    fq.append(f_ / rest_); drop.append(1 - rest_ / a_)
    print(f"  {d['w']}: n={len(x)} mean {a_:.2f} first quarter {f_:.2f} rest {rest_:.2f} us")
m("PSixWarmFirstLo", f"{min(fq):.1f}"); m("PSixWarmFirstHi", f"{max(fq):.1f}")
m("PSixWarmDropLo", f"{100*min(drop):.0f}"); m("PSixWarmDropHi", f"{100*max(drop):.0f}")
# equal windows: Recompute (ours) is measured on 30 batches at b <= 100; compare with Ours over its first 30 measured batches
recm = {r["label"]: r["mean_ms"] for r in jsonl("p9-rq3.jsonl" if P9 else "final6-rq3-ours.jsonl") if r["system"] == "full-ours" and r["label"].endswith("s=42|rep=1")}
half, f30, rat30, ratall = [], [], [], []
for r in jsonl(LATF):
    d = lab(r)
    if r["system"] != "shivm" or d.get("b") != "1" or r["label"] not in recm:
        continue
    x = r["lat_us"]; h = len(x) // 2
    half.append(st.mean(x[h:]) / st.mean(x[:h])); f30.append(st.mean(x[:30]) / st.mean(x))
    rat30.append(recm[r["label"]] * 1000 / st.mean(x[:30])); ratall.append(recm[r["label"]] * 1000 / st.mean(x))
print(f"  b=1 halves {min(half):.2f}-{max(half):.2f}; first30/all {min(f30):.2f}-{max(f30):.2f}; ratio equal window {min(rat30):.0f}-{max(rat30):.0f} vs {min(ratall):.0f}-{max(ratall):.0f}")
m("PSixWarmHalfLo", f"{min(half):.2f}"); m("PSixWarmHalfHi", f"{max(half):.2f}")
m("PSixWinThirtyLo", f"{min(f30):.1f}"); m("PSixWinThirtyHi", f"{max(f30):.1f}")
m("PSixWinRatioLo", num(round(min(rat30)))); m("PSixWinRatioHi", num(round(max(rat30))))

# ------------------------------------------------------------------ 6. knows-cycle stress (empty covers, large backward searches)
print("== knows: targets in a 100-node component, edits in a strongly connected component of n nodes (b=10)")
kn = Index("p11-knows.jsonl") if P11 else Index("p7-knows.jsonl")
rows = []; kworst = 0; kworstnr = 0
for n in (10000, 100000, 1000000):
    w = f"knows-n{n}"
    o, nr, rc = med3(kn, "shivm", w, 10), kn.field("shivm-norouter", w, 10, "mean_ms"), med3(kn, "full-ours", w, 10)
    cfg = kn.field("shivm-norouter", w, 10, "meanConfigs"); rs = kn.field("shivm", w, 10, "meanRecomputedShapes")
    ok = kn.field("shivm", w, 10, "checkEqualsFull") and kn.field("shivm-norouter", w, 10, "checkEqualsFull")
    print(f"  n={n}: ours {o:.3g} norouter {nr:.3g} recompute {rc:.3g} configs/batch {cfg:.0f} recomputed share {rs:.2f} checks {ok}")
    rows.append(" & ".join([num(n), ms(nr), num(round(cfg)), ms(o), f"{100*rs:.0f}\\%", ms(rc), ratio(nr, rc), ratio(o, rc)]) + r"\\")
    tag = {10000: "A", 100000: "B", 1000000: "C"}[n]
    kworst = max(kworst, o / rc); kworstnr = max(kworstnr, nr / rc)
    m(f"PSevKnows{tag}NoR", ms(nr)); m(f"PSevKnows{tag}Ours", ms(o)); m(f"PSevKnows{tag}Rec", ms(rc))
m("PSevKnowsWorst", f"{kworst:.1f}"); m("PSevKnowsNoRWorst", num(round(kworstnr)))
m("PSevKnowsRecShare", f"{100*kn.field('shivm', 'knows-n1000000', 10, 'meanRecomputedShapes'):.0f}")
write("p7-knows.tex", r"""\begin{table}[t]
\centering
\caption{Empty covers, large searches: path \texttt{ex:knows*} from 100 target nodes in a separate component; batches of 10 edit \ex{knows} edges inside a strongly connected component of $n$ nodes (ring plus two random out-edges per node), so every cover is empty. Mean time per batch (ms); Ours and Recompute (ours): median of three runs on the same batches; configs: configurations visited by the backward searches per batch; routed: share of updates the router routes to recomputation; over Recomp.: no router and Ours over Recompute (ours). Every check passed.}
\label{tab:knows}
\footnotesize
\setlength{\tabcolsep}{3pt}
\begin{tabular}{@{}rrrrrrrr@{}}
\toprule
 & & & & & & \multicolumn{2}{c}{over Recomp.}\\
\cmidrule(lr){7-8}
$n$ & no router & configs & Ours & routed & Recomp. & no router & Ours\\
\midrule
""" + "\n".join(rows) + r"""
\bottomrule
\end{tabular}
\end{table}
""")

# ------------------------------------------------------------------ 7. EntitySchema translation vs PyShEx (work/shex-check)
print("== EntitySchemas: PyShEx on the ShEx text vs our evaluator on the translation, sampled direct instances")
import csv
sx = list(csv.DictReader(open(os.path.join(ROOT, "work/shex-check/results.tsv")), delimiter="\t"))
full = [r for r in sx if r["agree"] == r["sample"]]
part = [r for r in sx if r["agree"] != r["sample"]]
for r in sx: print("  ", r)
m("PSevShexSchemas", str(len(sx))); m("PSevShexFull", str(len(full)))
m("PSevShexFullNodes", num(sum(int(r["sample"]) for r in full)))
m("PSevShexPartName", ",".join(r["schema"] for r in part))
m("PSevShexPartDiff", str(sum(int(r["sample"]) - int(r["agree"]) for r in part)))
m("PSevShexPartN", str(sum(int(r["sample"]) for r in part)))
m("PSevShexPartAgree", str(sum(int(r["agree"]) for r in part)))
m("PSevShexBothReject", num(sum(int(r["ours_nonconforming"]) for r in full)))

with open(os.path.join(TAB, "numbers-p6.tex"), "w", encoding="utf-8") as fh:
    for k, v in MAC.items():
        fh.write(f"\\newcommand{{\\{k}}}{{{v}}}\n")
print(len(MAC), "macros")

# ------------------------------------------------------------------ 8. one-hop heuristic baseline (P8)
if os.path.exists(os.path.join(RES, "p8.done")):
    print("== one-hop heuristic vs Ours (P8)")
    oh = jsonl("p8-onehop.jsonl")
    byk = {(r["system"], r["label"]): r for r in oh}
    labels = list(dict.fromkeys(r["label"] for r in oh))
    ONAMES = dict(NAMES); ONAMES.update({"cgmes": "CGMES MicroGrid, hourly", "cgmes-dm-microgrid": "CGMES MicroGrid, diff.\\ models", "bearb-hour": "BEAR-B, hourly",
                                         "bearb-day": "BEAR-B, daily", "wikidata-live-nk-hour": "Wikidata (QSE)", "wikidata-live-es-hour": "Wikidata (ES)"})
    rows, prev, wrong, missf, slow = [], None, 0, [], []
    for L in labels:
        a, o = byk.get(("shivm-onehop", L)), byk.get(("shivm", L))
        if not (a and o):
            continue
        w = L.split("|")[0]; b = L.split("|")[1][2:]
        miss, extra, full = a["checkMissing"], a["checkExtra"], a["checkFullResults"]
        if miss or extra: wrong += 1
        missf.append((miss / full if full else 0, w, b)); slow.append(a["mean_ms"] / o["mean_ms"])
        assert o["checkEqualsFull"], L
        if prev is not None and w != prev: rows.append(r"\midrule")
        rows.append(" & ".join([ONAMES.get(w, w) if w != prev else "", num(int(b)) if b.isdigit() else b, ms(o["mean_ms"]), ms(a["mean_ms"]),
                                ratio(a["mean_ms"], o["mean_ms"]), num(miss), num(extra), num(full)]) + r"\\")
        prev = w
    print(f"  runs {len(slow)}, wrong {wrong}, max missing share {max(missf)}, one-hop/ours {min(slow):.2f}-{max(slow):.2f}")
    m("PEightOneHopRuns", str(len(slow))); m("PEightOneHopWrong", str(wrong))
    m("PEightOneHopMissMax", f"{100*max(missf)[0]:.0f}"); m("PEightOneHopMissWhere", ONAMES.get(max(missf)[1], max(missf)[1]))
    m("PEightOneHopSlowLo", f"{min(slow):.2f}"); m("PEightOneHopSlowHi", f"{max(slow):.1f}")
    write("p8-onehop.tex", r"""\begin{table}[t]
\centering
\caption{One-hop heuristic: after every batch, re-evaluate only the owners among the subjects and objects of changed triples (targets maintained as in our method), against our method (one run each, on the same batches). Mean time per batch (ms); $b$: real or dm, the batches of the real stream or of the difference models; ratio: one-hop over Ours; missing and extra: results in which the final one-hop report differs from recomputation (multiset difference), and the size of the correct report. Our final report equaled recomputation in every run.}
\label{tab:onehop}
\footnotesize
\setlength{\tabcolsep}{3pt}
\begin{tabular}{@{}lrrrrrrr@{}}
\toprule
Data & $b$ & Ours & one-hop & ratio & missing & extra & results\\
\midrule
""" + "\n".join(rows) + r"""
\bottomrule
\end{tabular}
\end{table}
""")

# ------------------------------------------------------------------ 9. JVM sensitivity (P9 step G) and load time of Ours (R3)
if P9 and os.path.exists(os.path.join(RES, "p9-gc.jsonl")):
    print("== JVM: serial collector without -Xms vs parallel collector (8 threads, -Xms8g)")
    gc = jsonl("p9-gc.jsonl"); rat, rss_s, rss_p = [], [], []
    for w in G3:
        for b in (1, 100, 10000):
            se = [r for r in gc if r["label"].startswith(f"{w}|b={b}|") and r["label"].endswith("gc=serial")]
            pa = [r for r in gc if r["label"].startswith(f"{w}|b={b}|") and r["label"].endswith("gc=parallel8")]
            if not (se and pa): continue
            a, c = st.median(r["mean_ms"] for r in se), st.median(r["mean_ms"] for r in pa)
            rat.append(a / c); rss_s.append(st.median(r["peakRssMB_afterInit"] for r in se)); rss_p.append(st.median(r["peakRssMB_afterInit"] for r in pa))
            print(f"  {w} b={b}: serial {a:.4g} parallel8 {c:.4g} ({a/c:.2f}) RSS {rss_s[-1]} vs {rss_p[-1]}")
    m("PNineGcLo", f"{min(rat):.2f}"); m("PNineGcHi", f"{max(rat):.2f}")
    m("PNineRssSerialLo", f"{min(rss_s)/1000:.1f}"); m("PNineRssSerialHi", f"{max(rss_s)/1000:.1f}")
    ld = [r["load_s"] for r in jsonl("p9-rq3.jsonl") if r["system"] == "shivm" and lab(r)["w"] in G3]
    m("PNineLoadLo", f"{min(ld):.1f}"); m("PNineLoadHi", f"{max(ld):.1f}")

# ------------------------------------------------------------------ 10. RQ3 in one campaign (P9): headline numbers and run-to-run dispersion
if P9:
    print("== RQ3 (P9): Ours and Recompute (ours) on the same measured batches, 5 seeds x 3 runs")
    q = Index("p9-rq3.jsonl", "p9-variants.jsonl", "p9-base.jsonl")
    mean5 = lambda sy, w, b, f="mean_ms": st.mean(q.seeds(sy, w, b, f)) if q.seeds(sy, w, b, f) else None
    W5 = ["lubm-skg1", "era-es", "dbpedia1000", "lubm-mkg1", "cgmes-realgrid"]
    o1 = [mean5("shivm", w, 1) for w in W5]; r1 = [mean5("full-ours", w, 1) for w in W5]
    g1 = [r / o for r, o in zip(r1, o1)]
    m("PNineAtomUsLo", f"{1000*min(o1):.1f}"); m("PNineAtomUsHi", num(round(1000*max(o1))))
    m("PNineRecMsLo", f"{min(r1):.1f}"); m("PNineRecMsHi", num(round(max(r1))))
    m("PNineGainLo", num(round(min(g1)))); m("PNineGainHi", num(round(max(g1))))
    ne = [q.reps("shivm", w, 1, "fracNonEmptyCover") for w in W5[:4]]
    m("PNineNonEmptyLo", f"{100*min(ne):.0f}"); m("PNineNonEmptyHi", f"{100*max(ne):.0f}")
    m("PNineNonEmptyRG", f"{100*q.reps('shivm', 'cgmes-realgrid', 1, 'fracNonEmptyCover'):.0f}")
    nu = [q.reps("shivm", w, 1, "mean_nonEmpty_ms") for w in W5]
    ng = [q.reps("full-ours", w, 1, "mean_ms") / x for w, x in zip(W5, nu)]
    m("PNineNonEmptyUsLo", f"{1000*min(nu):.1f}"); m("PNineNonEmptyUsHi", num(round(1000*max(nu))))
    m("PNineNonEmptyGainLo", num(round(min(ng)))); m("PNineNonEmptyGainHi", num(round(max(ng), -1)))
    jr, jm = [], []
    for w in W5:
        for b in BS:
            j, r = q.reps("jena-full", w, b, "mean_ms"), q.reps("full-ours", w, b, "mean_ms")
            if j and r: jr.append(j / r); jm.append(j)
    m("PNineJenaLo", f"{min(jr):.1f}"); m("PNineJenaHi", f"{max(jr):.0f}")
    m("PNineJenaMsLo", f"{min(jm):.0f}"); m("PNineJenaSHi", f"{max(jm)/1000:.1f}")
    g4 = [mean5("full-ours", w, 10000) / mean5("shivm", w, 10000) for w in W5[:4]]
    m("PNineGainFourLo", f"{min(g4):.2f}"); m("PNineGainFourHi", f"{max(g4):.1f}")
    dl = [q.get("shivm", w, 10000)["meanSplitApplyDelta_ms"] / q.get("shivm", w, 10000)["mean_ms"] for w in W5[:4]]
    m("PNineDeltaLo", f"{100*min(dl):.0f}"); m("PNineDeltaHi", f"{100*max(dl):.0f}")
    sh = [q.reps("shivm-shape", w, 1, "mean_ms") / q.reps("shivm", w, 1, "mean_ms") for w in W5]
    m("PNineShapeLo", num(round(min(sh)))); m("PNineShapeHi", num(round(max(sh), -1)))
    chk = [r for r in jsonl("p9-rq3.jsonl") + jsonl("p9-variants.jsonl") if "checkEqualsFull" in r]
    m("PNineChecks", num(len(chk))); m("PNineChecksOk", num(sum(bool(r["checkEqualsFull"]) for r in chk)))
    print("== dispersion (max-min)/median over the three runs, seed 42 (P9)")
    meds, mx, over = [], [], {}
    for name, sy in [("Ours", "shivm"), ("Recompute (ours)", "full-ours"), ("Jena", "jena-full"), ("TopBraid", "topbraid-full"), ("ShaclSail", "rdf4j-shaclsail")]:
        v = []
        for w in W5:
            for b in BS:
                x = [q.field(sy, w, b, "mean_ms", "42", r) for r in "123"]
                x = [y for y in x if y is not None]
                if len(x) >= 2: v.append(((max(x) - min(x)) / st.median(x), w, b))
        if not v: continue
        v.sort(); meds.append(st.median(a for a, _, _ in v)); mx.append(v[-1])
        over[name] = (sum(1 for a, _, _ in v if a > 0.10), len(v))
        print(f"  {name}: n={len(v)} median {100*meds[-1]:.1f}% max {100*v[-1][0]:.1f}% ({v[-1][1]} b={v[-1][2]}) >10%: {over[name]}")
    m("PNineDispMedLo", f"{100*min(meds):.0f}"); m("PNineDispMedHi", f"{100*max(meds):.0f}")
    top = max(mx); m("PNineDispMax", f"{100*top[0]:.0f}"); m("PNineDispMaxWhere", f"{NAMES[top[1]]} $b={num(top[2])}$")
    m("PNineDispOursN", f"{over['Ours'][0]} of {over['Ours'][1]}")
    m("PNineDispSailN", f"{over.get('ShaclSail', (0, 0))[0]} of {over.get('ShaclSail', (0, 0))[1]}")

PSHAPE_ROWS, PSHAPE_ROUTER = [], {}   # merged into one table (p10-pshape.tex) after section 12
# ------------------------------------------------------------------ 11. owner granularity (P10): top-shape owners vs property-shape parts
if os.path.exists(os.path.join(RES, "p10-pshape.jsonl")):
    print("== owner granularity: owner (top shape, focus) vs parts (own components, each sh:property child), router off")
    P10 = [("wikidata-qse-hour", "Wikidata (QSE), hourly", 2), ("wikidata-qse-10min", "Wikidata (QSE), 10 min", 10),
           ("wikidata-es-hour", "Wikidata (ES), hourly", 2), ("wikidata-es-10min", "Wikidata (ES), 10 min", 10),
           ("bearb-hour", "BEAR-B, hourly", 50), ("cgmes-hourly", "CGMES MicroGrid, hourly", 3),
           ("dbpedia1000-b100", "DBpedia, $b=100$", 50), ("dbpedia1000-b10000", "DBpedia, $b=10^4$", 5),
           ("lubm-skg1-b100", "LUBM-S, $b=100$", 50), ("cgmes-realgrid-b100", "CGMES RG, $b=100$", 50)]
    pr = jsonl("p10-pshape.jsonl"); rows = []; rat = []; ok = n = 0
    for key, name, wu in P10:
        a = [r for r in pr if r["system"] == "shivm-norouter" and r["label"].split("|")[0] == key]
        c = [r for r in pr if r["system"] == "shivm-pshape" and r["label"].split("|")[0] == key]
        if not (a and c): continue
        for r in a + c:
            if r.get("checkEqualsFull") is not None: n += 1; ok += bool(r["checkEqualsFull"])
        ta, tc = st.median(r["mean_ms"] for r in a), st.median(r["mean_ms"] for r in c)
        r0 = c[0]; nb = r0["measuredBatches"] + wu
        ev = r0["meanOwnerEvals"]; parts = r0["partEvals"] / nb / ev if ev else None
        rat.append((ta / tc, name))
        print(f"  {name}: owner {ta:.4g} parts {tc:.4g} ({ta/tc:.2f}) owners/batch {ev:.1f} parts/owner eval {parts}")
        PSHAPE_ROWS.append((name, [ms(ta), ms(tc), f"{ta/tc:.2f}", cnt(ev), "--" if parts is None else f"{parts:.1f}"]))
    if PSHAPE_ROWS:
        m("PTenGainLo", f"{min(rat)[0]:.2f}"); m("PTenGainHi", f"{max(rat)[0]:.1f}"); m("PTenGainHiWhere", max(rat)[1])
        m("PTenChecks", f"{ok}/{n}")

# ------------------------------------------------------------------ 12. router against a per-batch oracle; router with split owners (P11)
if P11:
    print("== router vs per-batch oracle (min of owner replacement and recomputation per batch, run 1 of each, same batches)")
    lat = {}
    for r in jsonl("p11-lat.jsonl"):
        lat[(r["system"], r["label"])] = r["lat_us"]
    rows, orat = [], []
    RS = [("cgmes|b=real", "CGMES MicroGrid, hourly"), ("cgmes-dm-microgrid|b=dm", "CGMES MicroGrid, diff.\\ models"),
          ("cgmes-dm-fullgrid|b=dm", "CGMES FullGrid, diff.\\ models"), ("bearb-day", "BEAR-B, daily"), ("bearb-hour", "BEAR-B, hourly"),
          ("wikidata-live-hour", "Wikidata (QSE), hourly"), ("wikidata-live-10min", "Wikidata (QSE), 10 min"),
          ("wikidata-live-es-hour", "Wikidata (ES), hourly"), ("wikidata-live-es-10min", "Wikidata (ES), 10 min")]
    RS += [(f"{w}|b={b}", f"{NAMES[w]}, $b={num(b)}$") for w in G3 for b in (10000, 30000, 100000)]
    RS += [(f"knows-n{n}|b=10", f"knows, $n={num(n)}$") for n in (10000, 100000, 1000000)]
    RS += [(f"{x}|b=10", x) for x in ("chain-k1", "chain-k16", "chain-k64", "hub-k4", "hub-k16", "star-k1", "taxonomy-d5")]
    RS += [("wikidata-qse-hour", "Wikidata (QSE), hierarchy, hourly"), ("wikidata-qse-10min", "Wikidata (QSE), hierarchy, 10 min"),
           ("wikidata-es-hour", "Wikidata (ES), hierarchy, hourly"), ("wikidata-es-10min", "Wikidata (ES), hierarchy, 10 min")]

    def runs(sy, key):
        v = [lat.get((sy, f"{key}|rep={k}")) for k in "123"]
        return [x for x in v if x]

    def permed(v):   # per-batch median over runs
        return [st.median(col) for col in zip(*v)]
    for key, name in RS:
        a, n_, r_ = runs("shivm", key), runs("shivm-norouter", key), runs("full-ours", key)
        if not (a and n_ and r_) or len({len(x) for x in a + n_ + r_}) != 1:
            if a: print("  skip", key, [len(x) for x in a], [len(x) for x in n_], [len(x) for x in r_])
            continue
        nm, rmed = permed(n_), permed(r_)
        orc = st.mean(min(x, y) for x, y in zip(nm, rmed))
        ma, mn, mr = st.median(st.mean(x) for x in a), st.mean(nm), st.mean(rmed)
        orat.append((ma / orc, name))
        print(f"  {name}: runs {len(a)}/{len(n_)}/{len(r_)} ours {ma/1000:.4g} norouter {mn/1000:.4g} recompute {mr/1000:.4g} oracle {orc/1000:.4g} ours/oracle {ma/orc:.2f}")
        rows.append(" & ".join([name, ms(ma / 1000), ms(mn / 1000), ms(mr / 1000), ms(orc / 1000), f"{ma/orc:.2f}", f"{min(mn, mr)/orc:.2f}"]) + r"\\")
    if rows:
        write("p11-oracle.tex", r"""\begin{table}[t]
\centering
\caption{The router against a per-batch oracle that takes, for each batch, the faster of owner replacement (no router) and recomputation on the same batches, each batch's latency being the median over the runs of that system (three runs; one for no router on the stress and \ex{knows} scenarios and for recomputation of Wikidata (QSE) with the hierarchy). Mean ms per batch; Ours: median of three runs. Ours/or.\ and best/or.: the router and the better route over the oracle. The oracle is not a lower bound: the router chooses per shape, the oracle per batch. As means of per-batch medians, no router and Recomp.\ may differ slightly from Table~\ref{M-tab:real} of the paper and Tables~\ref{tab:hier} and~\ref{tab:knows}.}
\label{tab:oracle}
\footnotesize
\setlength{\tabcolsep}{3pt}
\begin{tabular}{@{}lrrrrrr@{}}
\toprule
Stream & Ours & no router & Recomp. & oracle & Ours/or. & best/or.\\
\midrule
""" + "\n".join(rows) + r"""
\bottomrule
\end{tabular}
\end{table}
""")
        m("PElevOracleLo", f"{min(orat)[0]:.2f}"); m("PElevOracleHi", f"{max(orat)[0]:.1f}"); m("PElevOracleHiWhere", max(orat)[1])
        m("PElevOracleMed", f"{st.median(x for x, _ in orat):.2f}")
        nk = [x for x, n in orat if not n.startswith("knows")]; m("PElevOracleNKHi", f"{max(nk):.2f}"); m("PElevOracleNKMed", f"{st.median(nk):.2f}")
    rr = Index("p11-real.jsonl")
    def rm(sy, w, b=None, f="mean_ms"): return rr.reps(sy, w, b, f)
    cg = [(w, b) for w, b in (("cgmes", "real"), ("cgmes-dm-microgrid", "dm"))]
    nrr = [rm("shivm-norouter", w, b) / rm("full-ours", w, b) for w, b in cg]
    m("PElevCgmesNoRLo", f"{min(nrr):.1f}"); m("PElevCgmesNoRHi", f"{max(nrr):.1f}")
    wr = [rm("shivm", w) / rm("shivm-norouter", w) for w in ("wikidata-live-hour", "wikidata-live-10min", "wikidata-live-es-hour", "wikidata-live-es-10min")]
    wr += [hi.reps("shivm", w, None, "mean_ms") / hi.reps("shivm-norouter", w, None, "mean_ms") for w in ("wikidata-qse-hour", "wikidata-qse-10min", "wikidata-es-hour", "wikidata-es-10min")]
    m("PElevWdRouterLo", f"{min(wr):.2f}"); m("PElevWdRouterHi", f"{max(wr):.2f}")
    wq = [rm("shivm", w) / rm("shivm-norouter", w) for w in ("wikidata-live-hour", "wikidata-live-10min")]
    m("PElevWdQseRouterLo", f"{min(wq):.2f}"); m("PElevWdQseRouterHi", f"{max(wq):.2f}")
    cv = []
    for (sy, w, b, s_, rep), r in rr.rows.items():
        pass
    spread = []
    for key in {(k[1], k[2]) for k in rr.rows if k[0] == "shivm"}:
        v = [rr.field("shivm", key[0], key[1], "meanCover", "42", k) for k in "123"]
        v = [x for x in v if x is not None]
        if len(v) == 3 and min(v) > 0: spread.append(((max(v) - min(v)) / min(v), key[0]))
    if spread:
        m("PElevCoverSpreadHi", f"{100*max(spread)[0]:.0f}"); m("PElevCoverSpreadWhere", max(spread)[1])
    def rg(pairs, num_, den_):
        v = [rm(num_, w, b) / rm(den_, w, b) for w, b in pairs]
        return min(v), max(v)
    CG5 = [("cgmes", "real"), ("cgmes-dm-microgrid", "dm"), ("cgmes-dm-fullgrid", "dm"), ("cgmes", "1"), ("cgmes", "100")]
    BB = [("bearb-day", None), ("bearb-hour", None)]
    lo, hi = rg(CG5, "shivm-norouter", "shivm"); m("PElevCgRouterLo", f"{lo:.1f}"); m("PElevCgRouterHi", f"{hi:.1f}")
    lo, hi = rg(BB, "shivm-norouter", "shivm"); m("PElevBbRouterLo", f"{lo:.2f}"); m("PElevBbRouterHi", f"{hi:.2f}")
    lo, hi = rg(BB, "full-ours", "shivm"); m("PElevBbRecLo", f"{lo:.1f}"); m("PElevBbRecHi", f"{hi:.1f}")
    jv = [rr.field("jena-full", w, b, "mean_ms") / rm("shivm", w, b) for w, b in BB + CG5]
    m("PElevJenaLo", f"{min(jv):.1f}"); m("PElevJenaHi", f"{max(jv):.0f}")
    for tag, (w, b) in (("Hourly", ("cgmes", "real")), ("Dm", ("cgmes-dm-microgrid", "dm")), ("Full", ("cgmes-dm-fullgrid", "dm"))):
        m(f"PElevCg{tag}Ours", ms(rm("shivm", w, b))); m(f"PElevCg{tag}Rec", ms(rm("full-ours", w, b)))
        m(f"PElevCg{tag}Ratio", f"{rm('full-ours', w, b) / rm('shivm', w, b):.1f}")
    mx = max(max(v) for (sy, L), v in lat.items() if sy == "full-ours" and L.startswith("wikidata-live"))
    m("PElevRecMaxS", f"{mx/1e6:.1f}")
    rs = [rr.field("shivm", w, None, "meanRecomputedShapes", "42", k) for w in ("wikidata-live-hour", "wikidata-live-10min") for k in "123"]
    rs = [x for x in rs if x is not None]
    m("PElevQseRecShLo", f"{min(rs):.0f}"); m("PElevQseRecShHi", f"{max(rs):.0f}")
    for w, tag in (("wikidata-live-nk-hour", "H"), ("wikidata-live-nk-10min", "T"), ("wikidata-live-hour", "QH"), ("wikidata-live-10min", "QT"),
                   ("wikidata-live-es-hour", "EH"), ("wikidata-live-es-10min", "ET")):
        o, r = rm("shivm", w), rm("full-ours", w)
        if o and r: m(f"PElevWd{tag}Ratio", f"{r/o:.0f}"); m(f"PElevWd{tag}Ours", ms(o)); m(f"PElevWd{tag}Rec", ms(r))
    # split owners with the router (P11 P and R): Ours vs split owners, both with the router
    pp = Index("p11-pshape.jsonl"); prow = []; prat = []
    for key, name in [("wikidata-live-hour", "Wikidata (QSE), hourly"), ("wikidata-live-10min", "Wikidata (QSE), 10 min"),
                      ("wikidata-live-es-hour", "Wikidata (ES), hourly"), ("bearb-hour", "BEAR-B, hourly"), ("cgmes|real", "CGMES MicroGrid, hourly")]:
        w, b = (key.split("|") + [None])[:2]
        o = rm("shivm", w, b); sp = rr.field("shivm-pshape-router", w, b, "mean_ms")
        if o and sp: prat.append((o / sp, name)); prow.append(name); PSHAPE_ROUTER[name] = [ms(o), ms(sp), f"{o/sp:.2f}"]
    for key, name in [("dbpedia1000-b100", "DBpedia, $b=100$"), ("dbpedia1000-b10000", "DBpedia, $b=10^4$"), ("lubm-skg1-b100", "LUBM-S, $b=100$"), ("cgmes-realgrid-b100", "CGMES RG, $b=100$")]:
        o, sp = pp.reps("shivm", key, None, "mean_ms"), pp.reps("shivm-pshape-router", key, None, "mean_ms")
        if o and sp: prat.append((o / sp, name)); prow.append(name); PSHAPE_ROUTER[name] = [ms(o), ms(sp), f"{o/sp:.2f}"]
    if prow:
        pc = [r.get("checkEqualsFull") for r in jsonl("p11-pshape.jsonl") + jsonl("p11-real.jsonl") if r["system"] == "shivm-pshape-router" and r.get("checkEqualsFull") is not None]
        m("PElevSplitLo", f"{min(prat)[0]:.2f}"); m("PElevSplitHi", f"{max(prat)[0]:.1f}"); m("PElevSplitHiWhere", max(prat)[1])
        m("PElevSplitChecks", f"{sum(map(bool, pc))}/{len(pc)}")

# ------------------------------------------------------------------ 11+12. owner granularity, router off (P10) and on (P11), one table
if PSHAPE_ROWS:
    rows = [" & ".join([name] + c + PSHAPE_ROUTER.get(name, ["--", "--", "--"])) + r"\\" for name, c in PSHAPE_ROWS]
    write("p10-pshape.tex", r"""\begin{table}[t]
\centering
\caption{Owner granularity: one owner per top shape and focus node (owner; our method) against split owners (a node shape's own components and one part per \sh{property} child; a covered owner re-evaluates only the parts whose cover contains the change). Mean ms per batch on the same batches. Router off: separate session (owner thus differs from no router elsewhere), median of three runs; gain: owner over split; owners: owners re-evaluated per batch (the cover also counts targets that leave, which are removed without evaluation); parts: parts re-evaluated per owner. Router on: owner median of three runs, split one run on real streams. Reports equal recomputation in every checked run.}
\label{tab:pshape}\label{tab:pshaperouter}
\footnotesize
\setlength{\tabcolsep}{2.5pt}
\begin{tabular}{@{}lrrrrrrrr@{}}
\toprule
 & \multicolumn{5}{c}{router off} & \multicolumn{3}{c}{router on}\\
\cmidrule(lr){2-6}\cmidrule(lr){7-9}
Workload & owner & split & gain & owners & parts & owner & split & gain\\
\midrule
""" + "\n".join(rows) + r"""
\bottomrule
\end{tabular}
\end{table}
""")

with open(os.path.join(TAB, "numbers-p6.tex"), "w", encoding="utf-8") as fh:
    for k in sorted(MAC):
        fh.write(f"\\newcommand{{\\{k}}}{{{MAC[k]}}}\n")
