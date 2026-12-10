package shivm.harness;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.system.StreamRDFBase;
import org.apache.jena.shacl.ShaclValidator;
import org.apache.jena.shacl.Shapes;
import org.apache.jena.shacl.ValidationReport;
import org.apache.jena.sparql.graph.GraphFactory;
import shivm.eval.FullValidator;
import shivm.io.Loader;
import shivm.ivm.Maintainer;
import shivm.ivm.UpdateStats;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.shapes.ShapesModel;

/**
 * Replays an update stream against one system and reports per-batch latency.
 * Systems: shivm, shivm-nocache, full-ours (our engine, recomputation), jena-full (Apache Jena SHACL).
 * Usage: Bench --system S --shapes F --stream P --data D1[,D2] [--warmup N] [--max-batches N] [--check] [--label L] [--out file]
 */
public final class Bench {
    public static void main(String[] args) throws Exception {
        Map<String, String> a = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--check")) a.put("check", "true");
            else a.put(args[i].substring(2), args[++i]);
        }
        String system = a.get("system");
        int warmup = Integer.parseInt(a.getOrDefault("warmup", "5"));
        int maxBatches = Integer.parseInt(a.getOrDefault("max-batches", "1000000"));
        Patch patch = Patch.read(Path.of(a.get("stream")));
        org.apache.jena.graph.Graph shapesGraph = RDFParser.source(Path.of(a.get("shapes"))).toGraph();
        String[] data = a.get("data").split(",");
        List<Long> lat = new ArrayList<>();
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("system", system);
        res.put("label", a.getOrDefault("label", ""));
        long covers = 0, evals = 0, configs = 0, effective = 0, changed = 0, fallbacks = 0, recomputedShapes = 0;
        List<long[]> perBatch = new ArrayList<>();   // our method: latency, cover, changed, configs, nsDelta, nsRefresh, nsTop, added, removed, refreshes, subclass edits, type edits
        int nb = Math.min(patch.batches.size(), maxBatches + warmup);

        if (system.startsWith("shivm") || system.equals("full-ours") || system.equals("filter-full")) {
            memory(res, "base");   // stream and shapes already parsed; the deltas below isolate graph and maintainer state
            Dict d = new Dict();
            Graph g = new Graph();
            long tl = System.nanoTime();
            for (String f : data) Loader.load(Path.of(f), d, g);
            for (Triple t : patch.prelude.deletes()) g.remove(id(d, t.getSubject()), id(d, t.getPredicate()), id(d, t.getObject()));
            res.put("load_s", (System.nanoTime() - tl) / 1e9);
            res.put("triples", g.size());
            res.put("dictTerms", d.size());
            memory(res, "afterLoad");
            ShapesModel m = ShapesModel.parse(shapesGraph, d);
            res.put("topShapes", m.top.size());
            res.put("ivmTopShapes", m.top.stream().filter(s -> s.unsupported == null).count());
            if (system.equals("full-ours") || system.equals("filter-full")) {
                // filter-full: recompute only when the batch touches a predicate that some shape depends on
                // (paths, rdf:type/rdfs:subClassOf for class constraints and class targets, pair predicates,
                // target predicates); closed shapes depend on every predicate.
                boolean filter = system.equals("filter-full");
                it.unimi.dsi.fastutil.ints.IntOpenHashSet rel = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();
                boolean any = false;
                int TYPE = d.intern(RDF_TYPE), SUB = d.intern(SUBCLASS_OF);
                for (shivm.shapes.Shape s : m.shapes) {
                    if (s.nfa != null) rel.addAll(s.nfa.preds);
                    for (shivm.shapes.Component c : s.components) {
                        if (c instanceof shivm.shapes.Component.ClassC) { rel.add(TYPE); rel.add(SUB); }
                        else if (c instanceof shivm.shapes.Component.PairC pc) rel.add(pc.p());
                        else if (c instanceof shivm.shapes.Component.ClosedC) any = true;
                    }
                    for (shivm.shapes.Target t : s.targets) {
                        if (t instanceof shivm.shapes.Target.ClassT) { rel.add(TYPE); rel.add(SUB); }
                        else if (t instanceof shivm.shapes.Target.SubjectsOfT so) rel.add(so.p());
                        else if (t instanceof shivm.shapes.Target.ObjectsOfT oo) rel.add(oo.p());
                    }
                }
                long t0 = System.nanoTime();
                var rep = FullValidator.validate(g, d, m);
                res.put("init_ms", (System.nanoTime() - t0) / 1e6);
                res.put("initialResults", rep.values().intStream().sum());
                long recomputed = 0;
                for (int b = 0; b < nb; b++) {
                    Patch.Batch batch = patch.batches.get(b);
                    long t1 = System.nanoTime();
                    boolean touched = !filter || any;
                    for (Triple t : batch.deletes()) { int pp = d.intern(t.getPredicate()); touched |= rel.contains(pp); g.remove(d.intern(t.getSubject()), pp, d.intern(t.getObject())); }
                    for (Triple t : batch.inserts()) { int pp = d.intern(t.getPredicate()); touched |= rel.contains(pp); g.add(d.intern(t.getSubject()), pp, d.intern(t.getObject())); }
                    if (touched) rep = FullValidator.validate(g, d, m);
                    if (b >= warmup) { lat.add(System.nanoTime() - t1); if (touched) recomputed++; }
                }
                res.put("finalResults", rep.values().intStream().sum());
                if (filter) res.put("fracRecomputed", lat.isEmpty() ? 0.0 : (double) recomputed / lat.size());
            } else {
                Maintainer.Options o = new Maintainer.Options();
                // shivm: our method (router COST, no conformance caches); shivm-norouter / shivm-nocache: owner replacement
                // for every touched shape (router NEVER); shivm-cache: legacy variant with conformance caches.
                o.conformanceCache = system.equals("shivm-cache");
                o.router = system.equals("shivm") || system.equals("shivm-pshape-router") ? Maintainer.Router.COST : Maintainer.Router.NEVER;
                if (a.containsKey("router")) o.router = Maintainer.Router.valueOf(a.get("router"));
                if (a.containsKey("ablate")) for (String x : a.get("ablate").split(",")) o.ablate.add(Maintainer.Ablation.valueOf(x));
                if (a.containsKey("cache-budget")) o.cacheBudget = Long.parseLong(a.get("cache-budget"));
                if (a.containsKey("fallback-delta")) o.fallbackDelta = Long.parseLong(a.get("fallback-delta"));
                int traceEvery = Integer.parseInt(a.getOrDefault("trace-every", "0"));
                int checkEvery = Integer.parseInt(a.getOrDefault("check-every", "0"));
                long checkedBatches = 0, checkMismatches = 0;
                long tStart = System.nanoTime();
                if (system.equals("shivm-shape")) o.granularity = Maintainer.Granularity.SHAPE;
                // shivm-onehop: unsound heuristic baseline that re-validates only the subjects and objects of changed triples
                if (system.equals("shivm-onehop")) o.granularity = Maintainer.Granularity.ONE_HOP;
                // shivm-pshape: owners split into a top node shape's own components and each sh:property child (router off)
                if (system.equals("shivm-pshape") || system.equals("shivm-pshape-router")) o.granularity = Maintainer.Granularity.PSHAPE;
                Maintainer mt = new Maintainer(g, d, m, o);
                StringBuilder rc = new StringBuilder();
                for (String k : new String[]{"router.ewma", "router.preExplore", "router.factor", "router.period", "router.seedRule", "router.coverRule"})
                    if (System.getProperty(k) != null) rc.append(k).append('=').append(System.getProperty(k)).append(';');
                if (rc.length() > 0) res.put("routerConf", rc.toString());
                if (!o.ablate.isEmpty()) res.put("ablate", o.ablate.toString());
                long t0 = System.nanoTime();
                mt.initialize();
                res.put("init_ms", (System.nanoTime() - t0) / 1e6);
                res.put("initialResults", mt.report().values().intStream().sum());
                memory(res, "afterInit");
                res.put("ownersAfterInit", mt.ownerCount());
                long partEvalsInit = mt.partEvals;
                res.put("cacheEntriesAfterInit", mt.cacheEntries());
                res.put("targetsAfterInit", mt.targetCount());
                for (int b = 0; b < nb; b++) {
                    Patch.Batch batch = patch.batches.get(b);
                    List<int[]> del = new ArrayList<>(), ins = new ArrayList<>();
                    long t1 = System.nanoTime();
                    for (Triple t : batch.deletes()) del.add(new int[]{d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject())});
                    for (Triple t : batch.inserts()) ins.add(new int[]{d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject())});
                    UpdateStats st = mt.apply(del, ins);
                    long t2 = System.nanoTime();
                    if (traceEvery > 0 && (b + 1) % traceEvery == 0) {
                        Runtime rt = Runtime.getRuntime();
                        String traceLine = String.format(Locale.ROOT, "{\"trace\":\"%s\",\"system\":\"%s\",\"batch\":%d,\"cacheEntries\":%d,\"owners\":%d,\"results\":%d,\"targets\":%d,\"droppedCaches\":%d,\"heapUsedMB\":%d,\"elapsed_s\":%.3f}",
                                a.getOrDefault("label", ""), system, b + 1, mt.cacheEntries(), mt.ownerCount(), mt.report().values().intStream().sum(),
                                mt.targetCount(), mt.droppedCaches, (rt.totalMemory() - rt.freeMemory()) >> 20, (System.nanoTime() - tStart) / 1e9);
                        if (a.containsKey("trace-out")) Files.writeString(Path.of(a.get("trace-out")), traceLine + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    }
                    if (checkEvery > 0 && (b + 1) % checkEvery == 0) {   // per-batch exactness check (untimed; use in check-only runs)
                        checkedBatches++;
                        if (!Reports.sameReport(mt.report(), FullValidator.validate(g, d, m))) checkMismatches++;
                    }
                    if (b >= warmup) {
                        lat.add(t2 - t1);
                        if (st.fallback) fallbacks++;
                        recomputedShapes += st.recomputedShapes;
                        covers += st.cover; evals += st.ownerEvals; configs += st.configs; effective += st.effective; changed += st.changedOwners;
                        perBatch.add(new long[]{t2 - t1, st.cover, st.changedOwners, st.configs, st.nsDelta, st.nsRefresh, st.nsTop,
                                st.resultsAdded, st.resultsRemoved, st.cacheRefreshes, countPred(batch, SUBCLASS_OF), countPred(batch, RDF_TYPE), st.nsCover});
                    }
                }
                if (checkEvery > 0) { res.put("checkedBatches", checkedBatches); res.put("checkMismatches", checkMismatches); }
                res.put("partEvals", mt.partEvals - partEvalsInit);
                res.put("finalResults", mt.report().values().intStream().sum());
                res.put("targets", mt.targetCount());
                res.put("owners", mt.ownerCount());
                res.put("cacheEntries", mt.cacheEntries());
                if (a.containsKey("check")) {
                    long t3 = System.nanoTime();
                    var full = FullValidator.validate(g, d, m);
                    var mine = mt.report();
                    boolean same = Reports.sameReport(mine, full);
                    res.put("checkEqualsFull", same);
                    long missing = 0, extra = 0;   // result multiset difference against full validation
                    for (var e : full.object2IntEntrySet()) missing += Math.max(0, e.getIntValue() - mine.getInt(e.getKey()));
                    for (var e : mine.object2IntEntrySet()) extra += Math.max(0, e.getIntValue() - full.getInt(e.getKey()));
                    res.put("checkMissing", missing);
                    res.put("checkExtra", extra);
                    res.put("checkFullResults", full.values().intStream().sum());
                    res.put("check_ms", (System.nanoTime() - t3) / 1e6);
                }
            }
        } else if (system.equals("hybrid")) {
            // ShIVM maintains the IVM-routed shapes; Jena SHACL revalidates the delegated shapes (--delegated-shapes) after each batch.
            Dict d = new Dict();
            Graph g = new Graph();
            org.apache.jena.graph.Graph jg = GraphFactory.createDefaultGraph();
            for (String f : data) RDFParser.source(Path.of(f)).parse(new StreamRDFBase() { @Override public void triple(Triple t) { jg.add(t); g.add(d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject())); } });
            for (Triple t : patch.prelude.deletes()) { jg.delete(t); g.remove(id(d, t.getSubject()), id(d, t.getPredicate()), id(d, t.getObject())); }
            ShapesModel m = ShapesModel.parse(shapesGraph, d);
            org.apache.jena.graph.Graph delegatedGraph = RDFParser.source(Path.of(a.get("delegated-shapes"))).toGraph();
            Shapes delegated = Shapes.parse(delegatedGraph);
            boolean useFilter = a.containsKey("delegate-filter");
            res.put("delegateFilter", useFilter);
            long revalidated = 0;
            res.put("triples", g.size());
            res.put("topShapes", m.top.size());
            res.put("ivmTopShapes", m.top.stream().filter(s -> s.unsupported == null).count());
            Maintainer mt = new Maintainer(g, d, m, new Maintainer.Options());
            long t0 = System.nanoTime();
            mt.initialize();
            ValidationReport dr = useFilter ? null : ShaclValidator.get().validate(delegated, jg);
            // with the filter: one part per delegated root, each with its own read set, revalidated only when touched
            List<Shapes> partShapes = new ArrayList<>();
            List<DelegateFilter> partFilters = new ArrayList<>();
            List<ValidationReport> partReports = new ArrayList<>();
            if (useFilter) {
                for (org.apache.jena.graph.Graph pg : DelegateFilter.splitByRoot(delegatedGraph)) {
                    Shapes ps = Shapes.parse(pg);
                    partShapes.add(ps);
                    partFilters.add(new DelegateFilter(pg));
                    partReports.add(ShaclValidator.get().validate(ps, jg));
                }
                long giveUps = partFilters.stream().filter(f -> f.matchesAll).count();
                res.put("delegateParts", partShapes.size());
                res.put("delegatePartsAlwaysRevalidated", giveUps);
            }
            res.put("init_ms", (System.nanoTime() - t0) / 1e6);
            long partRuns = 0;
            List<Long> ivm = new ArrayList<>(), del = new ArrayList<>();
            for (int b = 0; b < nb; b++) {
                Patch.Batch batch = patch.batches.get(b);
                long t1 = System.nanoTime();
                List<int[]> dl = new ArrayList<>(), il = new ArrayList<>();
                for (Triple t : batch.deletes()) dl.add(new int[]{d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject())});
                for (Triple t : batch.inserts()) il.add(new int[]{d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject())});
                mt.apply(dl, il);
                long t2 = System.nanoTime();
                for (Triple t : batch.deletes()) jg.delete(t);
                for (Triple t : batch.inserts()) jg.add(t);
                boolean rerun;
                if (!useFilter) { rerun = true; dr = ShaclValidator.get().validate(delegated, jg); }
                else {
                    rerun = false;
                    for (int pi = 0; pi < partShapes.size(); pi++)
                        if (partFilters.get(pi).relevant(batch.deletes(), batch.inserts())) {
                            partReports.set(pi, ShaclValidator.get().validate(partShapes.get(pi), jg));
                            rerun = true;
                            if (b >= warmup) partRuns++;
                        }
                }
                long t3 = System.nanoTime();
                if (b >= warmup) { lat.add(t3 - t1); ivm.add(t2 - t1); del.add(t3 - t2); if (rerun) revalidated++; }
            }
            Collections.sort(ivm);
            Collections.sort(del);
            res.put("fracDelegateRevalidated", ivm.isEmpty() ? 0.0 : (double) revalidated / ivm.size());
            if (!ivm.isEmpty()) { res.put("mean_delegate_ms", del.stream().mapToLong(x -> x).average().orElse(0) / 1e6); res.put("mean_ivm_ms", ivm.stream().mapToLong(x -> x).average().orElse(0) / 1e6); }
            if (!ivm.isEmpty()) { res.put("p50_ivm_ms", ivm.get(ivm.size() / 2) / 1e6); res.put("p50_delegate_ms", del.get(del.size() / 2) / 1e6); }
            int delegatedResults = 0;
            Map<String, Integer> delegatedKeys = new HashMap<>();
            if (useFilter) for (ValidationReport pr : partReports) { delegatedResults += pr.getEntries().size(); entryKeys(pr).forEach((k, v) -> delegatedKeys.merge(k, v, Integer::sum)); }
            else { delegatedResults = dr.getEntries().size(); delegatedKeys.putAll(entryKeys(dr)); }
            if (useFilter && !ivm.isEmpty()) res.put("meanPartsRevalidated", (double) partRuns / ivm.size());
            res.put("finalResults", mt.report().values().intStream().sum() + delegatedResults);
            if (a.containsKey("check")) {
                // the filtered delegated report must equal a fresh revalidation of the final graph
                ValidationReport fresh = ShaclValidator.get().validate(delegated, jg);
                res.put("checkDelegatedEqualsFresh", delegatedKeys.equals(entryKeys(fresh)));
                res.put("checkEqualsFull", Reports.sameReport(mt.report(), FullValidator.validate(g, d, m)));
            }
        } else if (system.equals("jena-full")) {
            org.apache.jena.graph.Graph g = GraphFactory.createDefaultGraph();
            long tl = System.nanoTime();
            for (String f : data) RDFParser.source(Path.of(f)).parse(new StreamRDFBase() { @Override public void triple(Triple t) { g.add(t); } });
            for (Triple t : patch.prelude.deletes()) g.delete(t);
            res.put("load_s", (System.nanoTime() - tl) / 1e9);
            res.put("triples", g.size());
            Shapes shapes = Shapes.parse(shapesGraph);
            long t0 = System.nanoTime();
            ValidationReport rep = ShaclValidator.get().validate(shapes, g);
            res.put("init_ms", (System.nanoTime() - t0) / 1e6);
            res.put("initialResults", rep.getEntries().size());
            memory(res, "afterInit");
            for (int b = 0; b < nb; b++) {
                Patch.Batch batch = patch.batches.get(b);
                long t1 = System.nanoTime();
                for (Triple t : batch.deletes()) g.delete(t);
                for (Triple t : batch.inserts()) g.add(t);
                rep = ShaclValidator.get().validate(shapes, g);
                if (b >= warmup) lat.add(System.nanoTime() - t1);
            }
            res.put("finalResults", rep.getEntries().size());
        } else throw new IllegalArgumentException("unknown system " + system);

        if (a.containsKey("perbatch-out") && !perBatch.isEmpty()) {   // latency_ns, cover, changed, subclassEdits, typeEdits per measured batch
            StringBuilder sb = new StringBuilder("{\"label\":\"" + a.getOrDefault("label", "") + "\",\"system\":\"" + system + "\",\"rows\":[");
            for (int i = 0; i < perBatch.size(); i++) { long[] r = perBatch.get(i); sb.append(i == 0 ? "" : ",").append("[").append(r[0]).append(",").append(r[1]).append(",").append(r[2]).append(",").append(r[10]).append(",").append(r[11]).append("]"); }
            Files.writeString(Path.of(a.get("perbatch-out")), sb.append("]}\n").toString(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        if (a.containsKey("lat-out")) {   // raw per-batch latencies in stream order (for CDFs)
            StringBuilder sb = new StringBuilder("{\"label\":\"" + a.getOrDefault("label", "") + "\",\"system\":\"" + system + "\",\"lat_us\":[");
            for (int i = 0; i < lat.size(); i++) { if (i > 0) sb.append(','); sb.append(String.format(Locale.ROOT, "%.2f", lat.get(i) / 1e3)); }
            Files.writeString(Path.of(a.get("lat-out")), sb.append("]}\n").toString(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        Collections.sort(lat);
        res.put("measuredBatches", lat.size());
        if (!lat.isEmpty()) {
            res.put("p50_ms", lat.get(lat.size() / 2) / 1e6);
            res.put("p95_ms", lat.get((int) Math.min(lat.size() - 1, Math.round(lat.size() * 0.95))) / 1e6);
            res.put("p99_ms", lat.get((int) Math.min(lat.size() - 1, Math.round(lat.size() * 0.99))) / 1e6);
            res.put("mean_ms", lat.stream().mapToLong(x -> x).average().orElse(0) / 1e6);
            res.put("max_ms", lat.get(lat.size() - 1) / 1e6);
        }
        if (system.startsWith("shivm") && !lat.isEmpty()) {
            res.put("meanEffective", (double) effective / lat.size());
            res.put("fallbackBatches", fallbacks);
            res.put("meanRecomputedShapes", lat.isEmpty() ? 0.0 : recomputedShapes / (double) lat.size());
            res.put("meanCover", (double) covers / lat.size());
            res.put("meanChangedOwners", (double) changed / lat.size());
            res.put("coverPrecision", covers == 0 ? 1.0 : (double) changed / covers);
            res.put("meanOwnerEvals", (double) evals / lat.size());
            res.put("meanConfigs", (double) configs / lat.size());
            perBatchSummary(res, perBatch);
        }
        memory(res, "end");
        StringBuilder sb = new StringBuilder("{");
        for (var e : res.entrySet()) {
            if (sb.length() > 1) sb.append(',');
            sb.append('"').append(e.getKey()).append("\":");
            Object v = e.getValue();
            sb.append(v instanceof String ? "\"" + v + "\"" : v instanceof Double dv ? String.format(Locale.ROOT, "%.4f", dv) : String.valueOf(v));
        }
        String line = sb.append('}').toString();
        System.out.println(line);
        if (a.containsKey("out")) Files.writeString(Path.of(a.get("out")), line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    static final org.apache.jena.graph.Node SUBCLASS_OF = org.apache.jena.graph.NodeFactory.createURI("http://www.w3.org/2000/01/rdf-schema#subClassOf");
    static final org.apache.jena.graph.Node RDF_TYPE = org.apache.jena.graph.NodeFactory.createURI("http://www.w3.org/1999/02/22-rdf-syntax-ns#type");

    static long countPred(Patch.Batch b, org.apache.jena.graph.Node p) {
        long n = 0;
        for (Triple t : b.deletes()) if (t.getPredicate().equals(p)) n++;
        for (Triple t : b.inserts()) if (t.getPredicate().equals(p)) n++;
        return n;
    }

    static double pctl(List<Long> sorted, double q) {
        return sorted.isEmpty() ? 0 : sorted.get((int) Math.min(sorted.size() - 1, Math.round(sorted.size() * q)));
    }

    /** Distributional statistics of our method: latency conditional on an empty / non-empty cover, cover-size quantiles, time split, report deltas. */
    static void perBatchSummary(Map<String, Object> res, List<long[]> pb) {
        if (pb.isEmpty()) return;
        List<Long> ne = new ArrayList<>(), em = new ArrayList<>(), cov = new ArrayList<>();
        double sDelta = 0, sRefresh = 0, sTop = 0, sAdd = 0, sRem = 0, sRefreshes = 0, sSub = 0, sType = 0, sCover = 0, total = 0;
        for (long[] x : pb) {
            (x[1] > 0 ? ne : em).add(x[0]);
            cov.add(x[1]);
            total += x[0]; sDelta += x[4]; sRefresh += x[5]; sTop += x[6]; sAdd += x[7]; sRem += x[8]; sRefreshes += x[9]; sSub += x[10]; sType += x[11]; sCover += x[12];
        }
        Collections.sort(ne); Collections.sort(em); Collections.sort(cov);
        int n = pb.size();
        res.put("fracNonEmptyCover", (double) ne.size() / n);
        if (!ne.isEmpty()) {
            res.put("p50_nonEmpty_ms", pctl(ne, 0.5) / 1e6);
            res.put("p99_nonEmpty_ms", pctl(ne, 0.99) / 1e6);
            res.put("mean_nonEmpty_ms", ne.stream().mapToLong(v -> v).average().orElse(0) / 1e6);
        }
        if (!em.isEmpty()) res.put("p50_emptyCover_ms", pctl(em, 0.5) / 1e6);
        res.put("cover_p50", pctl(cov, 0.5));
        res.put("cover_p99", pctl(cov, 0.99));
        res.put("cover_max", (double) cov.get(cov.size() - 1));
        res.put("total_ms", total / 1e6);
        res.put("meanSplitApplyDelta_ms", sDelta / n / 1e6);
        res.put("meanSplitCacheRefresh_ms", sRefresh / n / 1e6);
        res.put("meanSplitCoverEval_ms", sTop / n / 1e6);
        res.put("meanSplitCoverSearch_ms", sCover / n / 1e6);
        res.put("meanSplitOwnerEval_ms", (sTop - sCover) / n / 1e6);
        res.put("meanResultsAdded", sAdd / n);
        res.put("meanResultsRemoved", sRem / n);
        res.put("meanCacheRefreshes", sRefreshes / n);
        res.put("subclassEdits", sSub);
        res.put("typeEdits", sType);
    }

    static int id(Dict d, org.apache.jena.graph.Node n) {
        int i = d.lookup(n);
        return i < 0 ? d.intern(n) : i;
    }

    static void memory(Map<String, Object> res, String tag) {
        // Three full collections, then the heap occupancy right after the last one (sum over heap pools of the
        // collection usage), so that allocations after the collection and uncollected young objects do not count.
        for (int k = 0; k < 3; k++) System.gc();
        Runtime rt = Runtime.getRuntime();
        res.put("heapMBraw_" + tag, (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024));
        long used = 0;
        for (java.lang.management.MemoryPoolMXBean p : java.lang.management.ManagementFactory.getMemoryPoolMXBeans())
            if (p.getType() == java.lang.management.MemoryType.HEAP && p.getCollectionUsage() != null) used += p.getCollectionUsage().getUsed();
        res.put("heapMB_" + tag, used / (1024 * 1024));
        try {
            for (String l : Files.readAllLines(Path.of("/proc/self/status")))
                if (l.startsWith("VmHWM")) res.put("peakRssMB_" + tag, Long.parseLong(l.replaceAll("\\D", "")) / 1024);
        } catch (Exception e) { /* not on Linux */ }
    }

    static Map<String, Integer> entryKeys(ValidationReport r) {
        Map<String, Integer> m = new HashMap<>();
        for (var e : r.getEntries()) {
            String k = e.focusNode() + "|" + e.resultPath() + "|" + (e.value() == null || e.value().isBlank() ? "" : e.value()) + "|"
                    + (e.source() == null || e.source().isBlank() ? "_" : e.source()) + "|" + e.sourceConstraintComponent();
            m.merge(k, 1, Integer::sum);
        }
        return m;
    }
}
