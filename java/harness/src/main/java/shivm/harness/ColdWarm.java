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
 * Cold vs warm latency of our method on the SAME first K batches of a stream, in one JVM:
 *   cold: fresh JVM, fresh maintainer, batches 0..K-1 (this is what the UpSHACL table's "Ours" column timed);
 *   JIT warm-up: a second maintainer on a fresh copy of the graph replays batches 0..W-1 (discarded);
 *   warm: a third maintainer on a fresh copy replays batches 0..K-1 again (same states, warm JIT).
 * Times are the maintainer's own nsTotal per batch (as UpshaclCompare and Bench).
 * Usage: ColdWarm --data D1[,D2] --shapes F --stream P [--k 10] [--warm 1000] [--label L] --out F
 */
public final class ColdWarm {
    public static void main(String[] args) throws Exception {
        Map<String, String> a = new HashMap<>();
        for (int i = 0; i < args.length; i += 2) a.put(args[i].substring(2), args[i + 1]);
        int k = Integer.parseInt(a.getOrDefault("k", "10")), w = Integer.parseInt(a.getOrDefault("warm", "1000"));
        Dict d = new Dict();
        Graph g0 = new Graph();
        for (String f : a.get("data").split(",")) Loader.load(Path.of(f), d, g0);
        Patch p = Patch.read(Path.of(a.get("stream")));
        for (Triple t : p.prelude.deletes()) { int[] x = DiffTest.enc(d, t); g0.remove(x[0], x[1], x[2]); }
        ShapesModel m = ShapesModel.parse(RDFParser.source(Path.of(a.get("shapes"))).toGraph(), d);
        w = Math.min(w, p.batches.size());
        List<List<int[]>> dels = new ArrayList<>(), inss = new ArrayList<>();
        for (int i = 0; i < Math.max(k, w); i++) {
            List<int[]> de = new ArrayList<>(), in = new ArrayList<>();
            for (Triple t : p.batches.get(i).deletes()) de.add(DiffTest.enc(d, t));
            for (Triple t : p.batches.get(i).inserts()) in.add(DiffTest.enc(d, t));
            dels.add(de); inss.add(in);
        }
        double[] cold = new double[k], warm = new double[k];
        long t0 = System.nanoTime();
        Maintainer m1 = new Maintainer(g0.copy(), d, m, new Maintainer.Options());
        m1.initialize();
        double initCold = (System.nanoTime() - t0) / 1e6;
        for (int i = 0; i < k; i++) cold[i] = m1.apply(dels.get(i), inss.get(i)).nsTotal / 1e6;
        m1 = null;
        Maintainer m2 = new Maintainer(g0.copy(), d, m, new Maintainer.Options());
        m2.initialize();
        for (int i = 0; i < w; i++) m2.apply(dels.get(i), inss.get(i));
        m2 = null;
        System.gc();
        t0 = System.nanoTime();
        Maintainer m3 = new Maintainer(g0.copy(), d, m, new Maintainer.Options());
        m3.initialize();
        double initWarm = (System.nanoTime() - t0) / 1e6;
        for (int i = 0; i < k; i++) warm[i] = m3.apply(dels.get(i), inss.get(i)).nsTotal / 1e6;
        String line = String.format(Locale.ROOT, "{\"label\":\"%s\",\"k\":%d,\"warmupBatches\":%d,\"init_cold_ms\":%.1f,\"init_warm_ms\":%.1f,\"cold_median_ms\":%.4f,\"warm_median_ms\":%.4f,\"cold_first_ms\":%.4f,\"warm_first_ms\":%.4f,\"cold_ms\":%s,\"warm_ms\":%s}",
                a.getOrDefault("label", ""), k, w, initCold, initWarm, median(cold), median(warm), cold[0], warm[0], fmt(cold), fmt(warm));
        System.out.println(line);
        Files.writeString(Path.of(a.get("out")), line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    static double median(double[] x) { double[] y = x.clone(); Arrays.sort(y); return y.length % 2 == 1 ? y[y.length / 2] : (y[y.length / 2 - 1] + y[y.length / 2]) / 2; }

    static String fmt(double[] x) { StringBuilder sb = new StringBuilder("["); for (double v : x) sb.append(sb.length() > 1 ? "," : "").append(String.format(Locale.ROOT, "%.4f", v)); return sb.append(']').toString(); }
}
