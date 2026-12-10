package shivm.harness;

import static shivm.rdf.Vocab.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.apache.jena.datatypes.xsd.XSDDatatype;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.apache.jena.sparql.graph.GraphFactory;

/**
 * Grammar-based generator of random L5 shapes graphs, data graphs and update streams over a
 * deliberately small vocabulary, so that paths, classes, targets and nested shapes interact.
 */
public final class RandomWorld {
    static final String EX = "http://ex.org/";
    final Random r;
    final List<Node> preds = new ArrayList<>(), classes = new ArrayList<>(), nodes = new ArrayList<>(), literals = new ArrayList<>();
    final int depthLimit;
    /** When false, property shapes never get nested sh:property (Jena SHACL treats those differently from the spec). */
    public boolean nestPropertiesInProperties = true;
    /** When true, a quarter of the updates delete two chained rdfs:subClassOf edges at once (regression pattern). */
    public boolean chainDeletions = Boolean.getBoolean("chainDel");
    final java.util.Set<Node> nodeShapes = new java.util.HashSet<>();
    final java.util.Set<Node> hasQualified = new java.util.HashSet<>();

    public RandomWorld(long seed, int nNodes, int nPreds, int nClasses, int depthLimit) {
        r = new Random(seed);
        this.depthLimit = depthLimit;
        for (int i = 0; i < nPreds; i++) preds.add(iri("p" + i));
        for (int i = 0; i < nClasses; i++) classes.add(iri("C" + i));
        for (int i = 0; i < nNodes; i++) nodes.add(iri("n" + i));
        nodes.add(NodeFactory.createBlankNode("b0"));
        nodes.add(NodeFactory.createBlankNode("b1"));
        String[] ints = {"0", "1", "2", "5", "-3", "abc"};
        for (String s : ints) literals.add(NodeFactory.createLiteralDT(s, XSDDatatype.XSDinteger));
        literals.add(NodeFactory.createLiteralString("a"));
        literals.add(NodeFactory.createLiteralString("ab"));
        literals.add(NodeFactory.createLiteralString("B12"));
        literals.add(NodeFactory.createLiteralLang("x", "en"));
        literals.add(NodeFactory.createLiteralLang("y", "en"));
        literals.add(NodeFactory.createLiteralLang("z", "de"));
        literals.add(NodeFactory.createLiteralLang("w", "en-US"));
        literals.add(NodeFactory.createLiteralDT("2.5", XSDDatatype.XSDdecimal));
        literals.add(NodeFactory.createLiteralDT("true", XSDDatatype.XSDboolean));
        literals.add(NodeFactory.createLiteralDT("2020-01-01", XSDDatatype.XSDdate));
    }

    static Node iri(String local) { return NodeFactory.createURI(EX + local); }

    <T> T pick(List<T> l) { return l.get(r.nextInt(l.size())); }

    // ------------------------------------------------------------------ data

    Node randomObject() {
        int k = r.nextInt(10);
        if (k < 5) return pick(nodes);
        if (k < 6) return pick(classes);
        return pick(literals);
    }

    Triple randomTriple() {
        int k = r.nextInt(20);
        Node s = pick(nodes);
        if (k < 3) return Triple.create(s, RDF_TYPE, pick(classes));
        if (k == 3) return Triple.create(pick(classes), RDFS_SUBCLASS_OF, pick(classes));
        return Triple.create(s, pick(preds), randomObject());
    }

    public List<Triple> randomGraph(int n) {
        List<Triple> l = new ArrayList<>();
        for (int i = 0; i < n; i++) l.add(randomTriple());
        return l;
    }

    // ------------------------------------------------------------------ shapes

    final org.apache.jena.graph.Graph sg = GraphFactory.createDefaultGraph();
    int shapeCounter = 0, bnodeCounter = 0;

    void add(Node s, Node p, Node o) { sg.add(Triple.create(s, p, o)); }

    Node list(List<Node> items) {
        Node head = RDF_NIL;
        for (int i = items.size() - 1; i >= 0; i--) {
            Node cell = NodeFactory.createBlankNode("l" + (bnodeCounter++));
            add(cell, RDF_FIRST, items.get(i));
            add(cell, RDF_REST, head);
            head = cell;
        }
        return head;
    }

    Node bnode() { return NodeFactory.createBlankNode("s" + (bnodeCounter++)); }

    Node randomPath(int depth) {
        int k = depth >= 2 ? 0 : r.nextInt(12);
        switch (k) {
            case 0, 1, 2, 3, 4, 5: return pick(preds);
            case 6: { Node b = bnode(); add(b, INVERSE_PATH, randomPath(depth + 1)); return b; }
            case 7: return list(List.of(randomPath(depth + 1), randomPath(depth + 1)));
            case 8: { Node b = bnode(); add(b, ALTERNATIVE_PATH, list(List.of(randomPath(depth + 1), randomPath(depth + 1)))); return b; }
            case 9: { Node b = bnode(); add(b, ZERO_OR_MORE_PATH, randomPath(depth + 1)); return b; }
            case 10: { Node b = bnode(); add(b, ONE_OR_MORE_PATH, randomPath(depth + 1)); return b; }
            default: { Node b = bnode(); add(b, ZERO_OR_ONE_PATH, randomPath(depth + 1)); return b; }
        }
    }

    Node intLit(int i) { return NodeFactory.createLiteralDT(Integer.toString(i), XSDDatatype.XSDinteger); }
    Node bool(boolean b) { return NodeFactory.createLiteralDT(Boolean.toString(b), XSDDatatype.XSDboolean); }

    /** Adds a random body to shape s; refs are earlier shapes that may be referenced (keeps the graph acyclic). */
    void body(Node s, boolean property, int depth, List<Node> refs) {
        if (property) add(s, PATH, randomPath(0));
        int nc = 1 + r.nextInt(3);
        for (int i = 0; i < nc; i++) component(s, property, refs);
        if (!property) nodeShapes.add(s);
        if (depth < depthLimit && r.nextInt(3) == 0 && (!property || nestPropertiesInProperties)) {
            int np = 1 + r.nextInt(2);
            for (int i = 0; i < np; i++) {
                Node ps = r.nextBoolean() ? bnode() : iri("PS" + (shapeCounter++));
                add(s, PROPERTY, ps);
                body(ps, true, depth + 1, refs);
            }
        }
        if (r.nextInt(25) == 0) add(s, DEACTIVATED, bool(true));
        if (r.nextInt(8) == 0) add(s, SEVERITY, r.nextBoolean() ? sh("Warning") : sh("Info"));
        if (r.nextInt(8) == 0) add(s, MESSAGE, NodeFactory.createLiteralString("msg" + r.nextInt(2)));
    }

    void component(Node s, boolean property, List<Node> refs) {
        int k = r.nextInt(28);
        switch (k) {
            case 0, 1 -> add(s, CLASS, pick(classes));
            case 2 -> add(s, DATATYPE, NodeFactory.createURI(pick(List.of(XSD + "integer", XSD + "string", RDF + "langString", XSD + "boolean", XSD + "decimal"))));
            case 3 -> add(s, NODE_KIND, pick(List.of(NK_IRI, NK_BLANK, NK_LITERAL, NK_BLANK_OR_IRI, NK_BLANK_OR_LITERAL, NK_IRI_OR_LITERAL)));
            case 4, 5 -> { if (property) add(s, MIN_COUNT, intLit(r.nextInt(3))); else add(s, CLASS, pick(classes)); }
            case 6, 7 -> { if (property) add(s, MAX_COUNT, intLit(r.nextInt(3))); else add(s, NODE_KIND, NK_IRI); }
            case 8 -> add(s, pick(List.of(MIN_EXCLUSIVE, MIN_INCLUSIVE, MAX_EXCLUSIVE, MAX_INCLUSIVE)), intLit(r.nextInt(4) - 1));
            case 9 -> add(s, r.nextBoolean() ? MIN_LENGTH : MAX_LENGTH, intLit(r.nextInt(4)));
            case 10 -> { add(s, PATTERN, NodeFactory.createLiteralString(pick(List.of("^a", "b$", "^[0-9]+$", "n1")))); if (r.nextBoolean()) add(s, FLAGS, NodeFactory.createLiteralString("i")); }
            case 11 -> add(s, LANGUAGE_IN, list(List.of(NodeFactory.createLiteralString(pick(List.of("en", "de", "fr"))))));
            case 12 -> { if (property) add(s, UNIQUE_LANG, bool(true)); }
            case 13 -> add(s, r.nextBoolean() ? EQUALS : DISJOINT, pick(preds));
            case 14 -> { if (property) add(s, r.nextBoolean() ? LESS_THAN : LESS_THAN_OR_EQUALS, pick(preds)); }
            case 15, 16 -> {
                List<Node> nodeRefs = refs.stream().filter(nodeShapes::contains).toList();
                if (!nodeRefs.isEmpty()) add(s, NODE, pick(nodeRefs));
            }
            case 17 -> { if (!refs.isEmpty()) add(s, NOT, pick(refs)); }
            case 18 -> { if (!refs.isEmpty()) add(s, pick(List.of(AND, OR, XONE)), list(List.of(pick(refs), pick(refs)))); }
            case 19, 20 -> {
                if (property && !refs.isEmpty() && hasQualified.add(s)) {
                    add(s, QUALIFIED_VALUE_SHAPE, pick(refs));
                    if (r.nextBoolean()) add(s, QUALIFIED_MIN_COUNT, intLit(r.nextInt(3)));
                    else add(s, QUALIFIED_MAX_COUNT, intLit(r.nextInt(2)));
                    if (r.nextInt(3) == 0) add(s, QUALIFIED_DISJOINT, bool(true));
                }
            }
            case 21 -> {
                if (!property) {
                    add(s, CLOSED, bool(true));
                    if (r.nextBoolean()) add(s, IGNORED_PROPERTIES, list(List.of(RDF_TYPE)));
                }
            }
            case 22 -> add(s, HAS_VALUE, r.nextBoolean() ? pick(nodes.subList(0, nodes.size() - 2)) : pick(literals));
            case 23 -> add(s, IN, list(List.of(pick(nodes.subList(0, nodes.size() - 2)), pick(literals), pick(nodes.subList(0, nodes.size() - 2)))));
            default -> add(s, property ? CLASS : NODE_KIND, property ? pick(classes) : NK_BLANK_OR_IRI);
        }
    }

    /** Builds a shapes graph with nRef referencable shapes and nTop targeted shapes. */
    public org.apache.jena.graph.Graph randomShapes(int nRef, int nTop) {
        List<Node> refs = new ArrayList<>();
        for (int i = 0; i < nRef; i++) {
            Node s = r.nextBoolean() ? iri("R" + i) : bnode();
            boolean prop = r.nextInt(3) == 0;
            add(s, RDF_TYPE, prop ? PROPERTY_SHAPE : NODE_SHAPE);
            body(s, prop, 1, new ArrayList<>(refs));
            refs.add(s);
        }
        for (int i = 0; i < nTop; i++) {
            Node s = iri("S" + i);
            boolean prop = r.nextInt(3) == 0;
            add(s, RDF_TYPE, prop ? PROPERTY_SHAPE : NODE_SHAPE);
            int nt = 1 + r.nextInt(2);
            for (int t = 0; t < nt; t++) {
                switch (r.nextInt(4)) {
                    case 0 -> add(s, TARGET_NODE, r.nextBoolean() ? pick(nodes) : pick(literals));
                    case 1 -> add(s, TARGET_CLASS, pick(classes));
                    case 2 -> add(s, TARGET_SUBJECTS_OF, pick(preds));
                    default -> add(s, TARGET_OBJECTS_OF, pick(preds));
                }
            }
            body(s, prop, 0, refs);
        }
        return sg;
    }

    /** One update: mostly atomic, sometimes a batch; deletions favour existing triples. */
    public List<Triple>[] randomUpdate(List<Triple> current, int maxBatch) {
        @SuppressWarnings("unchecked") List<Triple>[] u = new List[]{new ArrayList<>(), new ArrayList<>()};
        if (chainDeletions && r.nextInt(4) == 0) {
            // regression pattern: delete two chained rdfs:subClassOf edges a ⊑ b ⊑ c in one batch (plus a type edge
            // onto a), so the instance status of a's instances w.r.t. c depends on deleted edges only
            List<Triple> subs = new ArrayList<>();
            for (Triple t : current) if (t.getPredicate().equals(RDFS_SUBCLASS_OF)) subs.add(t);
            java.util.Collections.shuffle(subs, r);
            for (Triple t1 : subs) for (Triple t2 : subs)
                if (t1 != t2 && t1.getObject().equals(t2.getSubject()) && !t1.getSubject().equals(t1.getObject())) {
                    u[0].add(t1); u[0].add(t2);
                    if (r.nextBoolean()) u[1].add(Triple.create(pick(nodes), RDF_TYPE, t1.getSubject()));
                    return u;
                }
        }
        int n = r.nextInt(10) < 6 ? 1 : 2 + r.nextInt(Math.max(1, maxBatch - 1));
        for (int i = 0; i < n; i++) {
            boolean del = r.nextBoolean();
            if (del) u[0].add(!current.isEmpty() && r.nextInt(10) < 8 ? pick(current) : randomTriple());
            else u[1].add(randomTriple());
        }
        return u;
    }
}
