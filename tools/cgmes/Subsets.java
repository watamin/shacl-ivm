import java.io.FileOutputStream;
import java.nio.file.*;
import java.util.*;
import org.apache.jena.graph.*;
import org.apache.jena.riot.*;
import shivm.rdf.Dict;
import shivm.shapes.Shape;
import shivm.shapes.ShapesModel;

/**
 * Shape-set scaling inputs.
 *   Subsets nested in.ttl outPrefix seed n1 n2 ...  -> outPrefix-n<k>.ttl, nested: a seeded random order of the
 *        top shapes, subset k keeps the first k. A dropped top shape loses all its triples when no shape references
 *        it, otherwise only its target triples (so referencing shapes stay intact). Writes outPrefix-order.tsv.
 *   Subsets rep in.ttl out.ttl k                    -> SYNTHETIC: k renamed copies of the shapes graph (copy 0 is the
 *        original); every IRI or blank node that is a subject of the shapes graph and not a CIM/vocabulary term gets
 *        a "_repC" suffix, so every copy is a distinct shape set over the same data predicates and classes.
 */
public class Subsets {
    static final List<String> TARGET_P = List.of("targetClass", "targetNode", "targetSubjectsOf", "targetObjectsOf");

    public static void main(String[] a) throws Exception {
        if (a[0].equals("nested")) nested(a); else if (a[0].equals("rep")) rep(a); else throw new IllegalArgumentException(a[0]);
    }

    static void nested(String[] a) throws Exception {
        Graph g = RDFParser.source(Path.of(a[1])).toGraph();
        ShapesModel m = ShapesModel.parse(g, new Dict());
        List<Shape> top = new ArrayList<>(m.top);
        top.sort(Comparator.comparing(s -> s.key));
        Collections.shuffle(top, new Random(Long.parseLong(a[3])));
        try (var w = Files.newBufferedWriter(Path.of(a[2] + "-order.tsv"))) {
            w.write("rank\tshape\troute\treferenced\ttargets\tpath\n");
            for (int i = 0; i < top.size(); i++) {
                Shape s = top.get(i);
                w.write((i + 1) + "\t" + s.key + "\t" + (s.unsupported == null ? "IVM" : "DELEGATE") + "\t" + s.referenced + "\t" + s.targets.size() + "\t" + (s.path == null ? "-" : s.path.getClass().getSimpleName()) + "\n");
            }
        }
        for (int i = 4; i < a.length; i++) {
            int n = a[i].equals("all") ? top.size() : Integer.parseInt(a[i]);
            if (n > top.size()) { System.out.println("skip n=" + n + " > " + top.size() + " top shapes"); continue; }
            // keep the triples of every node reachable from a kept top shape (property shapes, paths, lists, referenced
            // shapes); a reachable dropped top shape loses only its target triples
            Set<Node> reach = new HashSet<>();
            Deque<Node> q = new ArrayDeque<>();
            for (Shape s : top.subList(0, n)) q.add(s.node);
            while (!q.isEmpty()) {
                Node x = q.poll();
                if (!reach.add(x)) continue;
                g.find(x, Node.ANY, Node.ANY).forEachRemaining(t -> { if (!t.getObject().isLiteral()) q.add(t.getObject()); });
            }
            Set<Node> dropped = new HashSet<>();
            for (Shape s : top.subList(n, top.size())) dropped.add(s.node);
            Graph h = org.apache.jena.sparql.graph.GraphFactory.createDefaultGraph();
            g.find().forEachRemaining(t -> {
                if (!reach.contains(t.getSubject())) return;
                boolean target = t.getPredicate().getURI().startsWith("http://www.w3.org/ns/shacl#") && TARGET_P.contains(t.getPredicate().getLocalName());
                if (dropped.contains(t.getSubject()) && target) return;
                h.add(t);
            });
            String out = a[2] + "-n" + a[i] + ".ttl";
            try (FileOutputStream o = new FileOutputStream(out)) { RDFDataMgr.write(o, h, Lang.NTRIPLES); }
            ShapesModel mm = ShapesModel.parse(h, new Dict());
            System.out.printf("%s: top shapes %d (IVM %d), triples %d%n", out, mm.top.size(), mm.top.stream().filter(s -> s.unsupported == null).count(), h.size());
        }
    }

    static boolean vocab(Node n) {
        if (!n.isURI()) return false;
        String u = n.getURI();
        // data vocabulary only (classes and predicates the shapes talk about); shape IRIs such as
        // http://iec.ch/TC57/61970-552/ModelDescription/Constraints#... are renamed
        return u.startsWith("http://iec.ch/TC57/CIM100#") || u.startsWith("http://iec.ch/TC57/CIM100-European#")
                || u.startsWith("http://iec.ch/TC57/61970-552/ModelDescription/1#") || u.startsWith("http://iec.ch/TC57/61970-552/DifferenceModel/1#")
                || u.startsWith("http://www.w3.org/");
    }

    static void rep(String[] a) throws Exception {
        Graph g = RDFParser.source(Path.of(a[1])).toGraph();
        int k = Integer.parseInt(a[3]);
        Set<Node> subj = new HashSet<>();
        g.find().forEachRemaining(t -> { if (!vocab(t.getSubject())) subj.add(t.getSubject()); });
        Graph h = org.apache.jena.sparql.graph.GraphFactory.createDefaultGraph();
        for (int c = 0; c < k; c++) {
            Map<Node, Node> blank = new HashMap<>();
            final int cc = c;
            java.util.function.Function<Node, Node> ren = n -> {
                if (cc == 0) return n;
                if (n.isBlank()) return blank.computeIfAbsent(n, x -> NodeFactory.createBlankNode());
                if (n.isURI() && subj.contains(n)) return NodeFactory.createURI(n.getURI() + "_rep" + cc);
                return n;
            };
            g.find().forEachRemaining(t -> h.add(Triple.create(ren.apply(t.getSubject()), t.getPredicate(), ren.apply(t.getObject()))));
        }
        try (FileOutputStream o = new FileOutputStream(a[2])) { RDFDataMgr.write(o, h, Lang.NTRIPLES); }
        ShapesModel mm = ShapesModel.parse(h, new Dict());
        System.out.printf("%s: %d copies, top shapes %d (IVM %d), triples %d%n", a[2], k, mm.top.size(), mm.top.stream().filter(s -> s.unsupported == null).count(), h.size());
    }
}
