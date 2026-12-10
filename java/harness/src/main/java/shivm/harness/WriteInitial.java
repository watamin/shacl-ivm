package shivm.harness;

import java.io.BufferedWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.out.NodeFmtLib;
import shivm.io.Loader;
import shivm.rdf.Dict;
import shivm.rdf.Graph;

/** Writes the initial graph G0 = data minus the stream's PRELUDE deletions as N-Triples. Usage: WriteInitial out.nt stream data1[,data2] */
public final class WriteInitial {
    public static void main(String[] a) throws Exception {
        Dict d = new Dict();
        Graph g = new Graph();
        for (String f : a[2].split(",")) Loader.load(Path.of(f), d, g);
        Patch p = Patch.read(Path.of(a[1]));
        for (Triple t : p.prelude.deletes()) g.remove(d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject()));
        try (BufferedWriter w = Files.newBufferedWriter(Path.of(a[0]))) {
            g.forEach((s, pr, o) -> {
                try { w.write(NodeFmtLib.strNT(d.node(s)) + " " + NodeFmtLib.strNT(d.node(pr)) + " " + NodeFmtLib.strNT(d.node(o)) + " .\n"); }
                catch (Exception e) { throw new RuntimeException(e); }
            });
        }
        System.out.println("wrote " + g.size() + " triples to " + a[0]);
    }
}
