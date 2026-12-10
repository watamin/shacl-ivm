import java.nio.file.Path;
import java.util.*;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.RDFParser;
import shivm.cert.Certificate;
import shivm.io.Loader;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.shapes.Component;
import shivm.shapes.Shape;
import shivm.shapes.ShapesModel;
import shivm.shapes.Target;

/**
 * Routing statistics for one shapes graph over one data graph: route and delegation reason per top shape, path kinds
 * of all property shapes in the IVM closures, nesting depth, target kinds and how many top shapes have a non-empty
 * target set on the data (SHACL instance semantics: rdf:type/rdfs:subClassOf*).
 * Usage: Routing shapes.ttl data1[,data2]
 */
public class Routing {
    static ShapesModel m;

    public static void main(String[] a) throws Exception {
        Dict d = new Dict();
        Graph g = new Graph();
        for (String f : a[1].split(",")) Loader.load(Path.of(f), d, g);
        m = ShapesModel.parse(RDFParser.source(Path.of(a[0])).toGraph(), d);
        int TYPE = d.intern(org.apache.jena.graph.NodeFactory.createURI("http://www.w3.org/1999/02/22-rdf-syntax-ns#type"));
        int SUB = d.intern(org.apache.jena.graph.NodeFactory.createURI("http://www.w3.org/2000/01/rdf-schema#subClassOf"));
        // class -> instance count, closing over subClassOf
        Map<Integer, Set<Integer>> subs = new HashMap<>();   // superclass -> direct subclasses
        Map<Integer, Integer> direct = new HashMap<>();
        g.forEach((s, p, o) -> {
            if (p == SUB) subs.computeIfAbsent(o, k -> new HashSet<>()).add(s);
            if (p == TYPE) direct.merge(o, 1, Integer::sum);
        });
        Map<String, Integer> routes = new TreeMap<>(), reasons = new TreeMap<>(), pathKinds = new TreeMap<>(), targetKinds = new TreeMap<>(),
                depthHist = new TreeMap<>(), seqLen = new TreeMap<>(), comps = new TreeMap<>();
        int compoundNonEmpty = 0, nestedNonEmpty = 0, nonEmptyIvm = 0, nonEmptyDel = 0, ivmTop = 0, compound = 0, repetition = 0, nested = 0, classComp = 0, classSensitive = 0, propsInClosure = 0;
        Set<Shape> seenProps = new HashSet<>();
        for (Shape s : m.top) {
            String route = Certificate.route(s);
            routes.merge(route, 1, Integer::sum);
            boolean nonEmpty = false;
            for (Target t : s.targets) {
                targetKinds.merge(t.getClass().getSimpleName(), 1, Integer::sum);
                if (t instanceof Target.ClassT c) nonEmpty |= instances(c.cls(), subs, direct, new HashSet<>()) > 0;
                else nonEmpty = true;   // node / subjectsOf / objectsOf targets: not evaluated here
            }
            if (!route.equals("IVM")) { reasons.merge(reason(s.unsupported), 1, Integer::sum); if (nonEmpty) nonEmptyDel++; continue; }
            ivmTop++;
            if (nonEmpty) nonEmptyIvm++;
            boolean comp = false, rep = false, nest = false, cls = false;
            for (Shape x : closure(s)) {
                if (x.path != null) {
                    if (seenProps.add(x)) { propsInClosure++; pathKinds.merge(kind(x.path), 1, Integer::sum); seqLen.merge(String.valueOf(len(x.path)), 1, Integer::sum); }
                    if (!(x.path instanceof shivm.shapes.Path.Pred)) comp = true;
                    if (hasRep(x.path)) rep = true;
                }
                if (x.conformanceRefs.length > 0) nest = true;
                for (Component c : x.components) { comps.merge(c.getClass().getSimpleName(), 1, Integer::sum); if (c instanceof Component.ClassC) cls = true; }
            }
            if (comp) compound++;
            if (comp && nonEmpty) compoundNonEmpty++;
            if (nest && nonEmpty) nestedNonEmpty++;
            if (rep) repetition++;
            if (nest) nested++;
            if (cls) classComp++;
            if (cls || s.targets.stream().anyMatch(t -> t instanceof Target.ClassT)) classSensitive++;
            depthHist.merge(String.valueOf(depth(s, 0)), 1, Integer::sum);
        }
        System.out.println("shapes=" + a[0] + " data=" + a[1] + " triples=" + g.size());
        System.out.println("topShapes=" + m.top.size() + " routes=" + routes);
        System.out.println("delegation reasons=" + reasons);
        System.out.println("delegated top shapes with non-empty class targets on data=" + nonEmptyDel);
        System.out.printf("IVM top=%d nonEmptyTargetsOnData=%d compoundPathShapes=%d repetitionPathShapes=%d nestedRefShapes=%d withClassComponent=%d subclassSensitive(classTarget or sh:class)=%d%n",
                ivmTop, nonEmptyIvm, compound, repetition, nested, classComp, classSensitive);
        System.out.println("IVM top shapes with non-empty targets on data: compoundPath=" + compoundNonEmpty + " nestedRef=" + nestedNonEmpty);
        System.out.println("target kinds (all top)=" + targetKinds);
        System.out.println("distinct property shapes in IVM closures=" + propsInClosure + " pathKinds=" + pathKinds);
        System.out.println("path length (#predicate steps) histogram=" + seqLen);
        System.out.println("nesting depth histogram (top node shape=0, +1 per sh:property / sh:node / logical ref level)=" + depthHist);
        System.out.println("components in IVM closures=" + comps);
    }

    static int instances(int c, Map<Integer, Set<Integer>> subs, Map<Integer, Integer> direct, Set<Integer> seen) {
        if (!seen.add(c)) return 0;
        int n = direct.getOrDefault(c, 0);
        for (int x : subs.getOrDefault(c, Set.of())) n += instances(x, subs, direct, seen);
        return n;
    }

    static String reason(String r) {
        if (r == null) return "?";
        String root = r.contains("ill-formed") ? "ill-formed" : r.contains("sh:sparql") ? "SPARQL-based constraint" : r.contains("recursive") ? "recursive" : r.contains("SHACL-AF") ? "SHACL-AF" : r;
        return (r.startsWith("depends on") ? "via dependency: " : "") + root;
    }

    static String kind(shivm.shapes.Path p) {
        return switch (p) {
            case shivm.shapes.Path.Pred x -> "predicate";
            case shivm.shapes.Path.Inv x -> x.inner() instanceof shivm.shapes.Path.Pred ? "inverse" : "inverse(complex)";
            case shivm.shapes.Path.Seq x -> "sequence" + (x.parts().stream().allMatch(q -> q instanceof shivm.shapes.Path.Pred) ? "(of predicates)" : "(mixed)");
            case shivm.shapes.Path.Alt x -> "alternative";
            case shivm.shapes.Path.Star x -> "zeroOrMore";
            case shivm.shapes.Path.Plus x -> "oneOrMore";
            case shivm.shapes.Path.Opt x -> "zeroOrOne";
        };
    }

    static int len(shivm.shapes.Path p) {
        return switch (p) {
            case shivm.shapes.Path.Pred x -> 1;
            case shivm.shapes.Path.Inv x -> len(x.inner());
            case shivm.shapes.Path.Seq x -> x.parts().stream().mapToInt(Routing::len).sum();
            case shivm.shapes.Path.Alt x -> x.parts().stream().mapToInt(Routing::len).max().orElse(0);
            case shivm.shapes.Path.Star x -> len(x.inner());
            case shivm.shapes.Path.Plus x -> len(x.inner());
            case shivm.shapes.Path.Opt x -> len(x.inner());
        };
    }

    static boolean hasRep(shivm.shapes.Path p) {
        return switch (p) {
            case shivm.shapes.Path.Star x -> true;
            case shivm.shapes.Path.Plus x -> true;
            case shivm.shapes.Path.Pred x -> false;
            case shivm.shapes.Path.Inv x -> hasRep(x.inner());
            case shivm.shapes.Path.Opt x -> hasRep(x.inner());
            case shivm.shapes.Path.Seq x -> x.parts().stream().anyMatch(Routing::hasRep);
            case shivm.shapes.Path.Alt x -> x.parts().stream().anyMatch(Routing::hasRep);
        };
    }

    static int depth(Shape s, int lvl) {
        if (lvl > 50) return lvl;
        int best = lvl;
        for (int p : s.properties) best = Math.max(best, depth(m.shape(p), lvl + 1));
        for (int r : s.conformanceRefs) best = Math.max(best, depth(m.shape(r), lvl + 1));
        return best;
    }

    static Set<Shape> closure(Shape s) {
        Set<Shape> seen = new LinkedHashSet<>();
        Deque<Shape> q = new ArrayDeque<>(List.of(s));
        while (!q.isEmpty()) {
            Shape x = q.poll();
            if (!seen.add(x)) continue;
            for (int r : x.conformanceRefs) q.add(m.shape(r));
            for (int p : x.properties) q.add(m.shape(p));
        }
        return seen;
    }
}
