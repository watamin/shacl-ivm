package shivm.harness;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.RDFParser;
import shivm.rdf.Dict;
import shivm.rdf.Vocab;
import shivm.shapes.Shape;
import shivm.shapes.ShapesModel;

/**
 * Cross-check of an external engine's reports on exported worlds (ExportWorlds) against ours
 * (<seed>-ours.tsv), with automatic triage of every differing tuple into the three documented
 * divergences:
 *   (i)   LT-PAIRS     sh:lessThan / sh:lessThanOrEquals tuple present on both sides with different
 *                     multiplicity (spec: one result per failing (value, other) pair);
 *   (ii)  INCOMPARABLE range or order component (min/max ex/inclusive, lessThan[OrEquals]) reported
 *                     only by us for a value that is not a numeric literal (spec: incomparable values
 *                     violate);
 *   (iii) NESTED-PROP  tuple whose source shape (IRI) or path belongs to a property shape nested in a
 *                     property shape (spec: the nested shape validates each value node);
 *   (iv)  LITERAL-FOCUS tuple whose focus node is a literal (e.g. from sh:targetObjectsOf); observed for TopBraid,
 *                     which does not report results for literal focus nodes;
 *   (iii*) NESTED-VIA-CONFORMANCE  shape-based component (sh:node/not/and/or/xone/qualified*) in a world that nests
 *                     property shapes in property shapes: the conformance of a value node to an inner shape differs
 *                     because of (iii) (heuristic; checked by the strip-nesting counterfactual, scripts/strip_nested.py);
 *   (iv*) LITERAL-VIA-CONFORMANCE  shape-based component whose value node is a literal (heuristic: the inner shape is
 *                     validated with a literal focus node, cf. (iv));
 *   OTHER             anything else (inspected manually).
 * Usage: ExternalCross <dir> <engine> [-v]    reads <seed>-<engine>.ttl / <seed>-<engine>.err
 */
public final class ExternalCross {
    static final Set<String> SHAPE_BASED = Set.of("Node", "Not", "And", "Or", "Xone", "QualifiedMinCount", "QualifiedMaxCount");
    static final Set<String> RANGE = Set.of("MinExclusive", "MinInclusive", "MaxExclusive", "MaxInclusive", "LessThan", "LessThanOrEquals");

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        String engine = args[1];
        boolean verbose = Arrays.asList(args).contains("-v");
        int worlds = 0, agree = 0, disagree = 0, errors = 0, explained = 0;
        Map<String, Integer> byComp = new TreeMap<>(), byCat = new TreeMap<>(), worldsByCatSet = new TreeMap<>();
        List<Path> files;
        try (var s = Files.list(dir)) { files = s.filter(p -> p.getFileName().toString().endsWith("-shapes.ttl")).sorted(Comparator.comparingLong(p -> Long.parseLong(p.getFileName().toString().split("-")[0]))).toList(); }
        for (Path sf : files) {
            String seed = sf.getFileName().toString().split("-")[0];
            worlds++;
            Path rep = dir.resolve(seed + "-" + engine + ".ttl");
            if (!Files.exists(rep)) { errors++; continue; }
            Dict d = new Dict();
            var sg = RDFParser.source(sf).toGraph();
            ShapesModel m = ShapesModel.parse(sg, d);
            Map<String, Integer> ours = new HashMap<>();
            for (String l : Files.readAllLines(dir.resolve(seed + "-ours.tsv"))) if (!l.isEmpty()) ours.merge(normLang(l), 1, Integer::sum);
            var rg = RDFParser.source(rep).toGraph();
            Map<String, Integer> theirs = new HashMap<>();
            for (Triple r : rg.find(Node.ANY, Vocab.RDF_TYPE, Vocab.sh("ValidationReport")).toList())
                JenaCross.project(rg, r.getSubject(), d, m).forEach((k, v) -> theirs.merge(normLang(k), v, Integer::sum));
            if (ours.equals(theirs)) { agree++; continue; }
            disagree++;
            // nested-in-property shapes: keys (IRI shapes) and canonical paths
            Set<String> nestedKeys = new HashSet<>(), nestedPaths = new HashSet<>();
            for (Shape s : m.shapes)
                if (s.path != null) for (int c : s.properties) {
                    Shape q = m.shape(c);
                    if (!q.key.startsWith("_:")) nestedKeys.add(q.key);
                    if (q.pathId >= 0) nestedPaths.add(m.strings.get(q.pathId));
                }
            Set<String> cats = new TreeSet<>(), comps = new TreeSet<>();
            Set<String> keys = new HashSet<>(ours.keySet()); keys.addAll(theirs.keySet());
            List<String> lines = new ArrayList<>();
            for (String k : keys) {
                int o = ours.getOrDefault(k, 0), t = theirs.getOrDefault(k, 0);
                if (o == t) continue;
                String[] f = k.split("\t");
                String comp = f[4].replace(Vocab.SH, "").replace("ConstraintComponent", "");
                comps.add("sh:" + comp);
                String cat;
                if ((comp.equals("LessThan") || comp.equals("LessThanOrEquals")) && o > 0 && t > 0) cat = "i-LT-PAIRS";
                else if (RANGE.contains(comp) && o > t && !numeric(f[2])) cat = "ii-INCOMPARABLE";
                else if (f[0].startsWith("\"")) cat = "iv-LITERAL-FOCUS";
                else if (nestedKeys.contains(f[3]) || nestedPaths.contains(f[1])) cat = "iii-NESTED-PROP";
                else if (SHAPE_BASED.contains(comp) && (!nestedKeys.isEmpty() || !nestedPaths.isEmpty())) cat = "iii*-NESTED-VIA-CONFORMANCE";
                else if (SHAPE_BASED.contains(comp) && f[2].startsWith("\"")) cat = "iv*-LITERAL-VIA-CONFORMANCE";
                else cat = "OTHER";
                cats.add(cat);
                byCat.merge(cat, 1, Integer::sum);
                lines.add(String.format("    %s ours x%d %s x%d  %s", cat, o, engine, t, k));
            }
            for (String c : comps) byComp.merge(c, 1, Integer::sum);
            worldsByCatSet.merge(String.join("+", cats), 1, Integer::sum);
            if (!cats.contains("OTHER")) explained++;
            if (verbose) {
                System.out.println("=== seed " + seed + " " + cats);
                Collections.sort(lines);
                lines.forEach(System.out::println);
            }
        }
        System.out.printf("%s-cross dir=%s worlds=%d agree=%d disagree=%d errors=%d explainedByDivergences=%d%n  differingTuplesByCategory=%s%n  worldsByCategorySet=%s%n  worldsByComponent=%s%n",
                engine, dir, worlds, agree, disagree, errors, explained, byCat, worldsByCatSet, byComp);
    }

    static boolean numeric(String term) {
        return term.matches("\"[^\"]*\"\\^\\^<http://www.w3.org/2001/XMLSchema#(integer|decimal|double|float|int|long|short|byte|nonNegativeInteger|positiveInteger|negativeInteger|nonPositiveInteger|unsignedInt|unsignedLong)>");
    }

    static String normLang(String line) {
        // language tags compared case-insensitively (as in pyshacl_cross.py)
        StringBuilder sb = new StringBuilder();
        for (String f : line.split("\t", -1)) {
            if (sb.length() > 0) sb.append('\t');
            int i = f.lastIndexOf("\"@");
            sb.append(i >= 0 ? f.substring(0, i) + f.substring(i).toLowerCase(Locale.ROOT) : f);
        }
        return sb.toString();
    }
}
