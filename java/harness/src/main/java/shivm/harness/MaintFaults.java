package shivm.harness;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.*;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.riot.RDFParser;
import shivm.cert.Certificate;
import shivm.eval.FullValidator;
import shivm.ivm.Maintainer;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.rdf.Vocab;
import shivm.shapes.Component;
import shivm.shapes.Path;
import shivm.shapes.PathNfa;
import shivm.shapes.Shape;
import shivm.shapes.ShapesModel;
import shivm.shapes.Target;
import shivm.verifier.Verifier;

/**
 * RQ6 v15: value of the certificate against plan faults, including faults that only matter for
 * maintenance (refresh order, conformance-reference edges, qualified siblings, footprint predicates,
 * stale plans). For each faulty plan we record whether its certificate bytes differ from the genuine
 * ones, whether the deployment path (verifier on the exact bytes + byte binding in the maintainer)
 * rejects it, and, running the faulty plan without that check, whether and when the maintained report
 * first differs from recomputation with the correct plan: at initialization (init-visible, caught by
 * any one-time comparison with an independent engine at deployment) or only after some update.
 * v18: the refresh order is no longer certified; a bound maintainer re-derives it (RuntimeIndex.bottomUp), so
 * refresh-order faults are accepted by the verifier and matter only unbound with -Dcache=1.
 * Usage: MaintFaults worlds horizon family(std|ref) [ops-regex]   (-Drouter=..., -Dcache=1)
 */
public final class MaintFaults {
    interface Mut { boolean apply(ShapesModel m, Random r); }

    /** One faulty deployment: the plan that would run, the raw shapes it runs against, and the certificate bytes. */
    record Deployment(ShapesModel plan, ShapesModel correct, byte[] raw, byte[] cert, String base) {}

    public static void main(String[] args) {
        int worlds = Integer.parseInt(args[0]), horizon = Integer.parseInt(args[1]);
        String family = args[2];
        String only = args.length > 3 ? args[3] : ".*";
        Map<String, Mut> ops = new LinkedHashMap<>();
        // ---- the 12 RQ6 operators (same random choices as PlanMutation)
        ops.put("path-drop-step", (m, r) -> PlanMutation.mutatePath(m, r, p -> p instanceof Path.Seq s ? s.parts().get(0) : null));
        ops.put("path-drop-inverse", (m, r) -> PlanMutation.mutatePath(m, r, p -> p instanceof Path.Inv i ? i.inner() : null));
        ops.put("path-add-inverse", (m, r) -> PlanMutation.mutatePath(m, r, p -> p instanceof Path.Pred ? new Path.Inv(p) : null));
        ops.put("path-star-to-plus", (m, r) -> PlanMutation.mutatePath(m, r, p -> p instanceof Path.Star s ? new Path.Plus(s.inner()) : null));
        ops.put("path-alt-drop-branch", (m, r) -> PlanMutation.mutatePath(m, r, p -> p instanceof Path.Alt a ? a.parts().get(0) : null));
        ops.put("component-drop", (m, r) -> {
            List<Shape> l = m.shapes.stream().filter(s -> !s.components.isEmpty()).toList();
            if (l.isEmpty()) return false;
            Shape s = l.get(r.nextInt(l.size()));
            s.components.remove(r.nextInt(s.components.size()));
            return true;
        });
        ops.put("count-off-by-one", (m, r) -> {
            for (Shape s : PlanMutation.shuffled(m.shapes, r)) for (int i = 0; i < s.components.size(); i++) {
                Component c = s.components.get(i);
                if (c instanceof Component.MinCountC x) { s.components.set(i, new Component.MinCountC(x.n() + 1)); return true; }
                if (c instanceof Component.MaxCountC x) { s.components.set(i, new Component.MaxCountC(Math.max(0, x.n() - 1))); return true; }
            }
            return false;
        });
        ops.put("class-swap", (m, r) -> {
            int c0 = m.dict.intern(org.apache.jena.graph.NodeFactory.createURI(RandomWorld.EX + "C0"));
            int c1 = m.dict.intern(org.apache.jena.graph.NodeFactory.createURI(RandomWorld.EX + "C1"));
            for (Shape s : PlanMutation.shuffled(m.shapes, r)) for (int i = 0; i < s.components.size(); i++) {
                if (s.components.get(i) instanceof Component.ClassC x) { s.components.set(i, new Component.ClassC(c0 == x.cls() ? c1 : c0)); return true; }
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
            for (Shape s : PlanMutation.shuffled(m.shapes, r)) for (int i = 0; i < s.targets.size(); i++)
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
            for (Shape s : PlanMutation.shuffled(m.shapes, r)) for (int i = 0; i < s.components.size(); i++)
                if (s.components.get(i) instanceof Component.AndC x) { s.components.set(i, new Component.OrC(x.shapes())); return true; }
            return false;
        });
        // ---- maintenance-specific operators: plan elements read by covers and cache refresh only
        ops.put("refresh-order-swap-dependent", (m, r) -> {
            // move a referenced shape before one of its (transitive) dependencies
            List<Shape> o = m.referencedBottomUp;
            List<int[]> pairs = new ArrayList<>();
            for (int i = 0; i < o.size(); i++) for (int j = i + 1; j < o.size(); j++)
                if (dependsOn(m, o.get(j), o.get(i))) pairs.add(new int[]{i, j});
            if (pairs.isEmpty()) return false;
            int[] p = pairs.get(r.nextInt(pairs.size()));
            Shape moved = o.remove(p[1]);
            o.add(p[0], moved);
            return true;
        });
        ops.put("refresh-order-reverse", (m, r) -> {
            if (m.referencedBottomUp.size() < 2) return false;
            Collections.reverse(m.referencedBottomUp);
            return true;
        });
        ops.put("ref-edge-drop", (m, r) -> {
            // a conformance reference missing from the dependency data (component itself intact)
            List<Shape> l = m.shapes.stream().filter(s -> s.conformanceRefs.length > 0).toList();
            if (l.isEmpty()) return false;
            Shape s = l.get(r.nextInt(l.size()));
            int k = r.nextInt(s.conformanceRefs.length);
            int[] a = new int[s.conformanceRefs.length - 1];
            for (int i = 0, j = 0; i < s.conformanceRefs.length; i++) if (i != k) a[j++] = s.conformanceRefs[i];
            s.conformanceRefs = a;
            return true;
        });
        ops.put("sibling-drop-component", (m, r) -> {
            // bug in the sibling computation: the qualified component and the derived references lose the siblings
            for (Shape s : PlanMutation.shuffled(m.shapes, r)) {
                boolean hit = false;
                Set<Integer> dropped = new HashSet<>();
                for (int i = 0; i < s.components.size(); i++)
                    if (s.components.get(i) instanceof Component.QualifiedC q && q.disjoint() && q.siblings().length > 0) {
                        for (int y : q.siblings()) dropped.add(y);
                        s.components.set(i, new Component.QualifiedC(q.shape(), q.min(), q.max(), true, new int[0]));
                        hit = true;
                    }
                if (!hit) continue;
                Set<Integer> still = new HashSet<>();
                for (Component c : s.components) still.addAll(refsOf(c));
                s.conformanceRefs = Arrays.stream(s.conformanceRefs).filter(x -> !dropped.contains(x) || still.contains(x)).toArray();
                return true;
            }
            return false;
        });
        ops.put("sibling-drop-deps-only", (m, r) -> {
            // siblings evaluated correctly but missing from the dependency data used by covers
            for (Shape s : PlanMutation.shuffled(m.shapes, r)) {
                Set<Integer> sib = new HashSet<>(), other = new HashSet<>();
                for (Component c : s.components) {
                    if (c instanceof Component.QualifiedC q && q.disjoint()) { for (int y : q.siblings()) sib.add(y); other.add(q.shape()); }
                    else other.addAll(refsOf(c));
                }
                sib.removeAll(other);
                if (sib.isEmpty()) continue;
                s.conformanceRefs = Arrays.stream(s.conformanceRefs).filter(x -> !sib.contains(x)).toArray();
                return true;
            }
            return false;
        });
        ops.put("footprint-pair-pred-swap", (m, r) -> {
            for (Shape s : PlanMutation.shuffled(m.shapes, r)) for (int i = 0; i < s.components.size(); i++)
                if (s.components.get(i) instanceof Component.PairC x) {
                    int q;
                    do { q = m.dict.intern(org.apache.jena.graph.NodeFactory.createURI(RandomWorld.EX + "p" + r.nextInt(4))); } while (q == x.p());
                    s.components.set(i, new Component.PairC(x.kind(), q));
                    return true;
                }
            return false;
        });
        ops.put("footprint-nfa-pred-index-drop", (m, r) -> {
            // derived runtime index of the automaton (not serialized): drop one predicate from PathNfa.preds
            List<Shape> l = m.shapes.stream().filter(s -> s.nfa != null && !s.nfa.preds.isEmpty()).toList();
            if (l.isEmpty()) return false;
            Shape s = l.get(r.nextInt(l.size()));
            int[] ps = s.nfa.preds.toIntArray();
            Arrays.sort(ps);
            s.nfa.preds.remove(ps[r.nextInt(ps.length)]);
            return true;
        });
        ops.put("derived-simplepred-wrong", (m, r) -> {
            // derived single-predicate bypass points at another predicate (automaton itself intact)
            List<Shape> l = m.shapes.stream().filter(s -> s.nfa != null && s.nfa.simplePred >= 0).toList();
            if (l.isEmpty()) return false;
            Shape s = l.get(r.nextInt(l.size()));
            int q;
            do { q = m.dict.intern(org.apache.jena.graph.NodeFactory.createURI(RandomWorld.EX + "p" + r.nextInt(4))); } while (q == s.nfa.simplePred);
            s.nfa.simplePred = q;
            return true;
        });
        ops.put("derived-pattern-engine-wrong", (m, r) -> {
            // compiled regex engine disagrees with the serialized regex/flags (e.g. flags ignored by a compiler bug)
            for (Shape s : PlanMutation.shuffled(m.shapes, r)) for (int i = 0; i < s.components.size(); i++)
                if (s.components.get(i) instanceof Component.PatternC x) {
                    String other = x.regex().equals("^a") ? "b$" : "^a";
                    s.components.set(i, new Component.PatternC(x.regex(), x.flags(), org.apache.jena.sparql.expr.RegexEngine.create(other, null)));
                    return true;
                }
            return false;
        });
        // stale plans are handled separately (they need an edited shapes graph)
        List<String> stale = List.of("stale-cert-shapes-edited", "stale-plan-rehashed", "stale-in-memory-plan");

        System.out.println("family\toperator\tworlds\tapplicable\tcertUnchanged\trejected\trejectCodes\tdivergedWithoutCheck\tinitVisible\tupdateOnly\tdivergedBy30\twrongButAccepted\twrongButAcceptedCertUnchanged\tmedianFirstDivergence\twrongWhenDeployedBound");
        List<String> names = new ArrayList<>(ops.keySet());
        names.addAll(stale);
        for (String name : names) {
            if (!name.matches(only)) continue;
            int wrongDeployed = 0, applicable = 0, unchanged = 0, rejected = 0, diverged = 0, init = 0, upd = 0, by30 = 0, wrongAcc = 0, wrongAccUnchanged = 0;
            Map<String, Integer> codes = new TreeMap<>();
            List<Integer> firsts = new ArrayList<>();
            for (long seed = 1; seed <= worlds; seed++) {
                RandomWorld w = new RandomWorld(seed, 8, 4, 4, 2);
                var sg = family.equals("std") ? w.randomShapes(1 + w.r.nextInt(4), 1 + w.r.nextInt(3)) : w.randomShapes(3 + w.r.nextInt(4), 1 + w.r.nextInt(3));
                if (family.equals("chain")) addChain(w);
                if (family.equals("qual")) addQualified(w);
                byte[] raw = turtle(sg);
                String base = "http://ex.org/world/" + seed;
                List<Triple> data = w.randomGraph(10 + w.r.nextInt(30));
                Dict d = new Dict();
                ShapesModel correct = ShapesModel.parse(parse(raw, base), d);
                if (correct.shapes.stream().anyMatch(s -> s.unsupported != null)) continue;
                Deployment dep;
                Random r = new Random(seed * 31 + name.hashCode());
                if (stale.contains(name)) {
                    dep = staleDeployment(name, sg, raw, base, d, r);
                    if (dep == null) continue;
                } else {
                    ShapesModel faulty = ShapesModel.parse(parse(raw, base), d);
                    if (!ops.get(name).apply(faulty, r)) continue;
                    for (Shape s : faulty.shapes) if (s.path != null && name.startsWith("path-")) { s.nfa = PathNfa.compile(s.path); s.pathId = faulty.strings.id(Path.canonical(s.path, d)); }
                    dep = new Deployment(faulty, correct, raw, Certificate.utf8(Certificate.compile(faulty, raw, base)), base);
                }
                applicable++;
                // the plan that would run serializes, against the current shapes bytes, exactly like the correct plan
                boolean certUnchanged = Certificate.compile(dep.plan(), dep.raw(), dep.base()).equals(Certificate.compile(dep.correct(), dep.raw(), dep.base()));
                if (certUnchanged) unchanged++;
                // deployment check: verifier on the exact bytes, then byte binding of the plan that would run
                Verifier.Outcome o = Verifier.verify(dep.raw(), Lang.TURTLE, dep.cert());
                boolean accepted = o.accepted();
                Certificate.Binding binding = null;
                if (!accepted) for (String c : o.codes()) codes.merge(c, 1, Integer::sum);
                if (System.getProperty("debugCode") != null && o.codes().contains(System.getProperty("debugCode"))) System.err.println("DEBUG " + name + " seed=" + seed + " " + o.reasons());
                if (accepted) {
                    try { Certificate.checkBinding(dep.plan(), binding = new Certificate.Binding(dep.raw(), dep.base(), o.certificateSha256())); }
                    catch (Certificate.BindingException e) { accepted = false; codes.merge("BINDING", 1, Integer::sum); }
                }
                if (!accepted) rejected++;
                int first = firstDivergence(dep.plan(), dep.correct(), d, data, w, horizon, opts(seed));
                // deployment run: an accepted plan runs bound to the verified bytes (derived indexes rebuilt from them);
                // runs after the unchecked run (rebuild mutates the plan) and replays its update stream (fresh world with the same seed)
                if (accepted) {
                    RandomWorld w2 = replayWorld(seed, family);
                    List<Triple> data2 = w2.randomGraph(10 + w2.r.nextInt(30));
                    Maintainer.Options bo = opts(seed);
                    bo.binding = binding;
                    if (firstDivergence(dep.plan(), dep.correct(), d, data2, w2, horizon, bo) >= 0) wrongDeployed++;
                }
                if (first >= 0) {
                    diverged++;
                    firsts.add(first);
                    if (first == 0) init++; else upd++;
                    if (first <= 30) by30++;
                    if (accepted) { wrongAcc++; if (certUnchanged) wrongAccUnchanged++; }
                }
            }
            Collections.sort(firsts);
            String med = firsts.isEmpty() ? "-" : Integer.toString(firsts.get(firsts.size() / 2));
            System.out.printf("%s\t%s\t%d\t%d\t%d\t%d\t%s\t%d\t%d\t%d\t%d\t%d\t%d\t%s\t%d%n", family, name, worlds, applicable, unchanged, rejected, codes,
                    diverged, init, upd, by30, wrongAcc, wrongAccUnchanged, med, wrongDeployed);
        }
    }

    /**
     * family "chain": a top property shape whose values must conform to Q2, with Q2 = not Q1, Q1 = node Q0,
     * Q0 = class C: conformance caches of Q2, Q1 and Q0 hold entries for the same value nodes, so the
     * refresh order and the reference edges matter after rdf:type / rdfs:subClassOf updates.
     */
    static void addChain(RandomWorld w) {
        Node q0 = RandomWorld.iri("Q0"), q1 = RandomWorld.iri("Q1"), q2 = RandomWorld.iri("Q2"), top = RandomWorld.iri("QT"), ps = RandomWorld.iri("QTP");
        w.add(q0, Vocab.RDF_TYPE, Vocab.NODE_SHAPE);
        w.add(q0, Vocab.CLASS, w.pick(w.classes));
        w.add(q1, Vocab.RDF_TYPE, Vocab.NODE_SHAPE);
        w.add(q1, Vocab.NODE, q0);
        w.add(q2, Vocab.RDF_TYPE, Vocab.NODE_SHAPE);
        w.add(q2, w.r.nextBoolean() ? Vocab.NOT : Vocab.NODE, q1);
        w.add(top, Vocab.RDF_TYPE, Vocab.NODE_SHAPE);
        w.add(top, Vocab.TARGET_SUBJECTS_OF, w.pick(w.preds));
        w.add(top, Vocab.PROPERTY, ps);
        w.add(ps, Vocab.PATH, w.pick(w.preds));
        w.add(ps, Vocab.NODE, q2);
    }

    /**
     * family "qual": a top shape with two property shapes whose qualified value shapes are declared disjoint,
     * so each qualified component has the other's shape as sibling. QA tests a class, QB a property of the value.
     */
    static void addQualified(RandomWorld w) {
        Node top = RandomWorld.iri("QS"), pa = RandomWorld.iri("QPA"), pb = RandomWorld.iri("QPB"), qa = RandomWorld.iri("QA"), qb = RandomWorld.iri("QB"), qbp = RandomWorld.iri("QBP");
        Node yes = org.apache.jena.graph.NodeFactory.createLiteralDT("true", org.apache.jena.datatypes.xsd.XSDDatatype.XSDboolean);
        w.add(qa, Vocab.RDF_TYPE, Vocab.NODE_SHAPE);
        w.add(qa, Vocab.CLASS, w.pick(w.classes));
        w.add(qb, Vocab.RDF_TYPE, Vocab.NODE_SHAPE);
        w.add(qb, Vocab.PROPERTY, qbp);
        w.add(qbp, Vocab.PATH, w.pick(w.preds));
        w.add(qbp, Vocab.MIN_COUNT, w.intLit(1));
        w.add(top, Vocab.RDF_TYPE, Vocab.NODE_SHAPE);
        w.add(top, Vocab.TARGET_SUBJECTS_OF, w.pick(w.preds));
        for (Node[] x : new Node[][]{{pa, qa}, {pb, qb}}) {
            w.add(top, Vocab.PROPERTY, x[0]);
            w.add(x[0], Vocab.PATH, w.pick(w.preds));
            w.add(x[0], Vocab.QUALIFIED_VALUE_SHAPE, x[1]);
            w.add(x[0], w.r.nextBoolean() ? Vocab.QUALIFIED_MIN_COUNT : Vocab.QUALIFIED_MAX_COUNT, w.intLit(1));
            w.add(x[0], Vocab.QUALIFIED_DISJOINT, yes);
        }
    }

    /** v17 runs: -Drouter=COST|NEVER|ALWAYS|RANDOM and -Dcache=1 select maintainer options (defaults = Options()). */
    static Maintainer.Options opts(long seed) {
        Maintainer.Options o = new Maintainer.Options();
        if (System.getProperty("router") != null) { o.router = Maintainer.Router.valueOf(System.getProperty("router")); o.routerSeed = seed; }
        if (System.getProperty("cache") != null) o.conformanceCache = "1".equals(System.getProperty("cache"));
        return o;
    }

    static Set<Integer> refsOf(Component c) {
        Set<Integer> s = new HashSet<>();
        switch (c) {
            case Component.NotC x -> s.add(x.shape());
            case Component.NodeC x -> s.add(x.shape());
            case Component.AndC x -> { for (int y : x.shapes()) s.add(y); }
            case Component.OrC x -> { for (int y : x.shapes()) s.add(y); }
            case Component.XoneC x -> { for (int y : x.shapes()) s.add(y); }
            case Component.QualifiedC x -> { s.add(x.shape()); for (int y : x.siblings()) s.add(y); }
            default -> {}
        }
        return s;
    }

    /** True when a consults b (transitively, via conformance references and nested property shapes). */
    static boolean dependsOn(ShapesModel m, Shape a, Shape b) {
        Deque<Integer> q = new ArrayDeque<>();
        for (int x : a.conformanceRefs) q.add(x);
        for (int x : a.properties) q.add(x);
        Set<Integer> seen = new HashSet<>();
        while (!q.isEmpty()) {
            int x = q.poll();
            if (!seen.add(x)) continue;
            if (x == b.id) return true;
            for (int y : m.shape(x).conformanceRefs) q.add(y);
            for (int y : m.shape(x).properties) q.add(y);
        }
        return false;
    }

    static final Set<String> EDITABLE = Set.of("minCount", "maxCount", "class", "datatype", "nodeKind", "targetClass", "targetNode",
            "targetSubjectsOf", "targetObjectsOf", "node", "not", "hasValue", "pattern", "minLength", "maxLength", "equals", "disjoint",
            "lessThan", "lessThanOrEquals", "minInclusive", "maxInclusive", "minExclusive", "maxExclusive", "closed", "qualifiedMinCount",
            "qualifiedMaxCount", "uniqueLang", "severity", "deactivated");

    /**
     * Stale plans: the shapes graph S0 was edited to S1 (one constraint or target triple removed) after the plan
     * was compiled from S0. Three deployments of the stale plan P0 against S1:
     *  stale-cert-shapes-edited: the cached certificate of P0 (bound to S0's hash) is presented with S1;
     *  stale-plan-rehashed: a plan cache keyed wrongly re-emits P0 with S1's hash;
     *  stale-in-memory-plan: S1's genuine certificate is verified, but the maintainer runs the cached P0.
     */
    static Deployment staleDeployment(String name, org.apache.jena.graph.Graph s0, byte[] raw0, String base, Dict d, Random r) {
        List<Triple> cands = new ArrayList<>();
        for (Triple t : s0.find().toList())
            if (t.getPredicate().getURI().startsWith(Vocab.SH) && EDITABLE.contains(t.getPredicate().getURI().substring(Vocab.SH.length()))) cands.add(t);
        if (cands.isEmpty()) return null;
        cands.sort(Comparator.comparing(Triple::toString));
        org.apache.jena.graph.Graph s1 = org.apache.jena.sparql.graph.GraphFactory.createDefaultGraph();
        s0.find().forEach(s1::add);
        s1.delete(cands.get(r.nextInt(cands.size())));
        byte[] raw1 = turtle(s1);
        ShapesModel m1 = ShapesModel.parse(parse(raw1, base), d);
        if (m1.shapes.stream().anyMatch(s -> s.unsupported != null)) return null;
        ShapesModel m0 = ShapesModel.parse(parse(raw0, base), d);
        byte[] genuine1 = Certificate.utf8(Certificate.compile(m1, raw1, base));
        return switch (name) {
            case "stale-cert-shapes-edited" -> new Deployment(m0, m1, raw1, Certificate.utf8(Certificate.compile(m0, raw0, base)), base);
            case "stale-plan-rehashed" -> new Deployment(m0, m1, raw1, Certificate.utf8(Certificate.compile(m0, raw1, base)), base);
            default -> new Deployment(m0, m1, raw1, genuine1, base);   // verified bytes are genuine; the binding must catch m0
        };
    }

    static byte[] turtle(org.apache.jena.graph.Graph g) {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        RDFDataMgr.write(bo, g, Lang.TURTLE);
        return bo.toByteArray();
    }

    static org.apache.jena.graph.Graph parse(byte[] raw, String base) {
        return RDFParser.source(new ByteArrayInputStream(raw)).lang(Lang.TURTLE).base(base).toGraph();
    }

    /** -1 if the faulty plan's maintained report equals the correct recomputation throughout; 0 at initialization; k after update k. */
    /** A world in the state right after shape generation for (seed, family), so the data and update stream replay. */
    static RandomWorld replayWorld(long seed, String family) {
        RandomWorld w = new RandomWorld(seed, 8, 4, 4, 2);
        if (family.equals("std")) w.randomShapes(1 + w.r.nextInt(4), 1 + w.r.nextInt(3)); else w.randomShapes(3 + w.r.nextInt(4), 1 + w.r.nextInt(3));
        if (family.equals("chain")) addChain(w);
        if (family.equals("qual")) addQualified(w);
        return w;
    }

    static int firstDivergence(ShapesModel faulty, ShapesModel correct, Dict d, List<Triple> data, RandomWorld w, int steps, Maintainer.Options opts) {
        Graph g = new Graph();
        Set<Triple> cur = new LinkedHashSet<>(data);
        for (Triple t : cur) g.add(d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject()));
        Maintainer mt;
        try {
            mt = new Maintainer(g, d, faulty, opts);
            mt.initialize();
        } catch (RuntimeException e) { return 0; }
        if (!PlanMutation.same(mt, faulty, g, d, correct)) return 0;
        for (int i = 1; i <= steps; i++) {
            List<Triple>[] u = w.randomUpdate(new ArrayList<>(cur), 5);
            List<int[]> del = new ArrayList<>(), ins = new ArrayList<>();
            for (Triple t : u[0]) del.add(DiffTest.enc(d, t));
            for (Triple t : u[1]) ins.add(DiffTest.enc(d, t));
            try { mt.apply(del, ins); } catch (RuntimeException e) { return i; }
            for (Triple t : u[0]) cur.remove(t);
            cur.addAll(u[1]);
            if (!PlanMutation.same(mt, faulty, g, d, correct)) return i;
        }
        return -1;
    }
}
