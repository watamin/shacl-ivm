package shivm.harness;

import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.sparql.graph.GraphFactory;
import shivm.eval.FullValidator;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.shapes.ShapesModel;

/** Writes random worlds (shapes, data, our projected report) for external validators. Usage: ExportWorlds dir seeds [first] [-compat] [-skolem] */
public final class ExportWorlds {
    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        Files.createDirectories(dir);
        int seeds = Integer.parseInt(args[1]);
        long first = args.length > 2 && !args[2].startsWith("-") ? Long.parseLong(args[2]) : 1;
        boolean compat = List.of(args).contains("-compat"), skolem = List.of(args).contains("-skolem");
        for (long seed = first; seed < first + seeds; seed++) {
            RandomWorld w = new RandomWorld(seed, 8, 4, 4, 2);
            w.nestPropertiesInProperties = !compat;
            var sg = w.randomShapes(1 + w.r.nextInt(4), 1 + w.r.nextInt(3));
            List<Triple> data = w.randomGraph(10 + w.r.nextInt(30));
            if (skolem) {
                // [v15] blank nodes that occur in both the data and the shapes graph (the generator's _:b0 and fresh
                // blank nodes used as sh:targetNode / sh:hasValue / sh:in members) are shared in memory, but two
                // separately parsed files cannot share a blank node. For file-based cross-checks every such blank
                // node is replaced by an IRI <http://ex.org/sk/LABEL> in both graphs.
                java.util.Set<org.apache.jena.graph.Node> inData = new java.util.HashSet<>();
                for (Triple t : data) { if (t.getSubject().isBlank()) inData.add(t.getSubject()); if (t.getObject().isBlank()) inData.add(t.getObject()); }
                java.util.Set<org.apache.jena.graph.Node> shared = new java.util.HashSet<>();
                sg.find().forEachRemaining(t -> { if (inData.contains(t.getSubject())) shared.add(t.getSubject()); if (inData.contains(t.getObject())) shared.add(t.getObject()); });
                java.util.function.UnaryOperator<org.apache.jena.graph.Node> f = n -> shared.contains(n) ? org.apache.jena.graph.NodeFactory.createURI("http://ex.org/sk/" + n.getBlankNodeLabel().replaceAll("[^A-Za-z0-9]", "_")) : n;
                data = data.stream().map(t -> Triple.create(f.apply(t.getSubject()), t.getPredicate(), f.apply(t.getObject()))).toList();
                var sg2 = GraphFactory.createDefaultGraph();
                sg.find().forEachRemaining(t -> sg2.add(Triple.create(f.apply(t.getSubject()), t.getPredicate(), f.apply(t.getObject()))));
                sg = sg2;
            }
            Dict d = new Dict();
            Graph g = new Graph();
            for (Triple t : data) g.add(d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject()));
            ShapesModel m = ShapesModel.parse(sg, d);
            if (m.shapes.stream().anyMatch(s -> s.unsupported != null)) continue;
            try (OutputStream o = new FileOutputStream(dir.resolve(seed + "-shapes.ttl").toFile())) { RDFDataMgr.write(o, sg, Lang.TURTLE); }
            var jd = GraphFactory.createDefaultGraph();
            data.forEach(jd::add);
            try (OutputStream o = new FileOutputStream(dir.resolve(seed + "-data.ttl").toFile())) { RDFDataMgr.write(o, jd, Lang.TURTLE); }
            Map<String, Integer> ours = new TreeMap<>(Reports.toStrings(FullValidator.validate(g, d, m), d, m, true, false));
            StringBuilder sb = new StringBuilder();
            for (var e : ours.entrySet()) for (int i = 0; i < e.getValue(); i++) sb.append(e.getKey()).append('\n');
            Files.writeString(dir.resolve(seed + "-ours.tsv"), sb.toString());
        }
    }
}
