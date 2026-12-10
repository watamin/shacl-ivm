"""pySHACL full revalidation on the shared update streams (same format as StreamGen).

Per batch: apply deletions/insertions to an rdflib Graph, then run pyshacl.validate
on the whole graph. Prints one JSON line (also appended to --out).
"""
import argparse
import json
import resource
import statistics
import time

import pyshacl
from rdflib import Graph


def read_patch(path):
    prelude, batches = None, []
    dels, ins = [], []
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if line in ("PRELUDE", "TX"):
                dels, ins = [], []
            elif line == "END":
                prelude = (dels, ins)
            elif line == "TC":
                batches.append((dels, ins))
            elif line.startswith("D "):
                dels.append(line[2:])
            elif line.startswith("A "):
                ins.append(line[2:])
    return prelude, batches


def triples(lines):
    if not lines:
        return []
    g = Graph()
    g.parse(data="\n".join(lines), format="nt")
    return list(g)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--shapes", required=True)
    ap.add_argument("--stream", required=True)
    ap.add_argument("--data", required=True)
    ap.add_argument("--warmup", type=int, default=1)
    ap.add_argument("--max-batches", type=int, default=3)
    ap.add_argument("--label", default="")
    ap.add_argument("--out")
    a = ap.parse_args()
    res = {"system": "pyshacl-full", "label": a.label, "pyshacl": pyshacl.__version__}
    prelude, batches = read_patch(a.stream)
    t = time.perf_counter()
    g = Graph()
    for f in a.data.split(","):
        g.parse(f)
    for tr in triples(prelude[0] if prelude else []):
        g.remove(tr)
    res["load_s"] = time.perf_counter() - t
    res["triples"] = len(g)
    sg = Graph().parse(a.shapes)
    t = time.perf_counter()
    conforms, rg, _ = pyshacl.validate(g, shacl_graph=sg, inference="none", advanced=False, meta_shacl=False)
    res["init_ms"] = (time.perf_counter() - t) * 1000
    lat = []
    for b, (dels, ins) in enumerate(batches[: a.warmup + a.max_batches]):
        t = time.perf_counter()
        for tr in triples(dels):
            g.remove(tr)
        for tr in triples(ins):
            g.add(tr)
        pyshacl.validate(g, shacl_graph=sg, inference="none", advanced=False, meta_shacl=False)
        if b >= a.warmup:
            lat.append((time.perf_counter() - t) * 1000)
    res["measuredBatches"] = len(lat)
    if lat:
        res["p50_ms"] = statistics.median(lat)
        res["mean_ms"] = statistics.fmean(lat)
        res["max_ms"] = max(lat)
    res["peakRssMB_end"] = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss // 1024
    line = json.dumps(res)
    print(line)
    if a.out:
        with open(a.out, "a") as f:
            f.write(line + "\n")


if __name__ == "__main__":
    main()
