package shivm.harness;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.io.BufferedWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.system.StreamRDFBase;
import org.apache.jena.riot.out.NodeFmtLib;
import shivm.rdf.Dict;

/**
 * System-independent update streams (UpSHACL-style mixed batches). A random hold-out pool is
 * removed before initialization (PRELUDE block); each batch then deletes b/2 triples sampled
 * uniformly from the current graph and inserts b/2 triples from the pool (deleted triples
 * return to the pool); for odd b the extra change is a deletion or an insertion with probability 1/2. Triples with blank nodes are excluded (labels are not stable across files).
 * Usage: StreamGen out.patch batches batchSize holdout seed data1 [data2 ...]
 */
public final class StreamGen {
    public static void main(String[] args) throws Exception {
        Path out = Path.of(args[0]);
        int batches = Integer.parseInt(args[1]), batchSize = Integer.parseInt(args[2]), holdout = Integer.parseInt(args[3]);
        long seed = Long.parseLong(args[4]);
        Dict d = new Dict();
        IntArrayList s = new IntArrayList(), p = new IntArrayList(), o = new IntArrayList();
        for (int i = 5; i < args.length; i++) {
            RDFParser.source(Path.of(args[i])).parse(new StreamRDFBase() {
                @Override public void triple(Triple t) {
                    if (t.getSubject().isBlank() || t.getObject().isBlank()) return;
                    s.add(d.intern(t.getSubject())); p.add(d.intern(t.getPredicate())); o.add(d.intern(t.getObject()));
                }
            });
        }
        int n = s.size();
        Random r = new Random(seed);
        int[] perm = new int[n];
        for (int i = 0; i < n; i++) perm[i] = i;
        for (int i = n - 1; i > 0; i--) { int j = r.nextInt(i + 1); int t = perm[i]; perm[i] = perm[j]; perm[j] = t; }
        // present: perm[holdout..n), pool: perm[0..holdout)
        IntArrayList present = new IntArrayList(), pool = new IntArrayList();
        for (int i = 0; i < n; i++) (i < holdout ? pool : present).add(perm[i]);
        try (BufferedWriter w = Files.newBufferedWriter(out)) {
            w.write("PRELUDE\n");
            for (int i = 0; i < pool.size(); i++) line(w, "D", d, s, p, o, pool.getInt(i));
            w.write("END\n");
            for (int b = 0; b < batches; b++) {
                w.write("TX\n");
                // b/2 deletions and b/2 insertions; for odd b the remaining change is a deletion or an
                // insertion with equal probability (so atomic updates are not all insertions)
                int nd = batchSize / 2 + (batchSize % 2 == 1 && r.nextBoolean() ? 1 : 0), ni = batchSize - nd;
                IntArrayList deleted = new IntArrayList();
                for (int k = 0; k < nd && !present.isEmpty(); k++) {
                    int idx = r.nextInt(present.size());
                    int t = present.getInt(idx);
                    present.set(idx, present.getInt(present.size() - 1));
                    present.removeInt(present.size() - 1);
                    line(w, "D", d, s, p, o, t);
                    deleted.add(t);
                }
                for (int k = 0; k < ni && !pool.isEmpty(); k++) {
                    int idx = r.nextInt(pool.size());
                    int t = pool.getInt(idx);
                    pool.set(idx, pool.getInt(pool.size() - 1));
                    pool.removeInt(pool.size() - 1);
                    line(w, "A", d, s, p, o, t);
                    present.add(t);
                }
                pool.addAll(deleted);
                w.write("TC\n");
            }
        }
        System.out.printf("stream %s: %d source triples, holdout %d, %d batches of %d%n", out, n, holdout, batches, batchSize);
    }

    static void line(BufferedWriter w, String op, Dict d, IntArrayList s, IntArrayList p, IntArrayList o, int i) throws Exception {
        w.write(op);
        w.write(' ');
        w.write(fmt(d.node(s.getInt(i))));
        w.write(' ');
        w.write(fmt(d.node(p.getInt(i))));
        w.write(' ');
        w.write(fmt(d.node(o.getInt(i))));
        w.write(" .\n");
    }

    static String fmt(Node n) { return NodeFmtLib.strNT(n); }
}
