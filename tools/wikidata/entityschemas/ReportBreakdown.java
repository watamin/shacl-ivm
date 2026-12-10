import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.*;
import org.apache.jena.riot.RDFParser;
import shivm.eval.FullValidator;
import shivm.eval.ResultKey;
import shivm.io.Loader;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.shapes.ShapesModel;

/** Standalone (not part of impl/): breaks the full report of shapes on data down by constraint component and,
 *  per component, by the kind of value node: literal, absent, IRI dangling (no triple with it as subject),
 *  IRI in graph without rdf:type, IRI in graph with rdf:type. Usage: ReportBreakdown shapes.ttl data1.nt[,data2.nt] out.tsv [mincount-detail.tsv] */
public final class ReportBreakdown {
    public static void main(String[] a) throws Exception {
        Dict d = new Dict(); Graph g = new Graph();
        long t0 = System.nanoTime();
        for (String f : a[1].split(",")) Loader.load(Path.of(f), d, g);
        ShapesModel m = ShapesModel.parse(RDFParser.source(a[0]).toGraph(), d);
        int rdfType = d.intern(org.apache.jena.graph.NodeFactory.createURI("http://www.w3.org/1999/02/22-rdf-syntax-ns#type"));
        System.err.printf("loaded %d triples in %.1fs%n", g.size(), (System.nanoTime() - t0) / 1e9);
        Object2IntOpenHashMap<ResultKey> rep = FullValidator.validate(g, d, m);
        System.err.printf("validated in %.1fs, %d keys%n", (System.nanoTime() - t0) / 1e9, rep.size());
        // per component: total, noValue, literal, dangling, inGraphUntyped, typed ; plus distinct foci
        TreeMap<String, long[]> by = new TreeMap<>();
        Map<String, IntOpenHashSet> foci = new HashMap<>();
        Map<String, IntOpenHashSet> vals = new HashMap<>();
        IntOpenHashSet allFoci = new IntOpenHashSet();
        Object2IntOpenHashMap<String> minCountByShape = new Object2IntOpenHashMap<>();
        Object2IntOpenHashMap<String> minCountByPath = new Object2IntOpenHashMap<>();
        long total = 0;
        for (Object2IntMap.Entry<ResultKey> e : rep.object2IntEntrySet()) {
            ResultKey r = e.getKey(); int n = e.getIntValue(); total += n;
            String comp = render(r);
            long[] c = by.computeIfAbsent(comp, k -> new long[6]);
            c[0] += n;
            int v = r.value();
            if (v < 0) c[1] += n;
            else if (d.isLiteral(v)) c[2] += n;
            else if (g.predicatesOf(v).isEmpty()) c[3] += n;
            else if (g.objects(v, rdfType).isEmpty()) c[4] += n;
            else c[5] += n;
            foci.computeIfAbsent(comp, k -> new IntOpenHashSet()).add(r.focus());
            if (v >= 0) vals.computeIfAbsent(comp, k -> new IntOpenHashSet()).add(v);
            allFoci.add(r.focus());
            minCountByShape.addTo(m.strings.get(r.shape()) + "\t" + comp, n);
            if (comp.equals("sh:MinCount")) minCountByPath.addTo(m.strings.get(r.path()), n);
        }
        try (PrintWriter w = new PrintWriter(a[2])) {
            w.println("component\tresults\tpct_of_total\tof_which_dangling\tpct_dangling\tvalue_literal\tvalue_absent\tvalue_iri_in_graph_untyped\tvalue_iri_typed\tdistinct_focus\tdistinct_values");
            List<Map.Entry<String, long[]>> es = new ArrayList<>(by.entrySet());
            es.sort((x, y) -> Long.compare(y.getValue()[0], x.getValue()[0]));
            long[] tot = new long[6];
            for (var e : es) {
                long[] c = e.getValue(); for (int i = 0; i < 6; i++) tot[i] += c[i];
                w.printf(Locale.ROOT, "%s\t%d\t%.2f\t%d\t%.2f\t%d\t%d\t%d\t%d\t%d\t%d%n", e.getKey(), c[0], 100.0 * c[0] / total, c[3],
                        c[0] == 0 ? 0 : 100.0 * c[3] / c[0], c[2], c[1], c[4], c[5], foci.get(e.getKey()).size(),
                        vals.containsKey(e.getKey()) ? vals.get(e.getKey()).size() : 0);
            }
            w.printf(Locale.ROOT, "TOTAL\t%d\t100.00\t%d\t%.2f\t%d\t%d\t%d\t%d\t%d\t-%n", total, tot[3], 100.0 * tot[3] / total, tot[2], tot[1], tot[4], tot[5], allFoci.size());
        }
        if (a.length > 3) try (PrintWriter w = new PrintWriter(a[3])) {
            w.println("kind\tkey\tresults\tpath_predicate_triples_in_graph");
            for (var e : minCountByShape.object2IntEntrySet()) w.println("shape\t" + e.getKey() + "\t" + e.getIntValue() + "\t-");
            for (var e : minCountByPath.object2IntEntrySet()) {
                String k = e.getKey(); long cnt = -1;
                if (k.startsWith("<") && k.endsWith(">")) { int pid = d.lookup(org.apache.jena.graph.NodeFactory.createURI(k.substring(1, k.length() - 1)));
                    cnt = 0; if (pid >= 0) for (int s0 : g.subjectsOf(pid)) cnt += g.objects(s0, pid).size(); }
                w.println("path\t" + k + "\t" + e.getIntValue() + "\t" + cnt);
            }
        }
        System.err.printf("total %d results, %d focus nodes, done in %.1fs%n", total, allFoci.size(), (System.nanoTime() - t0) / 1e9);
    }
    static String render(ResultKey r) {
        return "sh:" + shivm.shapes.Component.Kind.values()[r.comp()].iri.substring("http://www.w3.org/ns/shacl#".length()).replace("ConstraintComponent", "");
    }
}
