#!/usr/bin/env python3
"""Convert a Wikidata incremental revision dump (pages-meta-hist-incr.xml, on stdin) into
   (1) base triples: the state of every pre-existing entity after its first revision in the dump;
   (2) change events: one line per triple-level change between consecutive revisions of an entity,
       "timestamp<TAB>revid<TAB>A|D<TAB>ntriple".
   Entities created inside the window (parentid absent/0) contribute no base triples; their creation
   revision becomes a batch of A events.  Redirects (merges) remove all triples of the entity.

RDF mapping: a subset of the Wikibase RDF format (https://www.mediawiki.org/wiki/Wikibase/Indexing/RDF_Dump_Format):
   wdt:P  truthy values (best rank, value snaks only; somevalue/novalue skipped)
   wdtn:P normalized external ids (properties with P1921 "formatter URI for RDF resource")
   schema:name (labels), schema:description, skos:altLabel, all languages
   rdf:type      copy of each wdt:P31 value, rdfs:subClassOf copy of each wdt:P279 value
                 (the convention of the Re-SHACL Wikidata samples that wikidata_shape100.ttl was built for)
Usage: bzip2 -dc dump.xml.bz2 | python3 -I wd2events.py property-types.csv property-rdf-formatters.csv base.nt events.tsv stats.json
"""
import sys, json, re, csv
import xml.etree.ElementTree as ET
from urllib.parse import quote

ptypes_f, fmt_f, base_f, ev_f, stats_f = sys.argv[1:6]
E = "http://www.wikidata.org/entity/"
WDT = "<http://www.wikidata.org/prop/direct/"
WDTN = "<http://www.wikidata.org/prop/direct-normalized/"
NAME = "<http://schema.org/name>"
DESC = "<http://schema.org/description>"
ALT = "<http://www.w3.org/2004/02/skos/core#altLabel>"
TYPE = "<http://www.w3.org/1999/02/22-rdf-syntax-ns#type>"
SUB = "<http://www.w3.org/2000/01/rdf-schema#subClassOf>"
XSD = "http://www.w3.org/2001/XMLSchema#"
WKT = "<http://www.opengis.net/ont/geosparql#wktLiteral>"

ptype = {}
with open(ptypes_f) as f:
    for row in csv.reader(f):
        if row[0].startswith(E):
            ptype[row[0][len(E):]] = row[1].rsplit("#", 1)[1]
fmt = {}
with open(fmt_f) as f:
    for row in csv.reader(f):
        if row[0].startswith(E):
            fmt.setdefault(row[0][len(E):], row[1])   # first formatter if several

LANG_RE = re.compile(r"^[a-zA-Z]+(-[a-zA-Z0-9]+)*$")
IRI_BAD = re.compile(r'[\x00-\x20<>"{}|^`\\\x7f]')
def iri(u):
    if IRI_BAD.search(u):
        u = IRI_BAD.sub(lambda m: "%%%02X" % ord(m.group(0)), u)
    return "<" + u + ">"
def iri_ok(u):
    return re.match(r"^[a-zA-Z][a-zA-Z0-9+.-]*:", u) is not None
ESC = {'\\': '\\\\', '"': '\\"', '\n': '\\n', '\r': '\\r', '\t': '\\t'}
CTRL = re.compile(r'[\\"\n\r\t\x00-\x08\x0b\x0c\x0e-\x1f\x7f\ud800-\udfff]')
def lit(s):
    return '"' + CTRL.sub(lambda m: ESC.get(m.group(0), "\\u%04X" % ord(m.group(0))) if not ('\ud800' <= m.group(0) <= '\udfff') else "\\uFFFD", s) + '"'
def lang_lit(s, l):
    if not LANG_RE.match(l or ""):
        return None
    return lit(s) + "@" + l
def time_lit(t):
    m = re.match(r"^([+-])(\d+)-(\d\d)-(\d\d)T(\d\d):(\d\d):(\d\d)Z$", t or "")
    if not m: return None
    sign, y, mo, d, hh, mi, ss = m.groups()
    y = y.lstrip("0").rjust(4, "0")
    if mo == "00": mo = "01"
    if d == "00": d = "01"
    return '"%s%s-%s-%sT%s:%s:%sZ"^^<%sdateTime>' % ("-" if sign == "-" else "", y, mo, d, hh, mi, ss, XSD)

def entity_iri(v):
    if isinstance(v, dict):
        i = v.get("id")
        if not i:
            et, n = v.get("entity-type"), v.get("numeric-id")
            if n is None: return None
            i = {"item": "Q", "property": "P"}.get(et, "?") + str(n)
            if i.startswith("?"): return None
        return iri(E + i)
    return None

def value_terms(pid, dv):
    """Return list of (predicate, object) for a value snak's datavalue."""
    t = dv.get("type"); v = dv.get("value")
    dt = ptype.get(pid)
    out = []
    P = WDT + pid + ">"
    if t == "wikibase-entityid":
        o = entity_iri(v)
        if o: out.append((P, o))
    elif t == "string":
        if not isinstance(v, str): return out
        if dt == "Url":
            if iri_ok(v): out.append((P, iri(v)))
        elif dt == "CommonsMedia":
            out.append((P, iri("http://commons.wikimedia.org/wiki/Special:FilePath/" + quote(v.replace(" ", "_"), safe=""))))
        elif dt in ("GeoShape", "TabularData"):
            out.append((P, iri("http://commons.wikimedia.org/data/main/" + quote(v.replace(" ", "_"), safe=":/"))))
        elif dt == "Math":
            out.append((P, lit(v) + "^^<http://www.w3.org/1998/Math/MathML>"))
        elif dt == "WikibaseEntitySchema":
            out.append((P, iri(E + v)))
        else:
            out.append((P, lit(v)))
            if dt == "ExternalId" and pid in fmt:
                out.append((WDTN + pid + ">", iri(fmt[pid].replace("$1", quote(v, safe="")))))
    elif t == "monolingualtext" and isinstance(v, dict):
        o = lang_lit(v.get("text", ""), v.get("language", ""))
        if o: out.append((P, o))
    elif t == "time" and isinstance(v, dict):
        o = time_lit(v.get("time"))
        if o: out.append((P, o))
    elif t == "quantity" and isinstance(v, dict):
        a = str(v.get("amount", ""))
        if re.match(r"^[+-]?\d+(\.\d+)?$", a):
            a = a.lstrip("+")
            out.append((P, '"%s"^^<%sdecimal>' % (a, XSD)))
    elif t == "globecoordinate" and isinstance(v, dict):
        try:
            lat, lon = float(v["latitude"]), float(v["longitude"])
        except Exception:
            return out
        g = v.get("globe") or "http://www.wikidata.org/entity/Q2"
        pt = "Point(%s %s)" % (repr(lon), repr(lat))
        if g != "http://www.wikidata.org/entity/Q2":
            pt = "<%s> %s" % (g, pt)
        out.append((P, lit(pt) + "^^" + WKT))
    return out

def entity_triples(doc):
    if not isinstance(doc, dict) or "redirect" in doc or "id" not in doc:
        return set()
    s = iri(E + doc["id"])
    out = set()
    for key, pred in (("labels", NAME), ("descriptions", DESC)):
        d = doc.get(key) or {}
        if isinstance(d, dict):
            for l, o in d.items():
                if isinstance(o, dict):
                    x = lang_lit(o.get("value", ""), o.get("language", l))
                    if x: out.add("%s %s %s ." % (s, pred, x))
    al = doc.get("aliases") or {}
    if isinstance(al, dict):
        for l, lst in al.items():
            for o in lst or []:
                if isinstance(o, dict):
                    x = lang_lit(o.get("value", ""), o.get("language", l))
                    if x: out.add("%s %s %s ." % (s, ALT, x))
    cl = doc.get("claims") or {}
    if isinstance(cl, dict):
        for pid, sts in cl.items():
            if not isinstance(sts, list): continue
            pref = [st for st in sts if isinstance(st, dict) and st.get("rank") == "preferred"]
            best = pref if pref else [st for st in sts if isinstance(st, dict) and st.get("rank", "normal") == "normal"]
            for st in best:
                ms = st.get("mainsnak") or {}
                if ms.get("snaktype") != "value" or "datavalue" not in ms: continue
                for p, o in value_terms(pid, ms["datavalue"]):
                    out.add("%s %s %s ." % (s, p, o))
                    if pid == "P31" and o.startswith("<"): out.add("%s %s %s ." % (s, TYPE, o))
                    if pid == "P279" and o.startswith("<"): out.add("%s %s %s ." % (s, SUB, o))
    return out

stats = dict(pages=0, pages_skipped_model=0, revisions=0, revisions_hidden=0, revisions_badjson=0,
             created=0, preexisting=0, redirected=0, base_triples=0, events_A=0, events_D=0, min_ts=None, max_ts=None)
base = open(base_f, "w", encoding="utf-8")
ev = open(ev_f, "w", encoding="utf-8")

def handle_page(model_ok, revs):
    # revs: list of (revid, parentid, ts, text or None) in dump order
    revs.sort(key=lambda r: r[0])
    stats["pages"] += 1
    if not model_ok:
        stats["pages_skipped_model"] += 1
        return
    state = None
    for i, (rid, pid, ts, text) in enumerate(revs):
        stats["revisions"] += 1
        if stats["min_ts"] is None or ts < stats["min_ts"]: stats["min_ts"] = ts
        if stats["max_ts"] is None or ts > stats["max_ts"]: stats["max_ts"] = ts
        if text is None:
            stats["revisions_hidden"] += 1
            continue
        try:
            doc = json.loads(text)
        except Exception:
            stats["revisions_badjson"] += 1
            continue
        if isinstance(doc, dict) and "redirect" in doc: stats["redirected"] += 1
        new = entity_triples(doc)
        if state is None:
            if not pid or pid == "0":
                stats["created"] += 1
                state = set()
            else:
                stats["preexisting"] += 1
                for t in new: base.write(t + "\n")
                stats["base_triples"] += len(new)
                state = new
                continue
        for t in state - new:
            ev.write("%s\t%s\tD\t%s\n" % (ts, rid, t)); stats["events_D"] += 1
        for t in new - state:
            ev.write("%s\t%s\tA\t%s\n" % (ts, rid, t)); stats["events_A"] += 1
        state = new

ctx = ET.iterparse(sys.stdin.buffer, events=("start", "end"))
ns = ""; root = None
revs = []; model_ok = True; cur = {}
for event, el in ctx:
    if event == "start":
        if root is None: root = el
        continue
    tag = el.tag
    if tag[0] == "{":
        ns, tag = tag[1:].split("}", 1)
    if tag == "revision":
        g = lambda n: el.find("{%s}%s" % (ns, n))
        rid = g("id").text
        p = g("parentid"); pid = p.text if p is not None else None
        ts = g("timestamp").text
        m = g("model"); model = m.text if m is not None else ""
        tx = g("text")
        text = tx.text if (tx is not None and tx.get("deleted") is None) else None
        if model not in ("wikibase-item", "wikibase-property"): model_ok = False
        revs.append((int(rid), pid, ts, text))
        el.clear()
    elif tag == "page":
        handle_page(model_ok, revs)
        revs = []; model_ok = True
        el.clear(); root.clear()
base.close(); ev.close()
json.dump(stats, open(stats_f, "w"), indent=1)
print(json.dumps(stats))
