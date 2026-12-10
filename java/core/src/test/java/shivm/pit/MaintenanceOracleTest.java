package shivm.pit;

import static org.junit.jupiter.api.Assertions.assertEquals;

import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import shivm.eval.ResultKey;
import shivm.ivm.Maintainer;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.shapes.Component;
import shivm.shapes.ShapesModel;

/**
 * Oracle 3 (wrong reports): maintenance driven by the plan of the (possibly mutated) compiler, run WITHOUT the
 * certificate check, must reproduce the reports recorded with the unmutated build after initialization and
 * after every update of the fixture streams.
 */
class MaintenanceOracleTest {
    @Test
    void maintainedReportsMatchRecordedReports() throws Exception {
        Assumptions.assumeTrue(Fixtures.root() != null, "no fixtures");
        for (Path dir : Fixtures.maintCases()) {
            String base = Files.readString(dir.resolve("base")).trim();
            Dict d = new Dict();
            ShapesModel m = ShapesModel.parse(RDFParser.source(new ByteArrayInputStream(Files.readAllBytes(dir.resolve("shapes.ttl")))).lang(Lang.TURTLE).base(base).toGraph(), d);
            String data = Files.readString(dir.resolve("data.nt"));
            List<String> upd = Files.readAllLines(dir.resolve("updates"));
            List<String> expected = splitSteps(Files.readAllLines(dir.resolve("expected")));
            Graph g = new Graph();
            for (String line : data.split("\n")) if (!line.isBlank()) { Triple t = parseLine(line); g.add(d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject())); }
            Maintainer mt = new Maintainer(g, d, m, Fixtures.opts());
            mt.initialize();
            assertEquals(expected.get(0), render(mt.report(), d, m), dir + " step 0");
            int step = 0;
            List<int[]> del = new ArrayList<>(), ins = new ArrayList<>();
            for (String l : upd) {
                if (l.equals("TX")) { del.clear(); ins.clear(); }
                else if (l.startsWith("D ")) del.add(enc(d, parseLine(l.substring(2))));
                else if (l.startsWith("A ")) ins.add(enc(d, parseLine(l.substring(2))));
                else if (l.equals("TC")) {
                    mt.apply(new ArrayList<>(del), new ArrayList<>(ins));
                    step++;
                    assertEquals(expected.get(step), render(mt.report(), d, m), dir + " step " + step);
                }
            }
        }
    }

    /** Parses one N-Triples line keeping blank-node labels as written, so all lines agree on blank nodes. */
    static Triple parseLine(String line) {
        return RDFParser.source(new ByteArrayInputStream(line.getBytes(StandardCharsets.UTF_8))).lang(Lang.NTRIPLES)
                .labelToNode(org.apache.jena.riot.lang.LabelToNode.createUseLabelAsGiven()).toGraph().find().next();
    }

    static int[] enc(Dict d, Triple t) { return new int[]{d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject())}; }

    static List<String> splitSteps(List<String> lines) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = null;
        for (String l : lines) {
            if (l.startsWith("STEP ")) { if (cur != null) out.add(cur.toString()); cur = new StringBuilder(); }
            else cur.append(l).append('\n');
        }
        if (cur != null) out.add(cur.toString());
        return out;
    }

    /** Independent re-implementation of the harness rendering (blank data nodes and blank shape keys anonymized). */
    static String render(Object2IntOpenHashMap<ResultKey> rep, Dict d, ShapesModel m) {
        Map<String, Integer> s = new HashMap<>();
        for (Object2IntMap.Entry<ResultKey> e : rep.object2IntEntrySet()) {
            ResultKey r = e.getKey();
            String key = m.strings.get(r.shape());
            String line = term(r.focus(), d) + "\t" + (r.path() < 0 ? "-" : m.strings.get(r.path())) + "\t" + (r.value() < 0 ? "-" : term(r.value(), d)) + "\t"
                    + (key.startsWith("_:") ? "_:shape" : key) + "\t" + Component.Kind.values()[r.comp()].iri + "\t" + m.strings.get(r.sev()) + "\t"
                    + (r.msg() < 0 ? "-" : m.strings.get(r.msg()));
            s.merge(line, e.getIntValue(), Integer::sum);
        }
        List<String> l = new ArrayList<>();
        for (var e : s.entrySet()) l.add(e.getValue() + "\t" + e.getKey());
        Collections.sort(l);
        StringBuilder sb = new StringBuilder();
        for (String x : l) sb.append(x.replace("\n", "\\n")).append('\n');
        return sb.toString();
    }

    static String term(int id, Dict d) {
        Node n = d.node(id);
        if (n.isBlank()) return "_:b";
        // own N-Triples-like rendering (same format as ShapesModel.nt), so the oracle does not run mutated code
        if (n.isURI()) return "<" + n.getURI() + ">";
        String lex = n.getLiteralLexicalForm().replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
        String lang = n.getLiteralLanguage();
        if (lang != null && !lang.isEmpty()) return "\"" + lex + "\"@" + lang;
        return "\"" + lex + "\"^^<" + n.getLiteralDatatypeURI() + ">";
    }
}
