package shivm.harness;

import java.io.BufferedOutputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.*;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.system.StreamRDF;
import org.apache.jena.riot.system.StreamRDFWriter;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import shivm.eval.FullValidator;
import shivm.eval.ResultKey;
import shivm.io.Loader;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.shapes.ShapesModel;

/**
 * Builds a valid (conforming) initial graph for the ShaclSail valid-store experiment:
 * starting from the stream's initial graph (data minus the hold-out prelude), repeatedly
 * removes every triple whose subject is the focus node of a violation, until the report is
 * empty. Writes the repaired graph as N-Triples.
 * Usage: RepairValid out.nt shapes stream data1[,data2...]
 */
public final class RepairValid {
    public static void main(String[] a) throws Exception {
        Dict d = new Dict();
        Graph g = new Graph();
        for (String f : a[3].split(",")) Loader.load(Path.of(f), d, g);
        Patch p = Patch.read(Path.of(a[2]));
        for (Triple t : p.prelude.deletes()) { int[] x = DiffTest.enc(d, t); g.remove(x[0], x[1], x[2]); }
        long n0 = g.size();
        ShapesModel m = ShapesModel.parse(RDFParser.source(Path.of(a[1])).toGraph(), d);
        long removed = 0;
        Set<Integer> allFocus = new HashSet<>();
        for (int it = 1; ; it++) {
            var rep = FullValidator.validate(g, d, m);
            IntOpenHashSet focus = new IntOpenHashSet();
            for (ResultKey r : rep.keySet()) focus.add(r.focus());
            System.out.printf("iteration %d: results=%d violatingFocusNodes=%d triples=%d%n", it, rep.size(), focus.size(), g.size());
            if (rep.isEmpty()) break;
            List<int[]> del = new ArrayList<>();
            g.forEach((s, pp, o) -> { if (focus.contains(s)) del.add(new int[] {s, pp, o}); });
            if (del.isEmpty()) throw new IllegalStateException("violations without outgoing triples of their focus nodes");
            for (int[] t : del) g.remove(t[0], t[1], t[2]);
            removed += del.size();
            for (int f : focus) allFocus.add(f);
        }
        try (OutputStream o = new BufferedOutputStream(new FileOutputStream(a[0]), 1 << 20)) {
            StreamRDF w = StreamRDFWriter.getWriterStream(o, Lang.NTRIPLES);
            w.start();
            g.forEach((s, pp, oo) -> w.triple(Triple.create(d.node(s), d.node(pp), d.node(oo))));
            w.finish();
        }
        System.out.printf("repair: initial=%d removedTriples=%d (%.3f%%) removedFocusNodes=%d final=%d%n", n0, removed, 100.0 * removed / n0, allFocus.size(), g.size());
    }
}
