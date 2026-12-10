package shivm.harness;

import java.io.FileOutputStream;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.riot.RDFParser;
import shivm.cert.Certificate;
import shivm.rdf.Dict;
import shivm.shapes.Shape;
import shivm.shapes.ShapesModel;

/**
 * Writes the shapes graph restricted to IVM-routed top shapes (drops DELEGATE/REJECT roots), or with
 * --delegated the complementary graph that keeps only the delegated roots.
 * Usage: IvmSubset in.ttl out.ttl [--delegated]
 */
public final class IvmSubset {
    static final String SH = "http://www.w3.org/ns/shacl#", RDF = "http://www.w3.org/1999/02/22-rdf-syntax-ns#", RDFS = "http://www.w3.org/2000/01/rdf-schema#";
    public static void main(String[] args) throws Exception {
        org.apache.jena.graph.Graph g = RDFParser.source(Path.of(args[0])).toGraph();
        ShapesModel m = ShapesModel.parse(g, new Dict());
        Set<Node> drop = new HashSet<>();
        boolean delegated = args.length > 2 && args[2].equals("--delegated");
        for (Shape s : m.top) if (Certificate.route(s).equals("IVM") == delegated) drop.add(s.node);
        // a dropped root that a kept shape still references (e.g. via sh:property or sh:node) keeps its body and
        // loses only its targets, so the kept part stays a well-formed shapes graph
        Set<Node> referencedByKept = new HashSet<>();
        for (Triple t : g.find().toList())
            if (!drop.contains(t.getSubject()) && t.getObject().isURI() && drop.contains(t.getObject())) referencedByKept.add(t.getObject());
        Set<String> targetPreds = Set.of(SH + "targetClass", SH + "targetNode", SH + "targetSubjectsOf", SH + "targetObjectsOf");
        int bodiesKept = 0;
        for (Triple t : g.find().toList()) {
            if (!drop.contains(t.getSubject())) continue;
            if (referencedByKept.contains(t.getSubject()) && !targetPreds.contains(t.getPredicate().getURI())
                    && !(t.getPredicate().getURI().equals(RDF + "type") && t.getObject().getURI().equals(RDFS + "Class"))) continue;
            g.delete(t);
        }
        bodiesKept = referencedByKept.size();
        if (bodiesKept > 0) System.out.println("kept the bodies (without targets) of " + bodiesKept + " dropped roots referenced by kept shapes");
        try (FileOutputStream o = new FileOutputStream(args[1])) { RDFDataMgr.write(o, g, Lang.TURTLE); }
        System.out.println("dropped " + drop.size() + (delegated ? " IVM" : " non-IVM") + " top shapes; kept " + (m.top.size() - drop.size()));
    }
}
