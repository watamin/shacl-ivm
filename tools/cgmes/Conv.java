import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import org.apache.jena.datatypes.TypeMapper;
import org.apache.jena.graph.*;
import org.apache.jena.riot.*;
import org.apache.jena.riot.out.NodeFmtLib;
import org.apache.jena.riot.system.StreamRDFBase;

/**
 * CIM/XML (CGMES 3.0) to N-Triples with one fixed base IRI, so that rdf:ID="_x" / rdf:resource="#_x"
 * resolve to the same IRI in every profile file (EQ, SSH, SV, TP, DL, BD, ...).
 * Untyped literals are typed from the CGMES RDFS vocabularies (cims:dataType, following CIMDatatype.value).
 *
 *   Conv rdfs  dtmap.tsv subclass.nt rdfsFile...   -> property->xsd map and the rdfs:subClassOf triples
 *   Conv nt    dtmap.tsv out.nt cimFile...          -> union of the files (DifferenceModel files are rejected)
 *   Conv dm    dtmap.tsv outPrefix dmFile           -> outPrefix.fwd.nt and outPrefix.rev.nt (IEC 61970-552 parseType="Statements")
 */
public class Conv {
    static final String DATA_BASE = "http://example.org/cgmes-tc";   // all instance IRIs become DATA_BASE#_uuid
    static final String CIM_BASE = "http://iec.ch/TC57/CIM100";
    static final String CIMS = "http://iec.ch/TC57/1999/rdf-schema-extensions-19990926#";
    static final String XSD = "http://www.w3.org/2001/XMLSchema#";
    static final Map<String, String> PRIM = Map.of("Float", "float", "Integer", "integer", "Boolean", "boolean", "String", "string",
            "DateTime", "dateTime", "Date", "date", "MonthDay", "gMonthDay", "Decimal", "decimal", "Duration", "duration", "Time", "time");

    public static void main(String[] a) throws Exception {
        switch (a[0]) {
            case "rdfs" -> rdfs(a);
            case "nt" -> nt(a);
            case "dm" -> dm(a);
            default -> throw new IllegalArgumentException(a[0]);
        }
    }

    static void rdfs(String[] a) throws Exception {
        Graph g = org.apache.jena.sparql.graph.GraphFactory.createDefaultGraph();
        for (int i = 3; i < a.length; i++) RDFParser.source(Path.of(a[i])).lang(Lang.RDFXML).base(CIM_BASE).parse(g);
        Node dt = NodeFactory.createURI(CIMS + "dataType"), st = NodeFactory.createURI(CIMS + "stereotype");
        Map<String, String> map = new TreeMap<>();
        int unresolved = 0;
        for (Triple t : g.find(Node.ANY, dt, Node.ANY).toList()) {
            String x = xsdOf(g, t.getObject(), dt, st, 0);
            if (x != null) map.put(t.getSubject().getURI(), x); else unresolved++;
        }
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(Path.of(a[1])))) { map.forEach((k, v) -> w.println(k + "\t" + v)); }
        Node sub = NodeFactory.createURI("http://www.w3.org/2000/01/rdf-schema#subClassOf");
        Set<String> lines = new TreeSet<>();
        for (Triple t : g.find(Node.ANY, sub, Node.ANY).toList()) if (t.getSubject().isURI() && t.getObject().isURI()) lines.add(fmt(t));
        Files.write(Path.of(a[2]), lines);
        System.out.println("properties with datatype: " + map.size() + ", unresolved dataType refs: " + unresolved + ", subClassOf triples: " + lines.size());
    }

    static String xsdOf(Graph g, Node d, Node dt, Node st, int depth) {
        if (!d.isURI() || depth > 3) return null;
        String u = d.getURI(), local = u.substring(u.lastIndexOf('#') + 1);
        if (u.startsWith(XSD)) return u;
        if (local.equals("URI") || local.equals("IRI")) return XSD + "anyURI";
        if (PRIM.containsKey(local)) return XSD + PRIM.get(local);   // CIM primitives (stereotype Primitive)
        // CIMDatatype: follow <D>.value
        Node v = NodeFactory.createURI(u + ".value");
        for (Triple t : g.find(v, dt, Node.ANY).toList()) { String x = xsdOf(g, t.getObject(), dt, st, depth + 1); if (x != null) return x; }
        return null;   // enumeration or class-valued attribute
    }

    static Map<String, String> loadMap(String f) throws IOException {
        Map<String, String> m = new HashMap<>();
        for (String l : Files.readAllLines(Path.of(f))) { String[] p = l.split("\t"); m.put(p[0], p[1]); }
        return m;
    }

    static long[] stats = new long[3];   // typed, kept-plain, triples

    static void emit(Triple t, Map<String, String> m, Collection<String> out) {
        Node o = t.getObject();
        if (o.isLiteral() && o.getLiteralLanguage().isEmpty() && o.getLiteralDatatypeURI().equals(XSD + "string")) {
            String x = m.get(t.getPredicate().getURI());
            if (x != null && !x.equals(XSD + "string")) {
                o = NodeFactory.createLiteralDT(o.getLiteralLexicalForm().strip(), TypeMapper.getInstance().getSafeTypeByName(x));
                stats[0]++;
            } else stats[1]++;
        }
        stats[2]++;
        out.add(fmt(Triple.create(t.getSubject(), t.getPredicate(), o)));
    }

    static void parseInto(String xml, Map<String, String> m, Collection<String> out) {
        RDFParser.fromString(xml, Lang.RDFXML).base(DATA_BASE).parse(new StreamRDFBase() {
            @Override public void triple(Triple t) {
                if (t.getSubject().isBlank() || t.getObject().isBlank()) throw new IllegalStateException("blank node in CIM data: " + t);
                emit(t, m, out);
            }
        });
    }

    static void nt(String[] a) throws Exception {
        Map<String, String> m = loadMap(a[1]);
        Set<String> out = new TreeSet<>();
        for (int i = 3; i < a.length; i++) {
            String xml = Files.readString(Path.of(a[i]), StandardCharsets.UTF_8).replaceFirst("^\\uFEFF", "");
            if (xml.contains("parseType=\"Statements\"")) throw new IllegalArgumentException("difference model, use dm: " + a[i]);
            parseInto(xml, m, out);
        }
        Files.write(Path.of(a[2]), out);
        System.out.printf("%s: %d distinct triples (%d parsed; literals typed %d, left plain %d)%n", a[2], out.size(), stats[2], stats[0], stats[1]);
    }

    static void dm(String[] a) throws Exception {
        Map<String, String> m = loadMap(a[1]);
        String xml = Files.readString(Path.of(a[3]), StandardCharsets.UTF_8).replaceFirst("^\\uFEFF", "");
        Matcher root = Pattern.compile("<rdf:RDF[^>]*>", Pattern.DOTALL).matcher(xml);
        if (!root.find()) throw new IllegalStateException("no rdf:RDF");
        String head = xml.substring(0, root.end());
        for (String dir : List.of("forward", "reverse")) {
            Pattern p = Pattern.compile("<dm:" + dir + "Differences[^>]*parseType=\"Statements\"[^>]*>(.*?)</dm:" + dir + "Differences>", Pattern.DOTALL);
            Matcher mm = p.matcher(xml);
            Set<String> out = new TreeSet<>();
            while (mm.find()) parseInto(head + mm.group(1) + "</rdf:RDF>", m, out);
            Files.write(Path.of(a[2] + (dir.equals("forward") ? ".fwd.nt" : ".rev.nt")), out);
            System.out.printf("%s %s: %d triples%n", a[3], dir, out.size());
        }
    }

    static String fmt(Triple t) {
        return NodeFmtLib.strNT(t.getSubject()) + " " + NodeFmtLib.strNT(t.getPredicate()) + " " + NodeFmtLib.strNT(t.getObject()) + " .";
    }
}
