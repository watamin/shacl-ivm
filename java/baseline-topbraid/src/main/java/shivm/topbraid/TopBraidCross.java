package shivm.topbraid;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.riot.RDFParser;
import org.topbraid.shacl.validation.ValidationUtil;

/**
 * Runs the TopBraid SHACL API on exported worlds (ExportWorlds: <seed>-shapes.ttl, <seed>-data.ttl)
 * and writes <seed>-topbraid.ttl (the validation report) or <seed>-topbraid.err.
 * Also usable on a single benchmark graph: TopBraidCross --report OUT.ttl --shapes S --data D1[,D2] [--prelude STREAM]
 * Usage: TopBraidCross <dir>
 */
public final class TopBraidCross {
    public static void main(String[] args) throws Exception {
        if (args[0].equals("--report")) { single(args); return; }
        Path dir = Path.of(args[0]);
        int ok = 0, err = 0;
        List<Path> files;
        try (var s = Files.list(dir)) { files = s.filter(p -> p.getFileName().toString().endsWith("-shapes.ttl")).sorted().toList(); }
        for (Path sf : files) {
            String seed = sf.getFileName().toString().replace("-shapes.ttl", "");
            Model shapes = ModelFactory.createDefaultModel(), data = ModelFactory.createDefaultModel();
            try {
                RDFParser.source(sf).parse(shapes.getGraph());
                RDFParser.source(dir.resolve(seed + "-data.ttl")).parse(data.getGraph());
                Resource rep = ValidationUtil.validateModel(data, shapes, false);
                try (OutputStream o = Files.newOutputStream(dir.resolve(seed + "-topbraid.ttl"))) { RDFDataMgr.write(o, rep.getModel(), Lang.TURTLE); }
                ok++;
            } catch (Throwable e) {
                Files.writeString(dir.resolve(seed + "-topbraid.err"), String.valueOf(e));
                err++;
            }
        }
        System.out.printf("topbraid-cross dir=%s reports=%d errors=%d%n", dir, ok, err);
    }

    static void single(String[] args) throws Exception {
        Map<String, String> a = new HashMap<>();
        for (int i = 0; i < args.length; i += 2) a.put(args[i].substring(2), args[i + 1]);
        Model data = ModelFactory.createDefaultModel(), shapes = ModelFactory.createDefaultModel();
        for (String f : a.get("data").split(",")) RDFParser.source(Path.of(f)).parse(data.getGraph());
        if (a.containsKey("prelude")) {
            List<TopBraidBench.Batch> bs = new ArrayList<>();
            TopBraidBench.Batch pre = TopBraidBench.read(Path.of(a.get("prelude")), bs);
            for (var t : pre.del()) data.getGraph().delete(t);
        }
        RDFParser.source(Path.of(a.get("shapes"))).parse(shapes.getGraph());
        long t0 = System.nanoTime();
        Resource rep = ValidationUtil.validateModel(data, shapes, false);
        System.out.printf(Locale.ROOT, "topbraid full validation %.1f ms, triples=%d%n", (System.nanoTime() - t0) / 1e6, data.size());
        try (OutputStream o = Files.newOutputStream(Path.of(a.get("report")))) { RDFDataMgr.write(o, rep.getModel(), Lang.TURTLE); }
    }
}
