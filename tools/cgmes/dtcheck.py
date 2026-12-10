import sys, re, collections
nt, dtmap = sys.argv[1], sys.argv[2]
path, dt = {}, collections.defaultdict(set)
L = re.compile(r'^(\S+) <([^>]+)> (.+) \.$')
for line in open(nt):
    m = L.match(line.strip())
    if not m: continue
    s, p, o = m.groups()
    if p == 'http://www.w3.org/ns/shacl#path' and o.startswith('<'): path[s] = o[1:-1]
    if p == 'http://www.w3.org/ns/shacl#datatype': dt[s].add(o[1:-1])
shp = collections.defaultdict(set)
for s, ds in dt.items():
    if s in path: shp[path[s]] |= ds
m = dict(l.rstrip('\n').split('\t') for l in open(dtmap))
agree = dis = missing = 0
for p, ds in shp.items():
    if p not in m: missing += 1; print('not in RDFS map:', p, ds)
    elif {m[p]} == ds: agree += 1
    else: dis += 1; print('DISAGREE', p, 'rdfs', m[p], 'shapes', ds)
print(f'paths with sh:datatype: {len(shp)}; agree {agree}; disagree {dis}; missing {missing}')
