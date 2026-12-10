package shivm.rdf4j;

import java.io.BufferedReader;
import java.io.File;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.vocabulary.RDF4J;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.RepositoryException;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.Rio;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import org.eclipse.rdf4j.sail.shacl.ShaclSail;
import org.eclipse.rdf4j.sail.shacl.ShaclSailValidationException;

/**
 * RDF4J ShaclSail on the same update streams. ShaclSail validates each transaction
 * incrementally and rejects commits that would leave violations. Per batch we time the
 * validated commit attempt (commit or rejection); a rejected batch is then re-applied with
 * validation disabled (timed separately) so the store follows the stream.
 * Usage: ShaclSailBench --shapes F --stream P --data D1[,D2] [--warmup N] [--max-batches N] [--label L] [--out file]
 */
public final class ShaclSailBench {
    record Batch(List<Statement> del, List<Statement> ins) {}

    public static void main(String[] args) throws Exception {
        Map<String, String> a = new HashMap<>();
        for (int i = 0; i < args.length; i += 2) a.put(args[i].substring(2), args[i + 1]);
        int warmup = Integer.parseInt(a.getOrDefault("warmup", "5"));
        int maxBatches = Integer.parseInt(a.getOrDefault("max-batches", "1000000"));
        // v15 options:
        //   --mode follow|valid   follow (v14 behaviour): a rejected batch is re-applied without validation so the
        //                         store follows the stream; valid: a rejected batch is dropped (store stays as before,
        //                         ShaclSail's design assumption when the initial store is valid)
        //   --approach auto|disabled   disabled: every commit unvalidated (cost of the transaction machinery alone)
        //   --parallel true|false      ShaclSail parallel validation (default true = RDF4J default)
        //   --rdfs-subclass true|false, --cache-select-nodes true|false   other ShaclSail settings (defaults true)
        //   --decisions F              per-batch JSON lines (decision, wall and process-CPU time, #results)
        //   --dump-reports DIR         unlimited result limits; write the validation report of every rejected batch
        //   --initial-report F         add the shapes in a Bulk-validated transaction (full validation of the
        //                              initial store) and write ShaclSail's report there
        String mode = a.getOrDefault("mode", "follow");
        boolean disabled = a.getOrDefault("approach", "auto").equals("disabled");
        Path dump = a.containsKey("dump-reports") ? Path.of(a.get("dump-reports")) : null;
        if (dump != null) Files.createDirectories(dump);
        List<Batch> batches = new ArrayList<>();
        Batch prelude = read(Path.of(a.get("stream")), batches);
        ShaclSail sail = new ShaclSail(new MemoryStore());
        if (a.containsKey("parallel")) sail.setParallelValidation(Boolean.parseBoolean(a.get("parallel")));
        if (a.containsKey("rdfs-subclass")) sail.setRdfsSubClassReasoning(Boolean.parseBoolean(a.get("rdfs-subclass")));
        if (a.containsKey("cache-select-nodes")) sail.setCacheSelectNodes(Boolean.parseBoolean(a.get("cache-select-nodes")));
        if (dump != null || a.containsKey("initial-report")) { sail.setValidationResultsLimitTotal(-1); sail.setValidationResultsLimitPerConstraint(-1); }
        SailRepository repo = new SailRepository(sail);
        repo.init();
        com.sun.management.OperatingSystemMXBean os = (com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean();
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("system", "rdf4j-shaclsail" + (disabled ? "-novalidation" : "") + (mode.equals("valid") ? "-validstore" : ""));
        res.put("label", a.getOrDefault("label", ""));
        res.put("config", "MemoryStore;rdf4j=6.1.0;jdk=" + System.getProperty("java.version") + ";mode=" + mode + ";approach=" + (disabled ? "Disabled" : "Auto")
                + ";parallelValidation=" + sail.isParallelValidation() + ";rdfsSubClassReasoning=" + sail.isRdfsSubClassReasoning()
                + ";transactionalValidationLimit=" + sail.getTransactionalValidationLimit() + ";cacheSelectNodes=" + sail.isCacheSelectNodes()
                + ";serializableValidation=" + sail.isSerializableValidation() + ";includeInferred=" + sail.isIncludeInferredStatements()
                + ";dashDataShapes=" + sail.isDashDataShapes() + ";rdf4jExtensions=" + sail.isEclipseRdf4jShaclExtensions()
                + ";resultsLimitTotal=" + sail.getValidationResultsLimitTotal() + ";resultsLimitPerConstraint=" + sail.getValidationResultsLimitPerConstraint()
                + ";isolation=" + sail.getDefaultIsolationLevel() + ";cpus=" + Runtime.getRuntime().availableProcessors());
        // shapes predicates that ShaclSail does not list as supported (would be ignored)
        Set<String> supported = new TreeSet<>();
        for (var iri : ShaclSail.getSupportedShaclPredicates()) supported.add(iri.stringValue());
        Model shapesModel = Rio.parse(Files.newBufferedReader(Path.of(a.get("shapes"))), "", RDFFormat.TURTLE);
        Set<String> unsupported = new TreeSet<>();
        for (Statement s : shapesModel) { String p = s.getPredicate().stringValue(); if (p.startsWith("http://www.w3.org/ns/shacl#") && !supported.contains(p)) unsupported.add(p.substring(27)); }
        res.put("unsupportedShaclPredicates", String.join(" ", unsupported));
        java.io.Writer dec = a.containsKey("decisions") ? Files.newBufferedWriter(Path.of(a.get("decisions")), StandardOpenOption.CREATE, StandardOpenOption.APPEND) : null;
        try (RepositoryConnection c = repo.getConnection()) {
            // DBpedia data contains IRIs such as <http://6.0> that Jena and our loader accept but RDF4J's N-Triples
            // parser rejects by default ("Invalid IPv4 address"); load them unchanged instead of failing.
            c.getParserConfig().set(org.eclipse.rdf4j.rio.helpers.BasicParserSettings.VERIFY_URI_SYNTAX, false);
            long tl = System.nanoTime();
            c.begin(ShaclSail.TransactionSettings.ValidationApproach.Disabled);
            for (String f : a.get("data").split(",")) c.add(new File(f), null, Rio.getParserFormatForFileName(f).orElse(RDFFormat.TURTLE));
            for (Statement s : prelude.del()) c.remove(s);
            c.commit();
            res.put("load_s", (System.nanoTime() - tl) / 1e9);
            res.put("triples", c.size());
            long t0 = System.nanoTime();
            if (a.containsKey("initial-report")) {
                c.begin(ShaclSail.TransactionSettings.ValidationApproach.Bulk);
                c.add(shapesModel, RDF4J.SHACL_SHAPE_GRAPH);
                boolean conforms = true;
                Model rep = null;
                try { c.commit(); }
                catch (RepositoryException e) {
                    if (!(e.getCause() instanceof ShaclSailValidationException v)) throw e;
                    c.rollback();
                    conforms = false;
                    rep = v.validationReportAsModel();
                }
                res.put("initialBulkValidation_ms", (System.nanoTime() - t0) / 1e6);
                res.put("initialConforms", conforms);
                try (var w = Files.newBufferedWriter(Path.of(a.get("initial-report")))) {
                    if (rep != null) Rio.write(rep, w, RDFFormat.TURTLE);
                    else w.write("@prefix sh: <http://www.w3.org/ns/shacl#> . [] a sh:ValidationReport ; sh:conforms true .\n");
                }
                if (!conforms) { c.begin(ShaclSail.TransactionSettings.ValidationApproach.Disabled); c.add(shapesModel, RDF4J.SHACL_SHAPE_GRAPH); c.commit(); }
                t0 = System.nanoTime();
            } else {
                c.begin(ShaclSail.TransactionSettings.ValidationApproach.Disabled);
                c.add(shapesModel, RDF4J.SHACL_SHAPE_GRAPH);
                c.commit();
            }
            res.put("shapesLoad_ms", (System.nanoTime() - t0) / 1e6);
            List<Long> lat = new ArrayList<>(), resync = new ArrayList<>(), cpu = new ArrayList<>();
            int rejected = 0, accepted = 0;
            int nb = Math.min(batches.size(), maxBatches + warmup);
            for (int b = 0; b < nb; b++) {
                Batch bt = batches.get(b);
                long c1 = os.getProcessCpuTime();
                long t1 = System.nanoTime();
                boolean ok;
                Model report = null;
                c.begin(disabled ? ShaclSail.TransactionSettings.ValidationApproach.Disabled : ShaclSail.TransactionSettings.ValidationApproach.Auto);
                for (Statement s : bt.del()) c.remove(s);
                for (Statement s : bt.ins()) c.add(s);
                try { c.commit(); ok = true; }
                catch (RepositoryException e) {
                    if (!(e.getCause() instanceof ShaclSailValidationException v)) throw e;
                    if (dump != null) report = v.validationReportAsModel();
                    c.rollback();
                    ok = false;
                }
                long t2 = System.nanoTime();
                long c2 = os.getProcessCpuTime();
                if (!ok && mode.equals("follow")) {
                    c.begin(ShaclSail.TransactionSettings.ValidationApproach.Disabled);
                    for (Statement s : bt.del()) c.remove(s);
                    for (Statement s : bt.ins()) c.add(s);
                    c.commit();
                }
                long t3 = System.nanoTime();
                int nres = -1;
                if (report != null) {
                    nres = report.filter(null, org.eclipse.rdf4j.model.util.Values.iri("http://www.w3.org/ns/shacl#focusNode"), null).size();
                    try (var w = Files.newBufferedWriter(dump.resolve("report-b" + b + ".ttl"))) { Rio.write(report, w, RDFFormat.TURTLE); }
                }
                if (dec != null) dec.write(String.format(Locale.ROOT, "{\"label\":\"%s\",\"system\":\"%s\",\"batch\":%d,\"accepted\":%s,\"ms\":%.4f,\"cpu_ms\":%.4f,\"results\":%d}%n",
                        a.getOrDefault("label", ""), res.get("system"), b, ok, (t2 - t1) / 1e6, (c2 - c1) / 1e6, nres));
                if (b >= warmup) {
                    lat.add(t2 - t1);
                    cpu.add(c2 - c1);
                    if (!ok) resync.add(t3 - t2);
                    if (ok) accepted++; else rejected++;
                }
            }
            if (dec != null) dec.close();
            res.put("measuredBatches", lat.size());
            res.put("acceptedCommits", accepted);
            res.put("rejectedCommits", rejected);
            if (!lat.isEmpty()) {
                res.put("meanCpu_ms", cpu.stream().mapToLong(x -> x).average().orElse(0) / 1e6);
                Collections.sort(lat);
                res.put("p50_ms", lat.get(lat.size() / 2) / 1e6);
                res.put("p95_ms", lat.get((int) Math.min(lat.size() - 1, Math.round(lat.size() * 0.95))) / 1e6);
                res.put("p99_ms", lat.get((int) Math.min(lat.size() - 1, Math.round(lat.size() * 0.99))) / 1e6);
                res.put("mean_ms", lat.stream().mapToLong(x -> x).average().orElse(0) / 1e6);
                res.put("max_ms", lat.get(lat.size() - 1) / 1e6);
            }
            if (!resync.isEmpty()) res.put("meanResyncUnvalidated_ms", resync.stream().mapToLong(x -> x).average().orElse(0) / 1e6);
        }
        repo.shutDown();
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

    static List<Statement> parse(StringBuilder nt) throws Exception {
        if (nt.length() == 0) return List.of();
        var parser = Rio.createParser(RDFFormat.NTRIPLES);
        parser.getParserConfig().set(org.eclipse.rdf4j.rio.helpers.BasicParserSettings.VERIFY_URI_SYNTAX, false);
        List<Statement> out = new ArrayList<>();
        parser.setRDFHandler(new org.eclipse.rdf4j.rio.helpers.StatementCollector(out));
        parser.parse(new StringReader(nt.toString()), "");
        return out;
    }
}
