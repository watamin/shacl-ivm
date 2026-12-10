package shivm.harness;

import static shivm.rdf.Vocab.*;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFLanguages;
import org.apache.jena.riot.RDFParser;
import shivm.cert.Certificate;
import shivm.rdf.Dict;
import shivm.shapes.Component;
import shivm.shapes.Shape;
import shivm.shapes.ShapesModel;
import shivm.shapes.Target;

/**
 * Census v15: per-file and per-top-shape rows for the applicability census. Routing is exactly
 * {@link Certificate#route} on {@link ShapesModel#parse} of each file on its own (no owl:imports),
 * as in the v14 {@link Census}; this class only records more per file and per top shape so that
 * deduplication, macro averages and feature tables can be computed offline.
 *
 * Usage: CensusV15 files.tsv shapes.tsv publisher=dir [publisher=dir ...]
 * A dir may also be a single file. Files with an RDF extension known to Jena are read; *.shacl
 * files are read as Turtle (v14 skipped them). Files over 200 MB are listed with status too-large.
 */
public final class CensusV15 {
    static final long MAX_BYTES = 200_000_000L;

    /** sh: terms that the evaluator interprets, or that are annotations without validation semantics. */
    static final Set<String> KNOWN_SH = Set.of(
            "path", "targetNode", "targetClass", "targetSubjectsOf", "targetObjectsOf", "target", "deactivated",
            "severity", "message", "class", "datatype", "nodeKind", "minCount", "maxCount", "minExclusive",
            "minInclusive", "maxExclusive", "maxInclusive", "minLength", "maxLength", "pattern", "flags",
            "languageIn", "uniqueLang", "equals", "disjoint", "lessThan", "lessThanOrEquals", "not", "and", "or",
            "xone", "node", "property", "qualifiedValueShape", "qualifiedMinCount", "qualifiedMaxCount",
            "qualifiedValueShapesDisjoint", "closed", "ignoredProperties", "hasValue", "in", "sparql",
            // non-validating (SHACL 1.0 sec. 2.3.2 / DASH-style form annotations)
            "name", "description", "order", "group", "defaultValue", "declare", "prefixes");

    public static void main(String[] args) throws Exception {
        try (PrintWriter fo = new PrintWriter(Files.newBufferedWriter(Path.of(args[0]), StandardCharsets.UTF_8));
             PrintWriter so = new PrintWriter(Files.newBufferedWriter(Path.of(args[1]), StandardCharsets.UTF_8))) {
            fo.println(String.join("\t", "publisher", "path", "ext", "bytes", "sha256", "mtime", "status", "triples",
                    "shapes", "top", "ivm", "delegate", "reject", "topNode", "topProperty", "owlImports",
                    "danglingRefs", "owlClassOnlyCandidates", "implicitOnlyTop", "shRules", "ccDeclared", "afTargetOnlyShapes", "error"));
            so.println(String.join("\t", "publisher", "path", "sha256", "key", "contentKey", "kind", "route",
                    "reasonRoot", "reasonDirect", "reasonDetail", "closureReasons", "closureSize", "propertyShapes",
                    "refEdges", "refDepth", "refFanout", "paths", "pathKinds", "components", "targets",
                    "shared", "deactivatedInClosure", "otherShTerms", "customParams", "recursionRefOnly"));
            for (int ai = 2; ai < args.length; ai++) {
                String a = args[ai];
                String label = a.substring(0, a.indexOf('=')), dir = a.substring(a.indexOf('=') + 1);
                Path root = Path.of(dir);
                List<Path> files;
                try (Stream<Path> s = Files.walk(root)) {
                    files = s.filter(p -> Files.isRegularFile(p) && langOf(p) != null).sorted().toList();
                }
                for (Path f : files) {
                    String rel = Files.isDirectory(root) ? root.relativize(f).toString() : f.getFileName().toString();
                    processFile(label, rel, f, fo, so);
                }
                fo.flush();
                so.flush();
                System.err.println("done " + label + " (" + files.size() + " files)");
            }
        }
    }

    static Lang langOf(Path p) {
        Lang l = RDFLanguages.filenameToLang(p.toString());
        if (l != null) return l;
        return p.toString().endsWith(".shacl") ? Lang.TURTLE : null;
    }

    static String ext(Path p) {
        String n = p.getFileName().toString();
        if (n.endsWith(".gz")) n = n.substring(0, n.length() - 3);
        int i = n.lastIndexOf('.');
        return i < 0 ? "" : n.substring(i + 1).toLowerCase();
    }

    static void processFile(String label, String rel, Path f, PrintWriter fo, PrintWriter so) throws Exception {
        long bytes = Files.size(f);
        long mtime = Files.getLastModifiedTime(f).toMillis() / 1000;
        String sha = bytes > MAX_BYTES ? "-" : sha256File(f);
        String head = String.join("\t", label, rel, ext(f), Long.toString(bytes), sha, Long.toString(mtime));
        if (bytes > MAX_BYTES) { fo.println(head + "\ttoo-large" + "\t-".repeat(16)); return; }
        org.apache.jena.graph.Graph g;
        try {
            g = RDFParser.source(f).lang(langOf(f)).toGraph();
        } catch (Exception e) {
            fo.println(head + "\tparse-error" + "\t-".repeat(15) + "\t" + clean(e.getMessage()));
            return;
        }
        ShapesModel m;
        try {
            m = ShapesModel.parse(g, new Dict());
        } catch (Exception e) {
            fo.println(head + "\tmodel-error\t" + g.size() + "\t-".repeat(14) + "\t" + clean(String.valueOf(e)));
            return;
        }
        FileCtx ctx = new FileCtx(m, g);
        int ivm = 0, del = 0, rej = 0, tn = 0, tp = 0, implicitOnly = 0;
        for (Shape s : m.top) {
            String route = Certificate.route(s);
            switch (route) { case "IVM" -> ivm++; case "DELEGATE" -> del++; default -> rej++; }
            if (s.isNodeShape()) tn++; else tp++;
            if (s.targets.stream().allMatch(t -> t instanceof Target.ClassT c && c.cls() == m.dict.intern(s.node)
                    && g.find(s.node, TARGET_CLASS, s.node).toList().isEmpty())) implicitOnly++;
            so.println(String.join("\t", label, rel, sha, s.key, ctx.contentKey(s), s.isNodeShape() ? "node" : "property",
                    route, reasonRoot(s.unsupported), Boolean.toString(s.unsupported != null && !s.unsupported.startsWith("depends on")),
                    reasonDetail(s.unsupported), ctx.closureReasons(s), Integer.toString(ctx.closure(s).size()),
                    Integer.toString((int) ctx.closure(s).stream().filter(x -> !x.isNodeShape()).count()),
                    Integer.toString(ctx.refEdges(s)), Integer.toString(ctx.refDepth(s)), Integer.toString(ctx.refFanout(s)),
                    Integer.toString(ctx.pathCount(s)), ctx.pathKinds(s), ctx.componentKinds(s), ctx.targetKinds(s),
                    Boolean.toString(ctx.shared(s)), Boolean.toString(ctx.closure(s).stream().anyMatch(x -> x.deactivated)),
                    ctx.otherSh(s), ctx.customParams(s), Boolean.toString(ctx.refOnlyCycle(s))));
        }
        int owlImports = g.find(Node.ANY, org.apache.jena.graph.NodeFactory.createURI("http://www.w3.org/2002/07/owl#imports"), Node.ANY).toList().size();
        int dangling = 0;
        for (Shape s : m.shapes) if (ctx.parents[s.id] > 0) {
            if (!g.find(s.node, Node.ANY, Node.ANY).hasNext()) dangling++;
        }
        // shapes with no explicit target that are owl:Class instances but not rdfs:Class instances in the shapes graph
        Node owlClass = org.apache.jena.graph.NodeFactory.createURI("http://www.w3.org/2002/07/owl#Class");
        int owlOnly = 0;
        for (Shape s : m.shapes) {
            if (s.deactivated || !s.targets.isEmpty() || !s.node.isURI()) continue;
            if (g.find(s.node, RDF_TYPE, owlClass).hasNext()) owlOnly++;
        }
        int rules = g.find(Node.ANY, sh("rule"), Node.ANY).toList().size();
        int cc = g.find(Node.ANY, RDF_TYPE, sh("ConstraintComponent")).toList().size();
        // shapes whose only targets are SHACL-AF custom targets (sh:target): not top shapes under the Core definition
        int afOnly = 0;
        for (Shape s : m.shapes)
            if (!s.deactivated && s.targets.isEmpty() && g.find(s.node, sh("target"), Node.ANY).hasNext()) afOnly++;
        fo.println(String.join("\t", head, "ok", Long.toString(g.size()), Integer.toString(m.shapes.size()),
                Integer.toString(m.top.size()), Integer.toString(ivm), Integer.toString(del), Integer.toString(rej),
                Integer.toString(tn), Integer.toString(tp), Integer.toString(owlImports), Integer.toString(dangling),
                Integer.toString(owlOnly), Integer.toString(implicitOnly), Integer.toString(rules), Integer.toString(cc),
                Integer.toString(afOnly), "-"));
    }

    static String clean(String s) {
        if (s == null) return "?";
        s = s.replaceAll("[\\t\\r\\n]+", " ");
        return s.length() > 200 ? s.substring(0, 200) : s;
    }

    /** Root reason category of an unsupported shape: the reason after all "depends on X: " prefixes. */
    static String reasonRoot(String r) {
        if (r == null) return "-";
        if (r.contains("ill-formed")) return "ill-formed";
        if (r.contains("SPARQL-based constraint")) return "sparql";
        if (r.contains("SHACL-AF custom target")) return "af-target";
        if (r.contains("recursive shape reference")) return "recursion";
        return "other";
    }

    static String reasonDetail(String r) {
        if (r == null) return "-";
        int i = r.indexOf("ill-formed: ");
        if (i < 0) return "-";
        String d = r.substring(i + 12);
        d = d.replaceAll("<[^>]*>|\"[^\"]*\"(\\^\\^\\S+|@\\S+)?|_:\\S+|\\S+://\\S+", "X");
        return clean(d);
    }

    static String sha256File(Path f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (var in = Files.newInputStream(f)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    static String sha256(String s) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** Per-file analysis context with memoized closures. */
    static final class FileCtx {
        final ShapesModel m;
        final org.apache.jena.graph.Graph g;
        final Map<Integer, Set<Shape>> closures = new HashMap<>();
        final int[] parents;
        final boolean[] onRefCycle;
        final Set<Node> customParamPreds = new HashSet<>();
        final Map<Integer, String> contentMemo = new HashMap<>();
        final Map<Integer, Integer> depthMemo = new HashMap<>();

        FileCtx(ShapesModel m, org.apache.jena.graph.Graph g) {
            this.m = m;
            this.g = g;
            int n = m.shapes.size();
            parents = new int[n];
            for (Shape s : m.shapes) {
                Set<Integer> kids = new HashSet<>();
                for (int r : s.conformanceRefs) kids.add(r);
                for (int p : s.properties) kids.add(p);
                for (int k : kids) parents[k]++;
            }
            onRefCycle = refOnlyCycles();
            // parameters of SHACL-SPARQL constraint components declared in this shapes graph
            for (Triple t : g.find(Node.ANY, sh("parameter"), Node.ANY).toList())
                for (Triple u : g.find(t.getObject(), PATH, Node.ANY).toList()) customParamPreds.add(u.getObject());
        }

        Set<Shape> closure(Shape s) {
            return closures.computeIfAbsent(s.id, k -> {
                Set<Shape> seen = new LinkedHashSet<>();
                Deque<Shape> q = new ArrayDeque<>(List.of(s));
                while (!q.isEmpty()) {
                    Shape x = q.poll();
                    if (!seen.add(x)) continue;
                    for (int r : x.conformanceRefs) q.add(m.shape(r));
                    for (int p : x.properties) q.add(m.shape(p));
                }
                return seen;
            });
        }

        String closureReasons(Shape s) {
            TreeSet<String> r = new TreeSet<>();
            for (Shape x : closure(s))
                if (x.unsupported != null && !x.unsupported.startsWith("depends on")) r.add(reasonRoot(x.unsupported));
            return r.isEmpty() ? "-" : String.join(",", r);
        }

        int refEdges(Shape s) {
            int e = 0;
            for (Shape x : closure(s)) e += x.conformanceRefs.length;
            return e;
        }

        /** Shapes reached through at least one reference edge (sh:node/not/and/or/xone/qualifiedValueShape). */
        int refFanout(Shape s) {
            Set<Integer> r = new HashSet<>();
            for (Shape x : closure(s)) for (int y : x.conformanceRefs) r.add(y);
            Set<Integer> all = new HashSet<>();
            for (int y : r) for (Shape z : closure(m.shape(y))) all.add(z.id);
            return all.size();
        }

        /** Max number of reference edges on a dependency path (sh:property edges count 0); -1 if cyclic. */
        int refDepth(Shape s) { return depth(s.id, new HashSet<>()); }

        private int depth(int id, Set<Integer> active) {
            Integer d = depthMemo.get(id);
            if (d != null) return d;
            if (!active.add(id)) return -1;
            Shape s = m.shape(id);
            int best = 0;
            boolean cyc = false;
            for (int r : s.conformanceRefs) { int x = depth(r, active); if (x < 0) cyc = true; else best = Math.max(best, x + 1); }
            for (int p : s.properties) { int x = depth(p, active); if (x < 0) cyc = true; else best = Math.max(best, x); }
            active.remove(id);
            int res = cyc ? -1 : best;
            depthMemo.put(id, res);
            return res;
        }

        int pathCount(Shape s) {
            Set<Integer> p = new HashSet<>();
            for (Shape x : closure(s)) if (x.path != null) p.add(x.pathId);
            return p.size();
        }

        String pathKinds(Shape s) {
            TreeSet<String> k = new TreeSet<>();
            for (Shape x : closure(s)) if (x.path != null) kinds(x.path, k);
            if (k.isEmpty()) return "-";
            return String.join(",", k);
        }

        static void kinds(shivm.shapes.Path p, Set<String> k) {
            switch (p) {
                case shivm.shapes.Path.Pred x -> k.add("pred");
                case shivm.shapes.Path.Inv x -> { k.add("inv"); kinds(x.inner(), k); }
                case shivm.shapes.Path.Seq x -> { k.add("seq"); x.parts().forEach(y -> kinds(y, k)); }
                case shivm.shapes.Path.Alt x -> { k.add("alt"); x.parts().forEach(y -> kinds(y, k)); }
                case shivm.shapes.Path.Star x -> { k.add("star"); kinds(x.inner(), k); }
                case shivm.shapes.Path.Plus x -> { k.add("plus"); kinds(x.inner(), k); }
                case shivm.shapes.Path.Opt x -> { k.add("opt"); kinds(x.inner(), k); }
            }
        }

        String componentKinds(Shape s) {
            TreeSet<String> k = new TreeSet<>();
            for (Shape x : closure(s)) for (Component c : x.components) {
                String n = c.getClass().getSimpleName();
                if (c instanceof Component.PairC pc) n = "PairC:" + pc.kind().name();
                if (c instanceof Component.QualifiedC qc && qc.disjoint()) k.add("QualifiedDisjoint");
                k.add(n);
            }
            return k.isEmpty() ? "-" : String.join(",", k);
        }

        String targetKinds(Shape s) {
            TreeSet<String> k = new TreeSet<>();
            for (Target t : s.targets) {
                switch (t) {
                    case Target.NodeT x -> k.add("node");
                    case Target.ClassT x -> k.add(g.find(s.node, TARGET_CLASS, m.dict.node(x.cls())).hasNext() ? "class" : "implicitClass");
                    case Target.SubjectsOfT x -> k.add("subjectsOf");
                    case Target.ObjectsOfT x -> k.add("objectsOf");
                }
            }
            return String.join(",", k);
        }

        /** Some shape in the closure (other than the top shape itself) has two or more parents. */
        boolean shared(Shape s) {
            for (Shape x : closure(s)) if (x != s && parents[x.id] >= 2) return true;
            return false;
        }

        String otherSh(Shape s) {
            TreeSet<String> k = new TreeSet<>();
            for (Shape x : closure(s)) {
                for (Triple t : g.find(x.node, Node.ANY, Node.ANY).toList()) {
                    String p = t.getPredicate().getURI();
                    if (p.startsWith(SH)) { String l = p.substring(SH.length()); if (!KNOWN_SH.contains(l)) k.add(l); }
                }
            }
            return k.isEmpty() ? "-" : String.join(",", k);
        }

        String customParams(Shape s) {
            if (customParamPreds.isEmpty()) return "-";
            TreeSet<String> k = new TreeSet<>();
            for (Shape x : closure(s)) for (Node p : customParamPreds)
                if (g.find(x.node, p, Node.ANY).hasNext()) k.add(p.isURI() ? p.getLocalName() : p.toString());
            return k.isEmpty() ? "-" : String.join(",", k);
        }

        boolean refOnlyCycle(Shape s) {
            for (Shape x : closure(s)) if (onRefCycle[x.id]) return true;
            return false;
        }

        /** Shapes on a cycle of reference edges alone (Tarjan SCC over conformanceRefs). */
        boolean[] refOnlyCycles() {
            int n = m.shapes.size();
            int[] idx = new int[n], low = new int[n];
            Arrays.fill(idx, -1);
            boolean[] on = new boolean[n], res = new boolean[n];
            Deque<Integer> st = new ArrayDeque<>();
            int[] counter = {0};
            for (int i = 0; i < n; i++) if (idx[i] < 0) tarjan(i, idx, low, on, st, counter, res);
            return res;
        }

        private void tarjan(int root, int[] idx, int[] low, boolean[] on, Deque<Integer> st, int[] counter, boolean[] res) {
            // iterative Tarjan to avoid deep recursion on long reference chains
            Deque<int[]> call = new ArrayDeque<>();
            call.push(new int[]{root, 0});
            idx[root] = low[root] = counter[0]++;
            st.push(root); on[root] = true;
            while (!call.isEmpty()) {
                int[] fr = call.peek();
                int v = fr[0];
                int[] succ = m.shape(v).conformanceRefs;
                if (fr[1] < succ.length) {
                    int w = succ[fr[1]++];
                    if (idx[w] < 0) {
                        idx[w] = low[w] = counter[0]++;
                        st.push(w); on[w] = true;
                        call.push(new int[]{w, 0});
                    } else if (on[w]) low[v] = Math.min(low[v], idx[w]);
                } else {
                    call.pop();
                    if (!call.isEmpty()) { int u = call.peek()[0]; low[u] = Math.min(low[u], low[v]); }
                    if (low[v] == idx[v]) {
                        List<Integer> comp = new ArrayList<>();
                        int w;
                        do { w = st.pop(); on[w] = false; comp.add(w); } while (w != v);
                        boolean self = false;
                        for (int r : m.shape(v).conformanceRefs) if (r == v) self = true;
                        if (comp.size() > 1 || self) for (int x : comp) res[x] = true;
                    }
                }
            }
        }

        /**
         * Structural key of a top shape: SHA-256 over targets, path, components, severity and the
         * structural keys of all nested/referenced shapes, independent of shape names, messages and
         * blank-node labels. Delegation-relevant content (sh:sparql query text, sh:target, ill-formedness)
         * is included so that equal keys imply equal routes.
         */
        String contentKey(Shape s) { return content(s, new HashSet<>()).substring(0, 24); }

        private String content(Shape s, Set<Integer> active) {
            String k = contentMemo.get(s.id);
            if (k != null) return k;
            if (!active.add(s.id)) return "rec";
            StringBuilder d = new StringBuilder();
            d.append(s.path == null ? "N" : "P" + m.strings.get(s.pathId)).append('|');
            d.append(s.deactivated).append('|').append(m.strings.get(s.severity)).append('|');
            List<String> parts = new ArrayList<>();
            for (Target t : s.targets) parts.add(m.targetDescription(t));
            Collections.sort(parts);
            d.append(parts).append('|');
            parts = new ArrayList<>();
            for (Component c : s.components) {
                switch (c) {
                    case Component.NotC x -> parts.add("not=" + content(m.shape(x.shape()), active));
                    case Component.NodeC x -> parts.add("node=" + content(m.shape(x.shape()), active));
                    case Component.AndC x -> parts.add("and=" + contents(x.shapes(), active));
                    case Component.OrC x -> parts.add("or=" + contents(x.shapes(), active));
                    case Component.XoneC x -> parts.add("xone=" + contents(x.shapes(), active));
                    case Component.QualifiedC x -> parts.add("qualified=" + content(m.shape(x.shape()), active) + "," + x.min() + "," + x.max() + "," + x.disjoint() + "," + contents(x.siblings(), active));
                    default -> parts.add(m.componentDescription(c));
                }
            }
            Collections.sort(parts);
            d.append(parts).append('|');
            parts = new ArrayList<>();
            for (int p : s.properties) parts.add(content(m.shape(p), active));
            Collections.sort(parts);
            d.append(parts).append('|');
            if (s.unsupported != null && !s.unsupported.startsWith("depends on")) d.append(s.unsupported);
            for (Triple t : g.find(s.node, SPARQL, Node.ANY).toList()) {
                for (Triple u : g.find(t.getObject(), Node.ANY, Node.ANY).toList())
                    if (u.getObject().isLiteral()) d.append("|sparql:").append(u.getPredicate().getURI()).append('=').append(u.getObject().getLiteralLexicalForm());
            }
            active.remove(s.id);
            k = sha256(d.toString());
            contentMemo.put(s.id, k);
            return k;
        }

        private String contents(int[] ids, Set<Integer> active) {
            List<String> l = new ArrayList<>();
            for (int i : ids) l.add(content(m.shape(i), active));
            Collections.sort(l);
            return l.toString();
        }
    }

}
