"""Cross-check exported random worlds against pySHACL.

Projects pySHACL's report to the same tab-separated tuples as the Java harness
(focus, canonical path, value, sourceShape, component, severity) with blank nodes
anonymized, and tallies multiset disagreements by constraint component.
Usage: python pyshacl_cross.py <dir> [-v]
"""
import collections
import glob
import os
import sys

import pyshacl
from rdflib import BNode, Graph, Literal, URIRef
from rdflib.collection import Collection
from rdflib.namespace import RDF, SH, XSD

XSD_STRING = str(XSD.string)


def nt(term):
    if isinstance(term, BNode):
        return "_:b"
    if isinstance(term, URIRef):
        return "<%s>" % term
    if isinstance(term, Literal):
        lex = str(term).replace("\\", "\\\\").replace('"', '\\"').replace("\n", "\\n").replace("\r", "\\r")
        if term.language:
            return '"%s"@%s' % (lex, term.language.lower())
        dt = str(term.datatype) if term.datatype else XSD_STRING
        return '"%s"^^<%s>' % (lex, dt)
    return str(term)


def norm_lang(field):
    # Java renders language tags as written; compare case-insensitively
    if '"@' in field:
        head, lang = field.rsplit("@", 1)
        return head + "@" + lang.lower()
    return field


def path_str(g, p):
    if isinstance(p, URIRef):
        return "<%s>" % p
    if (p, RDF.first, None) in g:
        parts = [path_str(g, x) for x in Collection(g, p)]
        return parts[0] if len(parts) == 1 else "(" + "/".join(parts) + ")"
    alt = g.value(p, SH.alternativePath)
    if alt is not None:
        parts = [path_str(g, x) for x in Collection(g, alt)]
        return parts[0] if len(parts) == 1 else "(" + "|".join(parts) + ")"
    for pred, fmt in ((SH.inversePath, "^({})"), (SH.zeroOrMorePath, "({})*"),
                      (SH.oneOrMorePath, "({})+"), (SH.zeroOrOnePath, "({})?")):
        x = g.value(p, pred)
        if x is not None:
            return fmt.format(path_str(g, x))
    return "?"


def project(report_graph):
    out = collections.Counter()
    # only top-level results; pySHACL nests inner results under sh:detail
    results = [r for rep in report_graph.subjects(RDF.type, SH.ValidationReport) for r in report_graph.objects(rep, SH.result)]
    for r in results:
        focus = report_graph.value(r, SH.focusNode)
        path = report_graph.value(r, SH.resultPath)
        value = report_graph.value(r, SH.value)
        src = report_graph.value(r, SH.sourceShape)
        comp = report_graph.value(r, SH.sourceConstraintComponent)
        sev = report_graph.value(r, SH.resultSeverity)
        line = "\t".join([
            nt(focus),
            "-" if path is None else path_str(report_graph, path),
            "-" if value is None else nt(value),
            "_:shape" if isinstance(src, BNode) else "<%s>" % src,
            str(comp),
            str(sev) if sev is not None else str(SH.Violation),
        ])
        out[line] += 1
    return out


def main():
    d = sys.argv[1]
    verbose = "-v" in sys.argv
    agree = disagree = errors = 0
    by_comp = collections.Counter()
    for shapes_file in sorted(glob.glob(os.path.join(d, "*-shapes.ttl")), key=lambda f: int(os.path.basename(f).split("-")[0])):
        seed = os.path.basename(shapes_file).split("-")[0]
        data = Graph().parse(os.path.join(d, seed + "-data.ttl"))
        shapes = Graph().parse(shapes_file)
        try:
            _, rg, _ = pyshacl.validate(data, shacl_graph=shapes, inference="none", advanced=False,
                                        meta_shacl=False)
        except Exception as e:  # noqa: BLE001 - record and continue
            errors += 1
            if verbose:
                print("seed", seed, "pyshacl error", repr(e)[:200])
            continue
        theirs = project(rg)
        ours = collections.Counter()
        with open(os.path.join(d, seed + "-ours.tsv")) as f:
            for line in f:
                line = line.rstrip("\n")
                if line:
                    ours["\t".join(norm_lang(x) for x in line.split("\t"))] += 1
        theirs = collections.Counter({"\t".join(norm_lang(x) for x in k.split("\t")): v for k, v in theirs.items()})
        if ours == theirs:
            agree += 1
            continue
        disagree += 1
        comps = set()
        for k in set(ours) | set(theirs):
            if ours[k] != theirs[k]:
                comps.add(k.split("\t")[4].replace(str(SH), "sh:"))
                if verbose:
                    print("seed %s  pyshacl x%d ours x%d  %s" % (seed, theirs[k], ours[k], k))
        for c in comps:
            by_comp[c] += 1
    print("pyshacl-cross worlds=%d agree=%d disagree=%d errors=%d byComponent=%s" % (
        agree + disagree + errors, agree, disagree, errors, dict(sorted(by_comp.items()))))


if __name__ == "__main__":
    main()
