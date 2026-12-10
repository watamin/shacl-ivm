package shivm.harness;

import java.io.BufferedReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.system.StreamRDFBase;

/** Reader for the stream files written by StreamGen (PRELUDE block + TX/TC batches of A/D lines). */
public final class Patch {
    public record Batch(List<Triple> deletes, List<Triple> inserts) {}
    public final Batch prelude;
    public final List<Batch> batches = new ArrayList<>();

    private Patch(Batch prelude) { this.prelude = prelude; }

    public static Patch read(Path file) throws Exception {
        Batch prelude = null;
        Patch p = null;
        StringBuilder del = new StringBuilder(), ins = new StringBuilder();
        try (BufferedReader r = Files.newBufferedReader(file)) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.equals("PRELUDE") || line.equals("TX")) { del.setLength(0); ins.setLength(0); }
                else if (line.equals("END")) { prelude = new Batch(parse(del), parse(ins)); p = new Patch(prelude); }
                else if (line.equals("TC")) { if (p == null) p = new Patch(new Batch(List.of(), List.of())); p.batches.add(new Batch(parse(del), parse(ins))); }
                else if (line.startsWith("D ")) del.append(line, 2, line.length()).append('\n');
                else if (line.startsWith("A ")) ins.append(line, 2, line.length()).append('\n');
            }
        }
        return p;
    }

    static List<Triple> parse(StringBuilder nt) {
        List<Triple> out = new ArrayList<>();
        if (nt.length() == 0) return out;
        RDFParser.fromString(nt.toString(), Lang.NTRIPLES).parse(new StreamRDFBase() {
            @Override public void triple(Triple t) { out.add(t); }
        });
        return out;
    }
}
