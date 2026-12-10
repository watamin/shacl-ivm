package shivm.shapes;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntIterator;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.List;
import shivm.rdf.Graph;

/**
 * Thompson epsilon-NFA of a SHACL path. Labelled transitions carry a predicate and a
 * direction (inverse transitions consume an edge backwards). Inversion is pushed to the
 * leaves during construction, so ^(P/Q) becomes ^Q/^P and so on. Reachability over
 * (node, state) configurations uses a visited set, which gives SHACL's set semantics and
 * terminates on cyclic automata (zeroOrMore/oneOrMore).
 */
public final class PathNfa {
    private static final int STATE_BITS = 20;
    private static final long STATE_MASK = (1L << STATE_BITS) - 1;

    // Primary fields: exactly what the certificate serializes (describe) and the verifier checks.
    public final int nStates, start, fin;
    public final int[] epsFrom, epsTo;
    public final int[] tFrom, tPred, tTo;
    public final boolean[] tInv;

    // Derived runtime indexes. They are not serialized; RuntimeIndex.derive computes them from the
    // primary fields (at construction, and again from the verified fields when the maintainer is bound).
    int[][] epsOut, epsIn, outT, inT;
    Int2ObjectOpenHashMap<int[]> byPred;
    /** Predicates labelling at least one transition. */
    public IntOpenHashSet preds;
    /** Predicate id when the automaton is a single forward transition start -> final (path = one predicate), else -1. */
    public int simplePred;

    private PathNfa(Builder b, int start, int fin) {
        this.nStates = b.n;
        this.start = start;
        this.fin = fin;
        epsFrom = b.epsFrom.toIntArray();
        epsTo = b.epsTo.toIntArray();
        tFrom = b.tFrom.toIntArray();
        tPred = b.tPred.toIntArray();
        tTo = b.tTo.toIntArray();
        tInv = new boolean[tFrom.length];
        for (int t = 0; t < tInv.length; t++) tInv[t] = b.tInv.getInt(t) != 0;
        RuntimeIndex.derive(this);
    }

    public int transitions() { return tFrom.length; }

    // ------------------------------------------------------------------ construction

    private static final class Builder {
        int n;
        final IntArrayList epsFrom = new IntArrayList(), epsTo = new IntArrayList();
        final IntArrayList tFrom = new IntArrayList(), tPred = new IntArrayList(), tTo = new IntArrayList(), tInv = new IntArrayList();
        int state() { return n++; }
        void eps(int a, int b) { epsFrom.add(a); epsTo.add(b); }
        void trans(int a, int p, boolean inv, int b) { tFrom.add(a); tPred.add(p); tInv.add(inv ? 1 : 0); tTo.add(b); }

        /** Builds a fragment; returns {start, end}. */
        int[] build(Path path, boolean inv) {
            switch (path) {
                case Path.Pred x -> { int s = state(), e = state(); trans(s, x.p(), inv, e); return new int[]{s, e}; }
                case Path.Inv x -> { return build(x.inner(), !inv); }
                case Path.Seq x -> {
                    List<Path> parts = x.parts();
                    int[] first = null, prev = null;
                    for (int i = 0; i < parts.size(); i++) {
                        Path part = inv ? parts.get(parts.size() - 1 - i) : parts.get(i);
                        int[] f = build(part, inv);
                        if (prev == null) first = f; else eps(prev[1], f[0]);
                        prev = f;
                    }
                    return new int[]{first[0], prev[1]};
                }
                case Path.Alt x -> {
                    int s = state(), e = state();
                    for (Path part : x.parts()) { int[] f = build(part, inv); eps(s, f[0]); eps(f[1], e); }
                    return new int[]{s, e};
                }
                case Path.Star x -> {
                    int s = state(), e = state(); int[] f = build(x.inner(), inv);
                    eps(s, e); eps(s, f[0]); eps(f[1], f[0]); eps(f[1], e);
                    return new int[]{s, e};
                }
                case Path.Plus x -> {
                    int s = state(), e = state(); int[] f = build(x.inner(), inv);
                    eps(s, f[0]); eps(f[1], f[0]); eps(f[1], e);
                    return new int[]{s, e};
                }
                case Path.Opt x -> {
                    int s = state(), e = state(); int[] f = build(x.inner(), inv);
                    eps(s, e); eps(s, f[0]); eps(f[1], e);
                    return new int[]{s, e};
                }
            }
        }
    }

    public static PathNfa compile(Path path) {
        Builder b = new Builder();
        int[] f = b.build(path, false);
        return new PathNfa(b, f[0], f[1]);
    }

    // ------------------------------------------------------------------ search

    private static long cfg(int node, int state) { return ((long) node << STATE_BITS) | state; }

    /** Mutable counter of visited configurations (for cost accounting). */
    public static final class Counter { public long configs; }

    /** Value nodes V_P(f) in g. */
    public IntSet values(Graph g, int f, Counter c) {
        if (simplePred >= 0) {
            IntSet objs = g.objects(f, simplePred);
            if (c != null) c.configs += 1 + objs.size();
            return objs;
        }
        IntOpenHashSet out = new IntOpenHashSet();
        LongOpenHashSet seen = new LongOpenHashSet();
        LongArrayList stack = new LongArrayList();
        long c0 = cfg(f, start);
        seen.add(c0); stack.add(c0);
        while (!stack.isEmpty()) {
            long cur = stack.popLong();
            int x = (int) (cur >>> STATE_BITS), q = (int) (cur & STATE_MASK);
            if (q == fin) out.add(x);
            for (int q2 : epsOut[q]) { long n = cfg(x, q2); if (seen.add(n)) stack.add(n); }
            for (int t : outT[q]) {
                IntSet next = tInv[t] ? g.subjects(tPred[t], x) : g.objects(x, tPred[t]);
                IntIterator it = next.iterator();
                while (it.hasNext()) { long n = cfg(it.nextInt(), tTo[t]); if (seen.add(n)) stack.add(n); }
            }
        }
        if (c != null) c.configs += seen.size();
        return out;
    }

    /** Backward search from the given configurations; adds every node reached at the start state. */
    private void backward(Graph g, LongArrayList seeds, IntOpenHashSet out, Counter c) {
        LongOpenHashSet seen = new LongOpenHashSet();
        LongArrayList stack = new LongArrayList();
        for (int i = 0; i < seeds.size(); i++) { long s = seeds.getLong(i); if (seen.add(s)) stack.add(s); }
        while (!stack.isEmpty()) {
            long cur = stack.popLong();
            int x = (int) (cur >>> STATE_BITS), q = (int) (cur & STATE_MASK);
            if (q == start) out.add(x);
            for (int q2 : epsIn[q]) { long n = cfg(x, q2); if (seen.add(n)) stack.add(n); }
            for (int t : inT[q]) {
                IntSet prev = tInv[t] ? g.objects(x, tPred[t]) : g.subjects(tPred[t], x);
                IntIterator it = prev.iterator();
                while (it.hasNext()) { long n = cfg(it.nextInt(), tFrom[t]); if (seen.add(n)) stack.add(n); }
            }
        }
        if (c != null) c.configs += seen.size();
    }

    /** Transitions labelled with predicate p (empty array when none). */
    public int[] transitionsFor(int p) {
        int[] a = byPred.get(p);
        return a == null ? EMPTY : a;
    }
    private static final int[] EMPTY = new int[0];

    /**
     * Path cover (first-change lemma): every focus f with a walk in g from (f, start) to the
     * entry configuration of some transition matching a changed triple. Triples are given
     * as parallel arrays (s, p, o).
     */
    public void pathCover(Graph g, int[] cs, int[] cp, int[] co, IntOpenHashSet out, Counter c) {
        if (simplePred >= 0) {
            for (int i = 0; i < cp.length; i++) if (cp[i] == simplePred) out.add(cs[i]);
            if (c != null) c.configs += cp.length;
            return;
        }
        LongArrayList seeds = new LongArrayList();
        for (int i = 0; i < cp.length; i++) {
            for (int t : transitionsFor(cp[i])) seeds.add(cfg(tInv[t] ? co[i] : cs[i], tFrom[t]));
        }
        if (!seeds.isEmpty()) backward(g, seeds, out, c);
    }

    /**
     * Path cover as above, but visiting only the changed triples whose predicate occurs in the
     * automaton: idxByPred maps a predicate to the indexes of the changed triples that carry it.
     */
    public void pathCover(Graph g, it.unimi.dsi.fastutil.ints.Int2ObjectMap<it.unimi.dsi.fastutil.ints.IntArrayList> idxByPred,
                          int[] cs, int[] co, IntOpenHashSet out, Counter c) {
        if (simplePred >= 0) {
            it.unimi.dsi.fastutil.ints.IntArrayList l = idxByPred.get(simplePred);
            if (l == null) return;
            for (int j = 0; j < l.size(); j++) out.add(cs[l.getInt(j)]);
            if (c != null) c.configs += l.size();
            return;
        }
        LongArrayList seeds = new LongArrayList();
        IntIterator pit = preds.iterator();
        while (pit.hasNext()) {
            int p = pit.nextInt();
            it.unimi.dsi.fastutil.ints.IntArrayList l = idxByPred.get(p);
            if (l == null) continue;
            int[] ts = transitionsFor(p);
            for (int j = 0; j < l.size(); j++) {
                int i = l.getInt(j);
                for (int t : ts) seeds.add(cfg(tInv[t] ? co[i] : cs[i], tFrom[t]));
            }
        }
        if (!seeds.isEmpty()) backward(g, seeds, out, c);
    }

    /** Reverse reach: every f such that some z in zs is a value node of f in g. */
    public void reverseReach(Graph g, IntSet zs, IntOpenHashSet out, Counter c) {
        if (zs.isEmpty()) return;
        if (simplePred >= 0) {
            IntIterator it = zs.iterator();
            while (it.hasNext()) {
                IntSet subs = g.subjects(simplePred, it.nextInt());
                out.addAll(subs);
                if (c != null) c.configs += 1 + subs.size();
            }
            return;
        }
        LongArrayList seeds = new LongArrayList(zs.size());
        IntIterator it = zs.iterator();
        while (it.hasNext()) seeds.add(cfg(it.nextInt(), fin));
        backward(g, seeds, out, c);
    }

    /** Canonical description used in certificates: states, start, final, epsilons, transitions. */
    public String describe(java.util.function.IntFunction<String> predName) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"states\":").append(nStates).append(",\"start\":").append(start).append(",\"final\":").append(fin).append(",\"eps\":[");
        boolean first = true;
        for (int i = 0; i < epsFrom.length; i++) { if (!first) sb.append(','); first = false; sb.append('[').append(epsFrom[i]).append(',').append(epsTo[i]).append(']'); }
        sb.append("],\"trans\":[");
        for (int t = 0; t < tFrom.length; t++) {
            if (t > 0) sb.append(',');
            sb.append('[').append(tFrom[t]).append(",\"").append(predName.apply(tPred[t])).append("\",\"").append(tInv[t] ? "inv" : "fwd").append("\",").append(tTo[t]).append(']');
        }
        return sb.append("]}").toString();
    }
}
