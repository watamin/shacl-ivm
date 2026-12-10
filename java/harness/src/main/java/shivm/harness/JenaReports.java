package shivm.harness;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.shacl.ShaclValidator;
import org.apache.jena.shacl.Shapes;
import org.apache.jena.shacl.ValidationReport;

/** Writes Apache Jena SHACL's report for every exported world as <seed>-jena.ttl (or .err). Usage: JenaReports dir */
public final class JenaReports {
    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        List<Path> files;
        try (var s = Files.list(dir)) { files = s.filter(p -> p.getFileName().toString().endsWith("-shapes.ttl")).toList(); }
        int ok = 0, err = 0;
        for (Path sf : files) {
            String seed = sf.getFileName().toString().replace("-shapes.ttl", "");
            try {
                var sg = RDFParser.source(sf).toGraph();
                var dg = RDFParser.source(dir.resolve(seed + "-data.ttl")).toGraph();
                ValidationReport rep = ShaclValidator.get().validate(Shapes.parse(sg), dg);
                try (OutputStream o = Files.newOutputStream(dir.resolve(seed + "-jena.ttl"))) { RDFDataMgr.write(o, rep.getGraph(), Lang.TURTLE); }
                ok++;
            } catch (Throwable e) {
                Files.writeString(dir.resolve(seed + "-jena.err"), String.valueOf(e));
                err++;
            }
        }
        System.out.printf("jena-reports dir=%s reports=%d errors=%d%n", dir, ok, err);
    }
}
