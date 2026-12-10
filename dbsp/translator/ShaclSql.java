package shivm.feldera;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import java.util.*;
import java.util.stream.Collectors;
import org.apache.jena.graph.Node;
import org.apache.jena.sparql.expr.NodeValue;
import shivm.rdf.Dict;
import shivm.rdf.Vocab;
import shivm.shapes.Component;
import shivm.shapes.Component.Kind;
import shivm.shapes.Path;
import shivm.shapes.Shape;
import shivm.shapes.ShapesModel;
import shivm.shapes.Target;

/**
 * Translation of a (non-recursive, SPARQL-free) SHACL Core shapes graph into a Feldera SQL program whose
 * single output view REPORT is the normalized validation report as a Z-set (bag) of
 * (focus, value, component instance, predicate-of-closed-result) rows.
 *
 * Design (demand-driven, i.e. a magic-set style restriction of every shape to the nodes it is evaluated on):
 *  - base tables TRIPLE(s,p,o) and TERM(id, kind, dtc, num, sstr, len, lex, lang) (static attributes);
 *  - per predicate p a filter view T_p(s,o);
 *  - per shape X: DEM_X(f) the nodes X is evaluated on (targets, value nodes of parents and of shapes that
 *    reference X), VN_X(f,v) value nodes (path evaluated from DEM_X; recursive views for * and +),
 *    RES_X(f,v,c,pr) the results of X's own components, ANY_X(f) foci with a result of X or of a nested
 *    property shape, CONF_X = DEM_X EXCEPT ANY_X;
 *  - OCC_X(f): bag of owner chains (top-shape target, then value nodes through nested sh:property), so that the
 *    report REPORT = UNION ALL_X OCC_X JOIN RES_X keeps the multiplicities of the normalized report;
 *  - class membership INST(x,c) = TYPE JOIN SUBCLS where SUBCLS(t,c) is the recursive rdfs:subClassOf* closure
 *    towards the classes the shapes mention.
 */
public final class ShaclSql {
    static final String XSD = Vocab.XSD;

    public record CInst(int id, String shapeKey, String compIri, String path) {}

    private final ShapesModel m;
    private final Dict d;
    private final StringBuilder sql = new StringBuilder();
    public final List<CInst> cinsts = new ArrayList<>();
    public final Map<String, Integer> dtCodes = new LinkedHashMap<>();
    public boolean needLex, needSstr, needLang;
    public int views;
    private final List<String> notes = new ArrayList<>();
    private final Set<Integer> preds = new TreeSet<>();
    private final Set<Integer> classes = new TreeSet<>();
    private int fresh;
    private final int TYPE, SUBCLASS;

    // per-shape state
    private final Map<Integer, List<String>> demSources = new HashMap<>();
    private final Set<Integer> needed = new LinkedHashSet<>(), reportNeeded = new LinkedHashSet<>(), anyNeeded = new HashSet<>();
    private final Map<Integer, String> anyView = new HashMap<>();   // null value: shape never has a result
    private final Map<Integer, String> resView = new HashMap<>();

    public ShaclSql(ShapesModel m, Dict d) {
        this.m = m;
        this.d = d;
        this.TYPE = d.intern(Vocab.RDF_TYPE);
        this.SUBCLASS = d.intern(Vocab.RDFS_SUBCLASS_OF);
    }

    public String coverage() {
        StringBuilder sb = new StringBuilder();
        long top = m.top.size(), sup = m.top.stream().filter(s -> s.unsupported == null).count();
        sb.append("top shapes: ").append(top).append(", translated (supported by our engine): ").append(sup).append('\n');
        sb.append("shapes in translated closure: ").append(needed.size()).append(", component instances: ").append(cinsts.size())
                .append(", views: ").append(views).append(", predicates: ").append(preds.size()).append(", classes: ").append(classes.size()).append('\n');
        for (String n : notes) sb.append(n).append('\n');
        return sb.toString();
    }

    private void emit(String s) { sql.append(s).append(";\n"); views++; }

    private String v(String prefix) { return prefix + "_" + (fresh++); }

    private String tp(int p) { preds.add(p); return "T_" + p; }

    private static String lit(String s) { return "'" + s.replace("'", "''") + "'"; }

    // ================================================================= driver

    public String translate() {
        List<Shape> tops = m.top.stream().filter(s -> s.unsupported == null).toList();
        // needed closure
        Deque<Integer> todo = new ArrayDeque<>();
        computeCanon();
        for (Shape s : tops) { todo.add(cn(s.id)); reportNeeded.add(cn(s.id)); }
        while (!todo.isEmpty()) {
            int x = todo.pop();
            if (!needed.add(x)) continue;
            Shape s = m.shape(x);
            if (s.deactivated) continue;
            for (int p : props(s)) todo.add(p);
            for (int r : refs(s)) todo.add(r);
        }
        // report-needed: tops and nested property shapes of report-needed shapes
        todo.addAll(reportNeeded);
        Set<Integer> rn = new LinkedHashSet<>();
        while (!todo.isEmpty()) {
            int x = todo.pop();
            if (!rn.add(x)) continue;
            Shape s = m.shape(x);
            if (s.deactivated) continue;
            for (int p : props(s)) todo.add(p);
        }
        reportNeeded.clear(); reportNeeded.addAll(rn);
        // any-needed: conformance-referenced shapes and nested property shapes of any-needed shapes
        for (int x : needed) for (int r : refs(m.shape(x))) todo.add(r);
        while (!todo.isEmpty()) {
            int x = todo.pop();
            if (!anyNeeded.add(x)) continue;
            Shape s = m.shape(x);
            if (s.deactivated) continue;
            for (int p : props(s)) todo.add(p);
        }
        // topological order (referrers before referees) over properties + conformanceRefs
        List<Integer> post = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (int x : needed) dfs(x, seen, post);
        List<Integer> topDown = new ArrayList<>(post);
        Collections.reverse(topDown);

        StringBuilder body = new StringBuilder();
        StringBuilder saved = sql;
        // phase 0: targets
        for (Shape s : tops) demSources.computeIfAbsent(cn(s.id), k -> new ArrayList<>()).add(targets(s));
        // phase 1: demand and value nodes, top-down
        for (int x : topDown) {
            Shape s = m.shape(x);
            List<String> src = demSources.getOrDefault(x, List.of());
            if (src.isEmpty()) throw new IllegalStateException("no demand for " + s);
            String dem = "DEM_" + x;
            emit("CREATE LOCAL VIEW " + dem + " AS " + src.stream().map(q -> "SELECT f FROM " + q).collect(Collectors.joining(" UNION ")));
            // shapes with the same demand sources evaluate their paths on one canonical demand view (CSE)
            String demKey = src.stream().sorted().collect(Collectors.joining(","));
            String cdem = OPT ? demCanon.computeIfAbsent(demKey, k -> dem) : dem;
            if (s.deactivated) continue;
            String vn = "VN_" + x;
            if (s.path == null) emit("CREATE LOCAL VIEW " + vn + " AS SELECT f, f AS v FROM " + dem);
            else {
                String pv = path(s.path, cdem);
                emit("CREATE LOCAL VIEW " + vn + " AS SELECT f, v FROM " + pv);
            }
            String vals = "VAL_" + x;
            boolean hasChildren = false;
            for (int p : props(s)) if (needed.contains(p)) hasChildren = true;
            for (int r : refs(s)) hasChildren = true;
            if (hasChildren) {
                emit("CREATE LOCAL VIEW " + vals + " AS SELECT DISTINCT v AS f FROM " + vn);
                for (int p : props(s)) demSources.computeIfAbsent(p, k -> new ArrayList<>()).add(vals);
                for (int r : refs(s)) demSources.computeIfAbsent(r, k -> new ArrayList<>()).add(vals);
            }
        }
        // phase 2: results, violation existence and conformance, bottom-up
        for (int x : post) {
            Shape s = m.shape(x);
            if (s.deactivated) { anyView.put(x, null); continue; }
            results(s);
            if (anyNeeded.contains(x)) {
                List<String> parts = new ArrayList<>();
                if (resView.get(x) != null) parts.add("SELECT f FROM " + resView.get(x));
                for (int p : props(s)) {
                    String ap = anyView.get(p);
                    if (ap != null) parts.add("SELECT vn.f FROM VN_" + x + " vn JOIN " + ap + " a ON vn.v = a.f");
                }
                if (parts.isEmpty()) anyView.put(x, null);
                else {
                    String av = "ANY_" + x;
                    emit("CREATE LOCAL VIEW " + av + " AS SELECT DISTINCT f FROM (" + String.join(" UNION ", parts) + ") av");
                    anyView.put(x, av);
                }
            }
        }
        // phase 3: owner multiplicities, top-down, and the report
        Map<Integer, List<String>> occSrc = new HashMap<>();
        for (Shape s : tops) occSrc.computeIfAbsent(cn(s.id), k -> new ArrayList<>()).add("SELECT f FROM " + targetView.get(s.id));
        List<String> report = new ArrayList<>();
        for (int x : topDown) {
            if (!reportNeeded.contains(x)) continue;
            Shape s = m.shape(x);
            if (s.deactivated) continue;
            List<String> src = occSrc.get(x);
            if (src == null) continue;
            String occ = "OCC_" + x;
            emit("CREATE LOCAL VIEW " + occ + " AS " + String.join(" UNION ALL ", src));
            for (int p : props(s))
                if (!m.shape(p).deactivated)
                    occSrc.computeIfAbsent(p, k -> new ArrayList<>()).add("SELECT vn.v AS f FROM " + occ + " o JOIN VN_" + x + " vn ON o.f = vn.f");
            if (resView.get(x) != null)
                report.add("SELECT r.f, r.v, r.c, r.pr FROM " + occ + " o JOIN " + resView.get(x) + " r ON o.f = r.f");
        }
        if (report.isEmpty()) report.add("SELECT CAST(0 AS BIGINT) AS f, CAST(0 AS BIGINT) AS v, 0 AS c, CAST(0 AS BIGINT) AS pr FROM TRIPLE WHERE FALSE");
        emit("CREATE VIEW REPORT AS " + String.join("\nUNION ALL\n", report));
        body.append(sql);

        // prelude: tables, predicate views, class closure
        StringBuilder pre = new StringBuilder();
        pre.append("CREATE TABLE TRIPLE (s BIGINT NOT NULL, p BIGINT NOT NULL, o BIGINT NOT NULL);\n");
        pre.append("CREATE TABLE TERM (id BIGINT NOT NULL, kind INT NOT NULL, dtc INT NOT NULL, num DOUBLE, sstr VARCHAR, len INT NOT NULL, lex VARCHAR, lang VARCHAR NOT NULL);\n");
        if (!classes.isEmpty()) { preds.add(TYPE); preds.add(SUBCLASS); }
        for (int p : preds) { pre.append("CREATE LOCAL VIEW T_").append(p).append(" AS SELECT s, o FROM TRIPLE WHERE p = ").append(p).append(";\n"); views++; }
        if (!classes.isEmpty()) {
            pre.append("DECLARE RECURSIVE VIEW SUBCLS (t BIGINT NOT NULL, c BIGINT NOT NULL);\n");
            pre.append("CREATE LOCAL VIEW SUBCLS AS SELECT * FROM (VALUES ")
                    .append(classes.stream().map(c -> "(CAST(" + c + " AS BIGINT), CAST(" + c + " AS BIGINT))").collect(Collectors.joining(", ")))
                    .append(") AS b(t, c) UNION SELECT sc.s AS t, r.c FROM T_" + SUBCLASS + " sc JOIN SUBCLS r ON sc.o = r.t;\n");
            pre.append("CREATE LOCAL VIEW INST AS SELECT DISTINCT ty.s AS x, r.c FROM T_" + TYPE + " ty JOIN SUBCLS r ON ty.o = r.t;\n");
            views += 2;
            for (int c : classes) { pre.append("CREATE LOCAL VIEW INST_").append(c).append(" AS SELECT x FROM INST WHERE c = ").append(c).append(";\n"); views++; }
        }
        return pre.append(body).toString();
    }

    // ================================================================= shape deduplication (common subexpressions)

    private int[] canon;
    public int merged;

    private int cn(int x) { return canon[x]; }

    private int[] props(Shape s) { int[] a = new int[s.properties.length]; for (int i = 0; i < a.length; i++) a[i] = cn(s.properties[i]); return a; }

    private int[] refs(Shape s) {
        LinkedHashSet<Integer> r = new LinkedHashSet<>();
        Set<Integer> skip = new HashSet<>();
        for (Component c : s.components) if (c instanceof Component.OrC oc && classOnlyOr(oc) != null) for (int y : oc.shapes()) skip.add(cn(y));
        for (int x : s.conformanceRefs) if (!skip.contains(cn(x))) r.add(cn(x));
        for (Component c : s.components) if (c instanceof Component.OrC oc && classOnlyOr(oc) == null) for (int y : oc.shapes()) r.add(cn(y));
        return r.stream().mapToInt(Integer::intValue).toArray();
    }

    /**
     * Blank-node shapes with the same canonical content key are semantically identical and share one set of views
     * (their demands are unioned; report multiplicities are kept because every parent contributes its own owner
     * chain). Shapes whose closure contains a disjoint qualified value shape are not merged, since their siblings
     * depend on the parent.
     */
    private void computeCanon() {
        int n = m.shapes.size();
        canon = new int[n];
        Boolean[] unsafe = new Boolean[n];
        Map<String, Integer> rep = new HashMap<>();
        for (Shape s : m.shapes) {
            canon[s.id] = s.id;
            if (!s.node.isBlank() || s.key == null || s.key.startsWith("_:rec") || unsafe(s.id, unsafe, new HashSet<>())) continue;
            Integer r = rep.putIfAbsent(s.key, s.id);
            if (r != null) { canon[s.id] = r; merged++; }
        }
        notes.add("deduplicated blank-node shapes (same content key): " + merged);
    }

    private boolean unsafe(int x, Boolean[] memo, Set<Integer> active) {
        if (memo[x] != null) return memo[x];
        if (!active.add(x)) return true;
        Shape s = m.shape(x);
        boolean u = false;
        for (Component c : s.components) if (c instanceof Component.QualifiedC q && q.disjoint()) u = true;
        for (int p : s.properties) u |= unsafe(p, memo, active);
        for (int r : s.conformanceRefs) u |= unsafe(r, memo, active);
        active.remove(x);
        memo[x] = u;
        return u;
    }

    private void dfs(int x, Set<Integer> seen, List<Integer> post) {
        if (!seen.add(x)) return;
        Shape s = m.shape(x);
        if (!s.deactivated) {
            for (int p : props(s)) dfs(p, seen, post);
            for (int r : refs(s)) dfs(r, seen, post);
        }
        post.add(x);
    }

    // ================================================================= targets

    private final Map<Integer, String> targetView = new HashMap<>();

    private String targets(Shape s) {
        List<String> parts = new ArrayList<>();
        List<Integer> nodes = new ArrayList<>();
        for (Target t : s.targets) {
            switch (t) {
                case Target.NodeT x -> nodes.add(x.node());
                case Target.ClassT x -> { classes.add(x.cls()); parts.add("SELECT x AS f FROM INST_" + x.cls()); }
                case Target.SubjectsOfT x -> parts.add("SELECT s AS f FROM " + tp(x.p()));
                case Target.ObjectsOfT x -> parts.add("SELECT o AS f FROM " + tp(x.p()));
            }
        }
        if (!nodes.isEmpty())
            parts.add("SELECT * FROM (VALUES " + nodes.stream().map(n -> "(CAST(" + n + " AS BIGINT))").collect(Collectors.joining(", ")) + ") AS tn(f)");
        String tv = "TGT_" + s.id;
        // emitted later in the prelude order: target views only depend on base views, so emit now into sql
        // DISTINCT: targetSubjectsOf/ObjectsOf and VALUES may repeat a node; the target set is a set
        emit("CREATE LOCAL VIEW " + tv + " AS SELECT DISTINCT f FROM (" + String.join(" UNION ", parts) + ") tg");
        targetView.put(s.id, tv);
        return tv;
    }

    // ================================================================= paths

    /** Returns a view (f, v) with the value nodes of path p for every focus in the demand view dem (set semantics). */
    private String path(Path p, String dem) {
        String key = p + "@" + dem;
        if (OPT && pathMemo.containsKey(key)) { cseHits++; return pathMemo.get(key); }
        String r = path0(p, dem);
        if (OPT) pathMemo.put(key, r);
        return r;
    }

    /** Optimized translation (round-7 review): shared path views and class-set joins for sh:or of class-only shapes. */
    public static boolean OPT = Boolean.getBoolean("shaclsql.opt");
    private final Map<String, String> demCanon = new HashMap<>();
    private final Map<String, String> pathMemo = new HashMap<>();
    public int cseHits, classSetOrs;

    /** Classes of an sh:or whose members are all node shapes with exactly one sh:class and nothing else; null otherwise. */
    private List<Integer> classOnlyOr(Component.OrC oc) {
        if (!OPT || oc.shapes().length == 0) return null;
        // an unconstrained member makes the sh:or always hold: returned as an empty list (no results, no member views)
        List<Integer> cls = new ArrayList<>();
        boolean always = false;
        for (int y : oc.shapes()) {
            Shape t = m.shape(cn(y));
            if (t.deactivated || t.path != null || t.properties.length > 0 || t.conformanceRefs.length > 0) return null;
            if (t.components.isEmpty()) { always = true; continue; }
            if (t.components.size() != 1 || !(t.components.get(0) instanceof Component.ClassC cc)) return null;
            cls.add(cc.cls());
        }
        return always ? List.of() : cls;
    }

    private String path0(Path p, String dem) {
        switch (p) {
            case Path.Pred x -> {
                String r = v("P");
                emit("CREATE LOCAL VIEW " + r + " AS SELECT d.f, t.o AS v FROM " + dem + " d JOIN " + tp(x.p()) + " t ON d.f = t.s");
                return r;
            }
            case Path.Inv x when x.inner() instanceof Path.Pred pr -> {
                String r = v("P");
                emit("CREATE LOCAL VIEW " + r + " AS SELECT d.f, t.s AS v FROM " + dem + " d JOIN " + tp(pr.p()) + " t ON d.f = t.o");
                return r;
            }
            case Path.Inv x -> { return path(invert(x.inner()), dem); }
            case Path.Seq x -> {
                String r = path(x.parts().get(0), dem);
                for (int i = 1; i < x.parts().size(); i++) {
                    Path q = x.parts().get(i);
                    String nr = v("P");
                    int[] step = step(q);
                    if (step != null) {
                        emit("CREATE LOCAL VIEW " + nr + " AS SELECT DISTINCT r.f, t." + (step[1] == 0 ? "o" : "s") + " AS v FROM " + r
                                + " r JOIN " + tp(step[0]) + " t ON r.v = t." + (step[1] == 0 ? "s" : "o"));
                    } else {
                        String dm = v("D");
                        emit("CREATE LOCAL VIEW " + dm + " AS SELECT DISTINCT v AS f FROM " + r);
                        String q2 = path(q, dm);
                        emit("CREATE LOCAL VIEW " + nr + " AS SELECT DISTINCT r.f, q.v FROM " + r + " r JOIN " + q2 + " q ON r.v = q.f");
                    }
                    r = nr;
                }
                return r;
            }
            case Path.Alt x -> {
                List<String> parts = new ArrayList<>();
                for (Path q : x.parts()) parts.add("SELECT f, v FROM " + path(q, dem));
                String r = v("P");
                emit("CREATE LOCAL VIEW " + r + " AS " + String.join(" UNION ", parts));
                return r;
            }
            case Path.Opt x -> {
                String q = path(x.inner(), dem);
                String r = v("P");
                emit("CREATE LOCAL VIEW " + r + " AS SELECT f, f AS v FROM " + dem + " UNION SELECT f, v FROM " + q);
                return r;
            }
            case Path.Star x -> { return closure(x.inner(), dem, true); }
            case Path.Plus x -> { return closure(x.inner(), dem, false); }
        }
    }

    /** {pred, 0 forward / 1 inverse} when q is a single (possibly inverse) predicate. */
    private static int[] step(Path q) {
        if (q instanceof Path.Pred pr) return new int[]{pr.p(), 0};
        if (q instanceof Path.Inv iv && iv.inner() instanceof Path.Pred pr) return new int[]{pr.p(), 1};
        return null;
    }

    private static Path invert(Path p) {
        return switch (p) {
            case Path.Pred x -> new Path.Inv(x);
            case Path.Inv x -> x.inner();
            case Path.Seq x -> { List<Path> l = new ArrayList<>(); for (Path q : x.parts()) l.add(0, invert(q)); yield new Path.Seq(l); }
            case Path.Alt x -> new Path.Alt(x.parts().stream().map(ShaclSql::invert).toList());
            case Path.Star x -> new Path.Star(invert(x.inner()));
            case Path.Plus x -> new Path.Plus(invert(x.inner()));
            case Path.Opt x -> new Path.Opt(invert(x.inner()));
        };
    }

    /** Reflexive (star) or irreflexive (plus) transitive closure of inner, from the demand view, as a recursive view. */
    private String closure(Path inner, String dem, boolean reflexive) {
        String r = v("R");
        String base;
        int[] st = step(inner);
        if (reflexive) base = "SELECT f, f AS v FROM " + dem;
        else if (st != null) base = "SELECT d.f, t." + (st[1] == 0 ? "o" : "s") + " AS v FROM " + dem + " d JOIN " + tp(st[0]) + " t ON d.f = t." + (st[1] == 0 ? "s" : "o");
        else base = "SELECT f, v FROM " + path(inner, dem);
        sql.append("DECLARE RECURSIVE VIEW ").append(r).append(" (f BIGINT NOT NULL, v BIGINT NOT NULL);\n");
        String rec;
        if (st != null) {
            rec = "SELECT r.f, t." + (st[1] == 0 ? "o" : "s") + " AS v FROM " + r + " r JOIN " + tp(st[0]) + " t ON r.v = t." + (st[1] == 0 ? "s" : "o");
        } else {
            String dm = v("D");
            emit("CREATE LOCAL VIEW " + dm + " AS SELECT DISTINCT v AS f FROM " + r);
            String q = path(inner, dm);
            rec = "SELECT r.f, q.v FROM " + r + " r JOIN " + q + " q ON r.v = q.f";
            notes.add("note: closure over a complex path (" + inner + ") uses a recursive demand view");
        }
        emit("CREATE LOCAL VIEW " + r + " AS " + base + " UNION " + rec);
        return r;
    }

    // ================================================================= components

    private int cinst(Shape s, Kind k, String pathOverride) {
        int id = cinsts.size();
        String path = pathOverride != null ? pathOverride : s.pathId < 0 ? "-" : m.strings.get(s.pathId);
        cinsts.add(new CInst(id, s.key, k.iri, path));
        return id;
    }

    private static String row(String f, String v, int c, String pr) {
        return "SELECT " + f + " AS f, " + v + " AS v, " + c + " AS c, " + pr + " AS pr";
    }

    private static final String NOV = "CAST(-1 AS BIGINT)";

    private String confView(int y0) {
        int y = cn(y0);
        String a = anyView.get(cn(y));
        if (a == null) return "DEM_" + y;
        String cv = "CONF_" + y;
        if (!confDone.contains(y)) {
            emit("CREATE LOCAL VIEW " + cv + " AS SELECT f FROM DEM_" + y + " EXCEPT SELECT f FROM " + a);
            confDone.add(y);
        }
        return cv;
    }

    private final Set<Integer> confDone = new HashSet<>();

    private void results(Shape s) {
        int x = s.id;
        String D = "DEM_" + x, V = "VN_" + x;
        List<String> parts = new ArrayList<>();
        String cnt = null;
        for (Component c : s.components) {
            switch (c) {
                case Component.ClassC cc -> {
                    classes.add(cc.cls());
                    int id = cinst(s, Kind.CLASS, null);
                    parts.add(row("vn.f", "vn.v", id, NOV) + " FROM " + V + " vn LEFT JOIN INST_" + cc.cls() + " i ON vn.v = i.x WHERE i.x IS NULL");
                }
                case Component.DatatypeC dc -> {
                    int code = dtCodes.computeIfAbsent(dc.dt(), k -> dtCodes.size() + 1);
                    int id = cinst(s, Kind.DATATYPE, null);
                    parts.add(row("vn.f", "vn.v", id, NOV) + " FROM " + V + " vn JOIN TERM t ON vn.v = t.id WHERE t.dtc <> " + code);
                }
                case Component.NodeKindC nk -> {
                    int id = cinst(s, Kind.NODE_KIND, null);
                    List<String> ok = new ArrayList<>();
                    for (int b : new int[]{1, 2, 4}) if ((nk.mask() & b) != 0) ok.add(String.valueOf(b));
                    parts.add(row("vn.f", "vn.v", id, NOV) + " FROM " + V + " vn JOIN TERM t ON vn.v = t.id WHERE t.kind NOT IN (" + String.join(", ", ok) + ")");
                }
                case Component.MinCountC mc -> {
                    if (mc.n() <= 0) { cinst(s, Kind.MIN_COUNT, null); break; }
                    if (cnt == null) cnt = count(x, V);
                    int id = cinst(s, Kind.MIN_COUNT, null);
                    parts.add(row("d.f", NOV, id, NOV) + " FROM " + D + " d LEFT JOIN " + cnt + " k ON d.f = k.f WHERE k.n IS NULL OR k.n < " + mc.n());
                }
                case Component.MaxCountC mc -> {
                    if (cnt == null) cnt = count(x, V);
                    int id = cinst(s, Kind.MAX_COUNT, null);
                    parts.add(row("k.f", NOV, id, NOV) + " FROM " + cnt + " k WHERE k.n > " + mc.n());
                }
                case Component.RangeC rc -> {
                    int id = cinst(s, rc.kind(), null);
                    String op = switch (rc.kind()) { case MIN_EXCLUSIVE -> ">"; case MIN_INCLUSIVE -> ">="; case MAX_EXCLUSIVE -> "<"; default -> "<="; };
                    String cond = boundCondition(rc.bound(), op, s);
                    parts.add(row("vn.f", "vn.v", id, NOV) + " FROM " + V + " vn JOIN TERM t ON vn.v = t.id WHERE NOT COALESCE(" + cond + ", FALSE)");
                }
                case Component.MinLengthC ml -> {
                    int id = cinst(s, Kind.MIN_LENGTH, null);
                    parts.add(row("vn.f", "vn.v", id, NOV) + " FROM " + V + " vn JOIN TERM t ON vn.v = t.id WHERE t.len < 0 OR t.len < " + ml.n());
                }
                case Component.MaxLengthC ml -> {
                    int id = cinst(s, Kind.MAX_LENGTH, null);
                    parts.add(row("vn.f", "vn.v", id, NOV) + " FROM " + V + " vn JOIN TERM t ON vn.v = t.id WHERE t.len < 0 OR t.len > " + ml.n());
                }
                case Component.PatternC pc -> {
                    needLex = true;
                    int id = cinst(s, Kind.PATTERN, null);
                    String re = rustRegex(pc.regex(), pc.flags());
                    parts.add(row("vn.f", "vn.v", id, NOV) + " FROM " + V + " vn JOIN TERM t ON vn.v = t.id WHERE t.kind = 2 OR NOT RLIKE(t.lex, " + lit(re) + ")");
                }
                case Component.LanguageInC li -> {
                    needLang = true;
                    int id = cinst(s, Kind.LANGUAGE_IN, null);
                    List<String> ors = new ArrayList<>();
                    for (String r : li.ranges()) {
                        String rl = r.toLowerCase(Locale.ROOT);
                        if (rl.equals("*")) ors.add("TRUE");
                        else ors.add("t.lang = " + lit(rl) + " OR t.lang LIKE " + lit(rl.replace("%", "\\%").replace("_", "\\_") + "-%"));
                    }
                    String ok = ors.isEmpty() ? "FALSE" : "(" + String.join(" OR ", ors) + ")";
                    parts.add(row("vn.f", "vn.v", id, NOV) + " FROM " + V + " vn JOIN TERM t ON vn.v = t.id WHERE NOT (t.lang <> '' AND " + ok + ")");
                }
                case Component.UniqueLangC ul -> {
                    needLang = true;
                    int id = cinst(s, Kind.UNIQUE_LANG, null);
                    parts.add(row("vn.f", NOV, id, NOV) + " FROM " + V + " vn JOIN TERM t ON vn.v = t.id WHERE t.lang <> '' GROUP BY vn.f, t.lang HAVING COUNT(*) > 1");
                }
                case Component.PairC pc -> {
                    int id = cinst(s, pc.kind(), null);
                    String O = v("O");
                    emit("CREATE LOCAL VIEW " + O + " AS SELECT d.f, t.o AS v FROM " + D + " d JOIN " + tp(pc.p()) + " t ON d.f = t.s");
                    switch (pc.kind()) {
                        case EQUALS -> {
                            parts.add("SELECT f, v, " + id + " AS c, " + NOV + " AS pr FROM (SELECT f, v FROM " + V + " EXCEPT SELECT f, v FROM " + O + ") e1");
                            parts.add("SELECT f, v, " + id + " AS c, " + NOV + " AS pr FROM (SELECT f, v FROM " + O + " EXCEPT SELECT f, v FROM " + V + ") e2");
                        }
                        case DISJOINT -> parts.add("SELECT f, v, " + id + " AS c, " + NOV + " AS pr FROM (SELECT f, v FROM " + V + " INTERSECT SELECT f, v FROM " + O + ") e3");
                        default -> {
                            needSstr = true; needLang = true;
                            String op = pc.kind() == Kind.LESS_THAN ? "<" : "<=";
                            String ok = "((a.num IS NOT NULL AND b.num IS NOT NULL AND a.num " + op + " b.num) OR (a.sstr IS NOT NULL AND b.sstr IS NOT NULL AND a.lang = b.lang AND a.sstr " + op + " b.sstr))";
                            parts.add(row("vn.f", "vn.v", id, NOV) + " FROM " + V + " vn JOIN " + O + " o ON vn.f = o.f JOIN TERM a ON a.id = vn.v JOIN TERM b ON b.id = o.v WHERE NOT COALESCE(" + ok + ", FALSE)");
                            notes.add("note: " + pc.kind() + " compares numeric, xsd:string and same-language literals only (other literal types are treated as incomparable)");
                        }
                    }
                }
                case Component.NotC nc -> {
                    int id = cinst(s, Kind.NOT, null);
                    parts.add(row("vn.f", "vn.v", id, NOV) + " FROM " + V + " vn JOIN " + confView(nc.shape()) + " c ON vn.v = c.f");
                }
                case Component.AndC ac -> {
                    int id = cinst(s, Kind.AND, null);
                    List<String> u = new ArrayList<>();
                    for (int y : ac.shapes()) if (anyView.get(cn(y)) != null) u.add("SELECT f FROM " + anyView.get(cn(y)));
                    if (!u.isEmpty())
                        parts.add(row("vn.f", "vn.v", id, NOV) + " FROM " + V + " vn JOIN (" + String.join(" UNION ", u) + ") a ON vn.v = a.f");
                }
                case Component.OrC oc when classOnlyOr(oc) != null -> {
                    int id = cinst(s, Kind.OR, null);
                    List<Integer> cls = classOnlyOr(oc);
                    classSetOrs++;
                    if (!cls.isEmpty()) { classes.addAll(cls); parts.add(row("vn.f", "vn.v", id, NOV) + " FROM " + V + " vn LEFT JOIN (SELECT DISTINCT x AS f FROM INST WHERE c IN ("
                            + cls.stream().distinct().map(String::valueOf).collect(Collectors.joining(", ")) + ")) a ON vn.v = a.f WHERE a.f IS NULL"); }
                }
                case Component.OrC oc -> {
                    int id = cinst(s, Kind.OR, null);
                    boolean always = false;
                    List<String> u = new ArrayList<>();
                    for (int y : oc.shapes()) { if (anyView.get(cn(y)) == null) always = true; u.add("SELECT f FROM " + confView(y)); }
                    if (!always) {
                        if (u.isEmpty()) parts.add(row("vn.f", "vn.v", id, NOV) + " FROM " + V + " vn");
                        else parts.add(row("vn.f", "vn.v", id, NOV) + " FROM " + V + " vn LEFT JOIN (" + String.join(" UNION ", u) + ") a ON vn.v = a.f WHERE a.f IS NULL");
                    }
                }
                case Component.XoneC xc -> {
                    int id = cinst(s, Kind.XONE, null);
                    List<String> u = new ArrayList<>();
                    for (int y : xc.shapes()) u.add("SELECT f FROM " + confView(y));
                    if (u.isEmpty()) parts.add(row("vn.f", "vn.v", id, NOV) + " FROM " + V + " vn");
                    else parts.add(row("vn.f", "vn.v", id, NOV) + " FROM " + V + " vn LEFT JOIN (SELECT f, COUNT(*) AS n FROM (" + String.join(" UNION ALL ", u)
                            + ") u GROUP BY f) a ON vn.v = a.f WHERE a.n IS NULL OR a.n <> 1");
                }
                case Component.NodeC nc -> {
                    int id = cinst(s, Kind.NODE, null);
                    String a = anyView.get(cn(nc.shape()));
                    if (a != null) parts.add(row("vn.f", "vn.v", id, NOV) + " FROM " + V + " vn JOIN " + a + " a ON vn.v = a.f");
                }
                case Component.QualifiedC qc -> {
                    String q = v("Q");
                    StringBuilder qs = new StringBuilder("SELECT vn.f, vn.v FROM " + V + " vn JOIN " + confView(qc.shape()) + " c ON vn.v = c.f");
                    if (qc.disjoint() && qc.siblings().length > 0) {
                        List<String> u = new ArrayList<>();
                        for (int y : qc.siblings()) u.add("SELECT f FROM " + confView(y));
                        qs.append(" LEFT JOIN (").append(String.join(" UNION ", u)).append(") sb ON vn.v = sb.f WHERE sb.f IS NULL");
                    }
                    emit("CREATE LOCAL VIEW " + q + " AS " + qs);
                    String qk = v("QK");
                    emit("CREATE LOCAL VIEW " + qk + " AS SELECT f, COUNT(*) AS n FROM " + q + " GROUP BY f");
                    if (qc.min() >= 0) {
                        int id = cinst(s, Kind.QUALIFIED_MIN_COUNT, null);
                        if (qc.min() > 0)
                            parts.add(row("d.f", NOV, id, NOV) + " FROM " + D + " d LEFT JOIN " + qk + " k ON d.f = k.f WHERE k.n IS NULL OR k.n < " + qc.min());
                    }
                    if (qc.max() >= 0) {
                        int id = cinst(s, Kind.QUALIFIED_MAX_COUNT, null);
                        parts.add(row("k.f", NOV, id, NOV) + " FROM " + qk + " k WHERE k.n > " + qc.max());
                    }
                }
                case Component.ClosedC cc -> {
                    int id = cinst(s, Kind.CLOSED, "@pred");
                    String notIn = cc.allowed().isEmpty() ? "" : " WHERE t.p NOT IN (" + Arrays.stream(cc.allowed().toIntArray()).sorted().mapToObj(String::valueOf).collect(Collectors.joining(", ")) + ")";
                    parts.add(row("vn.f", "t.o", id, "t.p") + " FROM " + V + " vn JOIN TRIPLE t ON vn.v = t.s" + notIn);
                }
                case Component.HasValueC hv -> {
                    int id = cinst(s, Kind.HAS_VALUE, null);
                    parts.add(row("d.f", NOV, id, NOV) + " FROM " + D + " d LEFT JOIN (SELECT f FROM " + V + " WHERE v = " + hv.term() + ") h ON d.f = h.f WHERE h.f IS NULL");
                }
                case Component.InC ic -> {
                    int id = cinst(s, Kind.IN, null);
                    String list = Arrays.stream(ic.terms().toIntArray()).sorted().mapToObj(String::valueOf).collect(Collectors.joining(", "));
                    parts.add(row("vn.f", "vn.v", id, NOV) + " FROM " + V + " vn" + (list.isEmpty() ? "" : " WHERE vn.v NOT IN (" + list + ")"));
                }
            }
        }
        if (parts.isEmpty()) { resView.put(x, null); return; }
        String rv = "RES_" + x;
        emit("CREATE LOCAL VIEW " + rv + " AS " + parts.stream().map(q -> "(" + q + ")").collect(Collectors.joining(" UNION ALL ")));
        resView.put(x, rv);
    }

    private String count(int x, String V) {
        String k = "CNT_" + x;
        emit("CREATE LOCAL VIEW " + k + " AS SELECT f, COUNT(*) AS n FROM " + V + " GROUP BY f");
        return k;
    }

    /** SQL condition "value op bound" over the TERM row t; NULL/FALSE when incomparable. */
    private String boundCondition(Node bound, String op, Shape s) {
        if (bound.isLiteral()) {
            try {
                NodeValue nv = NodeValue.makeNode(bound);
                if (nv.isNumber()) return "(t.num IS NOT NULL AND t.num " + op + " CAST(" + Double.toString(nv.getDouble()) + " AS DOUBLE))";
            } catch (Exception e) { /* fall through */ }
            String bl = bound.getLiteralLanguage() == null ? "" : bound.getLiteralLanguage().toLowerCase(Locale.ROOT);
            if (!bl.isEmpty() || (XSD + "string").equals(bound.getLiteralDatatypeURI())) {
                needSstr = true; needLang = true;
                return "(t.sstr IS NOT NULL AND t.lang = " + lit(bl) + " AND t.sstr " + op + " " + lit("=" + bound.getLiteralLexicalForm()) + ")";
            }
        }
        notes.add("GAP: range bound " + ShapesModel.nt(bound) + " in " + s.key + " is neither numeric nor xsd:string; translated as always violating");
        return "FALSE";
    }

    /** XPath/XSD regex (with SHACL flags) to Rust regex syntax (best effort; both are Perl-like). */
    static String rustRegex(String re, String flags) {
        StringBuilder f = new StringBuilder();
        String body = re;
        for (char ch : flags.toCharArray()) {
            switch (ch) {
                case 'i', 's', 'm', 'x' -> f.append(ch);
                case 'q' -> body = re.replaceAll("([\\\\.+*?()|\\[\\]{}^$#&~-])", "\\\\$1");
                default -> {}
            }
        }
        return (f.length() > 0 ? "(?" + f + ")" : "") + asciiClasses(body);
    }

    /** Java's (and XPath-in-Jena's) \d, \s, \w are ASCII classes; Rust's are Unicode: make them explicit. */
    static String asciiClasses(String re) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < re.length(); i++) {
            char c = re.charAt(i);
            if (c == '\\' && i + 1 < re.length()) {
                char n = re.charAt(++i);
                String rep = switch (n) {
                    case 'd' -> "0-9"; case 's' -> " \\t\\n\\x0B\\f\\r"; case 'w' -> "a-zA-Z_0-9";
                    case 'D' -> "^0-9"; case 'S' -> "^ \\t\\n\\x0B\\f\\r"; case 'W' -> "^a-zA-Z_0-9";
                    default -> null;
                };
                if (rep == null) { out.append(c).append(n); continue; }
                boolean inClass = inCharClass(re, i - 1);
                if (inClass && rep.startsWith("^")) { out.append(c).append(n); continue; } // negated class inside [...]: keep
                out.append(inClass ? rep : "[" + rep + "]");
            } else out.append(c);
        }
        return out.toString();
    }

    private static boolean inCharClass(String re, int pos) {
        boolean in = false;
        for (int i = 0; i < pos; i++) {
            char c = re.charAt(i);
            if (c == '\\') { i++; continue; }
            if (!in && c == '[') in = true;
            else if (in && c == ']') in = false;
        }
        return in;
    }
}
