package shivm.harness;

import static shivm.rdf.Vocab.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import shivm.eval.FullValidator;
import shivm.io.Loader;
import shivm.ivm.Maintainer;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.shapes.Shape;
import shivm.shapes.ShapesModel;

/**
 * Runs the W3C SHACL Core test suite against the snapshot evaluator and checks that the
 * maintainer's initialized report equals it. Results are compared as multisets of
 * (focus, path, value, sourceShape, component, severity); messages are ignored as the
 * test suite prescribes.
 */
public final class W3cSuite {
    static final String MF = "http://www.w3.org/2001/sw/DataAccess/tests/test-manifest#";
    static final String SHT = "http://www.w3.org/ns/shacl-test#";
    static final Node MF_ENTRIES = NodeFactory.createURI(MF + "entries");
    static final Node MF_ACTION = NodeFactory.createURI(MF + "action");
    static final Node MF_RESULT = NodeFactory.createURI(MF + "result");
    static final Node SHT_DATA = NodeFactory.createURI(SHT + "dataGraph");
    static final Node SHT_SHAPES = NodeFactory.createURI(SHT + "shapesGraph");
    static final Node SHT_FAILURE = NodeFactory.createURI(SHT + "Failure");
    static final Node SH_RESULT = sh("result");
    static final Node SH_CONFORMS = sh("conforms");

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        boolean verbose = args.length > 1 && args[1].equals("-v");
        List<Path> files;
        try (Stream<Path> s = Files.walk(root)) {
            files = s.filter(p -> p.toString().endsWith(".ttl") && !p.getFileName().toString().equals("manifest.ttl")).sorted().toList();
        }
        int pass = 0, fail = 0, skip = 0, certified = 0, certRejected = 0;
        Map<String, Integer> skipReasons = new TreeMap<>();
        for (Path f : files) {
            org.apache.jena.graph.Graph jg;
            try { jg = Loader.jena(f); } catch (Exception e) { skip++; skipReasons.merge("parse error", 1, Integer::sum); continue; }
            List<Triple> acts = jg.find(Node.ANY, MF_ACTION, Node.ANY).toList();
            for (Triple act : acts) {
                Node test = act.getSubject();
                String name = root.relativize(f).toString();
                Node dataRef = one(jg, act.getObject(), SHT_DATA), shapesRef = one(jg, act.getObject(), SHT_SHAPES);
                org.apache.jena.graph.Graph data = graphFor(jg, f, dataRef), shapes = graphFor(jg, f, shapesRef);
                Node result = one(jg, test, MF_RESULT);
                Dict d = new Dict();
                Graph g = new Graph();
                Loader.copy(data, d, g);
                ShapesModel m;
                try { m = ShapesModel.parse(shapes, d); }
                catch (RuntimeException e) { m = null; }
                boolean expectFailure = result != null && result.equals(SHT_FAILURE);
                String unsupported = null;
                if (m != null) for (Shape s : m.shapes) if (s.unsupported != null) { unsupported = s.unsupported; break; }
                if (expectFailure) {
                    boolean detected = m == null || (unsupported != null && unsupported.startsWith("ill-formed"));
                    if (detected) pass++; else { fail++; System.out.println("FAIL (expected failure) " + name); }
                    continue;
                }
                if (unsupported != null) {
                    skip++;
                    String reason = unsupported.replaceAll(":.*", "").replaceAll("depends on .*", "depends on unsupported");
                    skipReasons.merge(reason, 1, Integer::sum);
                    if (verbose) System.out.println("SKIP " + name + " : " + unsupported);
                    continue;
                }
                Map<String, Integer> expected = expectedResults(jg, result, d, m);
                var rep = FullValidator.validate(g, d, m);
                Map<String, Integer> actual = Reports.toStrings(rep, d, m, false, false);
                List<String> diff = Reports.diff(expected, actual);
                Maintainer.Options mo = new Maintainer.Options();
                try {
                    mo.binding = Certify.deploy(m, Certify.ntriples(shapes), org.apache.jena.riot.Lang.NTRIPLES, "http://ex.org/w3c/");
                    certified++;
                } catch (Certify.Rejected e) {
                    certRejected++;
                    System.out.println("CERT REJECTED " + name + " " + e.outcome.reasons());
                }
                Maintainer mt = new Maintainer(g, d, m, mo);
                mt.initialize();
                boolean maintEq = Reports.sameReport(rep, mt.report());
                if (diff.isEmpty() && maintEq) pass++;
                else {
                    fail++;
                    System.out.println("FAIL " + name + (maintEq ? "" : " [maintainer init differs]"));
                    for (String x : diff) System.out.println("    " + x);
                }
            }
        }
        System.out.printf("W3C core: pass=%d fail=%d skip=%d %s%n", pass, fail, skip, skipReasons);
        System.out.printf("certificates: verified-and-bound=%d rejected=%d%n", certified, certRejected);
    }

    static Node one(org.apache.jena.graph.Graph g, Node s, Node p) {
        var it = g.find(s, p, Node.ANY);
        return it.hasNext() ? it.next().getObject() : null;
    }

    static org.apache.jena.graph.Graph graphFor(org.apache.jena.graph.Graph self, Path file, Node ref) {
        if (ref == null) return self;
        String uri = ref.getURI();
        String fileUri = file.toUri().toString();
        if (uri.equals(fileUri) || uri.equals(fileUri.replace("file:///", "file:/"))) return self;
        Path other = Path.of(java.net.URI.create(uri));
        return Loader.jena(other);
    }

    static Map<String, Integer> expectedResults(org.apache.jena.graph.Graph jg, Node report, Dict d, ShapesModel m) {
        Map<String, Integer> out = new HashMap<>();
        if (report == null) return out;
        for (Triple t : jg.find(report, SH_RESULT, Node.ANY).toList()) {
            Node r = t.getObject();
            Node focus = one(jg, r, sh("focusNode")), path = one(jg, r, sh("resultPath")), value = one(jg, r, sh("value"));
            Node src = one(jg, r, sh("sourceShape")), comp = one(jg, r, sh("sourceConstraintComponent")), sev = one(jg, r, sh("resultSeverity"));
            Shape srcShape = src == null ? null : m.byNode.get(src);
            String pathStr = "-";
            if (path != null) pathStr = shivm.shapes.Path.canonical(m.parseExternalPath(jg, path), d);
            String line = ShapesModel.nt(focus) + "\t" + pathStr + "\t" + (value == null ? "-" : ShapesModel.nt(value)) + "\t"
                    + (srcShape != null ? srcShape.key : ShapesModel.nt(src)) + "\t" + (comp == null ? "-" : comp.getURI()) + "\t"
                    + (sev == null ? VIOLATION.getURI() : sev.getURI());
            out.merge(line, 1, Integer::sum);
        }
        return out;
    }
}
