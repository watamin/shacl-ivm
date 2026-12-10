package shivm.io;

import java.nio.file.Path;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.system.StreamRDFBase;
import shivm.rdf.Dict;
import shivm.rdf.Graph;

/** Loading RDF into the dictionary-encoded graph. */
public final class Loader {
    private Loader() {}

    /** Streams a file (any RIOT syntax, chosen by extension) into g. */
    public static long load(Path file, Dict d, Graph g) {
        long[] n = {0};
        RDFParser.source(file).parse(new StreamRDFBase() {
            @Override public void triple(Triple t) {
                if (g.add(d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject()))) n[0]++;
            }
        });
        return n[0];
    }

    /** Copies a Jena graph (keeps blank-node identity with that graph). */
    public static void copy(org.apache.jena.graph.Graph jg, Dict d, Graph g) {
        jg.find().forEach(t -> g.add(d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject())));
    }

    public static org.apache.jena.graph.Graph jena(Path file) {
        return RDFParser.source(file).toGraph();
    }
}
