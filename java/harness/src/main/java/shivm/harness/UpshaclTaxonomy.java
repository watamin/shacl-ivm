package shivm.harness;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.RDFParser;
import shivm.io.Loader;
import shivm.ivm.Maintainer;
import shivm.ivm.UpdateStats;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.shapes.ShapesModel;

/**
 * Cause taxonomy of UpSHACL's missed and spurious results (v15). Result keys are
 * focus|path|component|value (as UpshaclCompare). Per batch i:
 *   NEW = after - before and RESOLVED = before - after (exact, our maintained report);
 *   U   = UpSHACL's report (pySHACL 0.30.1 on the reduced graph, report-b<i>.ttl);
 *   F   = pySHACL 0.30.1 on the complete graph after the batch (fullreport-b<i>.ttl, same engine);
 *   A   = focus nodes of UpSHACL's affected (node, shape) pairs (affected-b<i>.json).
 * Missed m in NEW - U:
 *   engine           m not in F (the engine would not report it on the full graph either);
 *   notRevalidated   focus(m) not in A, split into
 *                    -ref    shape-based component (sh:node, qualified*, sh:not/and/or/xone): conformance of
 *                            another node to a referenced shape changed,
 *                    -direct focus(m) is the subject or object of a changed triple,
 *                    -path   otherwise (value reached over a longer path, class membership, ...);
 *   revalidated      focus(m) in A but the reduced graph lacks triples the result depends on.
 * Spurious s in U - after:
 *   engine           s in F (the engine reports it on the full graph; our evaluator does not);
 *   staleResolved    s in before (a violation the batch resolved, still reported from the reduced graph);
 *   reducedArtifact  otherwise (an artifact of validating the reduced graph), tallied by component.
 * Resolved r in RESOLVED: identified (focus in A and r not in U), stillReported (r in U), notRevalidated.
 * NEW is also split into reference-induced (shape-based component and focus not the subject of a changed
 * triple) and other, with UpSHACL's recall for each.
 * Usage: UpshaclTaxonomy g0 shapes stream K upshaclDir fullrefDir label out.jsonl [details.txt]
 */
public final class UpshaclTaxonomy {
    static final Set<String> SHAPE_BASED = Set.of("Node", "QualifiedMinCount", "QualifiedMaxCount", "Not", "And", "Or", "Xone", "Property");

    public static void main(String[] a) throws Exception {
        Dict d = new Dict();
        Graph g = new Graph();
        Loader.load(Path.of(a[0]), d, g);
        ShapesModel m = ShapesModel.parse(RDFParser.source(Path.of(a[1])).toGraph(), d);
        Patch p = Patch.read(Path.of(a[2]));
        int k = Integer.parseInt(a[3]);
        Path udir = Path.of(a[4]), fdir = Path.of(a[5]);
        String label = a[6];
        java.io.Writer det = a.length > 8 ? Files.newBufferedWriter(Path.of(a[8]), StandardOpenOption.CREATE, StandardOpenOption.APPEND) : null;
        Maintainer mt = new Maintainer(g, d, m, new Maintainer.Options());
        mt.initialize();
        for (int i = 0; i < k && i < p.batches.size(); i++) {
            Set<String> before = UpshaclCompare.keys(mt, d, m);
            Patch.Batch bt = p.batches.get(i);
            List<int[]> del = new ArrayList<>(), ins = new ArrayList<>();
            Set<String> deltaSubj = new HashSet<>(), deltaNodes = new HashSet<>();
            for (Triple t : bt.deletes()) { del.add(DiffTest.enc(d, t)); deltaSubj.add(UpshaclCompare.term(t.getSubject())); deltaNodes.add(UpshaclCompare.term(t.getSubject())); deltaNodes.add(UpshaclCompare.term(t.getObject())); }
            for (Triple t : bt.inserts()) { ins.add(DiffTest.enc(d, t)); deltaSubj.add(UpshaclCompare.term(t.getSubject())); deltaNodes.add(UpshaclCompare.term(t.getSubject())); deltaNodes.add(UpshaclCompare.term(t.getObject())); }
            UpdateStats st = mt.apply(del, ins);
            Set<String> after = UpshaclCompare.keys(mt, d, m);
            Set<String> nw = new HashSet<>(after); nw.removeAll(before);
            Set<String> gone = new HashSet<>(before); gone.removeAll(after);
            Path rep = udir.resolve("report-b" + i + ".ttl"), full = fdir.resolve("fullreport-b" + i + ".ttl"), aff = udir.resolve("affected-b" + i + ".json");
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("label", label);
            r.put("batch", i);
            if (!Files.exists(rep)) { r.put("missingUpshaclReport", true); emit(r, a[7]); continue; }
            Set<String> u = UpshaclCompare.reportKeys(RDFParser.source(rep).toGraph());
            Set<String> f = Files.exists(full) ? UpshaclCompare.reportKeys(RDFParser.source(full).toGraph()) : null;
            Set<String> af = new HashSet<>();
            if (Files.exists(aff)) {
                Matcher mm = Pattern.compile("\\[\"([^\"]*)\", \"([^\"]*)\"\\]").matcher(Files.readString(aff));
                while (mm.find()) af.add("<" + mm.group(1) + ">");
            }
            r.put("new", nw.size()); r.put("resolved", gone.size()); r.put("after", after.size());
            r.put("upshaclResults", u.size()); r.put("affectedFocusNodes", af.size());
            r.put("oursCover", st.cover); r.put("ours_ms", st.nsTotal / 1e6);
            Map<String, Integer> c = new TreeMap<>();
            for (String key : nw) {
                boolean ref = SHAPE_BASED.contains(comp(key)) && !deltaSubj.contains(focus(key));
                inc(c, ref ? "newRef" : "newOther");
                if (u.contains(key)) { inc(c, ref ? "foundRef" : "foundOther"); continue; }
                String cause;
                if (f != null && !f.contains(key)) cause = "missed_engine";
                else if (!af.contains(focus(key))) cause = SHAPE_BASED.contains(comp(key)) ? "missed_notRevalidated_ref" : deltaNodes.contains(focus(key)) ? "missed_notRevalidated_direct" : "missed_notRevalidated_path";
                else cause = "missed_revalidated_incompleteReducedGraph";
                inc(c, cause);
                inc(c, cause + "|" + comp(key));
                if (det != null) det.write(label + "\tb" + i + "\t" + cause + "\t" + key + "\n");
            }
            for (String key : u) {
                if (after.contains(key)) { inc(c, nw.contains(key) ? "reported_new" : "reported_preexisting"); continue; }
                String cause = f != null && f.contains(key) ? "spurious_engine" : before.contains(key) ? "spurious_staleResolved" : "spurious_reducedArtifact";
                inc(c, cause);
                inc(c, cause + "|" + comp(key));
                if (det != null && !cause.equals("spurious_reducedArtifact")) det.write(label + "\tb" + i + "\t" + cause + "\t" + key + "\n");
            }
            for (String key : gone) inc(c, u.contains(key) ? "resolved_stillReported" : af.contains(focus(key)) ? "resolved_identified" : "resolved_notRevalidated");
            if (f != null) {
                int fa = 0; for (String key : f) if (after.contains(key)) fa++;
                r.put("fullEngine_results", f.size()); r.put("fullEngine_common", fa);
                r.put("fullEngine_onlyEngine", f.size() - fa); r.put("fullEngine_onlyOurs", after.size() - fa);
            }
            r.putAll(c);
            emit(r, a[7]);
        }
        if (det != null) det.close();
    }

    static void inc(Map<String, Integer> c, String k) { c.merge(k, 1, Integer::sum); }

    static String focus(String key) { return key.substring(0, key.indexOf('|')); }

    static String comp(String key) {
        Matcher mm = Pattern.compile("http://www.w3.org/ns/shacl#(\\w+)ConstraintComponent").matcher(key);
        return mm.find() ? mm.group(1) : "?";
    }

    static void emit(Map<String, Object> r, String out) throws Exception {
        StringBuilder sb = new StringBuilder("{");
        for (var e : r.entrySet()) {
            if (sb.length() > 1) sb.append(',');
            Object v = e.getValue();
            sb.append('"').append(e.getKey()).append("\":").append(v instanceof String ? "\"" + v + "\"" : v instanceof Double x ? String.format(Locale.ROOT, "%.4f", x) : String.valueOf(v));
        }
        String line = sb.append('}').toString();
        System.out.println(line);
        Files.writeString(Path.of(out), line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
