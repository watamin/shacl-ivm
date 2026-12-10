package shivm.harness;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.*;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.riot.RDFParser;
import shivm.cert.Certificate;
import shivm.eval.FullValidator;
import shivm.ivm.Maintainer;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.shapes.Component;
import shivm.shapes.Path;
import shivm.shapes.PathNfa;
import shivm.shapes.Shape;
import shivm.shapes.ShapesModel;
import shivm.shapes.Target;
import shivm.verifier.Verifier;

/**
 * RQ6: value of independent verification. Simulated compiler bugs mutate the compiled plan
 * (path automaton, components, targets, nesting); the certificate is emitted from the faulty
 * plan. For each mutant we record (a) whether maintenance driven by the faulty plan silently
 * diverges from the correct report on a random update stream and (b) whether the independent
 * verifier rejects the certificate.
 * Usage: PlanMutation worlds steps
 */
public final class PlanMutation {
    interface Mut { boolean apply(ShapesModel m, Random r); }

    public static void main(String[] args) {
        int worlds = Integer.parseInt(args[0]), steps = Integer.parseInt(args[1]);
        Map<String, Mut> ops = new LinkedHashMap<>();
        ops.put("path-drop-step", (m, r) -> mutatePath(m, r, p -> p instanceof Path.Seq s ? s.parts().get(0) : null));
        ops.put("path-drop-inverse", (m, r) -> mutatePath(m, r, p -> p instanceof Path.Inv i ? i.inner() : null));
        ops.put("path-add-inverse", (m, r) -> mutatePath(m, r, p -> p instanceof Path.Pred ? new Path.Inv(p) : null));
        ops.put("path-star-to-plus", (m, r) -> mutatePath(m, r, p -> p instanceof Path.Star s ? new Path.Plus(s.inner()) : null));
        ops.put("path-alt-drop-branch", (m, r) -> mutatePath(m, r, p -> p instanceof Path.Alt a ? a.parts().get(0) : null));
        ops.put("component-drop", (m, r) -> {
            List<Shape> l = m.shapes.stream().filter(s -> !s.components.isEmpty()).toList();
            if (l.isEmpty()) return false;
            Shape s = l.get(r.nextInt(l.size()));
            s.components.remove(r.nextInt(s.components.size()));
            return true;
        });
        ops.put("count-off-by-one", (m, r) -> {
            for (Shape s : shuffled(m.shapes, r)) for (int i = 0; i < s.components.size(); i++) {
                Component c = s.components.get(i);
                if (c instanceof Component.MinCountC x) { s.components.set(i, new Component.MinCountC(x.n() + 1)); return true; }
                if (c instanceof Component.MaxCountC x) { s.components.set(i, new Component.MaxCountC(Math.max(0, x.n() - 1))); return true; }
            }
            return false;
        });
        ops.put("class-swap", (m, r) -> {
            for (Shape s : shuffled(m.shapes, r)) for (int i = 0; i < s.components.size(); i++) {
                if (s.components.get(i) instanceof Component.ClassC x) {
                    s.components.set(i, new Component.ClassC(m.dict.intern(org.apache.jena.graph.NodeFactory.createURI(RandomWorld.EX + "C0")) == x.cls()
                            ? m.dict.intern(org.apache.jena.graph.NodeFactory.createURI(RandomWorld.EX + "C1"))
                            : m.dict.intern(org.apache.jena.graph.NodeFactory.createURI(RandomWorld.EX + "C0"))));
                    return true;
                }
            }
            return false;
        });
        ops.put("target-drop", (m, r) -> {
            List<Shape> l = m.shapes.stream().filter(s -> s.targets.size() > 1).toList();
            if (l.isEmpty()) return false;
            Shape s = l.get(r.nextInt(l.size()));
            s.targets.remove(r.nextInt(s.targets.size()));
            return true;
        });
        ops.put("target-class-to-node", (m, r) -> {
            for (Shape s : shuffled(m.shapes, r)) for (int i = 0; i < s.targets.size(); i++)
                if (s.targets.get(i) instanceof Target.ClassT x) { s.targets.set(i, new Target.NodeT(x.cls())); return true; }
            return false;
        });
        ops.put("nested-property-drop", (m, r) -> {
            List<Shape> l = m.shapes.stream().filter(s -> s.properties.length > 0).toList();
            if (l.isEmpty()) return false;
            Shape s = l.get(r.nextInt(l.size()));
            s.properties = Arrays.copyOf(s.properties, s.properties.length - 1);
            return true;
        });
        ops.put("and-to-or", (m, r) -> {
            for (Shape s : shuffled(m.shapes, r)) for (int i = 0; i < s.components.size(); i++)
                if (s.components.get(i) instanceof Component.AndC x) { s.components.set(i, new Component.OrC(x.shapes())); return true; }
            return false;
        });

        System.out.println("operator\tmutants\tsilentlyWrongWithoutVerifier\trejectedByVerifier\twrongButAccepted");
        for (var op : ops.entrySet()) {
            int mutants = 0, wrong = 0, rejected = 0, wrongAccepted = 0;
            for (long seed = 1; seed <= worlds; seed++) {
                RandomWorld w = new RandomWorld(seed, 8, 4, 4, 2);
                var sg = w.randomShapes(1 + w.r.nextInt(4), 1 + w.r.nextInt(3));
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                RDFDataMgr.write(bo, sg, Lang.TURTLE);
                byte[] raw = bo.toByteArray();
                String base = "http://ex.org/world/" + seed;
                List<Triple> data = w.randomGraph(10 + w.r.nextInt(30));
                Dict d = new Dict();
                ShapesModel correct = ShapesModel.parse(parse(raw, base), d);
                ShapesModel faulty = ShapesModel.parse(parse(raw, base), d);
                if (correct.shapes.stream().anyMatch(s -> s.unsupported != null)) continue;
                if (!op.getValue().apply(faulty, new Random(seed * 31 + op.getKey().hashCode()))) continue;
                for (Shape s : faulty.shapes) if (s.path != null) { s.nfa = PathNfa.compile(s.path); s.pathId = faulty.strings.id(Path.canonical(s.path, d)); }
                mutants++;
                boolean accepted = Verifier.verify(raw, Lang.TURTLE, Certificate.compile(faulty, raw, base)).accepted();
                if (!accepted) rejected++;
                boolean diverged = diverges(faulty, correct, d, data, w, steps);
                if (diverged) wrong++;
                if (diverged && accepted) wrongAccepted++;
            }
            System.out.printf("%s\t%d\t%d\t%d\t%d%n", op.getKey(), mutants, wrong, rejected, wrongAccepted);
        }
    }

    static org.apache.jena.graph.Graph parse(byte[] raw, String base) {
        return RDFParser.source(new ByteArrayInputStream(raw)).lang(Lang.TURTLE).base(base).toGraph();
    }

    static <T> List<T> shuffled(List<T> l, Random r) { List<T> c = new ArrayList<>(l); Collections.shuffle(c, r); return c; }

    static boolean mutatePath(ShapesModel m, Random r, java.util.function.Function<Path, Path> f) {
        for (Shape s : shuffled(m.shapes, r)) {
            if (s.path == null) continue;
            Path p = rewriteFirst(s.path, f);
            if (p != null) { s.path = p; return true; }
        }
        return false;
    }

    /** Rewrites the first matching subpath (pre-order); null when nothing matched. */
    static Path rewriteFirst(Path p, java.util.function.Function<Path, Path> f) {
        Path q = f.apply(p);
        if (q != null) return q;
        return switch (p) {
            case Path.Pred x -> null;
            case Path.Inv x -> { Path y = rewriteFirst(x.inner(), f); yield y == null ? null : new Path.Inv(y); }
            case Path.Star x -> { Path y = rewriteFirst(x.inner(), f); yield y == null ? null : new Path.Star(y); }
            case Path.Plus x -> { Path y = rewriteFirst(x.inner(), f); yield y == null ? null : new Path.Plus(y); }
            case Path.Opt x -> { Path y = rewriteFirst(x.inner(), f); yield y == null ? null : new Path.Opt(y); }
            case Path.Seq x -> { for (int i = 0; i < x.parts().size(); i++) { Path y = rewriteFirst(x.parts().get(i), f); if (y != null) { List<Path> l = new ArrayList<>(x.parts()); l.set(i, y); yield new Path.Seq(l); } } yield null; }
            case Path.Alt x -> { for (int i = 0; i < x.parts().size(); i++) { Path y = rewriteFirst(x.parts().get(i), f); if (y != null) { List<Path> l = new ArrayList<>(x.parts()); l.set(i, y); yield new Path.Alt(l); } } yield null; }
        };
    }

    /** Runs maintenance with the faulty plan and compares with the correct snapshot report after every update. */
    static boolean diverges(ShapesModel faulty, ShapesModel correct, Dict d, List<Triple> data, RandomWorld w, int steps) {
        Graph g = new Graph();
        Set<Triple> cur = new LinkedHashSet<>(data);
        for (Triple t : cur) g.add(d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject()));
        Maintainer mt = new Maintainer(g, d, faulty, new Maintainer.Options());
        mt.initialize();
        if (!same(mt, faulty, g, d, correct)) return true;
        for (int i = 0; i < steps; i++) {
            List<Triple>[] u = w.randomUpdate(new ArrayList<>(cur), 5);
            List<int[]> del = new ArrayList<>(), ins = new ArrayList<>();
            for (Triple t : u[0]) del.add(DiffTest.enc(d, t));
            for (Triple t : u[1]) ins.add(DiffTest.enc(d, t));
            mt.apply(del, ins);
            for (Triple t : u[0]) cur.remove(t);
            cur.addAll(u[1]);
            if (!same(mt, faulty, g, d, correct)) return true;
        }
        return false;
    }

    static boolean same(Maintainer mt, ShapesModel faulty, Graph g, Dict d, ShapesModel correct) {
        // blank-node terms coming from the shapes graph get parse-specific labels in each model: compare with blank nodes anonymized
        return Reports.toStrings(mt.report(), d, faulty, true, true).equals(Reports.toStrings(FullValidator.validate(g, d, correct), d, correct, true, true));
    }
}
