package shivm.harness;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.RDFParser;
import shivm.eval.FullValidator;
import shivm.io.Loader;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.rdf.Vocab;
import shivm.shapes.ShapesModel;

/**
 * Compares an external engine's validation report (Turtle) of a benchmark initial graph with our
 * snapshot report. Tuples (focus, path, value, sourceShape, component, severity), blank nodes
 * anonymized, compared as multisets; differences tallied by component, examples written to a
 * details file.
 * Usage: ReportCompare --engine E --report R.ttl --shapes F --data D1[,D2] [--stream P (apply prelude)]
 *        [--label L] [--details F] --out F
 */
public final class ReportCompare {
    public static void main(String[] args) throws Exception {
        Map<String, String> a = new HashMap<>();
        for (int i = 0; i < args.length; i += 2) a.put(args[i].substring(2), args[i + 1]);
        Dict d = new Dict();
        Graph g = new Graph();
        for (String f : a.get("data").split(",")) Loader.load(Path.of(f), d, g);
        if (a.containsKey("stream")) {
            Patch p = Patch.read(Path.of(a.get("stream")));
            for (Triple t : p.prelude.deletes()) { int[] x = DiffTest.enc(d, t); g.remove(x[0], x[1], x[2]); }
        }
        ShapesModel m = ShapesModel.parse(RDFParser.source(Path.of(a.get("shapes"))).toGraph(), d);
        Map<String, Integer> ours = Reports.toStrings(FullValidator.validate(g, d, m), d, m, true, false);
        org.apache.jena.graph.Graph rg = RDFParser.source(Path.of(a.get("report"))).toGraph();
        Map<String, Integer> theirs = new HashMap<>();
        for (Triple rep : rg.find(Node.ANY, Vocab.RDF_TYPE, Vocab.sh("ValidationReport")).toList())
            JenaCross.project(rg, rep.getSubject(), d, m).forEach((k, v) -> theirs.merge(k, v, Integer::sum));
        long nOurs = ours.values().stream().mapToLong(x -> x).sum(), nTheirs = theirs.values().stream().mapToLong(x -> x).sum();
        long common = 0;
        Map<String, long[]> byComp = new TreeMap<>();   // [onlyOurs, onlyTheirs]
        Map<String, List<String>> ex = new TreeMap<>();
        Set<String> all = new HashSet<>(ours.keySet()); all.addAll(theirs.keySet());
        for (String k : all) {
            int o = ours.getOrDefault(k, 0), t = theirs.getOrDefault(k, 0);
            common += Math.min(o, t);
            if (o == t) continue;
            String c = k.split("\t")[4].replace(Vocab.SH, "sh:");
            long[] x = byComp.computeIfAbsent(c, z -> new long[2]);
            if (o > t) x[0] += o - t; else x[1] += t - o;
            List<String> l = ex.computeIfAbsent(c, z -> new ArrayList<>());
            if (l.size() < 5) l.add((o > t ? "only-ours x" + (o - t) : "only-" + a.get("engine") + " x" + (t - o)) + "\t" + k);
        }
        StringBuilder bc = new StringBuilder();
        for (var e : byComp.entrySet()) bc.append(bc.length() == 0 ? "" : " ").append(e.getKey()).append("=+").append(e.getValue()[0]).append("/-").append(e.getValue()[1]);
        String line = String.format(Locale.ROOT, "{\"label\":\"%s\",\"engine\":\"%s\",\"oursResults\":%d,\"engineResults\":%d,\"common\":%d,\"onlyOurs\":%d,\"onlyEngine\":%d,\"agreement\":%.6f,\"byComponent(+onlyOurs/-onlyEngine)\":\"%s\"}",
                a.getOrDefault("label", ""), a.get("engine"), nOurs, nTheirs, common, nOurs - common, nTheirs - common,
                Math.max(nOurs, nTheirs) == 0 ? 1.0 : (double) common / Math.max(nOurs, nTheirs), bc);
        System.out.println(line);
        Files.writeString(Path.of(a.get("out")), line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        if (a.containsKey("details")) {
            StringBuilder sb = new StringBuilder("== " + a.getOrDefault("label", "") + " " + a.get("engine") + "\n");
            for (var e : ex.entrySet()) for (String s : e.getValue()) sb.append(s).append('\n');
            Files.writeString(Path.of(a.get("details")), sb.toString(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }
}
