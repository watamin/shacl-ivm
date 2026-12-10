package shivm.harness;

import static shivm.rdf.Vocab.*;

import java.util.*;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.Triple;
import org.apache.jena.shacl.ShaclValidator;
import org.apache.jena.shacl.Shapes;
import org.apache.jena.shacl.ValidationReport;
import org.apache.jena.sparql.graph.GraphFactory;
import shivm.eval.FullValidator;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.shapes.Shape;
import shivm.shapes.ShapesModel;

/**
 * Cross-checks the snapshot evaluator against Apache Jena SHACL on random worlds. Both
 * reports are projected to (focus, path, value, sourceShape, component, severity) with
 * blank nodes anonymized; disagreements are tallied by component.
 * Usage: JenaCross seeds [firstSeed] [-v]
 */
public final class JenaCross {
    public static void main(String[] args) {
        int seeds = Integer.parseInt(args[0]);
        long first = args.length > 1 ? Long.parseLong(args[1]) : 1;
        boolean verbose = Arrays.asList(args).contains("-v");
        int agree = 0, disagree = 0, jenaError = 0;
        Map<String, Integer> byComponent = new TreeMap<>();
        for (long seed = first; seed < first + seeds; seed++) {
            RandomWorld w = new RandomWorld(seed, 8, 4, 4, 2);
            w.nestPropertiesInProperties = !Arrays.asList(args).contains("-compat");
            var sg = w.randomShapes(1 + w.r.nextInt(4), 1 + w.r.nextInt(3));
            List<Triple> data = w.randomGraph(10 + w.r.nextInt(30));
            org.apache.jena.graph.Graph jd = GraphFactory.createDefaultGraph();
            data.forEach(jd::add);
            Dict d = new Dict();
            Graph g = new Graph();
            for (Triple t : data) g.add(d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject()));
            ShapesModel m = ShapesModel.parse(sg, d);
            if (m.shapes.stream().anyMatch(s -> s.unsupported != null)) continue;
            Map<String, Integer> ours = Reports.toStrings(FullValidator.validate(g, d, m), d, m, true, false);
            Map<String, Integer> theirs;
            try {
                ValidationReport rep = ShaclValidator.get().validate(Shapes.parse(sg), jd);
                theirs = project(rep.getGraph(), rep.getResource().asNode(), d, m);
            } catch (Exception e) {
                jenaError++;
                if (verbose) System.out.println("seed " + seed + " jena error " + e);
                continue;
            }
            List<String> diff = Reports.diff(theirs, ours);
            if (diff.isEmpty()) agree++;
            else {
                disagree++;
                Set<String> comps = new TreeSet<>();
                for (String x : diff) comps.add(x.split("\t")[4].replace(SH, "sh:"));
                for (String c : comps) byComponent.merge(c, 1, Integer::sum);
                if (verbose) {
                    System.out.println("=== seed " + seed + " (expected=Jena, got=ours)");
                    if (Arrays.asList(args).contains("-dump")) {
                        org.apache.jena.riot.RDFDataMgr.write(System.out, sg, org.apache.jena.riot.Lang.TURTLE);
                        for (Triple t : data) System.out.println("   data " + t);
                    }
                    for (String x : diff) System.out.println("    " + x);
                }
            }
        }
        System.out.printf("jena-cross seeds=%d agree=%d disagree=%d jenaError=%d byComponent=%s%n", seeds, agree, disagree, jenaError, byComponent);
    }

    static Map<String, Integer> project(org.apache.jena.graph.Graph rg, Node report, Dict d, ShapesModel m) {
        Map<String, Integer> out = new HashMap<>();
        for (Triple t : rg.find(report, sh("result"), Node.ANY).toList()) {
            Node r = t.getObject();
            Node focus = one(rg, r, sh("focusNode")), path = one(rg, r, sh("resultPath")), value = one(rg, r, sh("value"));
            Node src = one(rg, r, sh("sourceShape")), comp = one(rg, r, sh("sourceConstraintComponent")), sev = one(rg, r, sh("resultSeverity"));
            Shape s = src == null ? null : m.byNode.get(src);
            String key = s != null ? s.key : ShapesModel.nt(src);
            String pathStr = path == null ? "-" : shivm.shapes.Path.canonical(m.parseExternalPath(rg, path), d);
            String line = anon(focus) + "\t" + pathStr + "\t" + (value == null ? "-" : anon(value)) + "\t"
                    + (key.startsWith("_:") ? "_:shape" : key) + "\t" + comp.getURI() + "\t" + (sev == null ? VIOLATION.getURI() : sev.getURI());
            out.merge(line, 1, Integer::sum);
        }
        return out;
    }

    static String anon(Node n) { return n.isBlank() ? "_:b" : ShapesModel.nt(n); }

    static Node one(org.apache.jena.graph.Graph g, Node s, Node p) {
        var it = g.find(s, p, Node.ANY);
        return it.hasNext() ? it.next().getObject() : null;
    }
}
