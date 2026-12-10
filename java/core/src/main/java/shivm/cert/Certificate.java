package shivm.cert;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import shivm.rdf.Vocab;
import shivm.shapes.Component;
import shivm.shapes.Shape;
import shivm.shapes.ShapesModel;
import shivm.shapes.Target;

/**
 * Certificate emitted by the compiler. It binds the raw shapes bytes (SHA-256), the semantic
 * configuration, the route of every top shape, and the maintenance plan of every shape:
 * canonical key, kind, targets, canonical components, nested property shapes, conformance
 * references, and the path and its automaton. (The bottom-up order of referenced shapes, used only
 * by the optional conformance caches, is not certified: a bound maintainer re-derives it, see RuntimeIndex.)
 * Serialization is canonical JSON (sorted keys, shapes sorted by key, fixed escaping).
 */
public final class Certificate {
    private Certificate() {}

    public static final String SCHEMA = "shivm-cert/3";
    public static final String SEMANTICS = "SHACL-Core-1.0;L5;class=rdf:type/rdfs:subClassOf*;recursion=rejected;"
            + "booleanParams=true-only;update=SPARQL-DELETE-INSERT;delta=symmetric-difference;"
            + "report=focus,path,value,sourceShape,component,severity,messages";

    public static String sha256(byte[] b) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(b);
            StringBuilder sb = new StringBuilder();
            for (byte x : h) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** base is the IRI the raw shapes were parsed against (it determines relative IRIs). */
    public static String compile(ShapesModel m, byte[] rawShapes, String base) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"base\":").append(q(base));
        sb.append(",\"schema\":").append(q(SCHEMA));
        sb.append(",\"semantics\":").append(q(SEMANTICS));
        sb.append(",\"shapesSha256\":").append(q(sha256(rawShapes)));
        // routes of top shapes
        List<String> routes = new ArrayList<>();
        for (Shape s : m.top)
            routes.add("{\"route\":" + q(route(s)) + ",\"shape\":" + q(!route(s).equals("IVM") && s.key.startsWith("_:") ? "_:x" : s.key) + "}");
        Collections.sort(routes);
        sb.append(",\"routes\":[").append(String.join(",", routes)).append(']');
        // plans
        List<String> plans = new ArrayList<>();
        for (Shape s : m.shapes) if (s.unsupported == null) plans.add(plan(m, s));
        Collections.sort(plans);
        sb.append(",\"shapes\":[").append(String.join(",", plans)).append(']');
        return sb.append('}').toString();
    }

    /**
     * Byte binding between a verified certificate and the plan a maintainer is about to run:
     * the digest of the exact certificate bytes the verifier accepted (Verifier.Outcome.certificateSha256)
     * together with the raw shapes bytes and base IRI that the certificate was compiled for.
     */
    public record Binding(byte[] rawShapes, String base, String verifiedCertificateSha256) {}

    public static final class BindingException extends RuntimeException {
        public BindingException(String m) { super(m); }
    }

    /**
     * Refuses to run a plan that is not the verified one: the in-memory plan is serialized again with the
     * canonical serializer and its SHA-256 must equal the digest of the verified bytes. A plan cached from an
     * older shapes graph, altered after verification, or compiled by a different compiler run fails here.
     */
    public static void checkBinding(ShapesModel m, Binding b) {
        String mine = sha256(utf8(compile(m, b.rawShapes(), b.base())));
        if (!mine.equals(b.verifiedCertificateSha256()))
            throw new BindingException("plan does not serialize to the verified certificate (sha256 " + mine + " vs verified " + b.verifiedCertificateSha256() + ")");
    }

    public static String route(Shape s) {
        // an ill-formed shapes graph (anywhere in the dependency closure) is rejected; SPARQL/SHACL-AF/recursion are delegated
        return s.unsupported == null ? "IVM" : s.unsupported.contains("ill-formed") ? "REJECT" : "DELEGATE";
    }

    static String plan(ShapesModel m, Shape s) {
        StringBuilder sb = new StringBuilder("{");
        List<String> comps = new ArrayList<>();
        for (Component c : s.components) {
            String d = m.componentDescription(c);
            // the sibling list of a disjoint qualified component is executed (evaluator, covers): certify it too
            if (c instanceof Component.QualifiedC q && q.disjoint()) {
                List<String> sib = new ArrayList<>();
                for (int y : q.siblings()) sib.add(m.shape(y).key);
                d = d + ",siblings=" + ShapesModel.jl(sib);
            }
            comps.add(d);
        }
        sb.append("\"components\":").append(sortedArray(comps));
        List<String> refs = new ArrayList<>();
        for (int r : s.conformanceRefs) refs.add(m.shape(r).key);
        sb.append(",\"conformanceRefs\":").append(sortedArray(refs));
        sb.append(",\"deactivated\":").append(s.deactivated);
        sb.append(",\"key\":").append(q(s.key));
        sb.append(",\"kind\":").append(q(s.isNodeShape() ? "node" : "property"));
        List<String> msgs = new ArrayList<>();
        if (s.messages >= 0) msgs.addAll(List.of(m.strings.get(s.messages).split("\n")));
        sb.append(",\"messages\":").append(array(msgs));
        if (s.nfa != null) {
            sb.append(",\"nfa\":").append(s.nfa.describe(p -> esc(m.dict.node(p).getURI())));
            sb.append(",\"path\":").append(q(m.strings.get(s.pathId)));
        }
        List<String> props = new ArrayList<>();
        for (int p : s.properties) props.add(m.shape(p).key);
        sb.append(",\"properties\":").append(sortedArray(props));
        sb.append(",\"referenced\":").append(s.referenced);
        sb.append(",\"severity\":").append(q(m.strings.get(s.severity)));
        List<String> ts = new ArrayList<>();
        for (Target t : s.targets) ts.add(m.targetDescription(t));
        sb.append(",\"targets\":").append(sortedArray(ts));
        return sb.append('}').toString();
    }

    /** Sorts the raw strings (not their escaped forms) and renders a JSON array. */
    static String sortedArray(List<String> l) {
        List<String> c = new ArrayList<>(l);
        Collections.sort(c);
        return array(c);
    }

    static String array(List<String> l) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < l.size(); i++) { if (i > 0) sb.append(','); sb.append(q(l.get(i))); }
        return sb.append(']').toString();
    }

    static String q(String s) { return "\"" + esc(s) + "\""; }

    static String esc(String s) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> { if (c < 0x20) sb.append(String.format("\\u%04x", (int) c)); else sb.append(c); }
            }
        }
        return sb.toString();
    }

    public static byte[] utf8(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    static { if (!Vocab.SH.endsWith("#")) throw new IllegalStateException(); }
}
