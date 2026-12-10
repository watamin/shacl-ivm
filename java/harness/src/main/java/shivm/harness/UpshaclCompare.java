package shivm.harness;

import static shivm.rdf.Vocab.sh;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.RDFParser;
import shivm.eval.ResultKey;
import shivm.io.Loader;
import shivm.ivm.Maintainer;
import shivm.ivm.UpdateStats;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.rdf.Vocab;
import shivm.shapes.ShapesModel;

/**
 * Completeness of UpSHACL's per-batch reports against the exact report delta. For batch i the
 * maintainer gives NEW_i = after_i − before_i; UpSHACL's pySHACL report on the reduced graph
 * (report-b<i>.ttl) is matched in the key space (focus, path, component, value).
 * Usage: UpshaclCompare g0.nt shapes stream batches reportDir label out.jsonl
 */
public final class UpshaclCompare {
    public static void main(String[] a) throws Exception {
        Dict d = new Dict();
        Graph g = new Graph();
        Loader.load(Path.of(a[0]), d, g);
        ShapesModel m = ShapesModel.parse(RDFParser.source(Path.of(a[1])).toGraph(), d);
        Patch p = Patch.read(Path.of(a[2]));
        int k = Integer.parseInt(a[3]);
        Path dir = Path.of(a[4]);
        Maintainer mt = new Maintainer(g, d, m, new Maintainer.Options());
        mt.initialize();
        for (int i = 0; i < k && i < p.batches.size(); i++) {
            Set<String> before = keys(mt, d, m);
            List<int[]> del = new ArrayList<>(), ins = new ArrayList<>();
            for (Triple t : p.batches.get(i).deletes()) del.add(DiffTest.enc(d, t));
            for (Triple t : p.batches.get(i).inserts()) ins.add(DiffTest.enc(d, t));
            UpdateStats st = mt.apply(del, ins);
            Set<String> after = keys(mt, d, m);
            Set<String> nw = new HashSet<>(after); nw.removeAll(before);
            Set<String> gone = new HashSet<>(before); gone.removeAll(after);
            Path rep = dir.resolve("report-b" + i + ".ttl");
            String line;
            if (!Files.exists(rep)) line = String.format("{\"label\":\"%s\",\"batch\":%d,\"missingReport\":true}", a[5], i);
            else {
                Set<String> red = reportKeys(RDFParser.source(rep).toGraph());
                Set<String> found = new HashSet<>(nw); found.retainAll(red);
                Set<String> spurious = new HashSet<>(red); spurious.removeAll(after);
                line = String.format(Locale.ROOT, "{\"label\":\"%s\",\"batch\":%d,\"new\":%d,\"resolved\":%d,\"newFoundByUpshacl\":%d,\"upshaclResults\":%d,\"upshaclSpurious\":%d,\"recall\":%.4f,\"oursCover\":%d,\"oursChangedOwners\":%d,\"ours_ms\":%.4f}",
                        a[5], i, nw.size(), gone.size(), found.size(), red.size(), spurious.size(), nw.isEmpty() ? 1.0 : (double) found.size() / nw.size(), st.cover, st.changedOwners, st.nsTotal / 1e6);
            }
            System.out.println(line);
            Files.writeString(Path.of(a[6]), line + "\n", java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        }
    }

    static Set<String> keys(Maintainer mt, Dict d, ShapesModel m) {
        Set<String> s = new HashSet<>();
        for (ResultKey r : mt.report().keySet())
            s.add(term(d.node(r.focus())) + "|" + (r.path() < 0 ? "" : m.strings.get(r.path())) + "|" + shivm.shapes.Component.Kind.values()[r.comp()].iri + "|" + (r.value() < 0 ? "" : term(d.node(r.value()))));
        return s;
    }

    static Set<String> reportKeys(org.apache.jena.graph.Graph rg) {
        Set<String> s = new HashSet<>();
        ShapesModel helper = ShapesModel.parse(org.apache.jena.sparql.graph.GraphFactory.createDefaultGraph(), new Dict());
        for (Triple rep : rg.find(Node.ANY, Vocab.RDF_TYPE, sh("ValidationReport")).toList())
            for (Triple t : rg.find(rep.getSubject(), sh("result"), Node.ANY).toList()) {
                Node r = t.getObject();
                Node f = one(rg, r, sh("focusNode")), path = one(rg, r, sh("resultPath")), c = one(rg, r, sh("sourceConstraintComponent")), v = one(rg, r, sh("value"));
                String ps = path == null ? "" : shivm.shapes.Path.canonical(helper.parseExternalPath(rg, path), helper.dict);
                s.add(term(f) + "|" + ps + "|" + c.getURI() + "|" + (v == null ? "" : term(v)));
            }
        return s;
    }

    static String term(Node n) { return n.isBlank() ? "_:b" : ShapesModel.nt(n); }

    static Node one(org.apache.jena.graph.Graph g, Node s, Node p) {
        var it = g.find(s, p, Node.ANY);
        return it.hasNext() ? it.next().getObject() : null;
    }
}
