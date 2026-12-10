package shivm.verifier;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.sparql.expr.RegexEngine;

/**
 * Independent certificate verifier. It shares no code with the compiler: it re-parses the raw
 * shapes graph, re-derives shape identities and canonical plans, checks the declared routes,
 * and checks that every certified path automaton accepts the same
 * language as an automaton it builds itself from the path expression (DFA equivalence),
 * which is all the maintenance algorithm relies on.
 */
public final class Verifier {
    private Verifier() {}

    /**
     * Reason codes. Every rejection reason starts with "CODE: ".
     * JSON_SYNTAX   certificate bytes are not strict UTF-8 JSON (trailing data, lenient syntax)
     * JSON_SCHEMA   duplicate key, unknown or missing field, or a field of the wrong type
     * SCHEMA, SEMANTICS, HASH   certificate format, semantic configuration, raw shapes binding
     * ROUTE         route of a top shape missing, altered or unjustified
     * PLAN          plan of a shape missing, altered or unjustified (all non-automaton fields)
     * NFA_MISSING   property shape without automaton, or node shape with one
     * NFA_FORM      automaton not in the form the maintainer executes (one integer start and one
     *               integer final state, state ids in range, at most 2^20 states, fwd/inv labels)
     * NFA_NOT_TRIM  a state is not reachable from start or cannot reach final
     * NFA_LANGUAGE  certified automaton does not accept the language of the path
     * BNODE_PARAM   a maintained shape has a blank-node parameter or target; blank-node labels are not canonical,
     *               so the certificate cannot say which blank node the plan uses (rejected; the file is delegated)
     * LIMIT         determinization budget exceeded (rejected; the deployment routes the file to DELEGATE)
     * INTERNAL      unexpected exception while verifying
     */
    public enum Code { JSON_SYNTAX, JSON_SCHEMA, SCHEMA, SEMANTICS, HASH, ROUTE, PLAN, NFA_MISSING, NFA_FORM, NFA_NOT_TRIM, NFA_LANGUAGE, BNODE_PARAM, LIMIT, INTERNAL }

    /** Cost counters of one verification. */
    public static final class Stats {
        public int automata, maxCertStates, maxDfaStates;
        public long maxPairs, totalPairs;
    }

    /** certificateSha256 is the digest of the exact bytes that were verified (null if they were not decodable). */
    public record Outcome(boolean accepted, List<String> reasons, Stats stats, String certificateSha256) {
        public Outcome(boolean accepted, List<String> reasons) { this(accepted, reasons, new Stats(), null); }
        /** Distinct reason codes of a rejection (empty when accepted). */
        public SortedSet<String> codes() {
            SortedSet<String> out = new TreeSet<>();
            for (String r : reasons) { int i = r.indexOf(':'); out.add(i < 0 ? r : r.substring(0, i)); }
            return out;
        }
    }

    static String why(Code c, String detail) { return c.name() + ": " + detail; }

    /** Pair budget of one automaton equivalence check (lazy determinization of both automata). */
    public static long PAIR_LIMIT = 1_000_000L;

    static final class LimitExceeded extends RuntimeException { LimitExceeded(String m) { super(m); } }

    static final String SH = "http://www.w3.org/ns/shacl#";
    static final String RDFNS = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
    static final String RDFSNS = "http://www.w3.org/2000/01/rdf-schema#";
    static final String XSDNS = "http://www.w3.org/2001/XMLSchema#";
    static final String SCHEMA = "shivm-cert/3";
    static final String SEMANTICS = "SHACL-Core-1.0;L5;class=rdf:type/rdfs:subClassOf*;recursion=rejected;"
            + "booleanParams=true-only;update=SPARQL-DELETE-INSERT;delta=symmetric-difference;"
            + "report=focus,path,value,sourceShape,component,severity,messages";

    static Node u(String s) { return NodeFactory.createURI(s); }
    static Node sh(String l) { return u(SH + l); }
    static final Node TYPE = u(RDFNS + "type"), FIRST = u(RDFNS + "first"), REST = u(RDFNS + "rest"), NIL = u(RDFNS + "nil");
    static final Node SUBCLASS = u(RDFSNS + "subClassOf"), RDFS_CLASS = u(RDFSNS + "Class");

    /** Compatibility entry: the string is encoded as UTF-8 and verified as bytes. */
    public static Outcome verify(byte[] raw, Lang lang, String certificateJson) {
        return verify(raw, lang, certificateJson.getBytes(StandardCharsets.UTF_8));
    }

    /** Verifies the exact certificate bytes; a maintainer may run only a plan bound to Outcome.certificateSha256. */
    public static Outcome verify(byte[] raw, Lang lang, byte[] certificateBytes) {
        List<String> why = new ArrayList<>();
        Stats st = new Stats();
        String digest = sha256(certificateBytes);
        JsonObject cert;
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(certificateBytes)).toString();
            cert = StrictJson.parse(text);
        } catch (StrictJson.SchemaError e) {
            return new Outcome(false, List.of(why(Code.JSON_SCHEMA, e.getMessage())), st, digest);
        } catch (Exception e) {
            return new Outcome(false, List.of(why(Code.JSON_SYNTAX, String.valueOf(e.getMessage()))), st, digest);
        }
        try {
            List<String> schemaErrors = StrictJson.checkCertificate(cert);
            if (!schemaErrors.isEmpty()) return new Outcome(false, schemaErrors, st, digest);
            if (!SCHEMA.equals(str(cert, "schema"))) why.add(why(Code.SCHEMA, "schema mismatch"));
            if (!SEMANTICS.equals(str(cert, "semantics"))) why.add(why(Code.SEMANTICS, "semantic configuration mismatch"));
            if (!sha256(raw).equals(str(cert, "shapesSha256"))) why.add(why(Code.HASH, "raw shapes hash mismatch"));
            String base = str(cert, "base");
            Graph g = RDFParser.source(new ByteArrayInputStream(raw)).lang(lang).base(base).toGraph();
            Model m = new Model(g);
            m.build();
            checkRoutes(m, cert, why);
            checkPlans(m, cert, why, st);
        } catch (RuntimeException e) {
            why.add(why(Code.INTERNAL, "verification error: " + e));
        }
        return new Outcome(why.isEmpty(), why, st, digest);
    }

    static String str(JsonObject o, String k) {
        JsonElement e = o.get(k);
        return e == null || e.isJsonNull() ? null : e.getAsString();
    }

    static String sha256(byte[] b) {
        try {
            StringBuilder sb = new StringBuilder();
            for (byte x : MessageDigest.getInstance("SHA-256").digest(b)) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    // ================================================================== checks

    static void checkRoutes(Model m, JsonObject cert, List<String> why) {
        List<JsonElement> mine = new ArrayList<>();
        for (Shp s : m.shapes) {
            if (s.deactivated || (s.targets.isEmpty() && !s.customTarget)) continue;
            String route = s.unsupported == null ? "IVM" : s.unsupported.contains("ill-formed") ? "REJECT" : "DELEGATE";
            JsonObject o = new JsonObject();
            o.addProperty("route", route);
            o.addProperty("shape", !route.equals("IVM") && s.key.startsWith("_:") ? "_:x" : s.key);
            mine.add(o);
        }
        List<JsonElement> theirs = new ArrayList<>();
        cert.getAsJsonArray("routes").forEach(theirs::add);
        diffMultiset("route", mine, theirs, why);
    }

    static void diffMultiset(String what, List<JsonElement> mine, List<JsonElement> theirs, List<String> why) {
        Map<JsonElement, Integer> rest = new HashMap<>();
        for (JsonElement e : theirs) rest.merge(e, 1, Integer::sum);
        for (JsonElement e : mine) {
            Integer k = rest.get(e);
            if (k == null) why.add(why(Code.ROUTE, what + " missing or altered in certificate: " + e));
            else if (k == 1) rest.remove(e); else rest.put(e, k - 1);
        }
        for (var e : rest.entrySet()) why.add(why(Code.ROUTE, what + " not justified by the shapes graph: " + e.getKey()));
    }

    static void checkPlans(Model m, JsonObject cert, List<String> why, Stats st) {
        // plans are compared per canonical key (identical blank-node shapes share a key and an identical plan)
        Map<String, List<JsonObject>> theirs = new HashMap<>();
        for (JsonElement e : cert.getAsJsonArray("shapes")) {
            JsonObject t = e.getAsJsonObject();
            theirs.computeIfAbsent(t.get("key").getAsString(), k -> new ArrayList<>()).add(t);
        }
        for (Shp s : m.shapes) {
            if (s.unsupported != null) continue;
            if (s.blankParam) why.add(why(Code.BNODE_PARAM, "shape " + s.key + " has a blank-node parameter or target"));
            JsonObject mine = m.plan(s);
            JsonObject match = null;
            List<JsonObject> cands = theirs.getOrDefault(s.key, List.of());
            for (JsonObject t : cands) {
                JsonObject withoutNfa = t.deepCopy();
                withoutNfa.remove("nfa");
                if (withoutNfa.equals(mine)) { match = t; break; }
            }
            if (match == null) { why.add(why(Code.PLAN, "plan missing or altered for shape " + s.key + " expected " + mine)); continue; }
            cands.remove(match);
            if (s.path != null) {
                JsonElement nfaJson = match.get("nfa");
                if (nfaJson == null) { why.add(why(Code.NFA_MISSING, "no automaton for property shape " + s.key)); continue; }
                Nfa certified;
                try { certified = Nfa.fromJson(nfaJson.getAsJsonObject()); }
                catch (RuntimeException e) { why.add(why(Code.NFA_FORM, "malformed automaton for " + s.key + ": " + e.getMessage())); continue; }
                String notTrim = certified.trimViolation();
                if (notTrim != null) { why.add(why(Code.NFA_NOT_TRIM, "automaton of " + s.key + " is not trim: " + notTrim)); continue; }
                Nfa own = Nfa.thompson(s.path);
                st.automata++;
                st.maxCertStates = Math.max(st.maxCertStates, certified.n);
                try {
                    if (!Nfa.equivalent(certified, own, st)) why.add(why(Code.NFA_LANGUAGE, "automaton of " + s.key + " does not accept the language of path " + s.pathCanon));
                } catch (LimitExceeded e) {
                    why.add(why(Code.LIMIT, "automaton of " + s.key + ": " + e.getMessage()));
                }
            } else if (match.has("nfa")) {
                why.add(why(Code.NFA_MISSING, "node shape " + s.key + " carries an automaton"));
            }
        }
        for (List<JsonObject> l : theirs.values())
            for (JsonObject t : l) { JsonObject x = t.deepCopy(); x.remove("nfa"); why.add(why(Code.PLAN, "plan not justified by the shapes graph: " + x)); }
    }

    // ================================================================== independent shapes model

    sealed interface Pth permits P, I, S, A, Z, O, Q {}
    record P(Node iri) implements Pth {}
    record I(Pth x) implements Pth {}
    record S(List<Pth> xs) implements Pth {}
    record A(List<Pth> xs) implements Pth {}
    record Z(Pth x) implements Pth {}   // zeroOrMore
    record O(Pth x) implements Pth {}   // oneOrMore
    record Q(Pth x) implements Pth {}   // zeroOrOne

    static String canon(Pth p) {
        if (p instanceof P x) return "<" + x.iri().getURI() + ">";
        if (p instanceof I x) return "^(" + canon(x.x()) + ")";
        if (p instanceof S x) { StringJoiner j = new StringJoiner("/", "(", ")"); x.xs().forEach(y -> j.add(canon(y))); return j.toString(); }
        if (p instanceof A x) { StringJoiner j = new StringJoiner("|", "(", ")"); x.xs().forEach(y -> j.add(canon(y))); return j.toString(); }
        if (p instanceof Z x) return "(" + canon(x.x()) + ")*";
        if (p instanceof O x) return "(" + canon(x.x()) + ")+";
        return "(" + canon(((Q) p).x()) + ")?";
    }

    static final class Bad extends RuntimeException { Bad(String m) { super(m); } }

    static final class Shp {
        final Node node;
        final int idx;
        String unsupported, key, pathCanon, severity, messages;
        boolean customTarget;
        Pth path;
        boolean deactivated, referenced, closed;
        /** Some parameter or target of this shape is a blank node (not identifiable across parses). */
        boolean blankParam;
        final List<String> targets = new ArrayList<>();
        final List<java.util.function.Supplier<String>> comps = new ArrayList<>();
        final List<Shp> properties = new ArrayList<>();
        final LinkedHashSet<Shp> refs = new LinkedHashSet<>();
        final List<Node> ignored = new ArrayList<>();
        final List<Shp[]> qualified = new ArrayList<>();
        /** Qualified siblings (sh:qualifiedValueShapesDisjoint); certified with each disjoint qualified component. */
        final List<Shp> siblings = new ArrayList<>();
        Shp(Node n, int idx) { node = n; this.idx = idx; }
    }

    static final class Model {
        final Graph g;
        final List<Shp> shapes = new ArrayList<>();
        final Map<Node, Shp> index = new HashMap<>();
        Model(Graph g) { this.g = g; }

        List<Node> vals(Node s, Node p) {
            List<Node> out = new ArrayList<>();
            g.find(s, p, Node.ANY).forEachRemaining(t -> out.add(t.getObject()));
            return out;
        }

        Node first(Node s, Node p) { List<Node> l = vals(s, p); return l.isEmpty() ? null : l.get(0); }

        List<Node> rdfList(Node head) {
            List<Node> out = new ArrayList<>();
            Set<Node> visited = new HashSet<>();
            for (Node c = head; !c.equals(NIL); ) {
                if (!visited.add(c)) throw new Bad("cyclic list");
                Node f = first(c, FIRST), r = first(c, REST);
                if (f == null || r == null) throw new Bad("broken list");
                out.add(f);
                c = r;
            }
            return out;
        }

        boolean typedInShapesGraph(Node n, Node cls) {
            Set<Node> seen = new HashSet<>();
            Deque<Node> q = new ArrayDeque<>(vals(n, TYPE));
            while (!q.isEmpty()) {
                Node t = q.poll();
                if (!seen.add(t)) continue;
                if (t.equals(cls)) return true;
                q.addAll(vals(t, SUBCLASS));
            }
            return false;
        }

        static final String[] PARAMS = {"class", "datatype", "nodeKind", "minCount", "maxCount", "minExclusive", "minInclusive",
                "maxExclusive", "maxInclusive", "minLength", "maxLength", "pattern", "flags", "languageIn", "uniqueLang", "equals",
                "disjoint", "lessThan", "lessThanOrEquals", "not", "and", "or", "xone", "node", "property", "qualifiedValueShape",
                "qualifiedMinCount", "qualifiedMaxCount", "qualifiedValueShapesDisjoint", "closed", "ignoredProperties", "hasValue",
                "in", "sparql"};

        Set<Node> customParams;

        /** Predicates declared as sh:path of an sh:parameter (custom constraint components), minus the core parameters. */
        Set<Node> customParameters() {
            if (customParams == null) {
                Set<Node> core = new HashSet<>();
                for (String p : PARAMS) core.add(sh(p));
                customParams = new HashSet<>();
                for (var t : g.find(Node.ANY, sh("parameter"), Node.ANY).toList())
                    for (Node p : vals(t.getObject(), sh("path"))) if (p.isURI() && !core.contains(p)) customParams.add(p);
            }
            return customParams;
        }

        void build() {
            Set<Node> found = new LinkedHashSet<>();
            for (String c : new String[]{"NodeShape", "PropertyShape"}) {
                Set<Node> classes = new HashSet<>();
                Deque<Node> q = new ArrayDeque<>(List.of(sh(c)));
                while (!q.isEmpty()) {
                    Node k = q.poll();
                    if (!classes.add(k)) continue;
                    g.find(Node.ANY, SUBCLASS, k).forEachRemaining(t -> q.add(t.getSubject()));
                }
                for (Node k : classes) g.find(Node.ANY, TYPE, k).forEachRemaining(t -> found.add(t.getSubject()));
            }
            for (String p : new String[]{"targetNode", "targetClass", "targetSubjectsOf", "targetObjectsOf", "target"})
                g.find(Node.ANY, sh(p), Node.ANY).forEachRemaining(t -> found.add(t.getSubject()));
            for (String p : PARAMS) g.find(Node.ANY, sh(p), Node.ANY).forEachRemaining(t -> found.add(t.getSubject()));
            for (String p : new String[]{"node", "property", "not", "qualifiedValueShape"})
                g.find(Node.ANY, sh(p), Node.ANY).forEachRemaining(t -> found.add(t.getObject()));
            for (String p : new String[]{"and", "or", "xone"})
                for (var t : g.find(Node.ANY, sh(p), Node.ANY).toList()) {
                    try { found.addAll(rdfList(t.getObject())); } catch (Bad e) { /* owner becomes ill-formed */ }
                }
            for (Node n : found) if ((n.isURI() || n.isBlank()) && !index.containsKey(n)) {
                Shp s = new Shp(n, shapes.size());
                shapes.add(s);
                index.put(n, s);
            }
            for (Shp s : shapes) parse(s);
            for (Shp s : shapes) finish(s);
            recursionAndPropagation();
            for (Shp s : shapes) key(s, new HashSet<>());
        }

        Shp ref(Node n) {
            Shp s = index.get(n);
            if (s == null) throw new Bad("not a shape: " + n);
            return s;
        }

        static boolean isTrue(Node n) {
            return n.isLiteral() && "true".equals(n.getLiteralLexicalForm()) && (XSDNS + "boolean").equals(n.getLiteralDatatypeURI());
        }

        static long num(Node n) {
            if (!n.isLiteral()) throw new Bad("non-literal count");
            try { return Long.parseLong(n.getLiteralLexicalForm().trim()); } catch (NumberFormatException e) { throw new Bad("bad count"); }
        }

        Pth parsePath(Node n) {
            if (n.isURI()) return new P(n);
            if (!n.isBlank()) throw new Bad("bad path node");
            if (first(n, FIRST) != null) {
                List<Pth> xs = new ArrayList<>();
                for (Node x : rdfList(n)) xs.add(parsePath(x));
                if (xs.isEmpty()) throw new Bad("empty sequence");
                return xs.size() == 1 ? xs.get(0) : new S(xs);
            }
            Node x;
            if ((x = first(n, sh("alternativePath"))) != null) {
                List<Pth> xs = new ArrayList<>();
                for (Node y : rdfList(x)) xs.add(parsePath(y));
                if (xs.isEmpty()) throw new Bad("empty alternative");
                return xs.size() == 1 ? xs.get(0) : new A(xs);
            }
            if ((x = first(n, sh("inversePath"))) != null) return new I(parsePath(x));
            if ((x = first(n, sh("zeroOrMorePath"))) != null) return new Z(parsePath(x));
            if ((x = first(n, sh("oneOrMorePath"))) != null) return new O(parsePath(x));
            if ((x = first(n, sh("zeroOrOnePath"))) != null) return new Q(parsePath(x));
            throw new Bad("unknown path form");
        }

        /** term() of a parameter or target value; marks the shape when the value is a blank node. */
        static String pterm(Shp s, Node n) {
            if (n.isBlank()) s.blankParam = true;
            return term(n);
        }

        /** JSON string literal (escapes '"', '\\' and control characters), written independently of the compiler. */
        static String jstr(String x) {
            StringBuilder b = new StringBuilder().append('"');
            for (int i = 0; i < x.length(); i++) {
                char c = x.charAt(i);
                switch (c) {
                    case '"' -> b.append("\\\"");
                    case '\\' -> b.append("\\\\");
                    default -> { if (c < 0x20) b.append(String.format("\\u%04x", (int) c)); else b.append(c); }
                }
            }
            return b.append('"').toString();
        }

        /** JSON array of JSON strings, in the given order. */
        static String jarr(List<String> l) {
            List<String> q = new ArrayList<>();
            for (String x : l) q.add(jstr(x));
            return "[" + String.join(",", q) + "]";
        }

        static String term(Node n) {
            if (n.isBlank()) return "_:b";
            if (n.isURI()) return "<" + n.getURI() + ">";
            String lex = n.getLiteralLexicalForm().replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
            String lang = n.getLiteralLanguage();
            if (lang != null && !lang.isEmpty()) return "\"" + lex + "\"@" + lang;
            return "\"" + lex + "\"^^<" + n.getLiteralDatatypeURI() + ">";
        }

        void parse(Shp s) {
            Node n = s.node;
            try {
                List<Node> paths = vals(n, sh("path"));
                if (paths.size() > 1) throw new Bad("several paths");
                if (!paths.isEmpty()) { s.path = parsePath(paths.get(0)); s.pathCanon = canon(s.path); }
                s.deactivated = vals(n, sh("deactivated")).stream().anyMatch(Model::isTrue);
                Node sev = first(n, sh("severity"));
                s.severity = sev == null ? SH + "Violation" : sev.isURI() ? sev.getURI() : term(sev);
                List<String> ms = new ArrayList<>();
                for (Node x : vals(n, sh("message"))) ms.add(term(x));
                Collections.sort(ms);
                s.messages = ms.isEmpty() ? null : String.join("\n", ms);
                for (Node x : vals(n, sh("targetNode"))) s.targets.add("node=" + pterm(s, x));
                for (Node x : vals(n, sh("targetClass"))) s.targets.add("class=" + pterm(s, x));
                if (n.isURI() && typedInShapesGraph(n, RDFS_CLASS)) s.targets.add("class=" + term(n));
                for (Node x : vals(n, sh("targetSubjectsOf"))) s.targets.add("subjectsOf=" + pterm(s, x));
                for (Node x : vals(n, sh("targetObjectsOf"))) s.targets.add("objectsOf=" + pterm(s, x));
                if (!vals(n, sh("target")).isEmpty()) { s.customTarget = true; if (s.unsupported == null) s.unsupported = "SHACL-AF custom target"; }
                if (!vals(n, sh("js")).isEmpty() && s.unsupported == null) s.unsupported = "SHACL-JS constraint";
                if (s.unsupported == null) for (Node p : customParameters()) if (!vals(n, p).isEmpty()) { s.unsupported = "SHACL-AF custom component"; break; }
                if (!vals(n, sh("sparql")).isEmpty() && s.unsupported == null) s.unsupported = "SPARQL-based constraint";
                boolean prop = s.path != null;
                for (Node x : vals(n, sh("class"))) add(s, "class=" + pterm(s, x));
                for (Node x : vals(n, sh("datatype"))) { if (!x.isURI()) throw new Bad("datatype"); add(s, "datatype=<" + x.getURI() + ">"); }
                for (Node x : vals(n, sh("nodeKind"))) add(s, "nodeKind=" + mask(x));
                if (prop) {
                    for (Node x : vals(n, sh("minCount"))) add(s, "minCount=" + num(x));
                    for (Node x : vals(n, sh("maxCount"))) add(s, "maxCount=" + num(x));
                }
                for (String[] r : new String[][]{{"minExclusive", "MIN_EXCLUSIVE"}, {"minInclusive", "MIN_INCLUSIVE"}, {"maxExclusive", "MAX_EXCLUSIVE"}, {"maxInclusive", "MAX_INCLUSIVE"}})
                    for (Node x : vals(n, sh(r[0]))) add(s, r[1] + "=" + pterm(s, x));
                for (Node x : vals(n, sh("minLength"))) add(s, "minLength=" + num(x));
                for (Node x : vals(n, sh("maxLength"))) add(s, "maxLength=" + num(x));
                Node fl = first(n, sh("flags"));
                String flags = fl == null ? "" : fl.getLiteralLexicalForm();
                for (Node x : vals(n, sh("pattern"))) {
                    String re = x.getLiteralLexicalForm();
                    RegexEngine.create(re, flags.isEmpty() ? null : flags); // same acceptance as the compiler's regex engine
                    add(s, "pattern=" + re + "/" + flags);
                }
                for (Node x : vals(n, sh("languageIn"))) {
                    List<String> rs = new ArrayList<>();
                    for (Node y : rdfList(x)) rs.add(y.getLiteralLexicalForm());
                    add(s, "languageIn=" + jarr(rs));
                }
                if (prop && vals(n, sh("uniqueLang")).stream().anyMatch(Model::isTrue)) add(s, "uniqueLang");
                for (Node x : vals(n, sh("equals"))) add(s, "EQUALS=" + pterm(s, x));
                for (Node x : vals(n, sh("disjoint"))) add(s, "DISJOINT=" + pterm(s, x));
                if (prop) {
                    for (Node x : vals(n, sh("lessThan"))) add(s, "LESS_THAN=" + pterm(s, x));
                    for (Node x : vals(n, sh("lessThanOrEquals"))) add(s, "LESS_THAN_OR_EQUALS=" + pterm(s, x));
                }
                for (Node x : vals(n, sh("not"))) { Shp r = ref(x); s.refs.add(r); s.comps.add(() -> "not=" + r.key); }
                for (String lop : new String[]{"and", "or", "xone"}) {
                    for (Node x : vals(n, sh(lop))) {
                        List<Shp> members = new ArrayList<>();
                        for (Node y : rdfList(x)) members.add(ref(y));
                        s.refs.addAll(members);
                        s.comps.add(() -> { List<String> ks = new ArrayList<>(); members.forEach(z -> ks.add(z.key)); return lop + "=" + jarr(ks); });
                    }
                }
                for (Node x : vals(n, sh("node"))) { Shp r = ref(x); s.refs.add(r); s.comps.add(() -> "node=" + r.key); }
                for (Node x : vals(n, sh("property"))) {
                    Shp r = ref(x);
                    if (r == s) throw new Bad("self property");
                    s.properties.add(r);
                }
                if (prop && !vals(n, sh("qualifiedValueShape")).isEmpty()) {
                    Node a = first(n, sh("qualifiedMinCount")), b = first(n, sh("qualifiedMaxCount"));
                    long min = a == null ? -1 : num(a), max = b == null ? -1 : num(b);
                    boolean disj = vals(n, sh("qualifiedValueShapesDisjoint")).stream().anyMatch(Model::isTrue);
                    if (min >= 0 || max >= 0) {
                        for (Node x : vals(n, sh("qualifiedValueShape"))) {
                            Shp r = ref(x);
                            s.refs.add(r);
                            s.qualified.add(new Shp[]{r});
                            s.comps.add(() -> "qualified=" + r.key + "," + min + "," + max + "," + disj);
                        }
                        if (disj) s.closed = s.closed; // siblings resolved in finish()
                        if (disj) s.ignored.add(null); // marker: needs siblings
                    }
                }
                if (vals(n, sh("closed")).stream().anyMatch(Model::isTrue)) {
                    s.closed = true;
                    for (Node x : vals(n, sh("ignoredProperties"))) s.ignored.addAll(rdfList(x));
                }
                for (Node x : vals(n, sh("hasValue"))) add(s, "hasValue=" + pterm(s, x));
                for (Node x : vals(n, sh("in"))) {
                    List<String> ts = new ArrayList<>();
                    for (Node y : new LinkedHashSet<>(rdfList(x))) ts.add(pterm(s, y));
                    Collections.sort(ts);
                    add(s, "in=" + jarr(ts));
                }
            } catch (RuntimeException e) {
                if (s.unsupported == null || !s.unsupported.startsWith("ill-formed")) s.unsupported = "ill-formed: " + e.getMessage();
            }
        }

        static void add(Shp s, String desc) { s.comps.add(() -> desc); }

        static int mask(Node x) {
            return switch (x.getURI() == null ? "" : x.getURI().substring(SH.length())) {
                case "IRI" -> 1; case "BlankNode" -> 2; case "Literal" -> 4;
                case "BlankNodeOrIRI" -> 3; case "BlankNodeOrLiteral" -> 6; case "IRIOrLiteral" -> 5;
                default -> throw new Bad("node kind");
            };
        }

        void finish(Shp s) {
            boolean needsSiblings = s.ignored.remove(null);
            if (s.closed) {
                Set<Node> allowed = new LinkedHashSet<>();
                for (Shp p : s.properties) if (p.path instanceof P pp) allowed.add(pp.iri());
                for (Node x : s.ignored) allowed.add(x);
                List<String> ts = new ArrayList<>();
                for (Node x : allowed) ts.add(pterm(s, x));
                Collections.sort(ts);
                add(s, "closed=" + jarr(ts));
            }
            if (needsSiblings) {
                Set<Shp> own = new HashSet<>();
                for (Shp[] q : s.qualified) own.add(q[0]);
                for (Shp parent : shapes) {
                    if (!parent.properties.contains(s)) continue;
                    for (Shp sib : parent.properties)
                        for (Node q : vals(sib.node, sh("qualifiedValueShape"))) {
                            Shp qs = index.get(q);
                            if (qs != null && !own.contains(qs)) { s.refs.add(qs); if (!s.siblings.contains(qs)) s.siblings.add(qs); }
                        }
                }
            }
            for (Shp r : s.refs) r.referenced = true;
        }

        List<Shp> deps(Shp s) {
            List<Shp> d = new ArrayList<>(s.refs);
            d.addAll(s.properties);
            return d;
        }

        Set<Shp> transitiveDeps(Shp s) {
            Set<Shp> seen = new LinkedHashSet<>();
            Deque<Shp> q = new ArrayDeque<>(deps(s));
            while (!q.isEmpty()) { Shp x = q.poll(); if (seen.add(x)) q.addAll(deps(x)); }
            return seen;
        }

        void recursionAndPropagation() {
            for (Shp s : shapes) if (transitiveDeps(s).contains(s) && s.unsupported == null) s.unsupported = "recursive";
            boolean changed = true;
            while (changed) {
                changed = false;
                for (Shp s : shapes) {
                    if (s.unsupported != null) continue;
                    for (Shp d : deps(s)) if (d.unsupported != null) { s.unsupported = "depends on unsupported: " + d.unsupported; changed = true; break; }
                }
            }
        }

        String key(Shp s, Set<Shp> active) {
            if (s.key != null) return s.key;
            if (s.node.isURI()) return s.key = "<" + s.node.getURI() + ">";
            if (!active.add(s)) return "_:rec" + s.idx;
            for (Shp r : deps(s)) key(r, active);
            List<String> ts = new ArrayList<>(s.targets);
            Collections.sort(ts);
            List<String> cs = new ArrayList<>();
            for (var c : s.comps) cs.add(c.get());
            Collections.sort(cs);
            List<String> ps = new ArrayList<>();
            for (Shp p : s.properties) ps.add(key(p, active));
            Collections.sort(ps);
            String desc = "[" + jstr(s.path == null ? "N" : "P" + s.pathCanon) + "," + s.deactivated + "," + jstr(s.severity) + ","
                    + (s.messages == null ? "null" : jstr(s.messages)) + "," + jarr(ts) + "," + jarr(cs) + "," + jarr(ps) + "]";
            active.remove(s);
            return s.key = "_:" + sha256(desc.getBytes(StandardCharsets.UTF_8)).substring(0, 20);
        }

        JsonObject plan(Shp s) {
            JsonObject o = new JsonObject();
            List<String> cs = new ArrayList<>();
            List<String> sibs = new ArrayList<>();
            for (Shp x : s.siblings) sibs.add(x.key);
            Collections.sort(sibs);
            for (var c : s.comps) {
                String d = c.get();
                // the evaluator and the covers use the sibling list of a disjoint qualified component: certify it
                if (d.startsWith("qualified=") && d.endsWith(",true")) d = d + ",siblings=" + jarr(sibs);
                cs.add(d);
            }
            Collections.sort(cs);
            o.add("components", arr(cs));
            List<String> rs = new ArrayList<>();
            for (Shp r : s.refs) rs.add(r.key);
            Collections.sort(rs);
            o.add("conformanceRefs", arr(rs));
            o.addProperty("deactivated", s.deactivated);
            o.addProperty("key", s.key);
            o.addProperty("kind", s.path == null ? "node" : "property");
            o.add("messages", arr(s.messages == null ? List.of() : List.of(s.messages.split("\n"))));
            if (s.path != null) o.addProperty("path", s.pathCanon);
            List<String> ps = new ArrayList<>();
            for (Shp p : s.properties) ps.add(p.key);
            Collections.sort(ps);
            o.add("properties", arr(ps));
            o.addProperty("referenced", s.referenced);
            o.addProperty("severity", s.severity);
            List<String> ts = new ArrayList<>(s.targets);
            Collections.sort(ts);
            o.add("targets", arr(ts));
            return o;
        }

        static JsonArray arr(List<String> l) { JsonArray a = new JsonArray(); l.forEach(a::add); return a; }
    }

    // ================================================================== automata

    static final class Nfa {
        int n, start, fin;
        final List<int[]> eps = new ArrayList<>();
        final List<Object[]> trans = new ArrayList<>(); // {from, label, to}

        int fresh() { return n++; }

        /** The maintainer packs a state into 20 bits of a configuration (PathNfa.STATE_BITS). */
        static final int MAX_STATES = 1 << 20;

        static int integer(JsonElement e, String what) {
            if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber() || !e.getAsString().matches("0|[1-9][0-9]{0,9}"))
                throw new Bad(what + " is not a single non-negative integer: " + e);
            long v = Long.parseLong(e.getAsString());
            if (v > Integer.MAX_VALUE) throw new Bad(what + " too large");
            return (int) v;
        }

        static String label(JsonElement e) {
            if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) throw new Bad("label is not a string: " + e);
            return e.getAsString();
        }

        /** Structural form the maintainer executes: one start, one final state, ids in range, fwd/inv labels. */
        static Nfa fromJson(JsonObject o) {
            Nfa a = new Nfa();
            a.n = integer(o.get("states"), "states");
            a.start = integer(o.get("start"), "start");
            a.fin = integer(o.get("final"), "final");
            if (a.n < 1 || a.n > MAX_STATES) throw new Bad("state count " + a.n + " outside [1, 2^20]");
            for (JsonElement e : o.getAsJsonArray("eps")) {
                JsonArray x = e.getAsJsonArray();
                if (x.size() != 2) throw new Bad("epsilon edge arity");
                a.eps.add(new int[]{integer(x.get(0), "eps"), integer(x.get(1), "eps")});
            }
            for (JsonElement e : o.getAsJsonArray("trans")) {
                JsonArray x = e.getAsJsonArray();
                if (x.size() != 4) throw new Bad("transition arity");
                String dir = label(x.get(2));
                if (!dir.equals("fwd") && !dir.equals("inv")) throw new Bad("direction " + dir);
                String pred = label(x.get(1));
                if (pred.isEmpty() || pred.contains(" ")) throw new Bad("predicate IRI " + pred);
                a.trans.add(new Object[]{integer(x.get(0), "trans"), pred + " " + dir, integer(x.get(3), "trans")});
            }
            int max = Math.max(a.start, a.fin);
            for (int[] e : a.eps) max = Math.max(max, Math.max(e[0], e[1]));
            for (Object[] t : a.trans) max = Math.max(max, Math.max((int) t[0], (int) t[2]));
            if (max >= a.n) throw new Bad("state out of range");
            return a;
        }

        /** Null when every state is accessible from start and co-accessible to final; else a description. */
        String trimViolation() {
            List<List<Integer>> fw = new ArrayList<>(), bw = new ArrayList<>();
            for (int i = 0; i < n; i++) { fw.add(new ArrayList<>()); bw.add(new ArrayList<>()); }
            for (int[] e : eps) { fw.get(e[0]).add(e[1]); bw.get(e[1]).add(e[0]); }
            for (Object[] t : trans) { fw.get((int) t[0]).add((int) t[2]); bw.get((int) t[2]).add((int) t[0]); }
            boolean[] acc = reach(fw, start), co = reach(bw, fin);
            for (int q = 0; q < n; q++) {
                if (!acc[q]) return "state " + q + " is not reachable from the start state";
                if (!co[q]) return "state " + q + " cannot reach the final state";
            }
            return null;
        }

        static boolean[] reach(List<List<Integer>> adj, int from) {
            boolean[] seen = new boolean[adj.size()];
            Deque<Integer> q = new ArrayDeque<>(List.of(from));
            seen[from] = true;
            while (!q.isEmpty()) for (int y : adj.get(q.poll())) if (!seen[y]) { seen[y] = true; q.add(y); }
            return seen;
        }

        /** Independent Thompson construction; inversion handled by a direction flag. */
        static Nfa thompson(Pth p) {
            Nfa a = new Nfa();
            int[] f = a.frag(p, false);
            a.start = f[0];
            a.fin = f[1];
            return a;
        }

        int[] frag(Pth p, boolean inv) {
            if (p instanceof P x) { int s = fresh(), e = fresh(); trans.add(new Object[]{s, x.iri().getURI() + (inv ? " inv" : " fwd"), e}); return new int[]{s, e}; }
            if (p instanceof I x) return frag(x.x(), !inv);
            if (p instanceof S x) {
                List<Pth> xs = new ArrayList<>(x.xs());
                if (inv) Collections.reverse(xs);
                int[] whole = null;
                for (Pth y : xs) {
                    int[] f = frag(y, inv);
                    if (whole == null) whole = f; else { eps.add(new int[]{whole[1], f[0]}); whole = new int[]{whole[0], f[1]}; }
                }
                return whole;
            }
            int s = fresh(), e = fresh();
            if (p instanceof A x) {
                for (Pth y : x.xs()) { int[] f = frag(y, inv); eps.add(new int[]{s, f[0]}); eps.add(new int[]{f[1], e}); }
                return new int[]{s, e};
            }
            Pth inner = p instanceof Z z ? z.x() : p instanceof O o ? o.x() : ((Q) p).x();
            int[] f = frag(inner, inv);
            eps.add(new int[]{s, f[0]});
            eps.add(new int[]{f[1], e});
            if (!(p instanceof O)) eps.add(new int[]{s, e});
            if (!(p instanceof Q)) eps.add(new int[]{f[1], f[0]});
            return new int[]{s, e};
        }

        TreeSet<Integer> close(Collection<Integer> states) {
            TreeSet<Integer> out = new TreeSet<>(states);
            Deque<Integer> q = new ArrayDeque<>(states);
            while (!q.isEmpty()) {
                int x = q.poll();
                for (int[] e : eps) if (e[0] == x && out.add(e[1])) q.add(e[1]);
            }
            return out;
        }

        TreeSet<Integer> step(Set<Integer> from, String label) {
            List<Integer> next = new ArrayList<>();
            for (Object[] t : trans) if (from.contains((Integer) t[0]) && t[1].equals(label)) next.add((Integer) t[2]);
            return close(next);
        }

        Set<String> labels() { Set<String> l = new TreeSet<>(); for (Object[] t : trans) l.add((String) t[1]); return l; }

        /** Hopcroft–Karp equivalence on the (lazily) determinized automata. */
        static boolean equivalent(Nfa a, Nfa b) { return equivalent(a, b, new Stats()); }

        static boolean equivalent(Nfa a, Nfa b, Stats st) {
            Set<String> seenA = new HashSet<>(), seenB = new HashSet<>();
            long pairs = 0;
            Set<String> sigma = new TreeSet<>(a.labels());
            sigma.addAll(b.labels());
            Map<String, String> parent = new HashMap<>();
            Deque<Object[]> work = new ArrayDeque<>();
            TreeSet<Integer> s0 = a.close(List.of(a.start)), t0 = b.close(List.of(b.start));
            union(parent, "a" + s0, "b" + t0);
            work.add(new Object[]{s0, t0});
            while (!work.isEmpty()) {
                Object[] pr = work.poll();
                @SuppressWarnings("unchecked") TreeSet<Integer> x = (TreeSet<Integer>) pr[0];
                @SuppressWarnings("unchecked") TreeSet<Integer> y = (TreeSet<Integer>) pr[1];
                pairs++;
                seenA.add(x.toString());
                seenB.add(y.toString());
                st.totalPairs++;
                st.maxPairs = Math.max(st.maxPairs, pairs);
                st.maxDfaStates = Math.max(st.maxDfaStates, Math.max(seenA.size(), seenB.size()));
                if (pairs > PAIR_LIMIT) throw new LimitExceeded("more than " + PAIR_LIMIT + " determinized state pairs");
                if (x.contains(a.fin) != y.contains(b.fin)) return false;
                for (String l : sigma) {
                    TreeSet<Integer> x2 = a.step(x, l), y2 = b.step(y, l);
                    String kx = "a" + x2, ky = "b" + y2;
                    if (!find(parent, kx).equals(find(parent, ky))) { union(parent, kx, ky); work.add(new Object[]{x2, y2}); }
                }
            }
            return true;
        }

        static String find(Map<String, String> p, String k) {
            String r = k;
            while (p.containsKey(r) && !p.get(r).equals(r)) r = p.get(r);
            return r;
        }

        static void union(Map<String, String> p, String a, String b) {
            String ra = find(p, a), rb = find(p, b);
            p.putIfAbsent(ra, ra);
            p.putIfAbsent(rb, rb);
            p.put(ra, rb);
        }
    }
}
