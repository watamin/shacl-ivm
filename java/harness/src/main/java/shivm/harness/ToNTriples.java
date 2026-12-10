package shivm.harness;

import java.io.BufferedOutputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.system.StreamRDF;
import org.apache.jena.riot.system.StreamRDFWriter;

/** Streams every RDF file under the given paths into one N-Triples file. Usage: ToNTriples out.nt in1 [in2 | dir ...] */
public final class ToNTriples {
    public static void main(String[] args) throws Exception {
        try (OutputStream o = new BufferedOutputStream(new FileOutputStream(args[0]), 1 << 20)) {
            StreamRDF w = StreamRDFWriter.getWriterStream(o, Lang.NTRIPLES);
            w.start();
            for (int i = 1; i < args.length; i++) {
                List<Path> files;
                try (Stream<Path> s = Files.walk(Path.of(args[i]))) { files = s.filter(Files::isRegularFile).sorted().toList(); }
                for (Path f : files) {
                    Lang lang = f.toString().endsWith(".owl") ? Lang.RDFXML : org.apache.jena.riot.RDFLanguages.filenameToLang(f.toString());
                    if (lang == null) continue; // skip non-RDF files (e.g. generator logs)
                    var p = RDFParser.source(f);
                    if (lang != null) p = p.lang(lang);
                    p.parse(new org.apache.jena.riot.system.StreamRDFWrapper(w) {
                        @Override public void start() {}
                        @Override public void finish() {}
                    });
                }
            }
            w.finish();
        }
    }
}
