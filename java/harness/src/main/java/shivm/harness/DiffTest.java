package shivm.harness;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import shivm.eval.FullValidator;
import shivm.ivm.Maintainer;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.shapes.Shape;
import shivm.shapes.ShapesModel;

/**
 * Randomized differential testing: after initialization and after every update the
 * maintained report must equal recomputation from scratch (multiset equality).
 * Usage: DiffTest seeds steps [cache|nocache] [firstSeed]
 */
public final class DiffTest {
    public static void main(String[] args) {
        int seeds = Integer.parseInt(args[0]);
        int steps = Integer.parseInt(args[1]);
        boolean cache = args.length < 3 || !args[2].startsWith("nocache");
        java.util.EnumSet<Maintainer.Ablation> ablate = java.util.EnumSet.noneOf(Maintainer.Ablation.class);
        if (args.length > 2 && args[2].contains(":")) for (String a : args[2].substring(args[2].indexOf(':') + 1).split(",")) ablate.add(Maintainer.Ablation.valueOf(a));
        boolean quiet = !ablate.isEmpty() || (args.length > 2 && args[2].startsWith("gran="));
        long first = args.length > 3 ? Long.parseLong(args[3]) : 1;
        long certified = 0, certRejected = 0;
        long checks = 0, mismatches = 0, skipped = 0, effectiveUpdates = 0, coverSum = 0, nonEmptyReports = 0;
        int[] kinds = new int[shivm.shapes.Component.Kind.values().length];
        for (long seed = first; seed < first + seeds; seed++) {
            RandomWorld w = new RandomWorld(seed, 8, 4, 4, 2);
            var sg = w.randomShapes(1 + w.r.nextInt(4), 1 + w.r.nextInt(3));
            Dict d = new Dict();
            Graph g = new Graph();
            Set<Triple> cur = new LinkedHashSet<>(w.randomGraph(10 + w.r.nextInt(30)));
            for (Triple t : cur) g.add(d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject()));
            ShapesModel m = ShapesModel.parse(sg, d);
            boolean bad = false;
            for (Shape s : m.shapes) if (s.unsupported != null) { bad = true; break; }
            if (bad) { skipped++; continue; }
            Maintainer.Options o = new Maintainer.Options();
            o.conformanceCache = cache;
            if (System.getProperty("cacheBudget") != null) o.cacheBudget = Long.parseLong(System.getProperty("cacheBudget"));
            if (System.getProperty("fallbackDelta") != null) o.fallbackDelta = Long.parseLong(System.getProperty("fallbackDelta"));
            if (System.getProperty("router") != null) { o.router = Maintainer.Router.valueOf(System.getProperty("router")); o.routerSeed = seed; }
            o.ablate = ablate;
            if (args.length > 2 && args[2].startsWith("gran=")) o.granularity = Maintainer.Granularity.valueOf(args[2].substring(5));
            if (!"0".equals(System.getProperty("cert"))) {
                // deployment path: verify the certificate bytes and bind the maintainer to them
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                RDFDataMgr.write(bo, sg, Lang.TURTLE);
                byte[] raw = bo.toByteArray();
                try { o.binding = Certify.deploy(m, raw, Lang.TURTLE, "http://ex.org/world/" + seed); certified++; }
                catch (Certify.Rejected e) { certRejected++; System.out.println("CERT REJECTED seed=" + seed + " " + e.outcome.reasons()); }
            }
            Maintainer mt = new Maintainer(g, d, m, o);
            mt.initialize();
            checks++;
            if (!Reports.sameReport(mt.report(), FullValidator.validate(g, d, m))) {
                mismatches++;
                if (!quiet) dump(seed, -1, sg, cur, null, mt, d, m);
                continue;
            }
            for (int step = 0; step < steps; step++) {
                List<Triple>[] u = w.randomUpdate(new ArrayList<>(cur), 5);
                List<int[]> del = new ArrayList<>(), ins = new ArrayList<>();
                for (Triple t : u[0]) del.add(enc(d, t));
                for (Triple t : u[1]) ins.add(enc(d, t));
                var st = mt.apply(del, ins);
                for (Triple t : u[0]) cur.remove(t);
                cur.addAll(u[1]);
                if (st.effective > 0) effectiveUpdates++;
                coverSum += st.cover;
                checks++;
                var full = FullValidator.validate(g, d, m);
                if (!full.isEmpty()) nonEmptyReports++;
                if (!Reports.sameReport(mt.report(), full)) {
                    mismatches++;
                    if (!quiet) dump(seed, step, sg, cur, u, mt, d, m);
                    break;
                }
            }
            for (Shape s : m.shapes) for (var c : s.components) kinds[kindOf(c)]++;
        }
        System.out.printf("diff-test ablate=%s cache=%s seeds=%d checks=%d mismatches=%d skipped=%d effectiveUpdates=%d nonEmptyReports=%d meanCover=%.2f%n",
                ablate, cache, seeds, checks, mismatches, skipped, effectiveUpdates, nonEmptyReports, (double) coverSum / Math.max(1, checks - seeds));
        System.out.printf("certificates: verified-and-bound=%d rejected=%d%n", certified, certRejected);
        StringBuilder sb = new StringBuilder("component instances generated:");
        for (var k : shivm.shapes.Component.Kind.values()) sb.append(' ').append(k.name()).append('=').append(kinds[k.ordinal()]);
        System.out.println(sb);
    }

    static int kindOf(shivm.shapes.Component c) {
        return switch (c) {
            case shivm.shapes.Component.ClassC x -> 0;
            case shivm.shapes.Component.DatatypeC x -> 1;
            case shivm.shapes.Component.NodeKindC x -> 2;
            case shivm.shapes.Component.MinCountC x -> 3;
            case shivm.shapes.Component.MaxCountC x -> 4;
            case shivm.shapes.Component.RangeC x -> x.kind().ordinal();
            case shivm.shapes.Component.MinLengthC x -> 9;
            case shivm.shapes.Component.MaxLengthC x -> 10;
            case shivm.shapes.Component.PatternC x -> 11;
            case shivm.shapes.Component.LanguageInC x -> 12;
            case shivm.shapes.Component.UniqueLangC x -> 13;
            case shivm.shapes.Component.PairC x -> x.kind().ordinal();
            case shivm.shapes.Component.NotC x -> 18;
            case shivm.shapes.Component.AndC x -> 19;
            case shivm.shapes.Component.OrC x -> 20;
            case shivm.shapes.Component.XoneC x -> 21;
            case shivm.shapes.Component.NodeC x -> 22;
            case shivm.shapes.Component.QualifiedC x -> x.max() >= 0 ? 24 : 23;
            case shivm.shapes.Component.ClosedC x -> 25;
            case shivm.shapes.Component.HasValueC x -> 26;
            case shivm.shapes.Component.InC x -> 27;
        };
    }

    static int[] enc(Dict d, Triple t) {
        return new int[]{d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject())};
    }

    static void dump(long seed, int step, org.apache.jena.graph.Graph sg, Set<Triple> cur, List<Triple>[] u, Maintainer mt, Dict d, ShapesModel m) {
        System.out.println("=== MISMATCH seed=" + seed + " step=" + step);
        RDFDataMgr.write(System.out, sg, Lang.TURTLE);
        System.out.println("--- data after update");
        for (Triple t : cur) System.out.println(t);
        if (u != null) { System.out.println("--- delete " + u[0]); System.out.println("--- insert " + u[1]); }
        var full = FullValidator.validate(mt.g, d, m);
        for (String x : Reports.diff(Reports.toStrings(full, d, m, false, true), Reports.toStrings(mt.report(), d, m, false, true)))
            System.out.println("    " + x);
    }
}
