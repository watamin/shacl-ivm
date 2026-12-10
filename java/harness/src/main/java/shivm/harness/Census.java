package shivm.harness;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;
import org.apache.jena.riot.RDFLanguages;
import org.apache.jena.riot.RDFParser;
import shivm.cert.Certificate;
import shivm.rdf.Dict;
import shivm.shapes.Component;
import shivm.shapes.Path.Pred;
import shivm.shapes.Shape;
import shivm.shapes.ShapesModel;

/**
 * Applicability census: routes every top shape of every shapes file found under the given
 * roots (IVM / DELEGATE / REJECT) and tallies reasons, component usage and path forms.
 * Usage: Census label=dir [label=dir ...]   (prints one TSV row per label and a summary)
 */
public final class Census {
    public static void main(String[] args) throws Exception {
        System.out.println("corpus\tfiles\tparsed\ttopShapes\tIVM\tDELEGATE\tREJECT\tcompoundPathShapesIVM\trepetitionPathShapesIVM\tnestedRefShapesIVM\treasons");
        Map<String, Integer> allComps = new TreeMap<>();
        int[] total = new int[9];
        Map<String, Integer> totalReasons = new TreeMap<>();
        for (String a : args) {
            String label = a.substring(0, a.indexOf('=')), dir = a.substring(a.indexOf('=') + 1);
            List<Path> files;
            try (Stream<Path> s = Files.walk(Path.of(dir))) {
                files = s.filter(p -> { var l = RDFLanguages.filenameToLang(p.toString()); return l != null && Files.isRegularFile(p); }).sorted().toList();
            }
            int parsed = 0, top = 0, ivm = 0, del = 0, rej = 0, compound = 0, repetition = 0, nested = 0;
            Map<String, Integer> reasons = new TreeMap<>();
            for (Path f : files) {
                if (Files.size(f) > 200_000_000L) continue;
                org.apache.jena.graph.Graph g;
                try { g = RDFParser.source(f).toGraph(); } catch (Exception e) { continue; }
                parsed++;
                ShapesModel m;
                try { m = ShapesModel.parse(g, new Dict()); } catch (Exception e) { reasons.merge("parser exception", 1, Integer::sum); continue; }
                for (Shape s : m.top) {
                    top++;
                    String route = Certificate.route(s);
                    switch (route) {
                        case "IVM" -> {
                            ivm++;
                            Set<Shape> closure = closure(m, s);
                            boolean comp = false, rep = false, nest = false;
                            for (Shape x : closure) {
                                if (x.path != null && !(x.path instanceof Pred)) comp = true;
                                if (x.path != null && hasRepetition(x.path)) rep = true;
                                if (x.conformanceRefs.length > 0) nest = true;
                                for (Component c : x.components) allComps.merge(c.getClass().getSimpleName(), 1, Integer::sum);
                            }
                            if (comp) compound++;
                            if (rep) repetition++;
                            if (nest) nested++;
                        }
                        case "DELEGATE" -> { del++; reasons.merge(shortReason(s.unsupported), 1, Integer::sum); }
                        default -> { rej++; reasons.merge(shortReason(s.unsupported), 1, Integer::sum); }
                    }
                }
            }
            System.out.printf("%s\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%s%n", label, files.size(), parsed, top, ivm, del, rej, compound, repetition, nested, reasons);
            int[] row = {files.size(), parsed, top, ivm, del, rej, compound, repetition, nested};
            for (int i = 0; i < 9; i++) total[i] += row[i];
            reasons.forEach((k, v) -> totalReasons.merge(k, v, Integer::sum));
        }
        System.out.printf("TOTAL\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%s%n", total[0], total[1], total[2], total[3], total[4], total[5], total[6], total[7], total[8], totalReasons);
        System.out.println("components used by IVM-routed shapes: " + allComps);
    }

    static String shortReason(String r) {
        if (r == null) return "?";
        String root = r.contains("ill-formed") ? "ill-formed" : r.contains("sh:sparql") ? "SPARQL-based constraint"
                : r.contains("recursive") ? "recursive shapes" : r.contains("SHACL-AF") ? "SHACL-AF target" : r;
        return (r.startsWith("depends on") ? "via dependency: " : "") + root;
    }

    static boolean hasRepetition(shivm.shapes.Path p) {
        return switch (p) {
            case shivm.shapes.Path.Star x -> true;
            case shivm.shapes.Path.Plus x -> true;
            case shivm.shapes.Path.Pred x -> false;
            case shivm.shapes.Path.Inv x -> hasRepetition(x.inner());
            case shivm.shapes.Path.Opt x -> hasRepetition(x.inner());
            case shivm.shapes.Path.Seq x -> x.parts().stream().anyMatch(Census::hasRepetition);
            case shivm.shapes.Path.Alt x -> x.parts().stream().anyMatch(Census::hasRepetition);
        };
    }

    static Set<Shape> closure(ShapesModel m, Shape s) {
        Set<Shape> seen = new LinkedHashSet<>();
        Deque<Shape> q = new ArrayDeque<>(List.of(s));
        while (!q.isEmpty()) {
            Shape x = q.poll();
            if (!seen.add(x)) continue;
            for (int r : x.conformanceRefs) q.add(m.shape(r));
            for (int p : x.properties) q.add(m.shape(p));
        }
        return seen;
    }
}
