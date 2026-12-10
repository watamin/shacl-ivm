#!/usr/bin/env python3
"""UpSHACL baseline runner: one JSON line per update batch.

UpSHACL (Zacouris, Ke, Acosta, ISWC 2025; github.com/DE-TUM/UpSHACL @ 26029a1, patched
for a Docker-free Virtuoso, see tools/baselines/UPSHACL-CHANGES.md) bulk-loads the data graph
into Virtuoso, applies the update batch there, computes the (node, shape) pairs affected
by the batch, extracts a reduced data graph around them and validates that graph with
pySHACL. This script replays src/upshacl.py::run_UpSHACL step by step (same functions,
same order, algorithm untouched) with a timer around each step, then validates the
reduced graph exactly as src/experiments/validation.py does.

Usage (Virtuoso must be running: /path/to/shacl-ivm/baselines/virtuoso-start.sh):
  python bench/upshacl_run.py --data D.ttl --shapes S.ttl --inserts I.ttl --deletes X.ttl \
      --out-dir OUT [--label NAME] [--jsonl FILE] [--keep-graphs]
--inserts/--deletes may be repeated pairwise to replay several batches in order against
one bulk load (as UpSHACL's run_experiments.py does). Any interpreter may launch this
script; it re-executes itself under baselines/upshacl-venv (rdflib 7.1.4, pySHACL 0.30.1).

Writes to OUT: reduced-b<i>.ttl (reduced graph exported from Virtuoso), report-b<i>.ttl
(pySHACL report on it), upshacl.log (UpSHACL's own prints and isql output) and
upshacl.jsonl (the JSON lines, also printed on stdout).

What is timed, mirrored from UpSHACL's experiment code
(src/experiments/run_experiments.py::benchmark_incremental_mixed and
src/experiments/validation.py::run_incremental_pipeline, @timed_step with time.time()),
and how the paper aggregates it (src/analysis/grouped_bar_comparison.py):
    UpSHACL = "Load shapes file" + "Affected pairs computation" + "Reduced graphs building"
              + "Load reduced graph from ttl" + "Reduced validation"
    Full    = "Load shapes file" + "Full validation"
(grouped_plot_by_shapes.py plots "Load reduced graph from ttl" as "Export Reduced Graph".)
Not timed there, hence NOT in the paper's per-update UpSHACL figure:
  * bulk load of data + shapes into Virtuoso (load_data, once per experiment);
  * parsing the delta files (DeltaCache.load_from_files, once per experiment);
  * applying the batch to the Virtuoso data graph (insert_triples / delete_triples, run
    before run_incremental_pipeline);
  * export_graph_raw, the SPARQL CONSTRUCT dump of the reduced graph from Virtuoso to a
    Turtle file (called between two timed steps but itself untimed);
  * triple counts, report serialisation, dropping temporary graphs.
Every step is timed here with time.perf_counter() and reported as
  load_s           bulk load into Virtuoso (excluded from the per-update cost)
  reduction_s      affected pairs + reduced graph building (affected-subgraph computation)
  validation_s     pySHACL on the reduced graph (their "Reduced validation")
  upshacl_paper_s  the paper's per-update UpSHACL figure (formula above)
  update_total_s   everything after the bulk load: paper figure + parse/apply delta + export
with each component in "timings_s". One deviation: UpSHACL parses the shapes file twice
(run_UpSHACL for its ShapeIndex, the experiments again for validation); we parse it once
per batch and hand the same rdflib graph to both, timed as their "Load shapes file".
"""
import argparse
import contextlib
import datetime
import json
import os
import platform
import resource
import subprocess
import sys
import time
import urllib.parse
import urllib.request
import uuid

VENV = "/path/to/shacl-ivm/baselines/upshacl-venv"
UPSHACL_DIR = "/path/to/shacl-ivm/baselines/upshacl"
SPARQL_ENDPOINT = "http://localhost:8890/sparql"  # same as UpSHACL's src/config.py
VIRTUOSO_LOCK = "/path/to/shacl-ivm/baselines/virtuoso-db/virtuoso.lck"

if os.path.realpath(sys.prefix) != os.path.realpath(VENV):
    _py = os.path.join(VENV, "bin", "python")
    os.execv(_py, [_py, os.path.abspath(__file__), *sys.argv[1:]])


@contextlib.contextmanager
def fds_redirected_to(path):
    """Send fd 1/2 (Python prints, logging and the isql subprocesses) to *path*."""
    sys.stdout.flush()
    sys.stderr.flush()
    saved = os.dup(1), os.dup(2)
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o644)
    os.dup2(fd, 1)
    os.dup2(fd, 2)
    os.close(fd)
    try:
        yield
    finally:
        sys.stdout.flush()
        sys.stderr.flush()
        os.dup2(saved[0], 1)
        os.dup2(saved[1], 2)
        os.close(saved[0])
        os.close(saved[1])


@contextlib.contextmanager
def timed(timings, key):
    t0 = time.perf_counter()
    try:
        yield
    finally:
        timings[key] = time.perf_counter() - t0


def check_virtuoso():
    body = urllib.parse.urlencode({"query": "ASK {}"}).encode()
    req = urllib.request.Request(SPARQL_ENDPOINT, data=body,
                                 headers={"Accept": "application/sparql-results+json"})
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            return resp.headers.get("Server", "")
    except Exception as exc:  # noqa: BLE001 - any failure means "not usable"
        sys.exit("Virtuoso SPARQL endpoint %s not reachable (%s); start it with "
                 "/path/to/shacl-ivm/baselines/virtuoso-start.sh" % (SPARQL_ENDPOINT, exc))


def virtuoso_memory_mb():
    try:
        with open(VIRTUOSO_LOCK) as f:
            pid = f.read().split("VIRT_PID=")[1].split()[0]
        vals = {}
        with open("/proc/%s/status" % pid) as f:
            for line in f:
                if line.startswith(("VmRSS:", "VmHWM:")):
                    vals[line.split(":")[0]] = round(int(line.split()[1]) / 1024)
        return vals.get("VmRSS"), vals.get("VmHWM")
    except (OSError, IndexError, ValueError):
        return None, None


def upshacl_revision():
    try:
        head = subprocess.run(["git", "-C", UPSHACL_DIR, "rev-parse", "--short", "HEAD"],
                              capture_output=True, text=True, check=True).stdout.strip()
        dirty = subprocess.run(["git", "-C", UPSHACL_DIR, "diff", "--quiet", "--", "src"]).returncode
        return head + ("+baseline-patch" if dirty else "")
    except (OSError, subprocess.CalledProcessError):
        return None


def main():
    ap = argparse.ArgumentParser(description="Run the UpSHACL baseline on update batch(es).")
    ap.add_argument("--data", required=True, help="data graph (Turtle)")
    ap.add_argument("--shapes", required=True, help="SHACL shapes graph (Turtle)")
    ap.add_argument("--inserts", required=True, action="append", help="inserted triples (Turtle); repeatable")
    ap.add_argument("--deletes", required=True, action="append", help="deleted triples (Turtle); repeatable")
    ap.add_argument("--out-dir", required=True)
    ap.add_argument("--label", default=None, help="label for the JSON lines (default: data+shapes names)")
    ap.add_argument("--jsonl", default=None, help="append JSON lines here (default: OUT/upshacl.jsonl)")
    ap.add_argument("--keep-graphs", action="store_true", help="do not drop the Virtuoso graphs afterwards")
    args = ap.parse_args()
    if len(args.inserts) != len(args.deletes):
        ap.error("--inserts and --deletes must be given the same number of times")

    data, shapes = os.path.abspath(args.data), os.path.abspath(args.shapes)
    batches = [(os.path.abspath(i), os.path.abspath(d)) for i, d in zip(args.inserts, args.deletes)]
    for p in [data, shapes] + [p for b in batches for p in b]:
        if not os.path.isfile(p):
            ap.error("no such file: %s" % p)
    out_dir = os.path.abspath(args.out_dir)
    os.makedirs(out_dir, exist_ok=True)
    jsonl = os.path.abspath(args.jsonl) if args.jsonl else os.path.join(out_dir, "upshacl.jsonl")
    log_path = os.path.join(out_dir, "upshacl.log")
    label = args.label or "%s+%s" % (os.path.splitext(os.path.basename(data))[0],
                                     os.path.splitext(os.path.basename(shapes))[0])
    server = check_virtuoso()
    sys.path.insert(0, UPSHACL_DIR)

    records = []
    with fds_redirected_to(log_path):
        print("\n===== upshacl_run %s label=%s =====" % (datetime.datetime.now().isoformat(), label), flush=True)
        # Importing src builds the shared VirtuosoClient (src/config.py) and checks write access.
        import pyshacl
        import rdflib
        from pyshacl import validate
        from rdflib import Graph
        from rdflib.namespace import RDF, SH
        from src.config_dynamic import set_graph_uris
        from src.data_loader import count_triples_in_graph, delete_data, export_graph_raw, load_data
        from src.graph_ops import (build_reduced_graphs, cleanup_temp_graphs, compute_affected_pairs,
                                   delete_triples, insert_triples)
        from src.shacl_index import ShapeIndex
        from src.utils.sanitizer import build_sparql_triples_nodes

        versions = {"python": platform.python_version(), "rdflib": rdflib.__version__,
                    "pyshacl": pyshacl.__version__, "virtuoso": server, "upshacl": upshacl_revision()}

        # Same named-graph scheme as run_UpSHACL.
        uid = str(uuid.uuid4())[:8]
        data_uri = "http://example.org/graph/entrypoint/%s" % uid
        shapes_uri = "http://example.org/shapes/entrypoint/%s" % uid
        set_graph_uris(data_uri, shapes_uri)
        red_uris = []
        try:
            t0 = time.perf_counter()
            load_data(data, shapes, data_uri, shapes_uri)  # ld_dir + rdf_loader_run via isql
            load_s = time.perf_counter() - t0
            triples_loaded = count_triples_in_graph(data_uri)

            for bi, (ins_file, del_file) in enumerate(batches):
                print("\n----- batch %d: inserts=%s deletes=%s" % (bi, ins_file, del_file), flush=True)
                t = {}
                with timed(t, "parse_deltas_s"):
                    inserted = list(Graph().parse(ins_file, format="turtle"))
                    deleted = list(Graph().parse(del_file, format="turtle"))
                with timed(t, "apply_delta_s"):  # run_UpSHACL order: deletions, then insertions
                    delete_triples(data_uri, deleted)
                    insert_triples(data_uri, inserted)
                triples_after = count_triples_in_graph(data_uri)

                with timed(t, "load_shapes_s"):
                    shapes_graph = Graph().parse(shapes, format="turtle")
                    ShapeIndex.override_with_graph(shapes_graph)
                with timed(t, "affected_pairs_s"):
                    affected = compute_affected_pairs(build_sparql_triples_nodes(inserted),
                                                      build_sparql_triples_nodes(deleted))
                with timed(t, "build_reduced_s"):
                    red_uri, _ = build_reduced_graphs(affected)
                red_uris.append(red_uri)
                reduced_path = os.path.join(out_dir, "reduced-b%d.ttl" % bi)
                with timed(t, "export_reduced_s"):
                    export_graph_raw(red_uri, reduced_path)
                reduced_triples_virtuoso = count_triples_in_graph(red_uri)
                with timed(t, "load_reduced_s"):
                    reduced_graph = Graph().parse(reduced_path, format="turtle")

                report_path = os.path.join(out_dir, "report-b%d.ttl" % bi)
                skipped = len(reduced_graph) == 0
                if skipped:
                    # validation.py returns before validating an empty reduced graph
                    t["validate_s"] = 0.0
                    conforms, report_graph = True, Graph()
                    rep = rdflib.BNode()
                    report_graph.add((rep, RDF.type, SH.ValidationReport))
                    report_graph.add((rep, SH.conforms, rdflib.Literal(True)))
                else:
                    with timed(t, "validate_s"):  # identical call to validation.py's reduced validation
                        conforms, report_graph, _ = validate(
                            data_graph=reduced_graph, shacl_graph=shapes_graph,
                            inference='none', abort_on_first=False, meta_shacl=False,
                            advanced=False, debug=False)
                report_graph.serialize(destination=report_path, format="turtle")
                n_results = sum(1 for rep in report_graph.subjects(RDF.type, SH.ValidationReport)
                                for _ in report_graph.objects(rep, SH.result))
                if not args.keep_graphs:
                    delete_data(red_uri)  # build_reduced_graphs' temp graph; run_UpSHACL never drops it

                virt_rss, virt_hwm = virtuoso_memory_mb()
                paper = (t["load_shapes_s"] + t["affected_pairs_s"] + t["build_reduced_s"]
                         + t["load_reduced_s"] + t["validate_s"])
                records.append({
                    "system": "upshacl", "label": label, "batch": bi,
                    "data": data, "shapes": shapes, "inserts": ins_file, "deletes": del_file,
                    "n_inserts": len(inserted), "n_deletes": len(deleted),
                    "triples_loaded": triples_loaded, "triples_after": triples_after,
                    "load_s": round(load_s, 4),
                    "reduction_s": round(t["affected_pairs_s"] + t["build_reduced_s"], 4),
                    "validation_s": round(t["validate_s"], 4),
                    "upshacl_paper_s": round(paper, 4),
                    "update_total_s": round(sum(t.values()), 4),
                    "timings_s": {k: round(v, 4) for k, v in t.items()},
                    "affected_pairs": len(affected),
                    "reduced_triples": len(reduced_graph),
                    "reduced_triples_virtuoso": reduced_triples_virtuoso,
                    "conforms": bool(conforms), "n_results": n_results,
                    "validation_skipped_empty_graph": skipped,
                    "reduced_graph": reduced_path, "report": report_path, "log": log_path,
                    "peak_rss_mb": round(resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / 1024),
                    "virtuoso_rss_mb": virt_rss, "virtuoso_hwm_mb": virt_hwm,
                    "versions": versions,
                    "timestamp": datetime.datetime.now().isoformat(timespec="seconds"),
                })
        finally:
            if not args.keep_graphs:  # run_UpSHACL's cleanup (cleanup=True)
                delete_data(data_uri)
                delete_data(shapes_uri)
                cleanup_temp_graphs()

    with open(jsonl, "a") as f:
        for rec in records:
            f.write(json.dumps(rec) + "\n")
    for rec in records:
        print(json.dumps(rec), flush=True)


if __name__ == "__main__":
    main()
