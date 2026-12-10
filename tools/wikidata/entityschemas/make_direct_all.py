#!/usr/bin/env python3
"""shapes.ttl -> shapes-direct-all.ttl: every start shape is applied to DIRECT instances of its class only
(wdt:P31 <class>), as a ShEx shape map `SELECT ?x { ?x wdt:P31 wd:C }` selects them.

* A start shape with `sh:targetClass C` loses the target; a guard shape X-direct targets C and requires
  sh:or ( [ sh:not [ wdt:P31 sh:hasValue C ] ] X ), so SHACL instances of C that are not direct instances conform.
* A query guard X-target (`sh:targetClass C ; sh:or ( [sh:not cond] X )`) gets the same direct-instance disjunct
  prepended: sh:or ( [sh:not [wdt:P31 hasValue C]] [sh:not cond] X ).
Usage: python3 -I make_direct_all.py shapes.ttl shapes-direct-all.ttl
"""
import re, sys

src, dst = sys.argv[1:3]
text = open(src, encoding="utf-8").read()
P31 = "<http://www.wikidata.org/prop/direct/P31>"
blocks = text.split("\n\n")
out, guards, n_start, n_query = [], [], 0, 0
for b in blocks:
    m = re.search(r"^(<[^>]+>) a sh:NodeShape ;", b, re.M)
    t = re.search(r"^\s*sh:targetClass (<[^>]+>) ;\n", b, re.M)
    if not (m and t):
        out.append(b); continue
    shape, cls = m.group(1), t.group(1)
    tcs = re.findall(r"^\s*sh:targetClass (<[^>]+>) ;\n", b, re.M)
    direct = "[ sh:not [ sh:property [ sh:path %s ; sh:hasValue %s ] ] ]" % (P31, cls)
    if "sh:or (" in b and shape.endswith("-target>"):
        b = b.replace("sh:or ( ", "sh:or ( %s " % direct, 1)
        n_query += 1
        out.append(b); continue
    b = re.sub(r"^\s*sh:targetClass <[^>]+> ;\n", "", b, flags=re.M)
    b = re.sub(r'rdfs:label "([^"]*)\(targets ([^)]*)\)"', r'rdfs:label "\1(no target; direct instances of \2 through the -direct guard)"', b)
    out.append(b)
    for k, c in enumerate(tcs):
        g = shape[:-1] + "-direct%s>" % ("" if len(tcs) == 1 else k + 1)
        d = "[ sh:not [ sh:property [ sh:path %s ; sh:hasValue %s ] ] ]" % (P31, c)
        guards.append("%s a sh:NodeShape ;\n    rdfs:label \"direct instances (wdt:P31) only\" ;\n    sh:targetClass %s ;\n"
                      "    sh:or ( %s %s ) ." % (g, c, d, shape))
    n_start += 1
res = "\n\n".join(out).rstrip() + "\n\n# Direct-instance guards (make_direct_all.py)\n" + "\n\n".join(guards) + "\n"
open(dst, "w", encoding="utf-8").write(res)
print("start shapes", n_start, "query guards", n_query)
