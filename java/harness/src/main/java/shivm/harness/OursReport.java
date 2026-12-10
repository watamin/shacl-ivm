package shivm.harness;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.apache.jena.riot.RDFParser;
import shivm.eval.FullValidator;
import shivm.io.Loader;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.shapes.ShapesModel;

/** Prints our snapshot report for every <seed>-shapes.ttl / <seed>-data.ttl in a directory as <seed>-ours.tsv
 *  (focus, path, value, sourceShape, component, severity; one line per result). Usage: OursReport dir */
public final class OursReport {
    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        List<Path> files;
        try (var s = Files.list(dir)) { files = s.filter(p -> p.getFileName().toString().endsWith("-shapes.ttl")).sorted().toList(); }
        for (Path sf : files) {
            String seed = sf.getFileName().toString().replace("-shapes.ttl", "");
            Dict d = new Dict();
            Graph g = new Graph();
            Loader.load(dir.resolve(seed + "-data.ttl"), d, g);
            ShapesModel m = ShapesModel.parse(RDFParser.source(sf).toGraph(), d);
            Map<String, Integer> rep = new TreeMap<>(Reports.toStrings(FullValidator.validate(g, d, m), d, m, true, false));
            StringBuilder sb = new StringBuilder();
            for (var e : rep.entrySet()) for (int i = 0; i < e.getValue(); i++) sb.append(e.getKey()).append('\n');
            Files.writeString(dir.resolve(seed + "-ours.tsv"), sb.toString());
        }
    }
}
