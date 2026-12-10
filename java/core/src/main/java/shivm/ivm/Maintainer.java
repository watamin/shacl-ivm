package shivm.ivm;

import it.unimi.dsi.fastutil.ints.Int2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntIterator;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.ints.IntSets;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import shivm.eval.Evaluator;
import shivm.eval.ResultKey;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.shapes.Component;
import shivm.shapes.PathNfa;
import shivm.shapes.Shape;
import shivm.shapes.ShapesModel;
import shivm.shapes.Target;

/**
 * Exact incremental maintenance of the normalized validation report (design notes §9).
 * State: indexed graph, target set and owner map per top shape, conformance caches for
 * referenced shapes, and the aggregate multiset.
 */
public final class Maintainer {

    public static final class Options {
        /** Exact refresh of conformance caches (false = candidate-only covers, no caches). */
        public boolean conformanceCache = false;
        /** Correctness ablations (each removes one cover term); empty in normal operation. */
        public java.util.EnumSet<Ablation> ablate = java.util.EnumSet.noneOf(Ablation.class);
        /** Cover granularity: FINE (this paper), SHAPE (all targets of a touched shape), ONE_HOP (unsound heuristic),
         *  PSHAPE (FINE covers, owners split into the node-level components and each sh:property child of a top node shape). */
        public Granularity granularity = Granularity.FINE;
        /**
         * Memory bound for conformance caches (total entries). When an update leaves more entries than this,
         * the largest caches are dropped until at most half the budget remains; a shape whose cache was dropped
         * propagates with its body cover (ΔK_Y = BD(Y), the cache-free rule) from then on.
         */
        public long cacheBudget = Long.MAX_VALUE;
        /**
         * Recomputation fallback: when a batch has more effective changes than this, the maintainer applies it
         * to the graph and recomputes the report from scratch instead of computing covers (off by default).
         */
        public long fallbackDelta = Long.MAX_VALUE;
        /**
         * Per-shape routing between owner replacement and recomputation of the shape (all its targets). COST decides
         * per update from the number of changed triples the shape depends on and online cost estimates; NEVER always
         * maintains; ALWAYS always recomputes; RANDOM decides at random (testing: both routes must give the same report).
         */
        public Router router = Router.COST;
        public long routerSeed = 1;
        /** When set, the maintainer runs only if its plan serializes to the verified certificate bytes. */
        public shivm.cert.Certificate.Binding binding;
    }

    public enum Granularity { FINE, SHAPE, ONE_HOP, PSHAPE }

    public enum Router { COST, NEVER, ALWAYS, RANDOM }

    public enum Ablation { PATH_COVER, REVERSE_REACH, INST_SUBCLASS, INST_TYPE, TARGET_DELTA, DELTA_K, CLOSED, PAIR, NESTED_PROPERTY,
        /** InstCand reachability over rdfs:subClassOf* in G+ only (ignores deleted subClassOf edges). */ INST_GPLUS_ONLY }

    public final Graph g;
    public final Dict d;
    public final ShapesModel m;
    public final Evaluator ev;
    public final Options opt;
    public final List<Shape> tops = new ArrayList<>();
    public final List<Shape> delegated = new ArrayList<>();
    private final List<IntOpenHashSet> targets = new ArrayList<>();
    private final List<Int2ObjectOpenHashMap<Object2IntOpenHashMap<ResultKey>>> owners = new ArrayList<>();
    /** PSHAPE only: per top shape and focus, the results of part 0 (own components) and part j (j-th sh:property child). */
    private final List<Int2ObjectOpenHashMap<Object2IntOpenHashMap<ResultKey>[]>> parts = new ArrayList<>();
    public long partEvals;
    /** Report multiset per top shape (the report is their sum); lets a recomputed shape drop its part at once. */
    private final List<Object2IntOpenHashMap<ResultKey>> aggregate = new ArrayList<>();
    private final PathNfa.Counter counter = new PathNfa.Counter();
    private UpdateStats st = new UpdateStats();

    public Maintainer(Graph g, Dict d, ShapesModel m, Options opt) {
        this.g = g;
        this.d = d;
        this.m = m;
        this.opt = opt;
        if (opt.binding != null) {
            shivm.cert.Certificate.checkBinding(m, opt.binding);
            shivm.shapes.RuntimeIndex.rebuild(m);   // derived structures from the verified fields only
        }
        // Without persistent caches the evaluator still memoizes conformance to referenced shapes within one update
        // (one fixed graph); the memo is forgotten before the next update changes the graph.
        this.ev = new Evaluator(g, d, m, true);
        for (Shape s : m.top) (s.unsupported == null ? tops : delegated).add(s);
        this.bottomUpPos = new int[m.shapes.size()];
        java.util.Arrays.fill(bottomUpPos, Integer.MAX_VALUE);
        for (int i = 0; i < m.referencedBottomUp.size(); i++) bottomUpPos[m.referencedBottomUp.get(i).id] = i;
        indexDependencies();
    }

    // ------------------------------------------------------------------ dependency index
    // For every shape X, the predicates its evaluation can depend on: the predicates of the paths of X
    // and of every shape reachable from X through nested property shapes and shape references
    // (sh:node/not/and/or/xone/qualifiedValueShape incl. siblings), plus rdf:type and
    // rdfs:subClassOf when one of them has sh:class, and the sh:equals/disjoint/lessThan(OrEquals)
    // predicates. A closed shape depends on every predicate of its focus node. If Δ contains no such
    // predicate, BD(X) = ∅ (every term of BD is built from changed triples with these predicates).

    private final Int2ObjectOpenHashMap<IntArrayList> shapesByPred = new Int2ObjectOpenHashMap<>();
    private final java.util.BitSet closedShapes = new java.util.BitSet();
    private static final IntArrayList EMPTY_IDX = new IntArrayList();

    /** Classes that some shape queries (sh:class values, class targets); InstCand is only asked for these. */
    private final IntOpenHashSet queriedClasses = new IntOpenHashSet();

    private void indexDependencies() {
        for (Shape s : m.shapes) {
            for (Component comp : s.components) if (comp instanceof Component.ClassC k) queriedClasses.add(k.cls());
            for (Target t : s.targets) if (t instanceof Target.ClassT k) queriedClasses.add(k.cls());
        }
        for (Shape s : m.shapes) {
            IntOpenHashSet preds = new IntOpenHashSet();
            boolean closed = false;
            java.util.ArrayDeque<Shape> q = new java.util.ArrayDeque<>();
            java.util.BitSet seen = new java.util.BitSet();
            q.add(s);
            while (!q.isEmpty()) {
                Shape x = q.poll();
                if (seen.get(x.id)) continue;
                seen.set(x.id);
                if (x.nfa != null) preds.addAll(x.nfa.preds);
                for (Component comp : x.components) {
                    switch (comp) {
                        case Component.ClassC k -> { preds.add(ev.TYPE); preds.add(ev.SUBCLASS); }
                        case Component.PairC k -> preds.add(k.p());
                        case Component.ClosedC k -> closed = true;
                        default -> {}
                    }
                }
                for (int r : x.conformanceRefs) q.add(m.shape(r));
                for (int p : x.properties) q.add(m.shape(p));
            }
            if (closed) closedShapes.set(s.id);
            IntIterator it = preds.iterator();
            while (it.hasNext()) {
                int p = it.nextInt();
                IntArrayList l = shapesByPred.get(p);
                if (l == null) { l = new IntArrayList(); shapesByPred.put(p, l); }
                l.add(s.id);
            }
        }
    }

    /** Position of each referenced shape in the bottom-up refresh order (by shape id). */
    private final int[] bottomUpPos;

    /** The maintained report (multiset of results), assembled from the per-shape parts. */
    public Object2IntOpenHashMap<ResultKey> report() {
        // presized: copying one open hash table into a smaller one in table order clusters quadratically
        int n = 0;
        for (Object2IntOpenHashMap<ResultKey> a : aggregate) n += a.size();
        Object2IntOpenHashMap<ResultKey> r = new Object2IntOpenHashMap<>(Math.max(16, n));
        for (Object2IntOpenHashMap<ResultKey> a : aggregate)
            for (Object2IntMap.Entry<ResultKey> e : a.object2IntEntrySet()) r.addTo(e.getKey(), e.getIntValue());
        return r;
    }

    public int targetCount() { int n = 0; for (IntOpenHashSet t : targets) n += t.size(); return n; }

    public int ownerCount() { int n = 0; for (var o : owners) n += o.size(); return n; }

    public long cacheEntries() { long n = 0; for (Int2BooleanOpenHashMap c : ev.conf) if (c != null) n += c.size(); return n; }

    // ================================================================== initialization

    public void initialize() {
        targets.clear();
        owners.clear();
        parts.clear();
        aggregate.clear();
        int n = tops.size();
        estRecomp = new double[n];
        estMaint = new double[n];
        estSeed = new double[n];
        maxSeeds = new int[n];
        preRuns = new int[n];
        sinceRecomp = new int[n];
        recomputed = new boolean[n];
        topPreds = new int[n][];
        topAny = new boolean[n];
        for (int i = 0; i < n; i++) {
            Shape s = tops.get(i);
            long t0 = System.nanoTime();
            IntOpenHashSet t = ev.targets(s);
            targets.add(t);
            owners.add(new Int2ObjectOpenHashMap<>());
            parts.add(new Int2ObjectOpenHashMap<>());
            aggregate.add(new Object2IntOpenHashMap<>());
            IntIterator it = t.iterator();
            while (it.hasNext()) evalOwner(i, it.nextInt());
            estRecomp[i] = System.nanoTime() - t0;   // cold (pre-JIT): refreshed by the first recomputation
            sinceRecomp[i] = EXPLORE_PERIOD;         // so the first plausible update explores at once
            topDependencies(i, s);
        }
        if (!opt.conformanceCache) ev.resetMemo();
    }

    // ------------------------------------------------------------------ routing between maintenance and recomputation
    // For a top shape S and an update, let seeds(S) be the number of changed triples whose predicate S depends on
    // (its dependency predicates plus its target predicates). Owner replacement costs about seeds(S) * m_S (target
    // deltas, cover search and re-evaluation of covered owners, per seed); recomputing S costs about R_S (target
    // computation plus one evaluation per target). m_S and R_S are exponentially weighted averages of measured times
    // (R_S starts from the initial evaluation, m_S is unknown, so a shape is maintained until a measurement says
    // otherwise; the first measurement of each replaces the initial value). Because the initial R_S is measured cold, a shape whose maintenance estimate comes within a factor
    // of 4 of R_S is recomputed at the first such update and then once every 32 (exploration). Both routes compute the
    // exact report: recomputation uses all of T_S as the cover.
    private double[] estRecomp, estMaint;
    /** estSeed: owner-replacement time per seed (whole update); maxSeeds: largest seed count seen while maintaining;
     *  preRuns: consecutive pre-search recomputations (every PRE_EXPLORE-th one searches to refresh estSeed). */
    private double[] estSeed;
    private int[] maxSeeds, preRuns;
    // Router constants (defaults as in the paper; system properties only for the sensitivity study).
    private static final int PRE_EXPLORE = Integer.getInteger("router.preExplore", 32);
    private static final int EXPLORE_FACTOR = Integer.getInteger("router.factor", 4);
    private static final int EXPLORE_PERIOD = Integer.getInteger("router.period", 32);
    private static final boolean SEED_RULE = !"0".equals(System.getProperty("router.seedRule"));
    private static final boolean COVER_RULE = !"0".equals(System.getProperty("router.coverRule"));
    private int[] sinceRecomp;

    private boolean[] recomputed;
    private int[][] topPreds;
    private boolean[] topAny;
    private static final double EWMA = Double.parseDouble(System.getProperty("router.ewma", "0.25"));
    private java.util.SplittableRandom rng;

    private void topDependencies(int i, Shape s) {
        IntOpenHashSet preds = new IntOpenHashSet();
        boolean any = closedShapes.get(s.id);
        for (Int2ObjectMap.Entry<IntArrayList> e : shapesByPred.int2ObjectEntrySet())
            if (e.getValue().contains(s.id)) preds.add(e.getIntKey());
        for (Target t : s.targets) {
            switch (t) {
                case Target.NodeT x -> {}
                case Target.ClassT x -> { preds.add(ev.TYPE); preds.add(ev.SUBCLASS); }
                case Target.SubjectsOfT x -> preds.add(x.p());
                case Target.ObjectsOfT x -> preds.add(x.p());
            }
        }
        topPreds[i] = preds.toIntArray();
        topAny[i] = any;
    }

    private int seeds(int i, Ctx c) {
        if (topAny[i]) return c.cs.length;
        int n = 0;
        for (int p : topPreds[i]) n += c.idx(p).size();
        return n;
    }

    private boolean recomputeShape(int i, int seeds) {
        return switch (opt.router) {
            case NEVER -> false;
            case ALWAYS -> true;
            case RANDOM -> { if (rng == null) rng = new java.util.SplittableRandom(opt.routerSeed); yield rng.nextBoolean(); }
            case COST -> {
                // stage 1, before the cover search: the per-seed model, used only within twice the observed seed range
                boolean pre = SEED_RULE && estSeed[i] > 0 && seeds <= 2L * maxSeeds[i] && seeds * estSeed[i] > estRecomp[i];
                if (!pre) { preRuns[i] = 0; yield false; }
                yield ++preRuns[i] % PRE_EXPLORE != 0;
            }
        };
    }

    /**
     * Recomputes top shape i: its owners' results are removed from the aggregate in one pass, its target set is
     * recomputed and every target evaluated (as in initialization). Changed owners are not counted for recomputed
     * shapes (instrumentation only).
     */
    private void recomputeTop(int i) {
        Shape s = tops.get(i);
        long t0 = System.nanoTime();
        for (int v : aggregate.get(i).values()) st.resultsRemoved += v;
        aggregate.set(i, new Object2IntOpenHashMap<>(Math.max(16, aggregate.get(i).size())));
        owners.set(i, new Int2ObjectOpenHashMap<>(Math.max(16, owners.get(i).size())));
        parts.set(i, new Int2ObjectOpenHashMap<>());
        IntOpenHashSet old = targets.get(i), now = ev.targets(s);
        int entered = 0;
        IntIterator it = now.iterator();
        while (it.hasNext()) {
            int x = it.nextInt();
            if (!old.contains(x)) entered++;
            st.resultsAdded += total(evalOwner(i, x));
        }
        st.cover += now.size();
        st.targetsEntered += entered;
        st.targetsLeft += old.size() - (now.size() - entered);
        targets.set(i, now);
        st.recomputedShapes++;
        double r = System.nanoTime() - t0;
        estRecomp[i] = recomputed[i] ? (1 - EWMA) * estRecomp[i] + EWMA * r : r;   // the first replaces the cold estimate
        recomputed[i] = true;
        sinceRecomp[i] = 0;
        if (!now.isEmpty()) {   // recomputation also evaluates owners: it refreshes the per-owner estimate (no lock-in)
            double per = r / now.size();
            estMaint[i] = estMaint[i] == 0 ? per : (1 - EWMA) * estMaint[i] + EWMA * per;
        }
    }

    private static final Object2IntOpenHashMap<ResultKey> EMPTY_COUNTER = new Object2IntOpenHashMap<>();

    /** Results of the owner being evaluated; copied only when non-empty (most owners have no results). */
    private Object2IntOpenHashMap<ResultKey> scratch = new Object2IntOpenHashMap<>();
    private final Evaluator.Sink scratchSink = r -> scratch.addTo(r, 1);

    private boolean split(Shape s) { return opt.granularity == Granularity.PSHAPE && s.nfa == null && s.properties.length > 0; }

    /** Results of one part of owner (top i, f): part 0 = own components, part j = eval of the (j-1)-th sh:property child at f. */
    private Object2IntOpenHashMap<ResultKey> evalPart(Shape s, int j, int f) {
        partEvals++;
        if (j == 0) ev.evalComponents(s, f, scratchSink); else ev.eval(m.shape(s.properties[j - 1]), f, scratchSink);
        if (scratch.isEmpty()) return null;
        Object2IntOpenHashMap<ResultKey> c = new Object2IntOpenHashMap<>(scratch);
        if (scratch.size() > 64) scratch = new Object2IntOpenHashMap<>(); else scratch.clear();
        return c;
    }

    @SuppressWarnings("unchecked")
    private Object2IntOpenHashMap<ResultKey> evalOwnerSplit(int i, int f) {
        Shape s = tops.get(i);
        st.ownerEvals++;
        Object2IntOpenHashMap<ResultKey>[] ps = new Object2IntOpenHashMap[s.properties.length + 1];
        Object2IntOpenHashMap<ResultKey> tot = null;
        for (int j = 0; j < ps.length; j++) {
            ps[j] = evalPart(s, j, f);
            if (ps[j] == null) continue;
            if (tot == null) tot = new Object2IntOpenHashMap<>();
            for (Object2IntMap.Entry<ResultKey> e : ps[j].object2IntEntrySet()) tot.addTo(e.getKey(), e.getIntValue());
        }
        if (tot == null) return EMPTY_COUNTER;
        owners.get(i).put(f, tot);
        parts.get(i).put(f, ps);
        Object2IntOpenHashMap<ResultKey> agg = aggregate.get(i);
        for (Object2IntMap.Entry<ResultKey> e : tot.object2IntEntrySet()) agg.addTo(e.getKey(), e.getIntValue());
        return tot;
    }

    /** Re-evaluates the parts of owner (i, f) flagged in `touched`; returns true if its results changed. */
    @SuppressWarnings("unchecked")
    private boolean replaceParts(int i, int f, boolean[] touched) {
        Shape s = tops.get(i);
        st.ownerEvals++;
        Object2IntOpenHashMap<ResultKey>[] ps = parts.get(i).get(f);
        Object2IntOpenHashMap<ResultKey> tot = owners.get(i).get(f);
        Object2IntOpenHashMap<ResultKey> agg = aggregate.get(i);
        boolean changed = false;
        for (int j = 0; j < touched.length; j++) {
            if (!touched[j]) continue;
            Object2IntOpenHashMap<ResultKey> old = ps == null ? null : ps[j], now = evalPart(s, j, f);
            if (old == null ? now == null : old.equals(now)) continue;
            changed = true;
            if (ps == null) { ps = new Object2IntOpenHashMap[touched.length]; parts.get(i).put(f, ps); }
            if (tot == null) { tot = new Object2IntOpenHashMap<>(); owners.get(i).put(f, tot); }
            if (old != null) for (Object2IntMap.Entry<ResultKey> e : old.object2IntEntrySet()) {
                int k = e.getIntValue();
                if (tot.addTo(e.getKey(), -k) == k) tot.removeInt(e.getKey());
                if (agg.addTo(e.getKey(), -k) == k) agg.removeInt(e.getKey());
                st.resultsRemoved += k;
            }
            if (now != null) for (Object2IntMap.Entry<ResultKey> e : now.object2IntEntrySet()) {
                tot.addTo(e.getKey(), e.getIntValue()); agg.addTo(e.getKey(), e.getIntValue()); st.resultsAdded += e.getIntValue();
            }
            ps[j] = now;
        }
        if (tot != null && tot.isEmpty()) { owners.get(i).remove(f); parts.get(i).remove(f); }
        return changed;
    }

    private Object2IntOpenHashMap<ResultKey> evalOwner(int i, int f) {
        Shape s = tops.get(i);
        if (split(s)) return evalOwnerSplit(i, f);
        ev.eval(s, f, scratchSink);
        st.ownerEvals++;
        if (scratch.isEmpty()) return EMPTY_COUNTER;
        Object2IntOpenHashMap<ResultKey> c = new Object2IntOpenHashMap<>(scratch);
        if (scratch.size() > 64) scratch = new Object2IntOpenHashMap<>(); else scratch.clear();
        owners.get(i).put(f, c);
        Object2IntOpenHashMap<ResultKey> agg = aggregate.get(i);
        for (Object2IntMap.Entry<ResultKey> e : c.object2IntEntrySet()) agg.addTo(e.getKey(), e.getIntValue());
        return c;
    }

    private Object2IntOpenHashMap<ResultKey> removeOwner(int i, int f) {
        Object2IntOpenHashMap<ResultKey> c = owners.get(i).remove(f);
        parts.get(i).remove(f);
        if (c == null) return EMPTY_COUNTER;
        Object2IntOpenHashMap<ResultKey> agg = aggregate.get(i);
        for (Object2IntMap.Entry<ResultKey> e : c.object2IntEntrySet()) {
            int prev = agg.addTo(e.getKey(), -e.getIntValue());
            if (prev - e.getIntValue() == 0) agg.removeInt(e.getKey());
        }
        return c;
    }

    // ================================================================== per-update context

    private final class Ctx {
        final int[] cs, cp, co;
        final boolean[] inserted;
        private IntOpenHashSet allSubjects;
        final Int2ObjectOpenHashMap<IntOpenHashSet> subjByPred = new Int2ObjectOpenHashMap<>();
        final Int2ObjectOpenHashMap<IntOpenHashSet> objByPred = new Int2ObjectOpenHashMap<>();
        /** Deleted rdfs:subClassOf edges sub -> supers (for reachability in G− ∪ G+). */
        final Int2ObjectOpenHashMap<IntArrayList> deletedSub = new Int2ObjectOpenHashMap<>();
        final IdentityHashMap<PathNfa, IntOpenHashSet> pathCover = new IdentityHashMap<>();
        final Int2ObjectOpenHashMap<IntOpenHashSet> body = new Int2ObjectOpenHashMap<>();
        final Int2ObjectOpenHashMap<IntOpenHashSet> deltaK = new Int2ObjectOpenHashMap<>();
        final Int2ObjectOpenHashMap<IntOpenHashSet> instCand = new Int2ObjectOpenHashMap<>();
        /** Indexes of the changed triples, grouped by predicate. */
        final Int2ObjectOpenHashMap<IntArrayList> idxByPred = new Int2ObjectOpenHashMap<>();
        /** Shapes whose dependency closure contains a changed predicate (or that are closed). */
        final java.util.BitSet relevant = new java.util.BitSet();
        /** Superclasses (reflexive) of a class over rdfs:subClassOf* in G− ∪ G+, restricted to queried classes. */
        private final Int2ObjectOpenHashMap<IntArrayList> supers = new Int2ObjectOpenHashMap<>();
        /** Queried class -> subjects of changed rdf:type triples whose class reaches it (built on first use). */
        private Int2ObjectOpenHashMap<IntOpenHashSet> typeCand;
        /** Queried class -> subclasses of changed rdfs:subClassOf triples whose superclass reaches it. */
        private Int2ObjectOpenHashMap<IntArrayList> subCand;

        Ctx(int[] cs, int[] cp, int[] co, boolean[] inserted) {
            this.cs = cs; this.cp = cp; this.co = co; this.inserted = inserted;
            for (int i = 0; i < cs.length; i++) {
                IntArrayList ix = idxByPred.get(cp[i]);
                if (ix == null) { ix = new IntArrayList(); idxByPred.put(cp[i], ix); }
                ix.add(i);
                if (!inserted[i] && cp[i] == ev.SUBCLASS) {
                    IntArrayList l = deletedSub.get(cs[i]);
                    if (l == null) { l = new IntArrayList(); deletedSub.put(cs[i], l); }
                    l.add(co[i]);
                }
            }
            for (int p : idxByPred.keySet()) {
                IntArrayList ids = shapesByPred.get(p);
                if (ids != null) for (int j = 0; j < ids.size(); j++) relevant.set(ids.getInt(j));
            }
            relevant.or(closedShapes);
        }

        IntArrayList idx(int p) { IntArrayList l = idxByPred.get(p); return l == null ? EMPTY_IDX : l; }

        IntSet subjects(int p) { return side(subjByPred, p, cs); }
        IntSet objects(int p) { return side(objByPred, p, co); }

        private IntSet side(Int2ObjectOpenHashMap<IntOpenHashSet> memo, int p, int[] col) {
            IntOpenHashSet s = memo.get(p);
            if (s != null) return s;
            IntArrayList l = idxByPred.get(p);
            if (l == null) return IntSets.EMPTY_SET;
            s = new IntOpenHashSet(l.size());
            for (int j = 0; j < l.size(); j++) s.add(col[l.getInt(j)]);
            memo.put(p, s);
            return s;
        }

        IntOpenHashSet allSubjects() {
            if (allSubjects == null) { allSubjects = new IntOpenHashSet(cs.length); for (int x : cs) allSubjects.add(x); }
            return allSubjects;
        }

        IntArrayList supers(int k) {
            IntArrayList r = supers.get(k);
            if (r != null) return r;
            r = new IntArrayList();
            IntOpenHashSet seen = new IntOpenHashSet();
            IntArrayList todo = new IntArrayList();
            todo.add(k);
            while (!todo.isEmpty()) {
                int x = todo.popInt();
                if (!seen.add(x)) continue;
                if (queriedClasses.contains(x)) r.add(x);
                IntIterator it = g.objects(x, ev.SUBCLASS).iterator();
                while (it.hasNext()) todo.add(it.nextInt());
                if (opt.ablate.contains(Ablation.INST_GPLUS_ONLY)) continue;
                IntArrayList del = deletedSub.get(x);
                if (del != null) todo.addAll(del);
            }
            supers.put(k, r);
            return r;
        }

        void buildClassIndex() {
            if (typeCand != null) return;
            typeCand = new Int2ObjectOpenHashMap<>();
            subCand = new Int2ObjectOpenHashMap<>();
            IntArrayList l = idx(ev.TYPE);
            for (int j = 0; j < l.size(); j++) {
                int i = l.getInt(j);
                IntArrayList sup = supers(co[i]);
                for (int q = 0; q < sup.size(); q++) bucket(typeCand, sup.getInt(q)).add(cs[i]);
            }
            l = idx(ev.SUBCLASS);
            for (int j = 0; j < l.size(); j++) {
                int i = l.getInt(j);
                IntArrayList sup = supers(co[i]);
                for (int q = 0; q < sup.size(); q++) {
                    IntArrayList b = subCand.get(sup.getInt(q));
                    if (b == null) { b = new IntArrayList(); subCand.put(sup.getInt(q), b); }
                    b.add(cs[i]);
                }
            }
        }
    }

    private static IntOpenHashSet bucket(Int2ObjectOpenHashMap<IntOpenHashSet> m, int k) {
        IntOpenHashSet s = m.get(k);
        if (s == null) { s = new IntOpenHashSet(); m.put(k, s); }
        return s;
    }

    private record T3(int s, int p, int o) {}

    /** Removes triples that were both deleted and re-inserted by the same update (no net change). */
    private void cancel(List<int[]> removed, List<int[]> added) {
        if (d.size() < (1 << 21)) {   // pack (s, p, o) into one long
            it.unimi.dsi.fastutil.longs.LongOpenHashSet r = new it.unimi.dsi.fastutil.longs.LongOpenHashSet(removed.size());
            for (int[] t : removed) r.add(pack(t));
            it.unimi.dsi.fastutil.longs.LongOpenHashSet both = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
            for (int[] t : added) { long k = pack(t); if (r.contains(k)) both.add(k); }
            if (both.isEmpty()) return;
            removed.removeIf(t -> both.contains(pack(t)));
            added.removeIf(t -> both.contains(pack(t)));
            return;
        }
        Set<T3> r = new HashSet<>();
        for (int[] t : removed) r.add(new T3(t[0], t[1], t[2]));
        Set<T3> both = new HashSet<>();
        for (int[] t : added) { T3 k = new T3(t[0], t[1], t[2]); if (r.contains(k)) both.add(k); }
        if (both.isEmpty()) return;
        removed.removeIf(t -> both.contains(new T3(t[0], t[1], t[2])));
        added.removeIf(t -> both.contains(new T3(t[0], t[1], t[2])));
    }

    private static long pack(int[] t) { return ((long) t[0] << 42) | ((long) t[1] << 21) | t[2]; }

    // ================================================================== update

    /** Applies one update (SPARQL Update semantics: deletions, then insertions) and maintains the report. */
    public UpdateStats apply(List<int[]> deletes, List<int[]> inserts) {
        st = new UpdateStats();
        long t0 = System.nanoTime();
        st.requested = deletes.size() + inserts.size();
        List<int[]> removed = new ArrayList<>(), added = new ArrayList<>();
        for (int[] t : deletes) if (g.remove(t[0], t[1], t[2])) removed.add(t);
        for (int[] t : inserts) if (g.add(t[0], t[1], t[2])) added.add(t);
        if (!removed.isEmpty() && !added.isEmpty()) cancel(removed, added);
        if (!opt.conformanceCache) ev.resetMemo();
        int n = removed.size() + added.size();
        st.effective = n;
        if (n == 0) { st.nsTotal = System.nanoTime() - t0; return st; }
        int[] cs = new int[n], cp = new int[n], co = new int[n];
        boolean[] ins = new boolean[n];
        int k = 0;
        boolean subclassChanged = false;
        for (int[] t : removed) { cs[k] = t[0]; cp[k] = t[1]; co[k] = t[2]; ins[k] = false; k++; }
        for (int[] t : added) { cs[k] = t[0]; cp[k] = t[1]; co[k] = t[2]; ins[k] = true; k++; }
        for (int i = 0; i < n; i++) if (cp[i] == ev.SUBCLASS) subclassChanged = true;
        if (subclassChanged) ev.clearClassCache();
        if (n > opt.fallbackDelta) {
            ev.clearConformanceCaches();
            initialize();
            st.fallback = true;
            st.nsTotal = System.nanoTime() - t0;
            return st;
        }
        Ctx c = new Ctx(cs, cp, co, ins);
        long t1 = System.nanoTime();
        st.nsDelta = t1 - t0;

        if (opt.conformanceCache) {
            // Only shapes whose cache holds entries can hold stale ones; visit them in bottom-up order.
            // Shapes with empty caches have ΔK = ∅ (deltaK() returns the empty set for them).
            IntArrayList ids = new IntArrayList();
            for (int id = ev.cachedShapes.nextSetBit(0); id >= 0; id = ev.cachedShapes.nextSetBit(id + 1)) ids.add(id);
            ids.sort((a, b) -> Integer.compare(bottomUpPos[a], bottomUpPos[b]));
            for (int j = 0; j < ids.size(); j++) {
                Shape y = m.shape(ids.getInt(j));
                if (y.unsupported == null) refresh(y, c);
            }
        }
        long t2 = System.nanoTime();
        st.nsRefresh = t2 - t1;

        for (int i = 0; i < tops.size(); i++) {
            int sd = seeds(i, c);
            if (sd == 0) continue;   // Δ touches nothing the shape depends on: its owners and targets are unchanged
            if ((opt.granularity == Granularity.FINE || opt.granularity == Granularity.PSHAPE) && recomputeShape(i, sd)) { recomputeTop(i); continue; }
            long ts = System.nanoTime();
            if (maintainTop(i, c)) {   // maintained (not recomputed after the search): refresh the per-seed model
                double per = (System.nanoTime() - ts) / (double) sd;
                estSeed[i] = estSeed[i] == 0 ? per : (1 - EWMA) * estSeed[i] + EWMA * per;
                if (sd > maxSeeds[i]) maxSeeds[i] = sd;
            }
        }
        if (opt.cacheBudget != Long.MAX_VALUE) enforceCacheBudget();
        long t3 = System.nanoTime();
        st.nsTop = t3 - t2;
        st.nsTotal = t3 - t0;
        st.configs = counter.configs;
        counter.configs = 0;
        return st;
    }

    /** Number of shapes whose cache was dropped by the memory bound. */
    public int droppedCaches = 0;

    private void enforceCacheBudget() {
        long total = 0;
        IntArrayList ids = new IntArrayList();
        for (int id = ev.cachedShapes.nextSetBit(0); id >= 0; id = ev.cachedShapes.nextSetBit(id + 1)) {
            if (ev.conf[id] == null) continue;
            total += ev.conf[id].size();
            ids.add(id);
        }
        if (total <= opt.cacheBudget) return;
        ids.sort((a, b) -> Integer.compare(ev.conf[b].size(), ev.conf[a].size()));
        for (int j = 0; j < ids.size() && total > opt.cacheBudget / 2; j++) {
            int id = ids.getInt(j);
            total -= ev.conf[id].size();
            ev.dropCache(id);
            droppedCaches++;
        }
    }

    private void refresh(Shape y, Ctx c) {
        Int2BooleanOpenHashMap cache = ev.conf[y.id];
        if (cache == null || cache.isEmpty()) return;
        IntOpenHashSet dk = new IntOpenHashSet();
        c.deltaK.put(y.id, dk);
        IntSet bd = bodyCover(y, c);
        if (bd.isEmpty()) return;
        IntIterator it = bd.iterator();
        while (it.hasNext()) {
            int v = it.nextInt();
            if (!cache.containsKey(v)) continue;
            boolean old = cache.get(v);
            boolean now = ev.conformsFresh(y, v);
            st.cacheRefreshes++;
            if (now != old) { cache.put(v, now); dk.add(v); st.cacheChanges++; }
        }
    }

    /** @return false if the shape was recomputed after its cover was found (stage 2 of the cost router) */
    private boolean maintainTop(int i, Ctx c) {
        Shape s = tops.get(i);
        IntOpenHashSet tset = targets.get(i);
        IntOpenHashSet entered = new IntOpenHashSet(), left = new IntOpenHashSet();
        long tc0 = System.nanoTime();
        IntOpenHashSet cand = opt.ablate.contains(Ablation.TARGET_DELTA) ? new IntOpenHashSet() : targetCandidates(s, c);
        IntIterator it = cand.iterator();
        while (it.hasNext()) {
            int x = it.nextInt();
            boolean now = ev.isTarget(s, x), was = tset.contains(x);
            if (now && !was) entered.add(x);
            else if (!now && was) left.add(x);
        }
        IntSet bd = switch (opt.granularity) {
            case FINE -> bodyCover(s, c);
            case SHAPE -> touches(s, c) ? new IntOpenHashSet(tset) : new IntOpenHashSet();
            case ONE_HOP -> { IntOpenHashSet h = new IntOpenHashSet(c.allSubjects()); for (int o : c.co) h.add(o); yield h; }
            case PSHAPE -> bodyCover(s, c);
        };
        st.nsCover += System.nanoTime() - tc0;
        int work = entered.size();
        if ((opt.granularity == Granularity.FINE || opt.granularity == Granularity.PSHAPE) && opt.router == Router.COST && COVER_RULE) {
            IntIterator b = bd.iterator();
            while (b.hasNext()) { int f = b.nextInt(); if (tset.contains(f) && !entered.contains(f)) work++; }
            // cost router: owner replacement re-evaluates `work` owners; recomputation re-derives targets and
            // evaluates every target. Both estimates are measured (EWMA); recomputation is exact (cover = all targets).
            double maint = work * estMaint[i];
            if (maint > estRecomp[i] || (maint * EXPLORE_FACTOR > estRecomp[i] && ++sinceRecomp[i] >= EXPLORE_PERIOD)) { recomputeTop(i); return false; }
        }
        long te0 = System.nanoTime();
        it = left.iterator();
        while (it.hasNext()) { int x = it.nextInt(); tset.remove(x); var r = removeOwner(i, x); if (!r.isEmpty()) { st.changedOwners++; st.resultsRemoved += total(r); } }
        it = entered.iterator();
        while (it.hasNext()) { int x = it.nextInt(); tset.add(x); var r = evalOwner(i, x); if (!r.isEmpty()) { st.changedOwners++; st.resultsAdded += total(r); } }
        st.targetsEntered += entered.size();
        st.targetsLeft += left.size();
        st.cover += entered.size() + left.size();
        if (split(s) && !bd.isEmpty()) {   // PSHAPE: per-part covers (own components, each sh:property child)
            IntSet[] pc = new IntSet[s.properties.length + 1];
            pc[0] = ownComponentCover(s, c);
            for (int j = 1; j < pc.length; j++) pc[j] = bodyCover(m.shape(s.properties[j - 1]), c);
            boolean[] touched = new boolean[pc.length];
            it = bd.iterator();
            while (it.hasNext()) {
                int f = it.nextInt();
                if (!tset.contains(f) || entered.contains(f)) continue;
                boolean any = false;
                for (int j = 0; j < pc.length; j++) { touched[j] = pc[j].contains(f); any |= touched[j]; }
                if (!any) continue;
                st.cover++;
                if (replaceParts(i, f, touched)) st.changedOwners++;
            }
            bd = IntSets.EMPTY_SET;
        }
        it = bd.iterator();
        while (it.hasNext()) {
            int f = it.nextInt();
            if (tset.contains(f) && !entered.contains(f)) {
                st.cover++;
                Object2IntOpenHashMap<ResultKey> before = removeOwner(i, f), after = evalOwner(i, f);
                if (before != after && !before.equals(after)) { st.changedOwners++; countDelta(before, after); }
            }
        }
        if (work > 0) {
            double per = (System.nanoTime() - te0) / (double) work;
            estMaint[i] = estMaint[i] == 0 ? per : (1 - EWMA) * estMaint[i] + EWMA * per;
        }
        return true;
    }

    // ------------------------------------------------------------------ report-delta accounting (instrumentation only)
    private static long total(Object2IntOpenHashMap<ResultKey> m) { long n = 0; for (int v : m.values()) n += v; return n; }

    /** Adds the multiset difference between an owner's old and new results to the per-update counters. */
    private void countDelta(Object2IntOpenHashMap<ResultKey> before, Object2IntOpenHashMap<ResultKey> after) {
        for (Object2IntMap.Entry<ResultKey> e : before.object2IntEntrySet()) {
            int d = e.getIntValue() - after.getInt(e.getKey());
            if (d > 0) st.resultsRemoved += d;
        }
        for (Object2IntMap.Entry<ResultKey> e : after.object2IntEntrySet()) {
            int d = e.getIntValue() - before.getInt(e.getKey());
            if (d > 0) st.resultsAdded += d;
        }
    }

    /** Shape-level relevance: does Δ touch any predicate the shape's closure depends on? */
    private final Int2ObjectOpenHashMap<IntOpenHashSet> relevantPreds = new Int2ObjectOpenHashMap<>();
    private final IntOpenHashSet anyPredicate = new IntOpenHashSet();

    private boolean touches(Shape s, Ctx c) {
        IntOpenHashSet preds = relevantPreds.get(s.id);
        if (preds == null) {
            preds = new IntOpenHashSet();
            boolean any = false;
            java.util.ArrayDeque<Shape> q = new java.util.ArrayDeque<>(List.of(s));
            java.util.HashSet<Integer> seen = new java.util.HashSet<>();
            while (!q.isEmpty()) {
                Shape x = q.poll();
                if (!seen.add(x.id)) continue;
                if (x.nfa != null) preds.addAll(x.nfa.preds);
                for (Component comp : x.components) {
                    switch (comp) {
                        case Component.ClassC k -> { preds.add(ev.TYPE); preds.add(ev.SUBCLASS); }
                        case Component.PairC k -> preds.add(k.p());
                        case Component.ClosedC k -> any = true;
                        default -> {}
                    }
                }
                for (int r : x.conformanceRefs) q.add(m.shape(r));
                for (int p : x.properties) q.add(m.shape(p));
            }
            relevantPreds.put(s.id, preds);
            if (any) anyPredicate.add(s.id);
        }
        if (anyPredicate.contains(s.id)) return true;
        for (int p : c.cp) if (preds.contains(p)) return true;
        return false;
    }

    private IntOpenHashSet targetCandidates(Shape s, Ctx c) {
        IntOpenHashSet out = new IntOpenHashSet();
        for (Target t : s.targets) {
            switch (t) {
                case Target.NodeT x -> {}
                case Target.ClassT x -> out.addAll(instCand(x.cls(), c));
                case Target.SubjectsOfT x -> out.addAll(c.subjects(x.p()));
                case Target.ObjectsOfT x -> out.addAll(c.objects(x.p()));
            }
        }
        return out;
    }

    // ================================================================== covers

    private IntSet deltaK(int y, Ctx c) {
        if (opt.ablate.contains(Ablation.DELTA_K)) return IntSets.EMPTY_SET;
        if (opt.conformanceCache && ev.conf[y] != null) {
            // cached shape: exact delta from the refresh (empty if the cache holds no entry)
            IntOpenHashSet dk = c.deltaK.get(y);
            return dk == null ? IntSets.EMPTY_SET : dk;
        }
        return bodyCover(m.shape(y), c);   // no cache (never had one, or dropped): cache-free rule
    }

    /** BD(X, Δ): every focus whose evaluation against X may differ between G− and G+. */
    /** Cover of a top node shape's own components (the body cover without its sh:property children). */
    private IntSet ownComponentCover(Shape x, Ctx c) {
        if (!c.relevant.get(x.id) || x.deactivated) return IntSets.EMPTY_SET;
        IntOpenHashSet z = new IntOpenHashSet();
        for (Component comp : x.components) {
            switch (comp) {
                case Component.ClassC k -> z.addAll(instCand(k.cls(), c));
                case Component.NodeC k -> z.addAll(deltaK(k.shape(), c));
                case Component.NotC k -> z.addAll(deltaK(k.shape(), c));
                case Component.AndC k -> { for (int y : k.shapes()) z.addAll(deltaK(y, c)); }
                case Component.OrC k -> { for (int y : k.shapes()) z.addAll(deltaK(y, c)); }
                case Component.XoneC k -> { for (int y : k.shapes()) z.addAll(deltaK(y, c)); }
                case Component.QualifiedC k -> {
                    z.addAll(deltaK(k.shape(), c));
                    if (k.disjoint()) for (int y : k.siblings()) z.addAll(deltaK(y, c));
                }
                case Component.ClosedC k -> z.addAll(c.allSubjects());
                case Component.PairC k -> z.addAll(c.subjects(k.p()));
                default -> {}
            }
        }
        return z;
    }

    private IntSet bodyCover(Shape x, Ctx c) {
        if (!c.relevant.get(x.id)) return IntSets.EMPTY_SET;   // Δ touches no predicate X depends on
        IntOpenHashSet memo = c.body.get(x.id);
        if (memo != null) return memo;
        IntOpenHashSet res = new IntOpenHashSet();
        c.body.put(x.id, res);
        if (x.deactivated) return res;
        IntOpenHashSet z = new IntOpenHashSet();
        for (Component comp : x.components) {
            switch (comp) {
                case Component.ClassC k -> z.addAll(instCand(k.cls(), c));
                case Component.NodeC k -> z.addAll(deltaK(k.shape(), c));
                case Component.NotC k -> z.addAll(deltaK(k.shape(), c));
                case Component.AndC k -> { for (int y : k.shapes()) z.addAll(deltaK(y, c)); }
                case Component.OrC k -> { for (int y : k.shapes()) z.addAll(deltaK(y, c)); }
                case Component.XoneC k -> { for (int y : k.shapes()) z.addAll(deltaK(y, c)); }
                case Component.QualifiedC k -> {
                    z.addAll(deltaK(k.shape(), c));
                    if (k.disjoint()) for (int y : k.siblings()) z.addAll(deltaK(y, c));
                }
                case Component.ClosedC k -> { if (!opt.ablate.contains(Ablation.CLOSED)) z.addAll(c.allSubjects()); }
                case Component.PairC k -> { if (!opt.ablate.contains(Ablation.PAIR)) res.addAll(c.subjects(k.p())); }
                default -> {}
            }
        }
        if (!opt.ablate.contains(Ablation.NESTED_PROPERTY)) for (int pid : x.properties) z.addAll(bodyCover(m.shape(pid), c));
        if (x.nfa == null) {
            res.addAll(z);
        } else {
            if (!opt.ablate.contains(Ablation.PATH_COVER)) res.addAll(pathCover(x.nfa, c));
            if (!z.isEmpty() && !opt.ablate.contains(Ablation.REVERSE_REACH)) x.nfa.reverseReach(g, z, res, counter);
        }
        return res;
    }

    private IntOpenHashSet pathCover(PathNfa nfa, Ctx c) {
        IntOpenHashSet s = c.pathCover.get(nfa);
        if (s != null) return s;
        s = new IntOpenHashSet();
        nfa.pathCover(g, c.idxByPred, c.cs, c.co, s, counter);
        c.pathCover.put(nfa, s);
        return s;
    }

    /**
     * InstCand(C, Δ): nodes whose SHACL-instance status w.r.t. cls may have changed: subjects of changed rdf:type
     * triples whose class reaches cls, and instances of the subclass of every changed rdfs:subClassOf triple whose
     * superclass reaches cls (reachability over rdfs:subClassOf* in G− ∪ G+). The per-batch class index computes the
     * superclasses of each changed class once instead of one search per (triple, queried class).
     */
    private IntOpenHashSet instCand(int cls, Ctx c) {
        IntOpenHashSet s = c.instCand.get(cls);
        if (s != null) return s;
        s = new IntOpenHashSet();
        c.buildClassIndex();
        if (!opt.ablate.contains(Ablation.INST_TYPE)) {
            IntOpenHashSet t = c.typeCand.get(cls);
            if (t != null) s.addAll(t);
        }
        if (!opt.ablate.contains(Ablation.INST_SUBCLASS)) {
            IntArrayList l = c.subCand.get(cls);
            if (l != null) for (int j = 0; j < l.size(); j++) s.addAll(ev.instancesOf(l.getInt(j)));
        }
        c.instCand.put(cls, s);
        return s;
    }
}
