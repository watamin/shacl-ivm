package shivm.topbraid;

import java.io.BufferedReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.Triple;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.system.StreamRDFBase;
import org.topbraid.shacl.validation.ValidationUtil;
import org.topbraid.shacl.vocabulary.SH;

/**
 * TopBraid SHACL API (full revalidation after each batch) on the same update streams.
 * Usage: TopBraidBench --shapes F --stream P --data D1[,D2] [--warmup N] [--max-batches N] [--label L] [--out file]
 */
public final class TopBraidBench {
    record Batch(List<Triple> del, List<Triple> ins) {}

    public static void main(String[] args) throws Exception {
        Map<String, String> a = new HashMap<>();
        for (int i = 0; i < args.length; i += 2) a.put(args[i].substring(2), args[i + 1]);
        int warmup = Integer.parseInt(a.getOrDefault("warmup", "2"));
        int maxBatches = Integer.parseInt(a.getOrDefault("max-batches", "5"));
        List<Batch> batches = new ArrayList<>();
        Batch prelude = read(Path.of(a.get("stream")), batches);
        Model data = ModelFactory.createDefaultModel();
        Graph g = data.getGraph();
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("system", "topbraid-full");
        res.put("label", a.getOrDefault("label", ""));
        long tl = System.nanoTime();
        for (String f : a.get("data").split(",")) RDFParser.source(Path.of(f)).parse(new StreamRDFBase() { @Override public void triple(Triple t) { g.add(t); } });
        for (Triple t : prelude.del()) g.delete(t);
        res.put("load_s", (System.nanoTime() - tl) / 1e9);
        res.put("triples", g.size());
        Model shapes = ModelFactory.createDefaultModel();
        RDFParser.source(Path.of(a.get("shapes"))).parse(shapes.getGraph());
        long t0 = System.nanoTime();
        Resource report = ValidationUtil.validateModel(data, shapes, true);
        res.put("init_ms", (System.nanoTime() - t0) / 1e6);
        res.put("initialResults", report.getModel().listSubjectsWithProperty(SH.focusNode).toList().size());
        List<Long> lat = new ArrayList<>();
        int nb = Math.min(batches.size(), maxBatches + warmup);
        for (int b = 0; b < nb; b++) {
            Batch bt = batches.get(b);
            long t1 = System.nanoTime();
            for (Triple t : bt.del()) g.delete(t);
            for (Triple t : bt.ins()) g.add(t);
            report = ValidationUtil.validateModel(data, shapes, true);
            if (b >= warmup) lat.add(System.nanoTime() - t1);
        }
        res.put("finalResults", report.getModel().listSubjectsWithProperty(SH.focusNode).toList().size());
        Collections.sort(lat);
        res.put("measuredBatches", lat.size());
        if (!lat.isEmpty()) {
            res.put("p50_ms", lat.get(lat.size() / 2) / 1e6);
            res.put("mean_ms", lat.stream().mapToLong(x -> x).average().orElse(0) / 1e6);
            res.put("max_ms", lat.get(lat.size() - 1) / 1e6);
        }
        System.gc();
        Runtime rt = Runtime.getRuntime();
        res.put("heapMB_end", (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024));
        for (String l : Files.readAllLines(Path.of("/proc/self/status"))) if (l.startsWith("VmHWM")) res.put("peakRssMB_end", Long.parseLong(l.replaceAll("\\D", "")) / 1024);
        StringBuilder sb = new StringBuilder("{");
        for (var e : res.entrySet()) {
            if (sb.length() > 1) sb.append(',');
            Object v = e.getValue();
            sb.append('"').append(e.getKey()).append("\":").append(v instanceof String ? "\"" + v + "\"" : v instanceof Double d ? String.format(Locale.ROOT, "%.4f", d) : String.valueOf(v));
        }
        String line = sb.append('}').toString();
        System.out.println(line);
        if (a.containsKey("out")) Files.writeString(Path.of(a.get("out")), line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    static Batch read(Path file, List<Batch> out) throws Exception {
        Batch prelude = new Batch(List.of(), List.of());
        StringBuilder del = new StringBuilder(), ins = new StringBuilder();
        try (BufferedReader r = Files.newBufferedReader(file)) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.equals("PRELUDE") || line.equals("TX")) { del.setLength(0); ins.setLength(0); }
                else if (line.equals("END")) prelude = new Batch(parse(del), parse(ins));
                else if (line.equals("TC")) out.add(new Batch(parse(del), parse(ins)));
                else if (line.startsWith("D ")) del.append(line, 2, line.length()).append('\n');
                else if (line.startsWith("A ")) ins.append(line, 2, line.length()).append('\n');
            }
        }
        return prelude;
    }

    static List<Triple> parse(StringBuilder nt) {
        List<Triple> l = new ArrayList<>();
        if (nt.length() == 0) return l;
        RDFParser.fromString(nt.toString(), Lang.NTRIPLES).parse(new StreamRDFBase() { @Override public void triple(Triple t) { l.add(t); } });
        return l;
    }
}
