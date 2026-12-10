package shivm.rdf;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntIterator;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.ints.IntSets;

/**
 * Dictionary-encoded RDF graph with predicate-first forward and backward indexes plus a
 * subject-to-predicates index (needed by sh:closed). Set semantics: add/remove report
 * whether the triple set actually changed.
 */
public final class Graph {
    private final Int2ObjectOpenHashMap<Int2ObjectOpenHashMap<IntOpenHashSet>> pso = new Int2ObjectOpenHashMap<>();
    private final Int2ObjectOpenHashMap<Int2ObjectOpenHashMap<IntOpenHashSet>> pos = new Int2ObjectOpenHashMap<>();
    private final Int2ObjectOpenHashMap<IntOpenHashSet> sp = new Int2ObjectOpenHashMap<>();
    private long size;

    public long size() { return size; }

    public boolean contains(int s, int p, int o) {
        Int2ObjectOpenHashMap<IntOpenHashSet> m = pso.get(p);
        if (m == null) return false;
        IntOpenHashSet set = m.get(s);
        return set != null && set.contains(o);
    }

    public boolean add(int s, int p, int o) {
        Int2ObjectOpenHashMap<IntOpenHashSet> m = pso.get(p);
        if (m == null) { m = new Int2ObjectOpenHashMap<>(); pso.put(p, m); }
        IntOpenHashSet objs = m.get(s);
        if (objs == null) { objs = new IntOpenHashSet(2); m.put(s, objs); }
        if (!objs.add(o)) return false;
        Int2ObjectOpenHashMap<IntOpenHashSet> mi = pos.get(p);
        if (mi == null) { mi = new Int2ObjectOpenHashMap<>(); pos.put(p, mi); }
        IntOpenHashSet subs = mi.get(o);
        if (subs == null) { subs = new IntOpenHashSet(2); mi.put(o, subs); }
        subs.add(s);
        IntOpenHashSet preds = sp.get(s);
        if (preds == null) { preds = new IntOpenHashSet(2); sp.put(s, preds); }
        preds.add(p);
        size++;
        return true;
    }

    public boolean remove(int s, int p, int o) {
        Int2ObjectOpenHashMap<IntOpenHashSet> m = pso.get(p);
        if (m == null) return false;
        IntOpenHashSet objs = m.get(s);
        if (objs == null || !objs.remove(o)) return false;
        if (objs.isEmpty()) {
            m.remove(s);
            if (m.isEmpty()) pso.remove(p);
            IntOpenHashSet preds = sp.get(s);
            preds.remove(p);
            if (preds.isEmpty()) sp.remove(s);
        }
        Int2ObjectOpenHashMap<IntOpenHashSet> mi = pos.get(p);
        IntOpenHashSet subs = mi.get(o);
        subs.remove(s);
        if (subs.isEmpty()) {
            mi.remove(o);
            if (mi.isEmpty()) pos.remove(p);
        }
        size--;
        return true;
    }

    /** Objects o with (s, p, o); a live view, empty when none. */
    public IntSet objects(int s, int p) {
        Int2ObjectOpenHashMap<IntOpenHashSet> m = pso.get(p);
        if (m == null) return IntSets.EMPTY_SET;
        IntOpenHashSet set = m.get(s);
        return set == null ? IntSets.EMPTY_SET : set;
    }

    /** Subjects s with (s, p, o); a live view, empty when none. */
    public IntSet subjects(int p, int o) {
        Int2ObjectOpenHashMap<IntOpenHashSet> m = pos.get(p);
        if (m == null) return IntSets.EMPTY_SET;
        IntOpenHashSet set = m.get(o);
        return set == null ? IntSets.EMPTY_SET : set;
    }

    /** Predicates used by subject s. */
    public IntSet predicatesOf(int s) {
        IntOpenHashSet set = sp.get(s);
        return set == null ? IntSets.EMPTY_SET : set;
    }

    /** All subjects having predicate p. */
    public IntSet subjectsOf(int p) {
        Int2ObjectOpenHashMap<IntOpenHashSet> m = pso.get(p);
        return m == null ? IntSets.EMPTY_SET : m.keySet();
    }

    /** All objects of predicate p. */
    public IntSet objectsOf(int p) {
        Int2ObjectOpenHashMap<IntOpenHashSet> m = pos.get(p);
        return m == null ? IntSets.EMPTY_SET : m.keySet();
    }

    public interface TripleConsumer { void accept(int s, int p, int o); }

    public void forEach(TripleConsumer c) {
        for (Int2ObjectMap.Entry<Int2ObjectOpenHashMap<IntOpenHashSet>> pe : pso.int2ObjectEntrySet()) {
            int p = pe.getIntKey();
            for (Int2ObjectMap.Entry<IntOpenHashSet> se : pe.getValue().int2ObjectEntrySet()) {
                int s = se.getIntKey();
                IntIterator it = se.getValue().iterator();
                while (it.hasNext()) c.accept(s, p, it.nextInt());
            }
        }
    }

    public Graph copy() {
        Graph g = new Graph();
        forEach(g::add);
        return g;
    }
}
