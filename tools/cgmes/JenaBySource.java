import java.nio.file.Path;
import java.util.*;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.shacl.*;
import org.apache.jena.shacl.validation.ReportEntry;

/** Jena SHACL report grouped by (sourceShape, component). Usage: JenaBySource shapes data */
public class JenaBySource {
    public static void main(String[] a) {
        var g = RDFParser.source(Path.of(a[1])).toGraph();
        ValidationReport r = ShaclValidator.get().validate(Shapes.parse(RDFParser.source(Path.of(a[0])).toGraph()), g);
        Map<String, Integer> m = new TreeMap<>();
        for (ReportEntry e : r.getEntries()) m.merge(e.source() + "\t" + e.sourceConstraintComponent(), 1, Integer::sum);
        m.forEach((k, v) -> System.out.println(v + "\t" + k));
    }
}
