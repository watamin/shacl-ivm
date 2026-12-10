package shivm.harness;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.RDFParser;
import shivm.io.Loader;
import shivm.ivm.Maintainer;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.shapes.ShapesModel;

/**
 * Ground truth for ShaclSail's commit decisions, from our maintained report (which equals
 * recomputation).
 *
 * --mode follow (ShaclSail run with mode=follow on the original, invalid initial graph): every batch
 *   is applied. Per batch: NEW = after - before (result keys focus|path|component|value), and, for a
 *   rejected batch whose report ShaclSail dumped, each ShaclSail result is classified as new,
 *   pre-existing (in before and after) or absent from our after-report.
 * --mode valid (guard; initial graph must conform): our method acts as a transaction guard. A batch
 *   is applied and maintained; if the report becomes non-empty the batch is rejected and undone
 *   (inverse update, also maintained). Timed per batch: apply + decision + undo. With --decisions,
 *   ShaclSail's decision is compared per batch (ground truth on a valid store: reject iff the
 *   post-state violates; ours is exact).
 * Usage: ShaclSailTruth --mode follow|valid --shapes F --stream P --data D1[,D2] [--decisions ss.jsonl]
 *        [--reports DIR] [--batches N] [--warmup W] [--nocache] [--label L] [--per-batch F] --out F
 */
public final class ShaclSailTruth {
    public static void main(String[] args) throws Exception {
        Map<String, String> a = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--nocache")) a.put("nocache", "true");
            else a.put(args[i].substring(2), args[++i]);
        }
        String mode = a.getOrDefault("mode", "follow");
        String label = a.getOrDefault("label", "");
        Dict d = new Dict();
        Graph g = new Graph();
        for (String f : a.get("data").split(",")) Loader.load(Path.of(f), d, g);
        Patch p = Patch.read(Path.of(a.get("stream")));
        for (Triple t : p.prelude.deletes()) { int[] x = DiffTest.enc(d, t); g.remove(x[0], x[1], x[2]); }
        ShapesModel m = ShapesModel.parse(RDFParser.source(Path.of(a.get("shapes"))).toGraph(), d);
        Maintainer.Options opt = new Maintainer.Options();
        opt.conformanceCache = !a.containsKey("nocache");
        Maintainer mt = new Maintainer(g, d, m, opt);
        mt.initialize();
        Map<Integer, Boolean> ss = new HashMap<>();
        if (a.containsKey("decisions"))
            for (String l : Files.readAllLines(Path.of(a.get("decisions")))) {
                int b = Integer.parseInt(l.replaceAll(".*\"batch\":(\\d+).*", "$1"));
                ss.put(b, l.contains("\"accepted\":true"));
            }
        int nb = Math.min(p.batches.size(), Integer.parseInt(a.getOrDefault("batches", "1000000")));
        int warmup = Integer.parseInt(a.getOrDefault("warmup", "0"));
        Path dir = a.containsKey("reports") ? Path.of(a.get("reports")) : null;
        java.io.Writer pb = a.containsKey("per-batch") ? Files.newBufferedWriter(Path.of(a.get("per-batch")), StandardOpenOption.CREATE, StandardOpenOption.APPEND) : null;
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("label", label);
        res.put("mode", mode);
        res.put("initialResults", mt.report().size());
        int[][] conf = new int[2][2];   // [ssRejected][oursPositive]
        int compared = 0, firstDisagreement = -1, disagreements = 0;
        long ssRes = 0, ssResNew = 0, ssResPre = 0, ssResAbsent = 0, rejNoNewAllPre = 0, rejNoNew = 0;
        Map<String, Integer> absentByComp = new TreeMap<>(), missedNewByComp = new TreeMap<>();
        List<Long> lat = new ArrayList<>();
        int oursRejected = 0;
        if (mode.equals("valid") && mt.report().size() != 0) throw new IllegalStateException("valid mode needs a conforming initial graph, results=" + mt.report().size());
        for (int i = 0; i < nb; i++) {
            Patch.Batch bt = p.batches.get(i);
            List<int[]> del = new ArrayList<>(), ins = new ArrayList<>();
            for (Triple t : bt.deletes()) del.add(DiffTest.enc(d, t));
            for (Triple t : bt.inserts()) ins.add(DiffTest.enc(d, t));
            if (mode.equals("valid")) {
                long t0 = System.nanoTime();
                // net effect of the batch (SPARQL Update order: deletions, then insertions)
                Set<List<Integer>> insSet = new HashSet<>();
                for (int[] t : ins) insSet.add(List.of(t[0], t[1], t[2]));
                List<int[]> netRemoved = new ArrayList<>(), netAdded = new ArrayList<>();
                Set<List<Integer>> seen = new HashSet<>();
                for (int[] t : del) if (g.contains(t[0], t[1], t[2]) && !insSet.contains(List.of(t[0], t[1], t[2])) && seen.add(List.of(t[0], t[1], t[2]))) netRemoved.add(t);
                for (int[] t : ins) if (!g.contains(t[0], t[1], t[2]) && seen.add(List.of(t[0], t[1], t[2]))) netAdded.add(t);
                mt.apply(netRemoved, netAdded);
                boolean reject = !mt.report().isEmpty();
                if (reject) mt.apply(netAdded, netRemoved);
                long t1 = System.nanoTime();
                if (reject && !mt.report().isEmpty()) throw new IllegalStateException("undo did not restore a conforming state at batch " + i);
                if (i >= warmup) { lat.add(t1 - t0); if (reject) oursRejected++; }
                Boolean acc = ss.get(i);
                if (acc != null) {
                    compared++;
                    conf[acc ? 0 : 1][reject ? 1 : 0]++;
                    if (acc == reject) { disagreements++; if (firstDisagreement < 0) firstDisagreement = i; }
                }
                if (pb != null) pb.write(String.format(Locale.ROOT, "{\"label\":\"%s\",\"batch\":%d,\"oursRejected\":%s,\"ssAccepted\":%s,\"ours_ms\":%.4f}%n", label, i, reject, acc, (t1 - t0) / 1e6));
                continue;
            }
            Set<String> before = UpshaclCompare.keys(mt, d, m);
            mt.apply(del, ins);
            Set<String> after = UpshaclCompare.keys(mt, d, m);
            Set<String> nw = new HashSet<>(after); nw.removeAll(before);
            Boolean acc = ss.get(i);
            int cNew = 0, cPre = 0, cAbs = 0, nss = -1;
            if (acc != null) {
                compared++;
                conf[acc ? 0 : 1][nw.isEmpty() ? 0 : 1]++;
                if (acc && !nw.isEmpty()) for (String k : nw) missedNewByComp.merge(comp(k), 1, Integer::sum);
                Path rep = dir == null ? null : dir.resolve("report-b" + i + ".ttl");
                if (!acc && rep != null && Files.exists(rep)) {
                    Set<String> sk = UpshaclCompare.reportKeys(RDFParser.source(rep).toGraph());
                    nss = sk.size();
                    for (String k : sk) {
                        if (nw.contains(k)) cNew++;
                        else if (after.contains(k)) cPre++;
                        else { cAbs++; absentByComp.merge(comp(k), 1, Integer::sum); }
                    }
                    ssRes += nss; ssResNew += cNew; ssResPre += cPre; ssResAbsent += cAbs;
                    if (nw.isEmpty()) { rejNoNew++; if (cPre == nss) rejNoNewAllPre++; }
                }
            }
            if (pb != null) pb.write(String.format(Locale.ROOT, "{\"label\":\"%s\",\"batch\":%d,\"new\":%d,\"after\":%d,\"ssAccepted\":%s,\"ssResults\":%d,\"ssNew\":%d,\"ssPreexisting\":%d,\"ssAbsentFromOurs\":%d}%n",
                    label, i, nw.size(), after.size(), acc, nss, cNew, cPre, cAbs));
        }
        if (pb != null) pb.close();
        res.put("batches", nb);
        res.put("comparedWithShaclSail", compared);
        String pos = mode.equals("valid") ? "oursReject" : "newViolation";
        res.put("ssReject_" + pos, conf[1][1]);
        res.put("ssReject_no" + pos.substring(0, 1).toUpperCase() + pos.substring(1), conf[1][0]);
        res.put("ssAccept_" + pos, conf[0][1]);
        res.put("ssAccept_no" + pos.substring(0, 1).toUpperCase() + pos.substring(1), conf[0][0]);
        if (mode.equals("valid")) {
            res.put("disagreements", disagreements);
            res.put("firstDisagreement", firstDisagreement);
            res.put("measuredBatches", lat.size());
            res.put("oursRejected", oursRejected);
            Collections.sort(lat);
            if (!lat.isEmpty()) {
                res.put("p50_ms", lat.get(lat.size() / 2) / 1e6);
                res.put("p95_ms", lat.get((int) Math.min(lat.size() - 1, Math.round(lat.size() * 0.95))) / 1e6);
                res.put("p99_ms", lat.get((int) Math.min(lat.size() - 1, Math.round(lat.size() * 0.99))) / 1e6);
                res.put("mean_ms", lat.stream().mapToLong(x -> x).average().orElse(0) / 1e6);
                res.put("max_ms", lat.get(lat.size() - 1) / 1e6);
            }
        } else {
            res.put("ssReportsParsed_rejectedNoNew", rejNoNew);
            res.put("rejectedNoNew_allResultsPreexisting", rejNoNewAllPre);
            res.put("ssResults", ssRes);
            res.put("ssResultsNew", ssResNew);
            res.put("ssResultsPreexisting", ssResPre);
            res.put("ssResultsAbsentFromOurs", ssResAbsent);
            res.put("ssAbsentByComponent", absentByComp.toString());
            res.put("acceptedButNewByComponent", missedNewByComp.toString());
        }
        StringBuilder sb = new StringBuilder("{");
        for (var e : res.entrySet()) {
            if (sb.length() > 1) sb.append(',');
            Object v = e.getValue();
            sb.append('"').append(e.getKey()).append("\":").append(v instanceof String ? "\"" + v + "\"" : v instanceof Double x ? String.format(Locale.ROOT, "%.4f", x) : String.valueOf(v));
        }
        String line = sb.append('}').toString();
        System.out.println(line);
        Files.writeString(Path.of(a.get("out")), line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    static String comp(String key) {
        var mm = java.util.regex.Pattern.compile("http://www.w3.org/ns/shacl#(\\w+ConstraintComponent)").matcher(key);
        return mm.find() ? "sh:" + mm.group(1) : "?";
    }
}
