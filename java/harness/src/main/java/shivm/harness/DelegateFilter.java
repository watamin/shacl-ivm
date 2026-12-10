package shivm.harness;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.apache.jena.query.Query;
import org.apache.jena.query.QueryFactory;
import org.apache.jena.sparql.expr.E_Exists;
import org.apache.jena.sparql.expr.E_NotExists;
import org.apache.jena.sparql.expr.Expr;
import org.apache.jena.sparql.expr.ExprFunctionOp;
import org.apache.jena.sparql.expr.ExprVisitorBase;
import org.apache.jena.sparql.syntax.Element;
import org.apache.jena.sparql.syntax.ElementFilter;
import org.apache.jena.sparql.syntax.ElementPathBlock;
import org.apache.jena.sparql.syntax.ElementSubQuery;
import org.apache.jena.sparql.syntax.ElementVisitorBase;
import org.apache.jena.sparql.syntax.ElementWalker;

/**
 * Relevance filter for delegated shapes: an over-approximation of the predicates whose triples the delegated
 * shapes (SHACL Core parts and SPARQL-based constraints) can read. A batch that changes no triple with one of
 * these predicates cannot change the delegated part of the report, so its revalidation is skipped.
 * The filter gives up (matchesAll) when a query uses a variable in predicate position, a negated property set,
 * a query that cannot be parsed, or sh:closed.
 */
public final class DelegateFilter {
    static final String SH = "http://www.w3.org/ns/shacl#";
    static final Pattern FULL_IRI = Pattern.compile("<([^<>\\s]+)>");
    static final Pattern PNAME = Pattern.compile("(?<![\\w?$<\"'])([A-Za-z][\\w\\-]*)?:([A-Za-z_][\\w\\-.]*[\\w\\-])?");

    public final Set<Node> preds = new HashSet<>();
    public boolean matchesAll;
    public String reason = "";

    public DelegateFilter(Graph shapes) {
        preds.add(NodeFactory.createURI("http://www.w3.org/1999/02/22-rdf-syntax-ns#type"));
        preds.add(NodeFactory.createURI("http://www.w3.org/2000/01/rdf-schema#subClassOf"));
        Map<String, String> prefixes = new HashMap<>();
        shapes.find().forEachRemaining(t -> {
            for (Node n : new Node[]{t.getSubject(), t.getPredicate(), t.getObject()})
                if (n.isURI() && !n.getURI().startsWith(SH)) preds.add(n);
            if (t.getPredicate().getURI().equals(SH + "closed") && t.getObject().isLiteral()
                    && t.getObject().getLiteralLexicalForm().equals("true")) giveUp("sh:closed");
        });
        // sh:declare [ sh:prefix "ex" ; sh:namespace "http://..."^^xsd:anyURI ]
        shapes.find(Node.ANY, NodeFactory.createURI(SH + "prefix"), Node.ANY).forEachRemaining(t -> {
            var ns = shapes.find(t.getSubject(), NodeFactory.createURI(SH + "namespace"), Node.ANY);
            if (ns.hasNext()) prefixes.put(t.getObject().getLiteralLexicalForm(), ns.next().getObject().getLiteralLexicalForm());
        });
        for (String prop : new String[]{"select", "ask"})
            shapes.find(Node.ANY, NodeFactory.createURI(SH + prop), Node.ANY).forEachRemaining(t -> query(t.getObject().getLiteralLexicalForm(), prefixes));
    }

    private void giveUp(String why) { if (!matchesAll) { matchesAll = true; reason = why; } }

    private void query(String text, Map<String, String> prefixes) {
        StringBuilder head = new StringBuilder();
        for (var e : prefixes.entrySet()) head.append("PREFIX ").append(e.getKey()).append(": <").append(e.getValue()).append(">\n");
        // textual over-approximation: every IRI constant mentioned in the query
        Matcher m = FULL_IRI.matcher(text);
        while (m.find()) preds.add(NodeFactory.createURI(m.group(1)));
        m = PNAME.matcher(text);
        while (m.find()) {
            String p = m.group(1) == null ? "" : m.group(1);
            if (prefixes.containsKey(p)) preds.add(NodeFactory.createURI(prefixes.get(p) + (m.group(2) == null ? "" : m.group(2))));
        }
        Query q;
        try {
            q = QueryFactory.create(head + text.replace("$this", "?this").replace("$currentShape", "?currentShape")
                    .replace("$shapesGraph", "?shapesGraph").replace("$PATH", "<urn:x-path>"));
        } catch (Exception e) { giveUp("unparsable query"); return; }
        walk(q.getQueryPattern());
    }

    private void walk(Element el) {
        if (el == null) return;
        ElementWalker.walk(el, new ElementVisitorBase() {
            @Override public void visit(ElementPathBlock b) {
                b.patternElts().forEachRemaining(tp -> {
                    if (tp.isTriple()) { if (!tp.getPredicate().isURI()) giveUp("variable predicate"); }
                    else {
                        String ps = tp.getPath().toString();
                        if (ps.contains("!")) giveUp("negated property set");
                        Matcher pm = FULL_IRI.matcher(ps);
                        while (pm.find()) preds.add(NodeFactory.createURI(pm.group(1)));
                    }
                });
            }
            @Override public void visit(ElementFilter f) { exists(f.getExpr()); }
            @Override public void visit(ElementSubQuery sq) { walk(sq.getQuery().getQueryPattern()); }
        });
    }

    private void exists(Expr e) {
        org.apache.jena.sparql.algebra.walker.Walker.walk(e, new ExprVisitorBase() {
            @Override public void visit(ExprFunctionOp op) {
                if (op instanceof E_Exists || op instanceof E_NotExists) walk(op.getElement());
            }
        });
    }

    /** Does the batch touch a predicate the delegated shapes may read? */
    public boolean relevant(Iterable<Triple> deletes, Iterable<Triple> inserts) {
        if (matchesAll) return true;
        for (Triple t : deletes) if (preds.contains(t.getPredicate())) return true;
        for (Triple t : inserts) if (preds.contains(t.getPredicate())) return true;
        return false;
    }

    /**
     * Splits a shapes graph into one part per root shape (a shape with a target): the root, everything reachable
     * from it (property and node shapes, lists, prefix declarations), with the targets of non-root shapes removed so
     * that each focus node is validated in exactly one part. The union of the parts' reports is the full report.
     */
    public static java.util.List<Graph> splitByRoot(Graph g) {
        Set<String> targetPreds = Set.of(SH + "targetClass", SH + "targetNode", SH + "targetSubjectsOf", SH + "targetObjectsOf");
        Node type = NodeFactory.createURI("http://www.w3.org/1999/02/22-rdf-syntax-ns#type");
        Node rdfsClass = NodeFactory.createURI("http://www.w3.org/2000/01/rdf-schema#Class");
        java.util.LinkedHashSet<Node> roots = new java.util.LinkedHashSet<>();
        g.find().forEachRemaining(t -> {
            if (targetPreds.contains(t.getPredicate().getURI())) roots.add(t.getSubject());
        });
        java.util.List<Graph> parts = new java.util.ArrayList<>();
        for (Node root : roots) {
            Graph part = org.apache.jena.sparql.graph.GraphFactory.createDefaultGraph();
            Set<Node> seen = new HashSet<>();
            java.util.ArrayDeque<Node> todo = new java.util.ArrayDeque<>();
            todo.add(root);
            while (!todo.isEmpty()) {
                Node x = todo.poll();
                if (!seen.add(x)) continue;
                g.find(x, Node.ANY, Node.ANY).forEachRemaining(t -> {
                    boolean target = targetPreds.contains(t.getPredicate().getURI())
                            || (t.getPredicate().equals(type) && t.getObject().equals(rdfsClass));
                    if (target && !x.equals(root)) return;
                    part.add(t);
                    Node o = t.getObject();
                    if ((o.isBlank() || o.isURI()) && g.contains(o, Node.ANY, Node.ANY)) todo.add(o);
                });
            }
            parts.add(part);
        }
        return parts;
    }
}
