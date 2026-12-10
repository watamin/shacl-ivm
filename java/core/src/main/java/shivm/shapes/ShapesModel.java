package shivm.shapes;

import static shivm.rdf.Vocab.*;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.Triple;
import org.apache.jena.sparql.expr.RegexEngine;
import shivm.rdf.Dict;

/**
 * Parsed shapes graph. Recognizes shapes as in W3C SHACL section 2.1, parses targets,
 * paths and every SHACL Core component, detects recursion and unsupported features, and
 * assigns canonical shape identities (IRI, or a content hash for blank-node shapes).
 */
public final class ShapesModel {
    public final Dict dict;
    public final List<Shape> shapes = new ArrayList<>();
    public final Map<Node, Shape> byNode = new HashMap<>();
    /** Non-deactivated shapes with targets, supported or not. */
    public final List<Shape> top = new ArrayList<>();
    /** Shapes consulted for conformance, dependencies first. */
    public final List<Shape> referencedBottomUp = new ArrayList<>();
    public final Strings strings = new Strings();

    private final org.apache.jena.graph.Graph sg;
    private final Map<Shape, List<Node>> closedIgnored = new HashMap<>();
    private final Map<Shape, boolean[]> qualifiedPending = new HashMap<>();

    private static final List<Node> PARAMS = List.of(CLASS, DATATYPE, NODE_KIND, MIN_COUNT, MAX_COUNT,
            MIN_EXCLUSIVE, MIN_INCLUSIVE, MAX_EXCLUSIVE, MAX_INCLUSIVE, MIN_LENGTH, MAX_LENGTH, PATTERN, FLAGS,
            LANGUAGE_IN, UNIQUE_LANG, EQUALS, DISJOINT, LESS_THAN, LESS_THAN_OR_EQUALS, NOT, AND, OR, XONE, NODE,
            PROPERTY, QUALIFIED_VALUE_SHAPE, QUALIFIED_MIN_COUNT, QUALIFIED_MAX_COUNT, QUALIFIED_DISJOINT, CLOSED,
            IGNORED_PROPERTIES, HAS_VALUE, IN, SPARQL);
    private static final List<Node> TARGET_PREDS = List.of(TARGET_NODE, TARGET_CLASS, TARGET_SUBJECTS_OF,
            TARGET_OBJECTS_OF, sh("target"));

    private ShapesModel(org.apache.jena.graph.Graph sg, Dict dict) {
        this.sg = sg;
        this.dict = dict;
    }

    public Shape shape(int id) { return shapes.get(id); }

    // ================================================================== parsing

    public static ShapesModel parse(org.apache.jena.graph.Graph sg, Dict dict) {
        ShapesModel m = new ShapesModel(sg, dict);
        m.collectShapes();
        for (Shape s : m.shapes) m.parseShape(s);
        for (Shape s : m.shapes) m.finishShape(s);
        m.analyzeDependencies();
        m.assignKeys();
        for (Shape s : m.shapes) if (s.isTop()) m.top.add(s);
        return m;
    }

    private List<Node> objects(Node s, Node p) {
        List<Node> out = new ArrayList<>();
        var it = sg.find(s, p, Node.ANY);
        while (it.hasNext()) out.add(it.next().getObject());
        return out;
    }

    private Node one(Node s, Node p) {
        List<Node> l = objects(s, p);
        return l.isEmpty() ? null : l.get(0);
    }

    private List<Node> list(Node head) {
        List<Node> out = new ArrayList<>();
        Set<Node> seen = new HashSet<>();
        Node cur = head;
        while (!cur.equals(RDF_NIL)) {
            if (!seen.add(cur)) throw new IllFormed("cyclic RDF list");
            Node f = one(cur, RDF_FIRST), r = one(cur, RDF_REST);
            if (f == null || r == null) throw new IllFormed("malformed RDF list");
            out.add(f);
            cur = r;
        }
        return out;
    }

    private Set<Node> customParams;

    /** Parameter predicates of custom constraint components (sh:ConstraintComponent ... sh:parameter [ sh:path p ]). */
    private Set<Node> customParams() {
        if (customParams != null) return customParams;
        customParams = new HashSet<>();
        Set<Node> core = new HashSet<>(PARAMS);
        var it = sg.find(Node.ANY, sh("parameter"), Node.ANY);
        while (it.hasNext()) {
            Node param = it.next().getObject();
            for (Node p : objects(param, PATH)) if (p.isURI() && !core.contains(p)) customParams.add(p);
        }
        return customParams;
    }

    private boolean isInstanceInSg(Node n, Node cls) {
        Deque<Node> todo = new ArrayDeque<>(objects(n, RDF_TYPE));
        Set<Node> seen = new HashSet<>();
        while (!todo.isEmpty()) {
            Node t = todo.pop();
            if (!seen.add(t)) continue;
            if (t.equals(cls)) return true;
            todo.addAll(objects(t, RDFS_SUBCLASS_OF));
        }
        return false;
    }

    private void collectShapes() {
        LinkedHashSet<Node> cand = new LinkedHashSet<>();
        for (Node cls : List.of(NODE_SHAPE, PROPERTY_SHAPE)) {
            // instances of the class or of its subclasses in the shapes graph
            Deque<Node> classes = new ArrayDeque<>(List.of(cls));
            Set<Node> seen = new HashSet<>();
            while (!classes.isEmpty()) {
                Node c = classes.pop();
                if (!seen.add(c)) continue;
                sg.find(Node.ANY, RDF_TYPE, c).forEach(t -> cand.add(t.getSubject()));
                sg.find(Node.ANY, RDFS_SUBCLASS_OF, c).forEach(t -> classes.add(t.getSubject()));
            }
        }
        for (Node p : TARGET_PREDS) sg.find(Node.ANY, p, Node.ANY).forEach(t -> cand.add(t.getSubject()));
        for (Node p : PARAMS) sg.find(Node.ANY, p, Node.ANY).forEach(t -> cand.add(t.getSubject()));
        for (Node p : List.of(NODE, PROPERTY, NOT, QUALIFIED_VALUE_SHAPE))
            sg.find(Node.ANY, p, Node.ANY).forEach(t -> cand.add(t.getObject()));
        for (Node p : List.of(AND, OR, XONE)) {
            for (Triple t : sg.find(Node.ANY, p, Node.ANY).toList()) {
                try { cand.addAll(list(t.getObject())); } catch (IllFormed e) { /* reported on the owning shape */ }
            }
        }
        // deterministic order independent of hash iteration: IRIs first (sorted), then blank nodes by first appearance
        List<Node> iris = new ArrayList<>(), others = new ArrayList<>();
        for (Node n : cand) {
            if (n.isURI()) iris.add(n); else if (n.isBlank()) others.add(n);
        }
        iris.sort(Comparator.comparing(Node::getURI));
        for (Node n : iris) addShape(n);
        for (Node n : others) addShape(n);
    }

    private void addShape(Node n) {
        if (byNode.containsKey(n)) return;
        Shape s = new Shape(shapes.size(), n);
        shapes.add(s);
        byNode.put(n, s);
    }

    private int shapeRef(Node n) {
        Shape s = byNode.get(n);
        if (s == null) throw new IllFormed("shape reference to non-shape " + n);
        return s.id;
    }

    private static boolean isTrue(Node n) {
        // only the literal true activates boolean parameters (W3C test uniqueLang-002: "1" does not)
        return n.isLiteral() && n.getLiteralLexicalForm().equals("true") && (XSD + "boolean").equals(n.getLiteralDatatypeURI());
    }

    private static long count(Node n) {
        if (!n.isLiteral()) throw new IllFormed("count is not a literal: " + n);
        try { return Long.parseLong(n.getLiteralLexicalForm().trim()); }
        catch (NumberFormatException e) { throw new IllFormed("count is not an integer: " + n); }
    }

    Path parsePath(Node n) {
        if (n.isURI()) return new Path.Pred(dict.intern(n));
        if (!n.isBlank()) throw new IllFormed("path is not an IRI or blank node: " + n);
        if (one(n, RDF_FIRST) != null) {
            List<Path> parts = new ArrayList<>();
            for (Node x : list(n)) parts.add(parsePath(x));
            if (parts.isEmpty()) throw new IllFormed("empty sequence path");
            return parts.size() == 1 ? parts.get(0) : new Path.Seq(parts);
        }
        Node x;
        if ((x = one(n, ALTERNATIVE_PATH)) != null) {
            List<Path> parts = new ArrayList<>();
            for (Node y : list(x)) parts.add(parsePath(y));
            if (parts.isEmpty()) throw new IllFormed("empty alternative path");
            return parts.size() == 1 ? parts.get(0) : new Path.Alt(parts);
        }
        if ((x = one(n, INVERSE_PATH)) != null) return new Path.Inv(parsePath(x));
        if ((x = one(n, ZERO_OR_MORE_PATH)) != null) return new Path.Star(parsePath(x));
        if ((x = one(n, ONE_OR_MORE_PATH)) != null) return new Path.Plus(parsePath(x));
        if ((x = one(n, ZERO_OR_ONE_PATH)) != null) return new Path.Opt(parsePath(x));
        throw new IllFormed("unrecognized path " + n);
    }

    /** Public entry for parsing sh:resultPath structures of external reports. */
    public Path parseExternalPath(org.apache.jena.graph.Graph g, Node n) {
        ShapesModel tmp = new ShapesModel(g, dict);
        return tmp.parsePath(n);
    }

    private void unsupported(Shape s, String why) { if (s.unsupported == null) s.unsupported = why; }

    private void parseShape(Shape s) {
        Node n = s.node;
        try {
            List<Node> paths = objects(n, PATH);
            if (paths.size() > 1) throw new IllFormed("multiple sh:path");
            if (paths.size() == 1) {
                s.path = parsePath(paths.get(0));
                s.nfa = PathNfa.compile(s.path);
                s.pathId = strings.id(Path.canonical(s.path, dict));
            }
            s.deactivated = objects(n, DEACTIVATED).stream().anyMatch(ShapesModel::isTrue);
            Node sev = one(n, SEVERITY);
            s.severity = strings.id(sev == null ? VIOLATION.getURI() : sev.isURI() ? sev.getURI() : ntc(sev));
            List<String> msgs = new ArrayList<>();
            for (Node m : objects(n, MESSAGE)) msgs.add(ntc(m));
            if (!msgs.isEmpty()) { Collections.sort(msgs); s.messages = strings.id(String.join("\n", msgs)); }

            for (Node o : objects(n, TARGET_NODE)) s.targets.add(new Target.NodeT(dict.intern(o)));
            for (Node o : objects(n, TARGET_CLASS)) s.targets.add(new Target.ClassT(dict.intern(o)));
            if (n.isURI() && isInstanceInSg(n, RDFS_CLASS)) s.targets.add(new Target.ClassT(dict.intern(n)));
            for (Node o : objects(n, TARGET_SUBJECTS_OF)) s.targets.add(new Target.SubjectsOfT(dict.intern(o)));
            for (Node o : objects(n, TARGET_OBJECTS_OF)) s.targets.add(new Target.ObjectsOfT(dict.intern(o)));
            if (!objects(n, sh("target")).isEmpty()) { s.customTarget = true; unsupported(s, "SHACL-AF custom target (sh:target)"); }
            if (!objects(n, sh("js")).isEmpty()) unsupported(s, "SHACL-JS constraint (sh:js)");
            for (Node p : customParams()) if (!objects(n, p).isEmpty()) { unsupported(s, "SHACL-AF custom constraint component"); break; }
            if (!objects(n, SPARQL).isEmpty()) unsupported(s, "SPARQL-based constraint (sh:sparql)");

            boolean ps = s.path != null;
            List<Component> cs = s.components;
            for (Node o : objects(n, CLASS)) cs.add(new Component.ClassC(dict.intern(o)));
            for (Node o : objects(n, DATATYPE)) {
                if (!o.isURI()) throw new IllFormed("sh:datatype must be an IRI");
                cs.add(new Component.DatatypeC(o.getURI()));
            }
            for (Node o : objects(n, NODE_KIND)) cs.add(new Component.NodeKindC(nodeKindMask(o)));
            if (ps) {
                for (Node o : objects(n, MIN_COUNT)) cs.add(new Component.MinCountC(count(o)));
                for (Node o : objects(n, MAX_COUNT)) cs.add(new Component.MaxCountC(count(o)));
            }
            for (Node o : objects(n, MIN_EXCLUSIVE)) cs.add(new Component.RangeC(Component.Kind.MIN_EXCLUSIVE, o));
            for (Node o : objects(n, MIN_INCLUSIVE)) cs.add(new Component.RangeC(Component.Kind.MIN_INCLUSIVE, o));
            for (Node o : objects(n, MAX_EXCLUSIVE)) cs.add(new Component.RangeC(Component.Kind.MAX_EXCLUSIVE, o));
            for (Node o : objects(n, MAX_INCLUSIVE)) cs.add(new Component.RangeC(Component.Kind.MAX_INCLUSIVE, o));
            for (Node o : objects(n, MIN_LENGTH)) cs.add(new Component.MinLengthC(count(o)));
            for (Node o : objects(n, MAX_LENGTH)) cs.add(new Component.MaxLengthC(count(o)));
            Node flags = one(n, FLAGS);
            String fl = flags == null ? "" : flags.getLiteralLexicalForm();
            for (Node o : objects(n, PATTERN)) {
                String re = o.getLiteralLexicalForm();
                cs.add(new Component.PatternC(re, fl, RegexEngine.create(re, fl.isEmpty() ? null : fl)));
            }
            for (Node o : objects(n, LANGUAGE_IN)) {
                List<String> ranges = new ArrayList<>();
                for (Node r : list(o)) ranges.add(r.getLiteralLexicalForm());
                cs.add(new Component.LanguageInC(ranges));
            }
            if (ps && objects(n, UNIQUE_LANG).stream().anyMatch(ShapesModel::isTrue)) cs.add(new Component.UniqueLangC());
            for (Node o : objects(n, EQUALS)) cs.add(new Component.PairC(Component.Kind.EQUALS, dict.intern(o)));
            for (Node o : objects(n, DISJOINT)) cs.add(new Component.PairC(Component.Kind.DISJOINT, dict.intern(o)));
            if (ps) {
                for (Node o : objects(n, LESS_THAN)) cs.add(new Component.PairC(Component.Kind.LESS_THAN, dict.intern(o)));
                for (Node o : objects(n, LESS_THAN_OR_EQUALS)) cs.add(new Component.PairC(Component.Kind.LESS_THAN_OR_EQUALS, dict.intern(o)));
            }
            for (Node o : objects(n, NOT)) cs.add(new Component.NotC(shapeRef(o)));
            for (Node o : objects(n, AND)) cs.add(new Component.AndC(shapeRefs(list(o))));
            for (Node o : objects(n, OR)) cs.add(new Component.OrC(shapeRefs(list(o))));
            for (Node o : objects(n, XONE)) cs.add(new Component.XoneC(shapeRefs(list(o))));
            for (Node o : objects(n, NODE)) cs.add(new Component.NodeC(shapeRef(o)));
            IntArrayList props = new IntArrayList();
            for (Node o : objects(n, PROPERTY)) {
                int id = shapeRef(o);
                if (shapes.get(id).node.equals(n)) throw new IllFormed("shape is its own property shape");
                props.add(id);
            }
            s.properties = props.toIntArray();
            if (ps && !objects(n, QUALIFIED_VALUE_SHAPE).isEmpty()) {
                Node qmin = one(n, QUALIFIED_MIN_COUNT), qmax = one(n, QUALIFIED_MAX_COUNT);
                boolean disjoint = objects(n, QUALIFIED_DISJOINT).stream().anyMatch(ShapesModel::isTrue);
                long min = qmin == null ? -1 : count(qmin), max = qmax == null ? -1 : count(qmax);
                if (min >= 0 || max >= 0) {
                    for (Node o : objects(n, QUALIFIED_VALUE_SHAPE))
                        cs.add(new Component.QualifiedC(shapeRef(o), min, max, disjoint, new int[0]));
                    if (disjoint) qualifiedPending.put(s, new boolean[]{true});
                }
            }
            if (objects(n, CLOSED).stream().anyMatch(ShapesModel::isTrue)) {
                List<Node> ignored = new ArrayList<>();
                for (Node o : objects(n, IGNORED_PROPERTIES)) ignored.addAll(list(o));
                closedIgnored.put(s, ignored);
            }
            for (Node o : objects(n, HAS_VALUE)) cs.add(new Component.HasValueC(dict.intern(o)));
            for (Node o : objects(n, IN)) {
                IntOpenHashSet terms = new IntOpenHashSet();
                for (Node t : list(o)) terms.add(dict.intern(t));
                cs.add(new Component.InC(terms));
            }
        } catch (IllFormed e) {
            unsupported(s, "ill-formed: " + e.getMessage());
        } catch (RuntimeException e) {
            unsupported(s, "ill-formed: " + e);
        }
    }

    private int[] shapeRefs(List<Node> nodes) {
        int[] a = new int[nodes.size()];
        for (int i = 0; i < a.length; i++) a[i] = shapeRef(nodes.get(i));
        return a;
    }

    private static int nodeKindMask(Node o) {
        if (o.equals(NK_IRI)) return 1;
        if (o.equals(NK_BLANK)) return 2;
        if (o.equals(NK_LITERAL)) return 4;
        if (o.equals(NK_BLANK_OR_IRI)) return 3;
        if (o.equals(NK_BLANK_OR_LITERAL)) return 6;
        if (o.equals(NK_IRI_OR_LITERAL)) return 5;
        throw new IllFormed("unknown node kind " + o);
    }

    /** Second pass: closed (needs the property shapes' paths) and qualified siblings. */
    private void finishShape(Shape s) {
        List<Node> ignored = closedIgnored.get(s);
        if (ignored != null) {
            IntOpenHashSet allowed = new IntOpenHashSet();
            for (int pid : s.properties) {
                Shape p = shapes.get(pid);
                if (p.path instanceof Path.Pred pr) allowed.add(pr.p());
            }
            for (Node i : ignored) allowed.add(dict.intern(i));
            s.components.add(new Component.ClosedC(allowed));
        }
        if (qualifiedPending.containsKey(s)) {
            // siblings: values of sh:property/sh:qualifiedValueShape of every parent, minus own qualified shapes
            IntOpenHashSet own = new IntOpenHashSet();
            for (Component c : s.components) if (c instanceof Component.QualifiedC q) own.add(q.shape());
            IntOpenHashSet sib = new IntOpenHashSet();
            for (Shape parent : shapes) {
                boolean isParent = false;
                for (int pid : parent.properties) if (pid == s.id) isParent = true;
                if (!isParent) continue;
                for (int pid : parent.properties) {
                    for (Node q : objects(shapes.get(pid).node, QUALIFIED_VALUE_SHAPE)) {
                        Shape qs = byNode.get(q);
                        if (qs != null && !own.contains(qs.id)) sib.add(qs.id);
                    }
                }
            }
            int[] sibs = sib.toIntArray();
            Arrays.sort(sibs);
            List<Component> cs = s.components;
            for (int i = 0; i < cs.size(); i++) {
                if (cs.get(i) instanceof Component.QualifiedC q && q.disjoint())
                    cs.set(i, new Component.QualifiedC(q.shape(), q.min(), q.max(), true, sibs));
            }
        }
        IntOpenHashSet refs = new IntOpenHashSet();
        for (Component c : s.components) {
            switch (c) {
                case Component.NotC x -> refs.add(x.shape());
                case Component.NodeC x -> refs.add(x.shape());
                case Component.AndC x -> { for (int y : x.shapes()) refs.add(y); }
                case Component.OrC x -> { for (int y : x.shapes()) refs.add(y); }
                case Component.XoneC x -> { for (int y : x.shapes()) refs.add(y); }
                case Component.QualifiedC x -> { refs.add(x.shape()); for (int y : x.siblings()) refs.add(y); }
                default -> {}
            }
        }
        s.conformanceRefs = refs.toIntArray();
        Arrays.sort(s.conformanceRefs);
        for (int r : s.conformanceRefs) shapes.get(r).referenced = true;
    }

    /** Recursion detection, propagation of unsupported status, bottom-up order of referenced shapes. */
    private void analyzeDependencies() {
        int n = shapes.size();
        int[] color = new int[n]; // 0 white, 1 grey, 2 black
        boolean[] onCycle = new boolean[n];
        List<Shape> post = new ArrayList<>();
        for (int i = 0; i < n; i++) if (color[i] == 0) dfs(i, color, onCycle, post, new ArrayDeque<>());
        for (int i = 0; i < n; i++) if (onCycle[i]) unsupported(shapes.get(i), "recursive shape reference");
        // propagate along dependencies in post-order (dependencies first)
        for (Shape s : post) {
            for (int d : deps(s)) {
                Shape t = shapes.get(d);
                if (t.unsupported != null && s.unsupported == null) s.unsupported = "depends on " + t + ": " + t.unsupported;
            }
        }
        for (Shape s : post) if (s.referenced) referencedBottomUp.add(s);
    }

    private int[] deps(Shape s) {
        int[] a = Arrays.copyOf(s.conformanceRefs, s.conformanceRefs.length + s.properties.length);
        System.arraycopy(s.properties, 0, a, s.conformanceRefs.length, s.properties.length);
        return a;
    }

    private void dfs(int i, int[] color, boolean[] onCycle, List<Shape> post, Deque<Integer> stack) {
        color[i] = 1;
        stack.push(i);
        for (int d : deps(shapes.get(i))) {
            if (color[d] == 0) dfs(d, color, onCycle, post, stack);
            else if (color[d] == 1) {
                for (int x : stack) { onCycle[x] = true; if (x == d) break; }
            }
        }
        stack.pop();
        color[i] = 2;
        post.add(shapes.get(i));
    }

    // ================================================================== canonical identities

    private void assignKeys() {
        Map<Integer, String> memo = new HashMap<>();
        for (Shape s : shapes) key(s, memo, new HashSet<>());
        for (Shape s : shapes) s.keyId = strings.id(s.key);
    }

    private String key(Shape s, Map<Integer, String> memo, Set<Integer> active) {
        String k = memo.get(s.id);
        if (k != null) return k;
        if (s.node.isURI()) { k = "<" + s.node.getURI() + ">"; memo.put(s.id, k); s.key = k; return k; }
        if (!active.add(s.id)) return "_:rec" + s.id;
        // injective encoding of the body: a JSON array of JSON strings (free text such as messages and regexes
        // cannot imitate a field or list separator)
        StringBuilder d = new StringBuilder("[");
        d.append(jq(s.path == null ? "N" : "P" + Path.canonical(s.path, dict))).append(',');
        d.append(s.deactivated).append(',').append(jq(strings.get(s.severity))).append(',');
        d.append(s.messages < 0 ? "null" : jq(strings.get(s.messages))).append(',');
        List<String> parts = new ArrayList<>();
        for (Target t : s.targets) parts.add(targetDesc(t));
        d.append(jl(parts)).append(',');
        parts = new ArrayList<>();
        for (Component c : s.components) parts.add(componentDesc(c, memo, active));
        d.append(jl(parts)).append(',');
        parts = new ArrayList<>();
        for (int p : s.properties) parts.add(key(shapes.get(p), memo, active));
        d.append(jl(parts)).append(']');
        active.remove(s.id);
        k = "_:" + sha256(d.toString()).substring(0, 20);
        memo.put(s.id, k);
        s.key = k;
        return k;
    }

    /** Canonical description of a shape's body (used by keys and certificates). */
    public String describe(Shape s) {
        StringBuilder d = new StringBuilder();
        List<String> parts = new ArrayList<>();
        for (Component c : s.components) parts.add(componentDesc(c, new HashMap<>(), new HashSet<>()));
        Collections.sort(parts);
        return d.append(parts).toString();
    }

    private String targetDesc(Target t) {
        return switch (t) {
            case Target.NodeT x -> "node=" + ntc(dict.node(x.node()));
            case Target.ClassT x -> "class=" + ntc(dict.node(x.cls()));
            case Target.SubjectsOfT x -> "subjectsOf=" + ntc(dict.node(x.p()));
            case Target.ObjectsOfT x -> "objectsOf=" + ntc(dict.node(x.p()));
        };
    }

    public String targetDescription(Target t) { return targetDesc(t); }

    private String componentDesc(Component c, Map<Integer, String> memo, Set<Integer> active) {
        return switch (c) {
            case Component.ClassC x -> "class=" + ntc(dict.node(x.cls()));
            case Component.DatatypeC x -> "datatype=<" + x.dt() + ">";
            case Component.NodeKindC x -> "nodeKind=" + x.mask();
            case Component.MinCountC x -> "minCount=" + x.n();
            case Component.MaxCountC x -> "maxCount=" + x.n();
            case Component.RangeC x -> x.kind().name() + "=" + ntc(x.bound());
            case Component.MinLengthC x -> "minLength=" + x.n();
            case Component.MaxLengthC x -> "maxLength=" + x.n();
            case Component.PatternC x -> "pattern=" + x.regex() + "/" + x.flags();
            case Component.LanguageInC x -> "languageIn=" + jlOrdered(x.ranges());
            case Component.UniqueLangC x -> "uniqueLang";
            case Component.PairC x -> x.kind().name() + "=" + ntc(dict.node(x.p()));
            case Component.NotC x -> "not=" + key(shapes.get(x.shape()), memo, active);
            case Component.AndC x -> "and=" + keys(x.shapes(), memo, active);
            case Component.OrC x -> "or=" + keys(x.shapes(), memo, active);
            case Component.XoneC x -> "xone=" + keys(x.shapes(), memo, active);
            case Component.NodeC x -> "node=" + key(shapes.get(x.shape()), memo, active);
            case Component.QualifiedC x -> "qualified=" + key(shapes.get(x.shape()), memo, active) + "," + x.min() + "," + x.max() + "," + x.disjoint();
            case Component.ClosedC x -> { List<String> l = new ArrayList<>(); var it = x.allowed().iterator(); while (it.hasNext()) l.add(ntc(dict.node(it.nextInt()))); yield "closed=" + jl(l); }
            case Component.HasValueC x -> "hasValue=" + ntc(dict.node(x.term()));
            case Component.InC x -> { List<String> l = new ArrayList<>(); var it = x.terms().iterator(); while (it.hasNext()) l.add(ntc(dict.node(it.nextInt()))); yield "in=" + jl(l); }
        };
    }

    public String componentDescription(Component c) { return componentDesc(c, new HashMap<>(), new HashSet<>()); }

    private String keys(int[] ids, Map<Integer, String> memo, Set<Integer> active) {
        List<String> l = new ArrayList<>();
        for (int i : ids) l.add(key(shapes.get(i), memo, active));
        return jlOrdered(l);
    }

    /** JSON string literal (escapes '"', '\\' and control characters): an injective rendering of free text. */
    public static String jq(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.append('"').toString();
    }

    /** JSON array of JSON strings in the given order (order-significant lists such as sh:and members). */
    public static String jlOrdered(List<String> l) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < l.size(); i++) { if (i > 0) sb.append(','); sb.append(jq(l.get(i))); }
        return sb.append(']').toString();
    }

    /** JSON array of the sorted strings (set-valued parameters). */
    public static String jl(List<String> l) {
        List<String> c = new ArrayList<>(l);
        Collections.sort(c);
        return jlOrdered(c);
    }

    /**
     * Parse-independent rendering for descriptions and keys: blank-node labels are not canonical, so every blank
     * node renders as "_:b". This is not injective; the verifier therefore rejects certificates in which a maintained
     * shape has a blank-node parameter or target (code BNODE_PARAM), so a bound plan never depends on it.
     */
    public static String ntc(Node n) {
        return n != null && n.isBlank() ? "_:b" : nt(n);
    }

    /** N-Triples-like canonical rendering of a term. */
    public static String nt(Node n) {
        if (n == null) return "null";
        if (n.isURI()) return "<" + n.getURI() + ">";
        if (n.isBlank()) return "_:" + n.getBlankNodeLabel();
        if (n.isLiteral()) {
            String lex = n.getLiteralLexicalForm().replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
            String lang = n.getLiteralLanguage();
            if (lang != null && !lang.isEmpty()) return "\"" + lex + "\"@" + lang;
            return "\"" + lex + "\"^^<" + n.getLiteralDatatypeURI() + ">";
        }
        return n.toString();
    }

    static String sha256(String s) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    public static final class IllFormed extends RuntimeException {
        public IllFormed(String m) { super(m); }
    }
}
