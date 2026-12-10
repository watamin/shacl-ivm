package shivm.feldera;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.io.BufferedOutputStream;
import java.io.BufferedWriter;
import java.io.DataOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.sparql.expr.NodeValue;
import shivm.eval.FullValidator;
import shivm.eval.ResultKey;
import shivm.harness.Patch;
import shivm.io.Loader;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.shapes.Component;
import shivm.shapes.Shape;
import shivm.shapes.ShapesModel;

/**
 * Prepares one workload for the Feldera/DBSP baseline.
 *
 * <pre>
 * FelderaPrep --shapes S --data D1[,D2] --stream P --out DIR [--check 0,10,100] [--max-batches N]
 * </pre>
 *
 * Writes into DIR:
 *   program.sql   SHACL -> Feldera SQL translation (ShaclSql)
 *   meta.tsv      component-instance id -> shape key, component IRI, path string
 *   terms.tsv     static term table: id, N-Triples string and the term attributes used by the SQL
 *   data.bin      initial graph (after the PRELUDE deletions) as little-endian i64 triples
 *   stream.tsv    the batches with N-Triples term strings (term -> id mapping is done by the Rust harness)
 *   oracle-bK.tsv report of our recomputation engine (FullValidator) after K batches, for each K in --check
 *   coverage.txt  translation coverage notes
 */
public final class FelderaPrep {
    public static void main(String[] args) throws Exception {
        Map<String, String> a = new HashMap<>();
        for (int i = 0; i < args.length; i += 2) a.put(args[i].substring(2), args[i + 1]);
        Path out = Path.of(a.get("out"));
        Files.createDirectories(out);
        long t0 = System.nanoTime();
        Dict d = new Dict();
        Graph g = new Graph();
        for (String f : a.get("data").split(",")) Loader.load(Path.of(f), d, g);
        Patch patch = Patch.read(Path.of(a.get("stream")));
        for (Triple t : patch.prelude.deletes()) g.remove(id(d, t.getSubject()), id(d, t.getPredicate()), id(d, t.getObject()));
        org.apache.jena.graph.Graph sg = RDFParser.source(Path.of(a.get("shapes"))).toGraph();
        ShapesModel m = ShapesModel.parse(sg, d);
        // constants of the translation are interned before the stream terms, so that program.sql (and the
        // compiled circuit) depend only on the shapes and the initial data, not on the stream
        ShaclSql tr = new ShaclSql(m, d);
        int maxBatches = Integer.parseInt(a.getOrDefault("max-batches", "1000000"));
        int nb = Math.min(maxBatches, patch.batches.size());
        // intern every stream term so that the static term table covers it
        for (int b = 0; b < nb; b++) {
            for (Triple t : patch.batches.get(b).deletes()) { d.intern(t.getSubject()); d.intern(t.getPredicate()); d.intern(t.getObject()); }
            for (Triple t : patch.batches.get(b).inserts()) { d.intern(t.getSubject()); d.intern(t.getPredicate()); d.intern(t.getObject()); }
        }
        System.err.printf("loaded %d triples, %d terms in %.1f s%n", g.size(), d.size(), (System.nanoTime() - t0) / 1e9);

        String sql = tr.translate();
        Files.writeString(out.resolve("program.sql"), sql);
        Files.writeString(out.resolve("coverage.txt"), tr.coverage());
        try (BufferedWriter w = Files.newBufferedWriter(out.resolve("meta.tsv"))) {
            for (ShaclSql.CInst c : tr.cinsts) w.write(c.id() + "\t" + c.shapeKey() + "\t" + c.compIri() + "\t" + c.path() + "\n");
        }
        writeTerms(out.resolve("terms.tsv"), d, tr);
        long[] n = {0};
        try (OutputStream os = new BufferedOutputStream(Files.newOutputStream(out.resolve("data.bin")), 1 << 20)) {
            ByteBuffer bb = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
            g.forEach((s, p, o) -> {
                bb.clear(); bb.putLong(s); bb.putLong(p); bb.putLong(o);
                try { os.write(bb.array()); } catch (Exception e) { throw new RuntimeException(e); }
                n[0]++;
            });
        }
        try (BufferedWriter w = Files.newBufferedWriter(out.resolve("stream.tsv"))) {
            for (int b = 0; b < nb; b++) {
                w.write("TX\n");
                for (Triple t : patch.batches.get(b).deletes()) w.write("D\t" + esc(t.getSubject()) + "\t" + esc(t.getPredicate()) + "\t" + esc(t.getObject()) + "\n");
                for (Triple t : patch.batches.get(b).inserts()) w.write("A\t" + esc(t.getSubject()) + "\t" + esc(t.getPredicate()) + "\t" + esc(t.getObject()) + "\n");
                w.write("TC\n");
            }
        }
        System.err.printf("wrote %d triples, %d terms, %d batches, %d views (%.1f s)%n", n[0], d.size(), nb, tr.views, (System.nanoTime() - t0) / 1e9);

        // oracle: our recomputation engine at the requested checkpoints
        if (a.containsKey("check")) {
            TreeSet<Integer> cps = new TreeSet<>();
            for (String s : a.get("check").split(",")) cps.add(Integer.parseInt(s));
            int done = 0;
            for (int cp : cps) {
                if (cp > nb) break;
                for (; done < cp; done++) {
                    Patch.Batch batch = patch.batches.get(done);
                    for (Triple t : batch.deletes()) g.remove(d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject()));
                    for (Triple t : batch.inserts()) g.add(d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject()));
                }
                long tv = System.nanoTime();
                Object2IntOpenHashMap<ResultKey> rep = FullValidator.validate(g, d, m);
                TreeMap<String, Integer> lines = new TreeMap<>();
                for (Object2IntMap.Entry<ResultKey> e : rep.object2IntEntrySet()) {
                    ResultKey r = e.getKey();
                    String line = ShapesModel.nt(d.node(r.focus())) + "\t" + (r.path() < 0 ? "-" : m.strings.get(r.path())) + "\t"
                            + (r.value() < 0 ? "-" : ShapesModel.nt(d.node(r.value()))) + "\t" + m.strings.get(r.shape()) + "\t"
                            + Component.Kind.values()[r.comp()].iri;
                    lines.merge(line.replace("\n", "\\n"), e.getIntValue(), Integer::sum);
                }
                try (BufferedWriter w = Files.newBufferedWriter(out.resolve("oracle-b" + cp + ".tsv"))) {
                    for (var e : lines.entrySet()) w.write(e.getValue() + "\t" + e.getKey() + "\n");
                }
                System.err.printf("oracle b=%d: %d results (%.1f s)%n", cp, rep.values().intStream().sum(), (System.nanoTime() - tv) / 1e9);
            }
        }
    }

    static int id(Dict d, Node n) { int i = d.lookup(n); return i < 0 ? d.intern(n) : i; }

    /** N-Triples rendering with tab escaped, so that the stream file stays tab-separated. */
    static String esc(Node n) { return ShapesModel.nt(n).replace("\t", "\\t"); }

    static String escStr(String s) {
        return s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r");
    }

    /**
     * Term table rows: id, nt, kind (1 IRI, 2 blank, 4 literal), dtc (code of the datatype if the literal is
     * well-formed and its datatype is one used by sh:datatype, 0 for other datatypes, -1 when ill-formed or not
     * a literal), num (numeric value or empty), sstr (lexical form of xsd:string and language-tagged literals, marked by a leading "="; empty otherwise),
     * len (code points of the IRI / lexical form, -1 for blank nodes), lex (pattern subject, empty for blank),
     * lang (lower-cased language tag).
     */
    static void writeTerms(Path file, Dict d, ShaclSql tr) throws Exception {
        try (BufferedWriter w = Files.newBufferedWriter(file)) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < d.size(); i++) {
                Node n = d.node(i);
                sb.setLength(0);
                sb.append(i).append('\t').append(esc(n)).append('\t');
                int kind = n.isURI() ? 1 : n.isBlank() ? 2 : 4;
                int dtc = -1;
                String num = "", sstr = "", lex = "", lang = "";
                int len = -1;
                if (n.isLiteral()) {
                    boolean wf;
                    try { wf = n.getLiteral().isWellFormed(); } catch (Exception e) { wf = false; }
                    if (wf) dtc = tr.dtCodes.getOrDefault(n.getLiteralDatatypeURI(), 0);
                    try {
                        NodeValue nv = NodeValue.makeNode(n);
                        if (nv.isNumber()) {
                            double x = nv.getDouble();
                            if (!Double.isNaN(x)) num = Double.toString(x);
                        }
                    } catch (Exception e) { /* not numeric */ }
                    String l = n.getLiteralLanguage();
                    // string comparison key: xsd:string and language-tagged literals (comparable only within the same language,
                    // which the SQL checks through the lang column)
                    if (l != null && !l.isEmpty()) { lang = l.toLowerCase(Locale.ROOT); sstr = "=" + n.getLiteralLexicalForm(); }
                    else if ((ShaclSql.XSD + "string").equals(n.getLiteralDatatypeURI())) sstr = "=" + n.getLiteralLexicalForm();
                }
                if (!n.isBlank()) {
                    String s = n.isURI() ? n.getURI() : n.getLiteralLexicalForm();
                    len = s.codePointCount(0, s.length());
                    if (tr.needLex) lex = s;
                }
                if (!tr.needSstr) sstr = "";
                if (!tr.needLang) lang = "";
                sb.append(kind).append('\t').append(dtc).append('\t').append(num).append('\t').append(escStr(sstr)).append('\t')
                        .append(len).append('\t').append(escStr(lex)).append('\t').append(escStr(lang)).append('\n');
                w.write(sb.toString());
            }
        }
    }
}
