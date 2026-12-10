package shivm.shapes;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import org.apache.jena.sparql.expr.RegexEngine;

/**
 * The single place where runtime data that is derived from the plan, but not serialized in the
 * certificate, is computed. Its inputs are only fields that the certificate serializes and the verifier
 * checks: the primary automaton fields (states, start, final, ε-edges, transitions) and the regex and
 * flags of sh:pattern. A maintainer bound to a verified certificate calls rebuild() after the byte
 * binding, so these structures are a function of the verified bytes, whatever the compiler computed.
 * This class belongs to the maintainer's trusted base, not to the compiler.
 */
public final class RuntimeIndex {
    private RuntimeIndex() {}

    /** Per-state ε and transition adjacency, per-predicate transition index, predicate set, single-predicate bypass. */
    static void derive(PathNfa a) {
        int n = a.nStates, nt = a.tFrom.length;
        IntArrayList[] eo = lists(n), ei = lists(n), to = lists(n), ti = lists(n);
        for (int i = 0; i < a.epsFrom.length; i++) { eo[a.epsFrom[i]].add(a.epsTo[i]); ei[a.epsTo[i]].add(a.epsFrom[i]); }
        Int2ObjectOpenHashMap<IntArrayList> bp = new Int2ObjectOpenHashMap<>();
        IntOpenHashSet preds = new IntOpenHashSet();
        for (int t = 0; t < nt; t++) {
            to[a.tFrom[t]].add(t);
            ti[a.tTo[t]].add(t);
            bp.computeIfAbsent(a.tPred[t], k -> new IntArrayList()).add(t);
            preds.add(a.tPred[t]);
        }
        Int2ObjectOpenHashMap<int[]> byPred = new Int2ObjectOpenHashMap<>();
        for (var e : bp.int2ObjectEntrySet()) byPred.put(e.getIntKey(), e.getValue().toIntArray());
        a.epsOut = arrays(eo); a.epsIn = arrays(ei); a.outT = arrays(to); a.inT = arrays(ti);
        a.byPred = byPred;
        a.preds = preds;
        // the bypass is taken only when the automaton itself is the one-transition automaton of a predicate
        a.simplePred = n == 2 && a.epsFrom.length == 0 && nt == 1 && !a.tInv[0] && a.tFrom[0] == a.start && a.tTo[0] == a.fin && a.start != a.fin
                ? a.tPred[0] : -1;
    }

    /** Re-derives every derived structure of a plan from its serialized fields (called after the byte binding). */
    public static void rebuild(ShapesModel m) {
        for (Shape s : m.shapes) {
            if (s.nfa != null) derive(s.nfa);
            for (int i = 0; i < s.components.size(); i++)
                if (s.components.get(i) instanceof Component.PatternC p)
                    s.components.set(i, new Component.PatternC(p.regex(), p.flags(), RegexEngine.create(p.regex(), p.flags().isEmpty() ? null : p.flags())));
        }
        bottomUp(m);
    }

    /**
     * Bottom-up order of the referenced shapes (dependencies first), used by the optional conformance-cache refresh.
     * Derived from the certified conformanceRefs, properties and referenced flags (post-order DFS), so the certificate
     * does not carry an order and a compiler cannot supply a wrong one.
     */
    static void bottomUp(ShapesModel m) {
        java.util.BitSet seen = new java.util.BitSet();
        m.referencedBottomUp.clear();
        for (Shape s : m.shapes) post(m, s, seen);
    }

    private static void post(ShapesModel m, Shape s, java.util.BitSet seen) {
        if (seen.get(s.id)) return;
        seen.set(s.id);
        for (int r : s.conformanceRefs) post(m, m.shape(r), seen);
        for (int p : s.properties) post(m, m.shape(p), seen);
        if (s.referenced) m.referencedBottomUp.add(s);
    }

    private static IntArrayList[] lists(int n) {
        IntArrayList[] a = new IntArrayList[n];
        for (int i = 0; i < n; i++) a[i] = new IntArrayList();
        return a;
    }

    private static int[][] arrays(IntArrayList[] l) {
        int[][] a = new int[l.length][];
        for (int i = 0; i < l.length; i++) a[i] = l[i].toIntArray();
        return a;
    }
}
