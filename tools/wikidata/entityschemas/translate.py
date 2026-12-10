#!/usr/bin/env python3
"""Translate selected Wikidata EntitySchemas (ShEx) into one SHACL shapes graph for the wikidata-live data subset.

Usage: python3 -I translate.py <shex-dir> <out-shapes.ttl> <out-decisions.tsv>

The translation is rule based (rules T1-T12 below, documented in bench/workloads/wikidata-live-es/README.md) plus
hand-written translations for the few constructs the line parser does not cover (marked MANUAL).
Every ShEx triple constraint produces one row in the decisions TSV: schema, shape, predicate, value expr,
cardinality, action (kept / mapped / dropped / manual) and the reason.
"""
import re, sys
from collections import OrderedDict

SHEX_DIR, OUT, DEC = sys.argv[1:4]
NS = "https://www.wikidata.org/wiki/Special:EntitySchemaText/"
WD = "http://www.wikidata.org/entity/"
PFX = {"wd": WD, "wdt": "http://www.wikidata.org/prop/direct/", "wdtn": "http://www.wikidata.org/prop/direct-normalized/",
       "xsd": "http://www.w3.org/2001/XMLSchema#", "rdf": "http://www.w3.org/1999/02/22-rdf-syntax-ns#",
       "rdfs": "http://www.w3.org/2000/01/rdf-schema#", "schema": "http://schema.org/",
       "skos": "http://www.w3.org/2004/02/skos/core#", "geo": "http://www.opengis.net/ont/geosparql#",
       "p": "http://www.wikidata.org/prop/", "ps": "http://www.wikidata.org/prop/statement/",
       "pq": "http://www.wikidata.org/prop/qualifier/", "prov": "http://www.w3.org/ns/prov#"}
INF = None
decisions = []   # (schema, shape, pred, value, card, action, note)
out = []         # turtle blocks
nshapes = {"node": 0, "prop": 0}

def iri(s): return "<" + s + ">"
def sid(schema, name): return iri(NS + schema + "#" + name)
def expand(q):
    if q.startswith("<"): return q
    pf, loc = q.split(":", 1)
    return iri(PFX[pf] + loc)

# ---------------------------------------------------------------- ShEx parsing (line-oriented subset)
def strip_comments(text):
    lines = []
    for l in text.split("\n"):
        l = re.sub(r'(^|\s)#.*$', '', l)
        lines.append(l)
    return "\n".join(lines)

def parse_shapes(text):
    """Returns OrderedDict name -> (extra_preds, body). Names normalised to the local part."""
    t = strip_comments(text)
    shapes = OrderedDict()
    for m in re.finditer(r'^\s*(<[^>\s]*>|:\w[\w-]*)\s*((?:EXTRA|CLOSED)[^{\n]*)?\{', t, re.M):
        name = m.group(1).strip("<>:").lstrip("#")
        name = name.split("#")[-1]
        extra = re.findall(r'(wdt:P\d+|p:P\d+|rdfs:label)', m.group(2) or "")
        if "CLOSED" in (m.group(2) or ""): raise SystemExit("CLOSED not handled: " + name)
        # body: up to the matching brace
        i, depth = m.end(), 1
        while depth:
            c = t[i]
            if c == "{": depth += 1
            elif c == "}": depth -= 1
            i += 1
        shapes[name] = (extra, t[m.end():i - 1])
    return shapes

def split_top(body, sep=";"):
    items, depth, cur = [], 0, ""
    for c in body:
        if c in "([{": depth += 1
        if c in ")]}": depth -= 1
        if c == sep and depth == 0:
            items.append(cur.strip()); cur = ""
        else: cur += c
    if cur.strip(): items.append(cur.strip())
    return [x for x in items if x]

CARD = re.compile(r'\s*(\?|\*|\+|\{\s*(\d+)\s*(,\s*(\d*)\s*)?\})\s*$')
def parse_card(s):
    m = CARD.search(s)
    if not m: return s.strip(), (1, 1), ""
    tok = m.group(1)
    if tok == "?": c = (0, 1)
    elif tok == "*": c = (0, INF)
    elif tok == "+": c = (1, INF)
    else:
        lo = int(m.group(2))
        if m.group(3) is None: c = (lo, lo)
        else: c = (lo, int(m.group(4)) if m.group(4) else INF)
    return s[:m.start()].strip(), c, tok

def card_str(c): return "{%s,%s}" % (c[0], "*" if c[1] is None else c[1])

# ---------------------------------------------------------------- value expressions -> SHACL
class Ctx:
    def __init__(self, schema, imports=None): self.schema, self.imports, self.inline = schema, imports or {}, []

def ref_iri(ctx, ref):
    ref = ref.strip()
    m = re.match(r'@\s*(E\d+):(\S+)', ref)
    if m: return sid(m.group(1), m.group(2).strip("<>#"))
    name = ref[1:].strip().strip("<>:").lstrip("#").split("#")[-1]
    return sid(ctx.schema, name)

def value_constraints(ctx, v, owner):
    """Returns (list of (pred, obj) turtle pairs) for a ShEx value expression; [] means unconstrained."""
    v = v.strip()
    if v in (".", ""): return []
    if re.fullmatch(r'(?i)IRI', v): return [("sh:nodeKind", "sh:IRI")]
    if re.fullmatch(r'(?i)LITERAL', v): return [("sh:nodeKind", "sh:Literal")]
    if re.fullmatch(r'(?i)NONLITERAL', v): return [("sh:nodeKind", "sh:BlankNodeOrIRI")]
    if " OR " in v:
        alts = [a.strip() for a in v.split(" OR ")]
        if all(re.fullmatch(r'\w+:\w+', a) for a in alts):
            return [("sh:or", "( " + " ".join("[ sh:datatype %s ]" % expand(a) for a in alts) + " )")]
        raise SystemExit("unhandled OR " + v)
    if re.fullmatch(r'(xsd|rdf|geo):\w+', v): return [("sh:datatype", expand(v))]
    if v.startswith("@"): return [("sh:node", ref_iri(ctx, v))]
    if v.startswith("["):
        items = v.strip("[] ").split()
        stems = [x for x in items if x.endswith("~")]
        vals = [x for x in items if not x.endswith("~")]
        if stems and not vals:
            pats = []
            for s in stems:
                s = s[:-1]
                base = s.strip("<>") if s.startswith("<") else PFX[s.split(":")[0]] + s.split(":", 1)[1]
                pats.append("^" + re.escape(base).replace("\\/", "/").replace("\\:", ":"))
            return [("sh:nodeKind", "sh:IRI"), ("sh:pattern", '"%s"' % "|".join(pats).replace("\\", "\\\\"))]
        if vals and not stems:
            return [("sh:in", "( " + " ".join(expand(x) for x in vals) + " )")]
        raise SystemExit("unhandled value set " + v)
    # inline shape: EXTRA ... { ... } or { ... }
    m = re.fullmatch(r'((?:EXTRA[^{]*)?)\{(.*)\}', v, re.S)
    if m:
        name = owner + "-value"
        extra = re.findall(r'wdt:P\d+', m.group(1))
        ctx.inline.append((name, extra, m.group(2)))
        return [("sh:node", sid(ctx.schema, name))]
    raise SystemExit("unhandled value expr: " + v)

def single_value(vc):
    if len(vc) == 1 and vc[0][0] == "sh:in":
        inner = vc[0][1].strip("() ").split()
        if len(inner) == 1: return inner[0]
    return None

# ---------------------------------------------------------------- triple constraints -> property shapes
PRED_MAP = {"rdfs:label": "schema:name"}   # T2: Wikibase RDF writes labels as rdfs:label, schema:name and skos:prefLabel; our subset keeps schema:name only
DROP_PFX = ("p:", "ps:", "pq:", "pr:", "prv:", "prn:", "psv:", "psn:", "prov:")
DROP_PRED = {"skos:prefLabel": "not in the RDF subset (duplicate of schema:name)"}

def emit_prop(ps_iri, path, pairs):
    nshapes["prop"] += 1
    body = ["%s a sh:PropertyShape" % ps_iri, "    sh:path %s" % path] + ["    %s %s" % (p, o) for p, o in pairs]
    out.append(" ;\n".join(body) + " .\n")

def translate_shape(ctx, name, extra, body, targets=None, extra_pairs=None, skip_preds=(), title=None, overrides=None):
    """Generic translation of one ShEx shape (rules T3-T9). overrides: list of (pred, pairs) property shapes written by hand."""
    sh = sid(ctx.schema, name)
    by_pred = OrderedDict()
    for item in split_top(body):
        if item.startswith("("):
            decisions.append((ctx.schema, name, "(group)", re.sub(r'\s+', ' ', item)[:120], "", "manual", "group handled by hand, see README"))
            continue
        m = re.match(r'(\S+)\s+(.*)$', item, re.S)
        pred, rest = m.group(1), m.group(2)
        val, card, tok = parse_card(rest)
        val = re.sub(r'\s+', ' ', val)
        if pred in skip_preds:
            decisions.append((ctx.schema, name, pred, val, card_str(card), "manual", "translated by hand")); continue
        if pred.startswith(DROP_PFX):
            decisions.append((ctx.schema, name, pred, val, card_str(card), "dropped", "full-statement/qualifier/reference vocabulary, not in the RDF subset")); continue
        if pred in DROP_PRED:
            decisions.append((ctx.schema, name, pred, val, card_str(card), "dropped", DROP_PRED[pred])); continue
        by_pred.setdefault(pred, []).append((val, card))
    lines = ["%s a sh:NodeShape" % sh]
    if title: lines.append('    rdfs:label "%s"' % title)
    for t in targets or []: lines.append("    %s %s" % t)
    for p, o in extra_pairs or []: lines.append("    %s %s" % (p, o))
    props = []
    for pred, occ in by_pred.items():
        path = expand(PRED_MAP.get(pred, pred))
        mapped = " (rdfs:label mapped to schema:name)" if pred in PRED_MAP else ""
        is_extra = pred in extra
        local = pred.split(":")[1] if ":" in pred else pred
        if len(occ) == 1 and not is_extra:                                      # T3
            val, card = occ[0]
            pairs = []
            if card[0] > 0: pairs.append(("sh:minCount", str(card[0])))
            if card[1] is not None: pairs.append(("sh:maxCount", str(card[1])))
            pairs += value_constraints(ctx, val, name + "/" + local)
            if not pairs:
                decisions.append((ctx.schema, name, pred, val, card_str(card), "dropped", "vacuous: any number of any values")); continue
            psi = sid(ctx.schema, name + "/" + local); emit_prop(psi, path, pairs); props.append(psi)
            decisions.append((ctx.schema, name, pred, val, card_str(card), "kept", "T3 property shape" + mapped))
            continue
        # EXTRA and/or repeated predicate: qualified value shapes (T4-T6)
        for k, (val, card) in enumerate(occ):
            vc = value_constraints(ctx, val, name + "/" + local + ("" if k == 0 else "-%d" % (k + 1)))
            psi = sid(ctx.schema, name + "/" + local + ("" if len(occ) == 1 else "-%d" % (k + 1)))
            if not vc:
                if len(occ) == 1:                                               # EXTRA with '.': counts on all values
                    pairs = []
                    if card[0] > 0: pairs.append(("sh:minCount", str(card[0])))
                    if card[1] is not None: pairs.append(("sh:maxCount", str(card[1])))
                    if pairs:
                        emit_prop(psi, path, pairs); props.append(psi)
                        decisions.append((ctx.schema, name, pred, val, card_str(card), "kept", "T3 (EXTRA with any value)")); continue
                if card == (0, INF) or len(occ) > 1 and card[0] == 0:
                    decisions.append((ctx.schema, name, pred, val, card_str(card), "dropped", "vacuous in a repeated/EXTRA predicate")); continue
            sv = single_value(vc)
            if sv and card[0] >= 1:                                             # T4: exactly one value equal to v == hasValue v
                emit_prop(psi, path, [("sh:hasValue", sv)]); props.append(psi)
                decisions.append((ctx.schema, name, pred, val, card_str(card), "kept", "T4 sh:hasValue (EXTRA/repeated, single value)")); continue
            if sv and card[0] == 0:
                decisions.append((ctx.schema, name, pred, val, card_str(card), "dropped", "vacuous: optional single value under EXTRA")); continue
            if card[0] == 0 and card[1] is None:
                decisions.append((ctx.schema, name, pred, val, card_str(card), "dropped", "vacuous: {0,*} qualified count (EXTRA or repeated predicate)")); continue
            qs = vc[0][1] if len(vc) == 1 and vc[0][0] == "sh:node" else "[ " + " ; ".join("%s %s" % pr for pr in vc) + " ]"
            pairs = [("sh:qualifiedValueShape", qs)]
            if card[0] > 0: pairs.append(("sh:qualifiedMinCount", str(card[0])))
            if card[1] is not None: pairs.append(("sh:qualifiedMaxCount", str(card[1])))
            emit_prop(psi, path, pairs); props.append(psi)
            decisions.append((ctx.schema, name, pred, val, card_str(card), "kept", "T5 qualified value shape" + (" (EXTRA)" if is_extra else " (repeated predicate)")))
        if len(occ) > 1 and not is_extra:                                       # T6 closing constraint
            alts = [value_constraints(ctx, v, "tmp") for v, c in occ]
            ctx.inline = [x for x in ctx.inline if not x[0].endswith("tmp-value")]
            pairs = []
            maxes = [c[1] for v, c in occ]
            if None not in maxes: pairs.append(("sh:maxCount", str(sum(maxes))))
            if all(alts):
                pairs.append(("sh:or", "( " + " ".join("[ " + " ; ".join("%s %s" % pr for pr in a) + " ]" for a in alts) + " )"))
            if pairs:
                psi = sid(ctx.schema, name + "/" + local + "-all"); emit_prop(psi, path, pairs); props.append(psi)
                decisions.append((ctx.schema, name, pred, "|".join(v for v, c in occ), "", "kept", "T6 closing constraint of a repeated predicate"))
    for pred, opath, *opairs in overrides or []:
        local = pred.split(":")[1] if ":" in pred else pred
        psi = sid(ctx.schema, name + "/" + local + "-manual")
        emit_prop(psi, opath, opairs); props.append(psi)
    for p in props: lines.append("    sh:property %s" % p)
    nshapes["node"] += 1
    out.append(" ;\n".join(lines) + " .\n")
    # inline shapes created while translating this shape
    while ctx.inline:
        iname, iextra, ibody = ctx.inline.pop(0)
        translate_shape(ctx, iname, iextra, ibody)

def load(e): return parse_shapes(open("%s/%s.shex" % (SHEX_DIR, e), encoding="utf-8").read())
def tc(cls): return ("sh:targetClass", iri(WD + cls))

def guard_shape(schema, name, cond_pairs, target_cls, then_shape, title):
    """T10: conditional target. ShEx shape maps select focus nodes with a query; SHACL Core cannot target by a
    path, so the node shape targets the class and states  'not cond OR conforms to then_shape'."""
    sh = sid(schema, name)
    nshapes["node"] += 1
    out.append(" ;\n".join([
        "%s a sh:NodeShape" % sh, '    rdfs:label "%s"' % title, "    sh:targetClass %s" % iri(WD + target_cls),
        "    sh:or ( [ sh:not [ sh:property [ %s ] ] ] %s )" % (" ; ".join("%s %s" % p for p in cond_pairs), then_shape)]) + " .\n")

# ================================================================ the schemas
# E10 human -------------------------------------------------------------------------------------------
s = load("E10"); ctx = Ctx("E10")
ex, body = s["human"]
translate_shape(ctx, "human", ex, body, targets=[tc("Q5")], title="E10 human (targets wd:Q5)")
# T8: the six self-references (P22 P25 P3373 P26 P40 P1038 -> @<human>) make <human> recursive. SHACL leaves recursion
# undefined and our engine delegates recursive shapes, so the recursion is unrolled once: the relatives must
# conform to <human-d1>, which is <human> with its six recursive value constraints removed (cardinalities kept).
body_d1 = re.sub(r'@<human>', '.', body)
translate_shape(ctx, "human-d1", ex, body_d1, title="E10 human, recursion unrolled once (used for relatives)")
for n in ("country", "language"):
    translate_shape(ctx, n, *s[n])
# rewrite the six recursive references of <human> to <human-d1>
for i, b in enumerate(out):
    for p in ("P22", "P25", "P3373", "P26", "P40", "P1038"):
        if b.startswith(sid("E10", "human/" + p) + " "):
            out[i] = b.replace("sh:node %s" % sid("E10", "human"), "sh:node %s" % sid("E10", "human-d1"))

# E257 politician ----------------------------------------------------------------------------------------
s = load("E257"); ctx = Ctx("E257")
translate_shape(ctx, "wikidata-politician", *s["wikidata-politician"], title="E257 politician")
for n in ("human", "country", "language", "given_name", "family_name", "position_held", "political_party"):
    translate_shape(ctx, n, *s[n])
guard_shape("E257", "politician-target", [("sh:path", expand("wdt:P106")), ("sh:hasValue", iri(WD + "Q82955"))], "Q5",
            sid("E257", "wikidata-politician"), "E257 politician on every wd:Q5 with occupation (P106) politician (Q82955)")

# E21 rower (MANUAL: the P106 group and the recursive <subclass_of_rower>) ---------------------------------
s = load("E21"); ctx = Ctx("E21")
P106_STAR = "( %s [ sh:zeroOrMorePath %s ] )" % (expand("wdt:P106"), expand("wdt:P279"))
ex, body = s["rower"]
translate_shape(ctx, "rower", ex, body, title="E21 rower",
                overrides=[("wdt:P106", P106_STAR, ("sh:hasValue", iri(WD + "Q13382576")))])
decisions.append(("E21", "rower", "wdt:P106 (group)", "(P106 [Q13382576]; P106 .*) | (P106 @<subclass_of_rower>; P106 .*)", "",
                  "manual", "T9: recursive subclass reference = path wdt:P106/wdt:P279* with sh:hasValue wd:Q13382576"))
decisions.append(("E21", "subclass_of_rower", "wdt:P279", "recursive", "", "manual", "T9: folded into the path wdt:P106/wdt:P279*"))
guard_shape("E21", "rower-target", [("sh:path", P106_STAR), ("sh:hasValue", iri(WD + "Q13382576"))], "Q5",
            sid("E21", "rower"), "E21 rower on every wd:Q5 whose occupation is a (subclass of) rower, as in the schema's query")

# E126 Nobel prize winner (MANUAL) ---------------------------------------------------------------------------
ctx = Ctx("E126")
nshapes["node"] += 2; nshapes["prop"] += 4
out.append(f"""{sid("E126","nobel_winner")} a sh:NodeShape ;
    rdfs:label "E126 Nobel Prize winner (targets subjects of wdt:P8024, the schema's example query)" ;
    sh:targetSubjectsOf {expand("wdt:P8024")} ;
    sh:property {sid("E126","nobel_winner/P31")} , {sid("E126","nobel_winner/P166")} , {sid("E126","nobel_winner/P8024")} .
{sid("E126","nobel_winner/P31")} a sh:PropertyShape ;
    sh:path {expand("wdt:P31")} ; sh:minCount 1 ; sh:maxCount 1 ; sh:in ( {iri(WD+"Q5")} {iri(WD+"Q43229")} ) .
{sid("E126","nobel_winner/P166")} a sh:PropertyShape ;
    sh:path {expand("wdt:P166")} ; sh:minCount 1 ; sh:node {sid("E126","nobel_award")} .
{sid("E126","nobel_winner/P8024")} a sh:PropertyShape ;
    sh:path {expand("wdt:P8024")} ; sh:minCount 1 ; sh:maxCount 1 ; sh:nodeKind sh:Literal .
{sid("E126","nobel_award")} a sh:NodeShape ;
    rdfs:label "E126 nobel_award: some P31 value is wd:Q7191 or a (transitive) subclass of it" ;
    sh:property {sid("E126","nobel_award/P31-P279star")} .
{sid("E126","nobel_award/P31-P279star")} a sh:PropertyShape ;
    sh:path ( {expand("wdt:P31")} [ sh:zeroOrMorePath {expand("wdt:P279")} ] ) ; sh:hasValue {iri(WD+"Q7191")} .
""")
for row in [("nobel_winner", "wdt:P31 | wdt:P31", "[Q5] | [Q43229]", "{1,1}", "T3: exactly one P31, in {Q5,Q43229}"),
            ("nobel_winner", "wdt:P166", "@<nobel_award>", "{1,*}", "T3: no EXTRA, so every award must be a Nobel award (as written)"),
            ("nobel_winner", "wdt:P8024", "LITERAL", "{1,1}", "T3"),
            ("nobel_award", "wdt:P31 (group)", "(P31 [Q7191]; P31 .*) | (P31 @<subclass_of_nobel_award>; P31 .*)", "", "T9: path wdt:P31/wdt:P279* hasValue Q7191"),
            ("subclass_of_nobel_award", "wdt:P279", "recursive", "", "T9: folded into the path")]:
    decisions.append(("E126",) + row[:4] + ("manual",) + row[4:])

# E272 video game (imports E10:human) --------------------------------------------------------------------------
s = load("E272"); ctx = Ctx("E272")
translate_shape(ctx, "video_game", *s["video_game"], targets=[tc("Q7889")], title="E272 video game (targets wd:Q7889)")
for n in ("series", "franchise", "genre", "game_mode", "country", "developer", "publisher", "platform", "engine",
          "esrb_rating", "pegi_rating", "cero_rating", "usk_rating"):
    translate_shape(ctx, n, *s[n])
decisions.append(("E272", "review_score", "pq:*", "", "", "dropped", "only reached through p:P444 (dropped); all qualifiers"))

# E11424 film -----------------------------------------------------------------------------------------------------
s = load("E11424"); ctx = Ctx("E11424")
translate_shape(ctx, "wikidata-film", *s["wikidata-film"], targets=[tc("Q11424")], title="E11424 film (targets wd:Q11424)")
translate_shape(ctx, "human", *s["human"])

# E35 written work / edition (recursive P179 unrolled once) ------------------------------------------------------
s = load("E35"); ctx = Ctx("E35")
ex, body = s["written_work"]
translate_shape(ctx, "written_work", ex, body.replace("@<written_work>", "@<written_work-d1>"), targets=[tc("Q47461344")],
                title="E35 written work (targets wd:Q47461344)")
translate_shape(ctx, "written_work-d1", ex, body.replace("@<written_work>", "."), title="E35 written work, recursion unrolled once (series P179)")
translate_shape(ctx, "edition_of_a_written_work", *s["edition_of_a_written_work"], targets=[tc("Q3331189")],
                title="E35 edition of a written work (targets wd:Q3331189)")
for n in ("author", "publisher", "language"):
    translate_shape(ctx, n, *s[n])

# E433 taxon ----------------------------------------------------------------------------------------------------------
s = load("E433"); ctx = Ctx("E433")
translate_shape(ctx, "taxon", *s["taxon"], targets=[tc("Q16521")], title="E433 taxon (targets wd:Q16521)")
for n in ("taxonomic_rank", "parent_taxon"):
    translate_shape(ctx, n, *s[n])

# E443 human settlement (MANUAL: the optional OSM one-of group) ---------------------------------------------------
s = load("E443"); ctx = Ctx("E443")
osm = ["wdt:P10689", "wdt:P402", "wdt:P11693"]
xone = "( " + " ".join("[ sh:property [ sh:path %s ; sh:minCount 1 ] ]" % expand(p) for p in osm) + \
       " [ " + " ; ".join("sh:property [ sh:path %s ; sh:maxCount 0 ]" % expand(p) for p in osm) + " ] )"
translate_shape(ctx, "human_settlement", *s["human_settlement"], targets=[tc("Q486972")], title="E443 human settlement (targets wd:Q486972)",
                extra_pairs=[("sh:xone", xone)],
                overrides=[(p, expand(p), ("sh:maxCount", "1"), ("sh:datatype", expand("xsd:string"))) for p in osm])
decisions.append(("E443", "human_settlement", "(P10689 | P402 | P11693)?", "xsd:string each", "{0,1}", "manual",
                  "T7: optional one-of = sh:xone over 'exactly one of them present' and 'none present', plus maxCount 1 and datatype per predicate"))
translate_shape(ctx, "human_settlement-P17", *s["human_settlement-P17"])

# E533 railway station --------------------------------------------------------------------------------------------
s = load("E533"); ctx = Ctx("E533")
translate_shape(ctx, "railwaystation", *s["railwaystation"], targets=[tc("Q55488"), tc("Q55485"), tc("Q1147171")],
                title="E533 railway station (targets the three P31 classes it allows)")

# E32 sovereign state -------------------------------------------------------------------------------------------------
s = load("E32"); ctx = Ctx("E32")
translate_shape(ctx, "state", *s["state"], targets=[tc("Q3624078")], title="E32 sovereign state (targets wd:Q3624078)")

# E125 museum ---------------------------------------------------------------------------------------------------------
s = load("E125"); ctx = Ctx("E125")
translate_shape(ctx, "museum", *s["museum"], targets=[tc("Q33506")], title="E125 museum (targets wd:Q33506)")

# E292 scholarly article (MANUAL: truthy projection of statement shapes) ---------------------------------------------
# T11: every triple constraint of E292 is on full statements (p:Pn @<#Pn_x> where <#Pn_x> = { ps:Pn V ; prov:wasDerivedFrom ... }).
# They are projected to the truthy predicate: p:Pn @<S> card  ->  wdt:Pn V card, dropping references and qualifiers.
ctx = Ctx("E292")
proj = [("P31", "[wd:Q13442814]", "{1,1}"), ("P1433", "IRI", "{1,1}"), ("P1476", "rdf:langString", "{1,1}"),
        ("P2093", "xsd:string", "{0,*}"), ("P304", "xsd:string", "{1,1}"), ("P356", "xsd:string", "{0,1}"),
        ("P433", "xsd:string", "{1,1}"), ("P478", "xsd:string", "{1,1}"), ("P577", "xsd:dateTime", "{1,1}")]
body = "rdfs:label rdf:langString * ; schema:description rdf:langString * ; schema:name rdf:langString * ; skos:prefLabel rdf:langString * ;\n"
for p, v, c in proj:
    cc = {"{1,1}": "", "{0,*}": "*", "{0,1}": "?"}[c]
    body += "wdt:%s %s %s ;\n" % (p, "[ wd:Q13442814 ]" if p == "P31" else v, cc)
translate_shape(ctx, "scholarly_article", [], body, targets=[tc("Q13442814")],
                title="E292 scholarly article, truthy projection of its statement shapes (targets wd:Q13442814)")
for p, v, c in proj:
    decisions.append(("E292", "scholarly_article", "p:" + p, "@<#%s_...> {ps:%s %s; prov:wasDerivedFrom @<#reference>}" % (p, p, v), c,
                      "manual", "T11: projected to wdt:%s %s; reference/qualifier part dropped%s" %
                      (p, v, "; [wd:~] stem -> IRI" if p == "P1433" else "")))

# ---------------------------------------------------------------- write
hdr = "".join("@prefix %s: <%s> .\n" % (k, v) for k, v in [("sh", "http://www.w3.org/ns/shacl#"), ("rdfs", PFX["rdfs"]), ("xsd", PFX["xsd"])])
hdr += ("# SHACL translation of Wikidata EntitySchemas (CC0) for bench/workloads/wikidata-live-es.\n"
        "# Generated by work/wd-entityschemas/build/translate.py; see README.md for every rule and dropped construct.\n\n")
open(OUT, "w").write(hdr + "\n".join(out))
with open(DEC, "w") as f:
    f.write("schema\tshape\tpredicate\tvalue\tcard\taction\tnote\n")
    for d in decisions: f.write("\t".join(str(x) for x in d) + "\n")
print("node shapes", nshapes["node"], "property shapes", nshapes["prop"])
