package shivm.eval;

import static shivm.shapes.Component.Kind;

import it.unimi.dsi.fastutil.ints.Int2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntIterator;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.ints.IntSets;
import java.util.HashMap;
import java.util.Map;
import org.apache.jena.graph.Node;
import org.apache.jena.sparql.expr.Expr;
import org.apache.jena.sparql.expr.ExprEvalException;
import org.apache.jena.sparql.expr.NodeValue;
import org.apache.jena.sparql.expr.nodevalue.NodeFunctions;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.rdf.Vocab;
import shivm.shapes.Component;
import shivm.shapes.PathNfa;
import shivm.shapes.Shape;
import shivm.shapes.ShapesModel;
import shivm.shapes.Target;

/** Snapshot evaluator of SHACL Core shapes over the indexed graph. */
public final class Evaluator {
    public final Graph g;
    public final Dict d;
    public final ShapesModel m;
    /** Conformance caches K_X, one per referenced shape (null entries when caching is off). */
    public final Int2BooleanOpenHashMap[] conf;
    /** Ids of the shapes whose conformance cache has received at least one entry. */
    public final java.util.BitSet cachedShapes = new java.util.BitSet();

    /** Drops the conformance cache of a shape for good; its conformance is evaluated fresh afterwards. */
    public void dropCache(int shapeId) { conf[shapeId] = null; cachedShapes.clear(shapeId); }
    private final Int2ObjectOpenHashMap<IntOpenHashSet> superCache = new Int2ObjectOpenHashMap<>();
    public final PathNfa.Counter counter = new PathNfa.Counter();
    public long evals, confEvals, confHits;
    public final int TYPE, SUBCLASS;

    public interface Sink {
        void add(ResultKey r);
        default boolean done() { return false; }
    }

    private static final class FirstSink implements Sink {
        boolean found;
        @Override public void add(ResultKey r) { found = true; }
        @Override public boolean done() { return found; }
    }

    public Evaluator(Graph g, Dict d, ShapesModel m, boolean cacheConformance) {
        this.g = g;
        this.d = d;
        this.m = m;
        this.TYPE = d.intern(Vocab.RDF_TYPE);
        this.SUBCLASS = d.intern(Vocab.RDFS_SUBCLASS_OF);
        this.conf = new Int2BooleanOpenHashMap[m.shapes.size()];
        if (cacheConformance)
            for (Shape s : m.shapes) if (s.referenced) conf[s.id] = new Int2BooleanOpenHashMap();
    }

    // ------------------------------------------------------------------ classes

    public void clearClassCache() { superCache.clear(); }
    /** Empties every conformance cache (caches stay enabled); used by the recomputation fallback. */
    /**
     * Forgets every memoized conformance result (memo mode: results are valid for one fixed graph only). Small maps are
     * cleared in place, large ones replaced, so the cost is proportional to what the last update memoized.
     */
    public void resetMemo() {
        for (int id = cachedShapes.nextSetBit(0); id >= 0; id = cachedShapes.nextSetBit(id + 1)) {
            if (conf[id] == null) continue;
            if (conf[id].size() > 64) conf[id] = new Int2BooleanOpenHashMap(); else conf[id].clear();
        }
        cachedShapes.clear();
    }

    public void clearConformanceCaches() {
        for (Int2BooleanOpenHashMap c : conf) if (c != null) c.clear();
        cachedShapes.clear();
    }

    /** Reflexive-transitive rdfs:subClassOf closure of class c in the current graph. */
    public IntSet superclasses(int c) {
        IntOpenHashSet s = superCache.get(c);
        if (s != null) return s;
        s = new IntOpenHashSet();
        IntArrayList todo = new IntArrayList();
        todo.add(c);
        while (!todo.isEmpty()) {
            int k = todo.popInt();
            if (s.add(k)) {
                IntIterator it = g.objects(k, SUBCLASS).iterator();
                while (it.hasNext()) todo.add(it.nextInt());
            }
        }
        superCache.put(c, s);
        return s;
    }

    /** SHACL instance test: some rdf:type of v is c or a SHACL subclass of c. */
    public boolean isInstance(int v, int cls) {
        if (d.isLiteral(v)) return false;
        IntIterator it = g.objects(v, TYPE).iterator();
        while (it.hasNext()) {
            int t = it.nextInt();
            if (t == cls || superclasses(t).contains(cls)) return true;
        }
        return false;
    }

    /** All SHACL instances of cls (instances of cls and of its subclasses). */
    public IntOpenHashSet instancesOf(int cls) {
        IntOpenHashSet classes = new IntOpenHashSet();
        IntArrayList todo = new IntArrayList();
        todo.add(cls);
        while (!todo.isEmpty()) {
            int k = todo.popInt();
            if (classes.add(k)) {
                IntIterator it = g.subjects(SUBCLASS, k).iterator();
                while (it.hasNext()) todo.add(it.nextInt());
            }
        }
        IntOpenHashSet out = new IntOpenHashSet();
        IntIterator it = classes.iterator();
        while (it.hasNext()) out.addAll(g.subjects(TYPE, it.nextInt()));
        return out;
    }

    // ------------------------------------------------------------------ targets

    public IntOpenHashSet targets(Shape s) {
        IntOpenHashSet out = new IntOpenHashSet();
        for (Target t : s.targets) {
            switch (t) {
                case Target.NodeT x -> out.add(x.node());
                case Target.ClassT x -> out.addAll(instancesOf(x.cls()));
                case Target.SubjectsOfT x -> out.addAll(g.subjectsOf(x.p()));
                case Target.ObjectsOfT x -> out.addAll(g.objectsOf(x.p()));
            }
        }
        return out;
    }

    public boolean isTarget(Shape s, int x) {
        for (Target t : s.targets) {
            boolean hit = switch (t) {
                case Target.NodeT y -> y.node() == x;
                case Target.ClassT y -> isInstance(x, y.cls());
                case Target.SubjectsOfT y -> !g.objects(x, y.p()).isEmpty();
                case Target.ObjectsOfT y -> !g.subjects(y.p(), x).isEmpty();
            };
            if (hit) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ evaluation

    public IntSet valueNodes(Shape s, int f) {
        return s.nfa == null ? IntSets.singleton(f) : s.nfa.values(g, f, counter);
    }

    /** Validates focus f against shape s and passes every normalized result to out. */
    public void eval(Shape s, int f, Sink out) {
        if (s.deactivated) return;
        evals++;
        IntSet vn = valueNodes(s, f);
        for (Component c : s.components) {
            component(s, c, f, vn, out);
            if (out.done()) return;
        }
        for (int pid : s.properties) {
            Shape ps = m.shape(pid);
            IntIterator it = vn.iterator();
            while (it.hasNext()) {
                eval(ps, it.nextInt(), out);
                if (out.done()) return;
            }
        }
    }

    /** The shape's own components at f, without its nested property shapes (owner parts, Granularity.PSHAPE). */
    public void evalComponents(Shape s, int f, Sink out) {
        if (s.deactivated) return;
        IntSet vn = valueNodes(s, f);
        for (Component c : s.components) {
            component(s, c, f, vn, out);
            if (out.done()) return;
        }
    }

    /** Conformance with the shape's cache (when it has one). */
    public boolean conforms(Shape s, int v) {
        if (s.deactivated) return true;
        Int2BooleanOpenHashMap c = conf[s.id];
        if (c != null) {
            if (c.containsKey(v)) { confHits++; return c.get(v); }
            boolean r = conformsFresh(s, v);
            if (c.isEmpty()) cachedShapes.set(s.id);
            c.put(v, r);
            return r;
        }
        return conformsFresh(s, v);
    }

    /** Conformance computed now (inner shapes may still use their caches). */
    public boolean conformsFresh(Shape s, int v) {
        if (s.deactivated) return true;
        confEvals++;
        FirstSink fs = new FirstSink();
        eval(s, v, fs);
        return !fs.found;
    }

    private ResultKey res(Shape s, int f, int value, Kind k) {
        return new ResultKey(f, s.pathId, value, s.keyId, k.ordinal(), s.severity, s.messages);
    }

    private int kindBit(int v) {
        Node n = d.node(v);
        return n.isURI() ? 1 : n.isBlank() ? 2 : 4;
    }

    private static String str(Node n) { return n.isURI() ? n.getURI() : n.getLiteralLexicalForm(); }

    private static int len(Node n) { String s = str(n); return s.codePointCount(0, s.length()); }

    private static boolean datatypeOk(Node n, String dt) {
        if (!n.isLiteral()) return false;
        if (!dt.equals(n.getLiteralDatatypeURI())) return false;
        return n.getLiteral().isWellFormed();
    }

    /** SPARQL comparison of value v against bound; incomparable values fail. Returns sign or null. */
    private static Integer compare(Node a, Node b) {
        if (!a.isLiteral() || !b.isLiteral()) return null;
        try {
            int c = NodeValue.compare(NodeValue.makeNode(a), NodeValue.makeNode(b));
            if (c == Expr.CMP_INDETERMINATE) return null;
            return c;
        } catch (ExprEvalException e) {
            return null;
        }
    }

    /** sh:resultPath of a sh:closed result: the canonical rendering "<iri>" of the predicate (runtime memo). */
    private final it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap closedPaths = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap();
    private int closedPathId(int p) {
        if (closedPaths.containsKey(p)) return closedPaths.get(p);
        int id = m.strings.id("<" + d.node(p).getURI() + ">");
        closedPaths.put(p, id);
        return id;
    }

    private boolean conformsTo(int shape, int v) { return conforms(m.shape(shape), v); }

    private void component(Shape s, Component c, int f, IntSet vn, Sink out) {
        switch (c) {
            case Component.ClassC x -> {
                IntIterator it = vn.iterator();
                while (it.hasNext()) { int v = it.nextInt(); if (!isInstance(v, x.cls())) out.add(res(s, f, v, Kind.CLASS)); }
            }
            case Component.DatatypeC x -> {
                IntIterator it = vn.iterator();
                while (it.hasNext()) { int v = it.nextInt(); if (!datatypeOk(d.node(v), x.dt())) out.add(res(s, f, v, Kind.DATATYPE)); }
            }
            case Component.NodeKindC x -> {
                IntIterator it = vn.iterator();
                while (it.hasNext()) { int v = it.nextInt(); if ((x.mask() & kindBit(v)) == 0) out.add(res(s, f, v, Kind.NODE_KIND)); }
            }
            case Component.MinCountC x -> { if (vn.size() < x.n()) out.add(res(s, f, -1, Kind.MIN_COUNT)); }
            case Component.MaxCountC x -> { if (vn.size() > x.n()) out.add(res(s, f, -1, Kind.MAX_COUNT)); }
            case Component.RangeC x -> {
                IntIterator it = vn.iterator();
                while (it.hasNext()) {
                    int v = it.nextInt();
                    Integer cmp = compare(d.node(v), x.bound());
                    boolean ok = cmp != null && switch (x.kind()) {
                        case MIN_EXCLUSIVE -> cmp > 0;
                        case MIN_INCLUSIVE -> cmp >= 0;
                        case MAX_EXCLUSIVE -> cmp < 0;
                        default -> cmp <= 0;
                    };
                    if (!ok) out.add(res(s, f, v, x.kind()));
                }
            }
            case Component.MinLengthC x -> {
                IntIterator it = vn.iterator();
                while (it.hasNext()) { int v = it.nextInt(); Node n = d.node(v); if (n.isBlank() || len(n) < x.n()) out.add(res(s, f, v, Kind.MIN_LENGTH)); }
            }
            case Component.MaxLengthC x -> {
                IntIterator it = vn.iterator();
                while (it.hasNext()) { int v = it.nextInt(); Node n = d.node(v); if (n.isBlank() || len(n) > x.n()) out.add(res(s, f, v, Kind.MAX_LENGTH)); }
            }
            case Component.PatternC x -> {
                IntIterator it = vn.iterator();
                while (it.hasNext()) { int v = it.nextInt(); Node n = d.node(v); if (n.isBlank() || !x.engine().match(str(n))) out.add(res(s, f, v, Kind.PATTERN)); }
            }
            case Component.LanguageInC x -> {
                IntIterator it = vn.iterator();
                while (it.hasNext()) {
                    int v = it.nextInt();
                    Node n = d.node(v);
                    boolean ok = false;
                    if (n.isLiteral()) {
                        String lang = n.getLiteralLanguage();
                        if (lang != null && !lang.isEmpty())
                            for (String r : x.ranges()) if (NodeFunctions.langMatches(lang, r)) { ok = true; break; }
                    }
                    if (!ok) out.add(res(s, f, v, Kind.LANGUAGE_IN));
                }
            }
            case Component.UniqueLangC x -> {
                Map<String, Integer> counts = new HashMap<>();
                IntIterator it = vn.iterator();
                while (it.hasNext()) {
                    Node n = d.node(it.nextInt());
                    if (!n.isLiteral()) continue;
                    String lang = n.getLiteralLanguage();
                    if (lang == null || lang.isEmpty()) continue;
                    counts.merge(lang.toLowerCase(java.util.Locale.ROOT), 1, Integer::sum);
                }
                for (int cnt : counts.values()) if (cnt > 1) out.add(res(s, f, -1, Kind.UNIQUE_LANG));
            }
            case Component.PairC x -> pair(s, x, f, vn, out);
            case Component.NotC x -> {
                IntIterator it = vn.iterator();
                while (it.hasNext()) { int v = it.nextInt(); if (conformsTo(x.shape(), v)) out.add(res(s, f, v, Kind.NOT)); }
            }
            case Component.AndC x -> {
                IntIterator it = vn.iterator();
                while (it.hasNext()) {
                    int v = it.nextInt();
                    for (int y : x.shapes()) if (!conformsTo(y, v)) { out.add(res(s, f, v, Kind.AND)); break; }
                }
            }
            case Component.OrC x -> {
                IntIterator it = vn.iterator();
                while (it.hasNext()) {
                    int v = it.nextInt();
                    boolean any = false;
                    for (int y : x.shapes()) if (conformsTo(y, v)) { any = true; break; }
                    if (!any) out.add(res(s, f, v, Kind.OR));
                }
            }
            case Component.XoneC x -> {
                IntIterator it = vn.iterator();
                while (it.hasNext()) {
                    int v = it.nextInt();
                    int k = 0;
                    for (int y : x.shapes()) if (conformsTo(y, v)) k++;
                    if (k != 1) out.add(res(s, f, v, Kind.XONE));
                }
            }
            case Component.NodeC x -> {
                IntIterator it = vn.iterator();
                while (it.hasNext()) { int v = it.nextInt(); if (!conformsTo(x.shape(), v)) out.add(res(s, f, v, Kind.NODE)); }
            }
            case Component.QualifiedC x -> {
                long k = 0;
                IntIterator it = vn.iterator();
                while (it.hasNext()) {
                    int v = it.nextInt();
                    if (!conformsTo(x.shape(), v)) continue;
                    boolean sib = false;
                    if (x.disjoint()) for (int y : x.siblings()) if (conformsTo(y, v)) { sib = true; break; }
                    if (!sib) k++;
                }
                if (x.min() >= 0 && k < x.min()) out.add(res(s, f, -1, Kind.QUALIFIED_MIN_COUNT));
                if (x.max() >= 0 && k > x.max()) out.add(res(s, f, -1, Kind.QUALIFIED_MAX_COUNT));
            }
            case Component.ClosedC x -> {
                IntIterator it = vn.iterator();
                while (it.hasNext()) {
                    int v = it.nextInt();
                    IntIterator pi = g.predicatesOf(v).iterator();
                    while (pi.hasNext()) {
                        int p = pi.nextInt();
                        if (x.allowed().contains(p)) continue;
                        IntIterator oi = g.objects(v, p).iterator();
                        while (oi.hasNext())
                            out.add(new ResultKey(f, closedPathId(p), oi.nextInt(), s.keyId, Kind.CLOSED.ordinal(), s.severity, s.messages));
                    }
                }
            }
            case Component.HasValueC x -> { if (!vn.contains(x.term())) out.add(res(s, f, -1, Kind.HAS_VALUE)); }
            case Component.InC x -> {
                IntIterator it = vn.iterator();
                while (it.hasNext()) { int v = it.nextInt(); if (!x.terms().contains(v)) out.add(res(s, f, v, Kind.IN)); }
            }
        }
    }

    private void pair(Shape s, Component.PairC x, int f, IntSet vn, Sink out) {
        IntSet other = g.objects(f, x.p());
        switch (x.kind()) {
            case EQUALS -> {
                IntIterator it = vn.iterator();
                while (it.hasNext()) { int v = it.nextInt(); if (!other.contains(v)) out.add(res(s, f, v, Kind.EQUALS)); }
                it = other.iterator();
                while (it.hasNext()) { int w = it.nextInt(); if (!vn.contains(w)) out.add(res(s, f, w, Kind.EQUALS)); }
            }
            case DISJOINT -> {
                IntIterator it = vn.iterator();
                while (it.hasNext()) { int v = it.nextInt(); if (other.contains(v)) out.add(res(s, f, v, Kind.DISJOINT)); }
            }
            default -> {
                boolean strict = x.kind() == Kind.LESS_THAN;
                IntIterator it = vn.iterator();
                while (it.hasNext()) {
                    int v = it.nextInt();
                    IntIterator wi = other.iterator();
                    while (wi.hasNext()) {
                        int w = wi.nextInt();
                        Integer cmp = compare(d.node(v), d.node(w));
                        boolean ok = cmp != null && (strict ? cmp < 0 : cmp <= 0);
                        if (!ok) out.add(res(s, f, v, x.kind()));
                    }
                }
            }
        }
    }
}
