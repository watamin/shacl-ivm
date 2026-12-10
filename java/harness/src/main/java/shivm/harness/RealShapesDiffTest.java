package shivm.harness;

import static shivm.rdf.Vocab.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;
import org.apache.jena.datatypes.xsd.XSDDatatype;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.RDFLanguages;
import org.apache.jena.riot.RDFParser;
import shivm.eval.FullValidator;
import shivm.ivm.Maintainer;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.shapes.Component;
import shivm.shapes.Shape;
import shivm.shapes.ShapesModel;
import shivm.shapes.Target;

/**
 * Differential testing on real-world shapes: for every shapes file in the given corpora, random
 * data and update streams are generated from the file's own vocabulary (path predicates,
 * classes, sh:in / sh:hasValue / target terms, literals of the mentioned datatypes and
 * languages). After every update the maintained report must equal recomputation.
 * Usage: RealShapesDiffTest worldsPerFile steps label=dir [label=dir ...]
 */
public final class RealShapesDiffTest {
    public static void main(String[] args) throws Exception {
        int worlds = Integer.parseInt(args[0]), steps = Integer.parseInt(args[1]);
        long totalChecks = 0, totalMismatch = 0, files = 0, filesWithIvm = 0;
        System.out.println("corpus\tfiles\tfilesWithIvmShapes\tchecks\tmismatches\tnonEmptyReports");
        for (int ai = 2; ai < args.length; ai++) {
            String label = args[ai].substring(0, args[ai].indexOf('=')), dir = args[ai].substring(args[ai].indexOf('=') + 1);
            List<Path> fl;
            try (Stream<Path> s = Files.walk(Path.of(dir))) {
                fl = s.filter(p -> Files.isRegularFile(p) && RDFLanguages.filenameToLang(p.toString()) != null).sorted().toList();
            }
            long checks = 0, mism = 0, nonEmpty = 0, cf = 0, ci = 0;
            for (Path f : fl) {
                if (Files.size(f) > 20_000_000L) continue;
                org.apache.jena.graph.Graph sg;
                try { sg = RDFParser.source(f).toGraph(); } catch (Exception e) { continue; }
                cf++;
                Vocabulary v;
                {
                    Dict probe = new Dict();
                    ShapesModel pm;
                    try { pm = ShapesModel.parse(sg, probe); } catch (Exception e) { continue; }
                    if (pm.top.stream().noneMatch(s -> s.unsupported == null)) continue;
                    v = Vocabulary.of(pm, probe);
                }
                ci++;
                for (int wi = 0; wi < worlds; wi++) {
                    Random r = new Random(Objects.hash(f.toString(), wi));
                    Dict d = new Dict();
                    ShapesModel m = ShapesModel.parse(sg, d);
                    Graph g = new Graph();
                    Set<Triple> cur = new LinkedHashSet<>();
                    for (int i = 0; i < 20 + r.nextInt(60); i++) cur.add(v.triple(r));
                    for (Triple t : cur) g.add(d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject()));
                    Maintainer mt = new Maintainer(g, d, m, new Maintainer.Options());
                    mt.initialize();
                    checks++;
                    if (!Reports.sameReport(mt.report(), FullValidator.validate(g, d, m))) { mism++; System.out.println("MISMATCH init " + f); continue; }
                    for (int st = 0; st < steps; st++) {
                        List<int[]> del = new ArrayList<>(), ins = new ArrayList<>();
                        List<Triple> dl = new ArrayList<>(), il = new ArrayList<>();
                        int n = r.nextInt(10) < 6 ? 1 : 2 + r.nextInt(4);
                        List<Triple> curList = new ArrayList<>(cur);
                        for (int k = 0; k < n; k++) {
                            if (r.nextBoolean() && !curList.isEmpty()) dl.add(curList.get(r.nextInt(curList.size())));
                            else il.add(v.triple(r));
                        }
                        for (Triple t : dl) del.add(DiffTest.enc(d, t));
                        for (Triple t : il) ins.add(DiffTest.enc(d, t));
                        mt.apply(del, ins);
                        dl.forEach(cur::remove);
                        cur.addAll(il);
                        checks++;
                        var full = FullValidator.validate(g, d, m);
                        if (!full.isEmpty()) nonEmpty++;
                        if (!Reports.sameReport(mt.report(), full)) { mism++; System.out.println("MISMATCH " + f + " world " + wi + " step " + st); break; }
                    }
                }
            }
            System.out.printf("%s\t%d\t%d\t%d\t%d\t%d%n", label, cf, ci, checks, mism, nonEmpty);
            totalChecks += checks; totalMismatch += mism; files += cf; filesWithIvm += ci;
        }
        System.out.printf("TOTAL\t%d\t%d\t%d\t%d%n", files, filesWithIvm, totalChecks, totalMismatch);
    }

    /** Vocabulary harvested from a shapes graph. */
    static final class Vocabulary {
        final List<Node> preds = new ArrayList<>(), classes = new ArrayList<>(), nodes = new ArrayList<>(), literals = new ArrayList<>();

        static Vocabulary of(ShapesModel m, Dict d) {
            Vocabulary v = new Vocabulary();
            Set<Node> preds = new LinkedHashSet<>(), classes = new LinkedHashSet<>(), terms = new LinkedHashSet<>();
            Set<String> datatypes = new LinkedHashSet<>(), langs = new LinkedHashSet<>(List.of("en", "de"));
            for (Shape s : m.shapes) {
                if (s.nfa != null) for (int p : s.nfa.preds.toIntArray()) preds.add(d.node(p));
                for (Target t : s.targets) {
                    switch (t) {
                        case Target.ClassT x -> classes.add(d.node(x.cls()));
                        case Target.NodeT x -> terms.add(d.node(x.node()));
                        case Target.SubjectsOfT x -> preds.add(d.node(x.p()));
                        case Target.ObjectsOfT x -> preds.add(d.node(x.p()));
                    }
                }
                for (Component c : s.components) {
                    switch (c) {
                        case Component.ClassC x -> classes.add(d.node(x.cls()));
                        case Component.DatatypeC x -> datatypes.add(x.dt());
                        case Component.PairC x -> preds.add(d.node(x.p()));
                        case Component.HasValueC x -> terms.add(d.node(x.term()));
                        case Component.InC x -> { var it = x.terms().iterator(); while (it.hasNext()) terms.add(d.node(it.nextInt())); }
                        case Component.LanguageInC x -> x.ranges().forEach(l -> { if (!l.equals("*")) langs.add(l); });
                        case Component.ClosedC x -> { var it = x.allowed().iterator(); while (it.hasNext()) preds.add(d.node(it.nextInt())); }
                        case Component.RangeC x -> terms.add(x.bound());
                        default -> {}
                    }
                }
            }
            preds.removeIf(n -> !n.isURI());
            classes.removeIf(n -> !n.isURI());
            v.preds.addAll(preds);
            if (v.preds.isEmpty()) v.preds.add(NodeFactory.createURI("http://ex.org/p"));
            v.classes.addAll(classes);
            if (v.classes.isEmpty()) v.classes.add(NodeFactory.createURI("http://ex.org/C"));
            for (int i = 0; i < 12; i++) v.nodes.add(NodeFactory.createURI("http://ex.org/n" + i));
            for (Node t : terms) if (t.isURI()) v.nodes.add(t); else if (t.isLiteral()) v.literals.add(t);
            v.literals.add(NodeFactory.createLiteralString("abc"));
            v.literals.add(NodeFactory.createLiteralString(""));
            v.literals.add(NodeFactory.createLiteralDT("7", XSDDatatype.XSDinteger));
            v.literals.add(NodeFactory.createLiteralDT("x7", XSDDatatype.XSDinteger));
            for (String dt : datatypes) {
                for (String lex : List.of("1", "2024-05-01", "true", "abc", "3.5", "2024-05-01T10:00:00Z", "http://ex.org/x"))
                    v.literals.add(NodeFactory.createLiteralDT(lex, org.apache.jena.datatypes.TypeMapper.getInstance().getSafeTypeByName(dt)));
            }
            for (String l : langs) v.literals.add(NodeFactory.createLiteralLang("txt", l));
            return v;
        }

        <T> T pick(List<T> l, Random r) { return l.get(r.nextInt(l.size())); }

        Triple triple(Random r) {
            int k = r.nextInt(20);
            Node s = pick(nodes, r);
            if (k < 4) return Triple.create(s, RDF_TYPE, pick(classes, r));
            if (k == 4) return Triple.create(pick(classes, r), RDFS_SUBCLASS_OF, pick(classes, r));
            Node o = r.nextInt(3) == 0 ? pick(literals, r) : r.nextInt(4) == 0 ? pick(classes, r) : pick(nodes, r);
            return Triple.create(s, pick(preds, r), o);
        }
    }
}
