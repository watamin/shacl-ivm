package shivm.harness;

import java.nio.file.Path;
import java.util.*;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.RDFParser;
import shivm.eval.ResultKey;
import shivm.io.Loader;
import shivm.ivm.Maintainer;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.shapes.ShapesModel;

/**
 * Applies one update (Turtle insert/delete files) with the maintainer and prints the report
 * delta in the key space (focus, path, component, value) used by the UpSHACL ground-truth script.
 * Usage: DeltaCheck data shapes inserts.ttl deletes.ttl
 */
public final class DeltaCheck {
    public static void main(String[] a) {
        Dict d = new Dict();
        Graph g = new Graph();
        Loader.load(Path.of(a[0]), d, g);
        ShapesModel m = ShapesModel.parse(RDFParser.source(Path.of(a[1])).toGraph(), d);
        Maintainer mt = new Maintainer(g, d, m, new Maintainer.Options());
        mt.initialize();
        Set<String> before = keys(mt, d, m);
        List<int[]> ins = new ArrayList<>(), del = new ArrayList<>();
        for (Triple t : RDFParser.source(Path.of(a[2])).toGraph().find().toList()) ins.add(DiffTest.enc(d, t));
        for (Triple t : RDFParser.source(Path.of(a[3])).toGraph().find().toList()) del.add(DiffTest.enc(d, t));
        var st = mt.apply(del, ins);
        Set<String> after = keys(mt, d, m);
        Set<String> nw = new HashSet<>(after); nw.removeAll(before);
        Set<String> gone = new HashSet<>(before); gone.removeAll(after);
        System.out.printf("before=%d after=%d new=%d resolved=%d | cover=%d ownerEvals=%d changedOwners=%d latency_ms=%.3f%n",
                before.size(), after.size(), nw.size(), gone.size(), st.cover, st.ownerEvals, st.changedOwners, st.nsTotal / 1e6);
    }

    static Set<String> keys(Maintainer mt, Dict d, ShapesModel m) {
        Set<String> s = new HashSet<>();
        for (ResultKey r : mt.report().keySet())
            s.add(d.node(r.focus()) + "|" + (r.path() < 0 ? "" : m.strings.get(r.path())) + "|" + r.comp() + "|" + (r.value() < 0 ? "" : d.node(r.value())));
        return s;
    }
}
