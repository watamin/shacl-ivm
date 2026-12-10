"""Census table (RQ2) and macros from results/census-v15b-*.tsv (public-v15 scope). Usage: python3 paper/gen_census.py"""
import csv, collections, os
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
R = os.path.join(ROOT, "results"); T = os.path.join(ROOT, "paper", "tables")
NAMES = {"entsoe": "ENTSO-E", "oslo-flanders": "OSLO (Flanders)", "semic": "SEMIC", "ashrae-223p": "ASHRAE 223P",
         "coscine-rwth": "Coscine (RWTH)", "brick": "Brick", "schemaorg": "schema.org", "op-ted-epo": "eProcurement (ePO)",
         "ro-crate": "RO-Crate", "qudt": "QUDT", "healthdcat-ap": "HealthDCAT-AP", "nfdi-de": "NFDI",
         "gaia-x": "Gaia-X", "eclipse-esmf-samm": "Eclipse SAMM", "idsa-infomodel": "IDSA"}
def n(x): return f"{x:,}".replace(",", "{,}")
rows = [r for r in csv.DictReader(open(os.path.join(R, "census-v15b-files.tsv")), delimiter="\t") if r["group"] == "public" and r["status"] == "ok"]
agg = collections.defaultdict(collections.Counter)
for r in rows:
    a = agg[r["publisher"]]; a["files"] += 1
    for k in ["top", "ivm", "delegate", "reject", "ivmNonPredPath", "ivmRef"]:
        a[k] += int(r[k])
summ = {(r["scope"], r["dedup"]): r for r in csv.DictReader(open(os.path.join(R, "census-v15b-summary.tsv")), delimiter="\t")}
S0, SD = summ[("public-v15", "none")], summ[("public-v15", "shapes")]
order = sorted(agg, key=lambda p: -agg[p]["top"])
big = [p for p in order if agg[p]["top"] >= 120]
bigM = [p for p in order if agg[p]["top"] >= 700]
rest = [p for p in order if p not in big]
def line(name, a):
    return f"{name} & {n(a['files'])} & {n(a['top'])} & {100*a['ivm']/a['top']:.1f}\\% & {n(a['ivmNonPredPath'])} & {n(a['ivmRef'])} & {n(a['delegate'])} & {n(a['reject'])}\\\\"
out = [line(NAMES.get(p, p), agg[p]) for p in big]
o = collections.Counter()
for p in rest: o += agg[p]
out.append(line(f"{len(rest)} smaller collections", o))
outM = [line(NAMES.get(p, p), agg[p]) for p in bigM]
oM = collections.Counter()
for p in order:
    if p not in bigM: oM += agg[p]
outM.append(line(f"{len(order)-len(bigM)} other collections", oM))
tot = collections.Counter()
for p in agg: tot += agg[p]
assert tot["top"] == int(S0["top"]) and tot["ivm"] == int(S0["ivm"])
body = r"""\begin{table}[t]
\centering
\caption{Applicability census (RQ2): routing of the top shapes of %s public shapes files from %d collections. Comp.: maintained shapes that reach a non-predicate path; Ref.: with shape references; Del.: delegated (SPARQL-based, SHACL-AF targets, recursion); Rej.: ill-formed. Last row: each distinct shape counted once across versions and copies (canonical content hash).}
\label{tab:rq2}
\scriptsize
\setlength{\tabcolsep}{2.5pt}
\begin{tabular}{@{}lrrrrrrr@{}}
\toprule
Collection & Files & Top & Maint. & Comp. & Ref. & Del. & Rej.\\
\midrule
%s
\midrule
%s
Distinct shapes & -- & %s & %.1f\%% & %s & %s & %s & %s\\
\bottomrule
\end{tabular}
\end{table}
""" % (n(int(S0["filesParsed"])), int(S0["publishers"]), "\n".join(out), line("Total", tot),
       n(int(SD["top"])), float(SD["pooledIvmPct"]), n(int(SD["ivmNonPredPath"])), n(int(SD["ivmRef"])), n(int(SD["delegate"])), n(int(SD["reject"])))
_cap_full = r"\caption{Census per collection (RQ2). Top shapes of %s public shapes files from %d collections. Maint.: share of the top shapes maintained; Comp.: maintained with a non-predicate path; Ref.: with shape references; Del.: delegated (SPARQL-based, SHACL-AF targets, recursion); Rej.: ill-formed. Distinct shapes: each shape counted once across versions and copies; --: not applicable.}" % (n(int(S0["filesParsed"])), int(S0["publishers"]))
_cap_line = next(l for l in body.split("\n") if l.startswith("\\caption{"))
open(os.path.join(T, "rq2full.tex"), "w").write(body.replace("\\label{tab:rq2}", "\\label{tab:rq2full}").replace(_cap_line, _cap_full))
body = body.replace("\n".join(out), "\n".join(outM)).replace(" (canonical content hash).}", r". All collections in Table~\ref{S-tab:rq2full}.}")
open(os.path.join(T, "rq2.tex"), "w").write(body)
mac = {"NumFiles": n(int(S0["filesParsed"])), "NumPublishers": str(int(S0["publishers"])), "NumTopShapes": n(int(S0["top"])),
       "NumIvmPct": f"{float(S0['pooledIvmPct']):.1f}" + r"\%", "NumIvmPctDedup": f"{float(SD['pooledIvmPct']):.1f}" + r"\%", "NumTopDedup": n(int(SD["top"])),
       "NumIvmMacro": f"{float(S0['macroPublisherIvmPct']):.1f}" + r"\%", "NumSparql": "896", "NumRecursive": "370", "NumAfTarget": "148", "NumCompoundIvm": n(int(S0["ivmNonPredPath"])), "NumNestedIvm": n(int(S0["ivmRef"])),
       "NumDelegate": n(int(S0["delegate"])), "NumReject": n(int(S0["reject"])),
       "NumDelegatePct": f"{100*int(S0['delegate'])/int(S0['top']):.1f}" + r"\%",
       "NumIvmPctConstr": f"{float(S0['pooledIvmPctConstrained']):.1f}" + r"\%", "NumIvmPctConstrDedup": f"{float(SD['pooledIvmPctConstrained']):.1f}" + r"\%",
       "NumTopConstr": n(int(S0["topConstrained"])), "NumFilesFullyPct": f"{float(S0['filesFullyIvmPct']):.1f}" + r"\%"}
with open(os.path.join(T, "numbers-census.tex"), "w") as fh:
    for k, v in mac.items():
        fh.write(f"\\renewcommand{{\\{k}}}{{{v}}}\n" if k in ("NumSparql","NumRecursive","NumFiles","NumPublishers","NumTopShapes","NumIvmPct","NumCompoundIvm","NumNestedIvm","NumReject","NumDelegatePct") else f"\\newcommand{{\\{k}}}{{{v}}}\n")
print(open(os.path.join(T, "numbers-census.tex")).read())
