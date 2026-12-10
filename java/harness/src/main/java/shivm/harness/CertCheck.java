package shivm.harness;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Stream;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.riot.RDFParser;
import shivm.cert.Certificate;
import shivm.rdf.Dict;
import shivm.shapes.ShapesModel;
import shivm.verifier.Verifier;

/**
 * Certificate integrity experiment: genuine certificates must be accepted; mutated
 * certificates are tallied per mutation operator (accepted/rejected). Operators marked
 * "preserving" do not change the certified semantics and should be accepted.
 * Usage: CertCheck <w3c-core-dir> <randomWorlds>
 */
public final class CertCheck {
    record Op(String name, boolean preserving, Function<JsonObject, Boolean> apply) {}

    static final Random R = new Random(7);

    public static void main(String[] args) throws Exception {
        List<byte[]> inputs = new ArrayList<>();
        List<String> bases = new ArrayList<>();
        try (Stream<Path> s = Files.walk(Path.of(args[0]))) {
            for (Path p : s.filter(x -> x.toString().endsWith(".ttl") && !x.getFileName().toString().equals("manifest.ttl")).sorted().toList()) {
                inputs.add(Files.readAllBytes(p));
                bases.add(p.toUri().toString());
            }
        }
        int worlds = Integer.parseInt(args[1]);
        for (long seed = 1; seed <= worlds; seed++) {
            RandomWorld w = new RandomWorld(seed, 8, 4, 4, 2);
            var sg = w.randomShapes(1 + w.r.nextInt(4), 1 + w.r.nextInt(3));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            RDFDataMgr.write(out, sg, Lang.TURTLE);
            inputs.add(out.toByteArray());
            bases.add("http://ex.org/world/" + seed);
        }
        List<Op> ops = operators();
        Map<String, int[]> tally = new LinkedHashMap<>(); // name -> {applied, accepted, rejected, acceptedButChanged, rejectedButPreserved}
        Map<String, Map<String, Integer>> codes = new LinkedHashMap<>();
        for (Op op : ops) { tally.put(op.name(), new int[5]); codes.put(op.name(), new TreeMap<>()); }
        for (String b : BYTE_OPS.keySet()) { tally.put(b, new int[5]); codes.put(b, new TreeMap<>()); }
        int genuineAccepted = 0, genuine = 0, timeMs = 0;
        long verifyNanos = 0, compileNanos = 0, certBytes = 0;
        List<String> genuineFailures = new ArrayList<>();
        for (int i = 0; i < inputs.size(); i++) {
            byte[] raw = inputs.get(i);
            String base = bases.get(i);
            org.apache.jena.graph.Graph jg = RDFParser.source(new ByteArrayInputStream(raw)).lang(Lang.TURTLE).base(base).toGraph();
            long t0 = System.nanoTime();
            ShapesModel m = ShapesModel.parse(jg, new Dict());
            String cert = Certificate.compile(m, raw, base);
            long t1 = System.nanoTime();
            var res = Verifier.verify(raw, Lang.TURTLE, cert);
            long t2 = System.nanoTime();
            compileNanos += t1 - t0;
            verifyNanos += t2 - t1;
            certBytes += cert.length();
            genuine++;
            if (res.accepted()) genuineAccepted++;
            else genuineFailures.add(base + " " + res.reasons());
            // mutate only certificates whose genuine form is accepted (v18: the verifier rejects genuine certificates
            // with blank-node parameters, BNODE_PARAM; mutating those would only re-measure that rejection)
            if (!res.accepted()) continue;
            JsonObject original = JsonParser.parseString(cert).getAsJsonObject();
            for (Op op : ops) {
                JsonObject c = original.deepCopy();
                if (!op.apply().apply(c)) continue; // operator not applicable to this certificate
                var r = Verifier.verify(raw, Lang.TURTLE, c.toString());
                for (String code : r.codes()) codes.get(op.name()).merge(code, 1, Integer::sum);
                int[] t = tally.get(op.name());
                t[0]++;
                if (r.accepted()) t[1]++; else t[2]++;
                // independent ground truth for operators whose effect may be semantics-preserving
                Boolean preserved = null;
                // automata: in contract = same language (bounded enumeration) and trim (checked here independently)
                if (op.name().contains("-as-")) preserved = false;   // automaton not in the executed form
                else if (op.name().startsWith("nfa-")) {
                    try { preserved = boundedSameLanguages(original, c, 5) && allTrim(c); }
                    catch (RuntimeException e) { preserved = false; }   // not an automaton in the executed form
                }
                else preserved = op.preserving();
                if (r.accepted() && !preserved) t[3]++;
                if (!r.accepted() && preserved) t[4]++;
            }
            for (var bop : BYTE_OPS.entrySet()) {
                byte[] mutated = bop.getValue().apply(cert);
                if (mutated == null || Arrays.equals(mutated, b(cert))) continue;
                var r = Verifier.verify(raw, Lang.TURTLE, mutated);
                for (String code : r.codes()) codes.get(bop.getKey()).merge(code, 1, Integer::sum);
                int[] t = tally.get(bop.getKey());
                t[0]++;
                if (r.accepted()) { t[1]++; t[3]++; } else t[2]++;   // every byte-level operator is outside the canonical form
            }
        }
        System.out.printf("genuine certificates: %d/%d accepted; mean compile %.2f ms, mean verify %.2f ms, mean size %.1f KB%n",
                genuineAccepted, genuine, compileNanos / 1e6 / genuine, verifyNanos / 1e6 / genuine, certBytes / 1024.0 / genuine);
        genuineFailures.stream().limit(5).forEach(x -> System.out.println("  REJECTED GENUINE " + x));
        System.out.println("operator\tapplied\taccepted\trejected\taccepted-but-out-of-contract\trejected-but-in-contract\treasonCodes");
        for (String name : tally.keySet()) {
            int[] t = tally.get(name);
            System.out.printf("%s\t%d\t%d\t%d\t%d\t%d\t%s%n", name, t[0], t[1], t[2], t[3], t[4], codes.get(name));
        }
    }

    static JsonArray plans(JsonObject c) { return c.getAsJsonArray("shapes"); }


    /** Bounded language comparison of every automaton (all words up to maxLen), independent of compiler and verifier. */
    static boolean boundedSameLanguages(JsonObject a, JsonObject b, int maxLen) {
        JsonArray pa = plans(a), pb = plans(b);
        if (pa.size() != pb.size()) return false;
        for (int i = 0; i < pa.size(); i++) {
            JsonObject x = pa.get(i).getAsJsonObject(), y = pb.get(i).getAsJsonObject();
            if (!x.has("nfa")) continue;
            if (!sameBounded(x.getAsJsonObject("nfa"), y.getAsJsonObject("nfa"), maxLen)) return false;
        }
        return true;
    }

    static boolean sameBounded(JsonObject n1, JsonObject n2, int maxLen) {
        Set<String> sigma = new TreeSet<>();
        for (JsonObject n : List.of(n1, n2))
            for (JsonElement e : n.getAsJsonArray("trans")) { JsonArray t = e.getAsJsonArray(); sigma.add(t.get(1).getAsString() + " " + t.get(2).getAsString()); }
        List<String> alphabet = new ArrayList<>(sigma);
        List<List<String>> frontier = new ArrayList<>();
        frontier.add(new ArrayList<>());
        for (int len = 0; len <= maxLen; len++) {
            List<List<String>> next = new ArrayList<>();
            for (List<String> w : frontier) {
                if (accepts(n1, w) != accepts(n2, w)) return false;
                if (len < maxLen) for (String l : alphabet) { List<String> w2 = new ArrayList<>(w); w2.add(l); next.add(w2); }
            }
            frontier = next;
            if (frontier.size() > 200000) break;
        }
        return true;
    }

    static boolean accepts(JsonObject n, List<String> word) {
        Set<Integer> cur = closure(n, Set.of(n.get("start").getAsInt()));
        for (String l : word) {
            Set<Integer> nx = new HashSet<>();
            for (JsonElement e : n.getAsJsonArray("trans")) {
                JsonArray t = e.getAsJsonArray();
                if (cur.contains(t.get(0).getAsInt()) && (t.get(1).getAsString() + " " + t.get(2).getAsString()).equals(l)) nx.add(t.get(3).getAsInt());
            }
            cur = closure(n, nx);
        }
        return cur.contains(n.get("final").getAsInt());
    }

    static Set<Integer> closure(JsonObject n, Set<Integer> s) {
        Set<Integer> out = new HashSet<>(s);
        Deque<Integer> q = new ArrayDeque<>(s);
        while (!q.isEmpty()) {
            int x = q.poll();
            for (JsonElement e : n.getAsJsonArray("eps")) {
                JsonArray a = e.getAsJsonArray();
                if (a.get(0).getAsInt() == x && out.add(a.get(1).getAsInt())) q.add(a.get(1).getAsInt());
            }
        }
        return out;
    }

    /** Independent trim check of every automaton of a certificate (all states accessible and co-accessible). */
    static boolean allTrim(JsonObject c) {
        for (JsonElement e : plans(c)) {
            JsonObject p = e.getAsJsonObject();
            if (!p.has("nfa")) continue;
            JsonObject n = p.getAsJsonObject("nfa");
            int k;
            try { k = Integer.parseInt(n.get("states").getAsString()); } catch (RuntimeException x) { return false; }
            List<int[]> edges = new ArrayList<>();
            for (JsonElement x : n.getAsJsonArray("eps")) edges.add(new int[]{x.getAsJsonArray().get(0).getAsInt(), x.getAsJsonArray().get(1).getAsInt()});
            for (JsonElement x : n.getAsJsonArray("trans")) edges.add(new int[]{x.getAsJsonArray().get(0).getAsInt(), x.getAsJsonArray().get(3).getAsInt()});
            Set<Integer> fw = reachAll(edges, n.get("start").getAsInt(), false), bw = reachAll(edges, n.get("final").getAsInt(), true);
            for (int q = 0; q < k; q++) if (!fw.contains(q) || !bw.contains(q)) return false;
        }
        return true;
    }

    static Set<Integer> reachAll(List<int[]> edges, int from, boolean backwards) {
        Set<Integer> seen = new HashSet<>(List.of(from));
        Deque<Integer> q = new ArrayDeque<>(List.of(from));
        while (!q.isEmpty()) { int x = q.poll(); for (int[] e : edges) { int a = backwards ? e[1] : e[0], b = backwards ? e[0] : e[1]; if (a == x && seen.add(b)) q.add(b); } }
        return seen;
    }

    /** Byte-level operators: the certificate text leaves the canonical form (parser-differential attacks). */
    static final Map<String, Function<String, byte[]>> BYTE_OPS = new LinkedHashMap<>();
    static byte[] b(String s) { return s.getBytes(java.nio.charset.StandardCharsets.UTF_8); }
    static {
        // a second "shapes" key: Gson's tree model keeps the last one, so a lenient reader sees no plans
        BYTE_OPS.put("bytes-duplicate-key", c -> b(c.substring(0, c.length() - 1) + ",\"shapes\":[]}"));
        BYTE_OPS.put("bytes-trailing-data", c -> b(c + "{}"));
        BYTE_OPS.put("bytes-lenient-syntax", c -> b(c.replaceFirst("\"schema\":\"([^\"]*)\"", "\"schema\":'$1'")));
        BYTE_OPS.put("bytes-invalid-utf8", c -> {   // a lone 0xFF byte inside the base IRI string
            byte[] x = b(c);
            int i = c.indexOf("\"base\":\"") + 8;
            byte[] y = new byte[x.length + 1];
            System.arraycopy(x, 0, y, 0, i);
            y[i] = (byte) 0xFF;
            System.arraycopy(x, i, y, i + 1, x.length - i);
            return y;
        });
    }

    static JsonObject randomPlan(JsonObject c, java.util.function.Predicate<JsonObject> p) {
        List<JsonObject> l = new ArrayList<>();
        for (JsonElement e : plans(c)) if (p.test(e.getAsJsonObject())) l.add(e.getAsJsonObject());
        return l.isEmpty() ? null : l.get(R.nextInt(l.size()));
    }

    static List<Op> operators() {
        List<Op> ops = new ArrayList<>();
        ops.add(new Op("hash-flip", false, c -> { String h = c.get("shapesSha256").getAsString(); c.addProperty("shapesSha256", (h.charAt(0) == 'a' ? "b" : "a") + h.substring(1)); return true; }));
        ops.add(new Op("semantics-change", false, c -> { c.addProperty("semantics", c.get("semantics").getAsString().replace("rdfs:subClassOf*", "direct")); return true; }));
        ops.add(new Op("schema-stale", false, c -> { c.addProperty("schema", "shivm-cert/0"); return true; }));
        ops.add(new Op("route-flip", false, c -> {
            JsonArray r = c.getAsJsonArray("routes");
            if (r.isEmpty()) return false;
            JsonObject o = r.get(R.nextInt(r.size())).getAsJsonObject();
            o.addProperty("route", o.get("route").getAsString().equals("IVM") ? "DELEGATE" : "IVM");
            return true;
        }));
        ops.add(new Op("plan-drop", false, c -> { JsonArray a = plans(c); if (a.isEmpty()) return false; a.remove(R.nextInt(a.size())); return true; }));
        ops.add(new Op("plan-duplicate", false, c -> { JsonArray a = plans(c); if (a.isEmpty()) return false; a.add(a.get(R.nextInt(a.size())).deepCopy()); return true; }));
        ops.add(new Op("key-rename", false, c -> { JsonObject p = randomPlan(c, x -> true); if (p == null) return false; p.addProperty("key", "<http://ex.org/forged>"); return true; }));
        ops.add(new Op("component-drop", false, c -> {
            JsonObject p = randomPlan(c, x -> !x.getAsJsonArray("components").isEmpty());
            if (p == null) return false;
            JsonArray a = p.getAsJsonArray("components");
            a.remove(R.nextInt(a.size()));
            return true;
        }));
        ops.add(new Op("component-weaken", false, c -> {
            JsonObject p = randomPlan(c, x -> x.getAsJsonArray("components").toString().matches(".*(minCount|maxCount|minLength|maxLength)=\\d+.*"));
            if (p == null) return false;
            JsonArray a = p.getAsJsonArray("components");
            for (int i = 0; i < a.size(); i++) {
                String s = a.get(i).getAsString();
                if (s.matches("(minCount|maxCount|minLength|maxLength)=\\d+")) {
                    String[] kv = s.split("=");
                    a.set(i, new com.google.gson.JsonPrimitive(kv[0] + "=" + (Long.parseLong(kv[1]) + 1)));
                    return true;
                }
            }
            return false;
        }));
        ops.add(new Op("target-drop", false, c -> {
            JsonObject p = randomPlan(c, x -> !x.getAsJsonArray("targets").isEmpty());
            if (p == null) return false;
            JsonArray a = p.getAsJsonArray("targets");
            a.remove(R.nextInt(a.size()));
            return true;
        }));
        ops.add(new Op("property-drop", false, c -> {
            JsonObject p = randomPlan(c, x -> !x.getAsJsonArray("properties").isEmpty());
            if (p == null) return false;
            p.getAsJsonArray("properties").remove(0);
            return true;
        }));
        ops.add(new Op("conformance-ref-drop", false, c -> {
            JsonObject p = randomPlan(c, x -> !x.getAsJsonArray("conformanceRefs").isEmpty());
            if (p == null) return false;
            p.getAsJsonArray("conformanceRefs").remove(0);
            return true;
        }));
        ops.add(new Op("deactivated-flip", false, c -> { JsonObject p = randomPlan(c, x -> true); if (p == null) return false; p.addProperty("deactivated", !p.get("deactivated").getAsBoolean()); return true; }));
        ops.add(new Op("severity-change", false, c -> { JsonObject p = randomPlan(c, x -> true); if (p == null) return false; p.addProperty("severity", "http://www.w3.org/ns/shacl#Info".equals(p.get("severity").getAsString()) ? "http://www.w3.org/ns/shacl#Violation" : "http://www.w3.org/ns/shacl#Info"); return true; }));
        ops.add(new Op("nfa-direction-flip", false, c -> {
            JsonObject p = randomPlan(c, x -> x.has("nfa"));
            if (p == null) return false;
            JsonArray t = p.getAsJsonObject("nfa").getAsJsonArray("trans");
            JsonArray x = t.get(R.nextInt(t.size())).getAsJsonArray();
            x.set(2, new com.google.gson.JsonPrimitive(x.get(2).getAsString().equals("fwd") ? "inv" : "fwd"));
            return true;
        }));
        ops.add(new Op("nfa-predicate-swap", false, c -> {
            JsonObject p = randomPlan(c, x -> x.has("nfa"));
            if (p == null) return false;
            JsonArray t = p.getAsJsonObject("nfa").getAsJsonArray("trans");
            JsonArray x = t.get(R.nextInt(t.size())).getAsJsonArray();
            x.set(1, new com.google.gson.JsonPrimitive("http://ex.org/forgedPredicate"));
            return true;
        }));
        ops.add(new Op("nfa-transition-drop", false, c -> {
            JsonObject p = randomPlan(c, x -> x.has("nfa"));
            if (p == null) return false;
            JsonArray t = p.getAsJsonObject("nfa").getAsJsonArray("trans");
            t.remove(R.nextInt(t.size()));
            return true;
        }));
        ops.add(new Op("nfa-shortcut-epsilon", false, c -> {
            JsonObject p = randomPlan(c, x -> x.has("nfa") && !x.get("path").getAsString().endsWith("*") && !x.get("path").getAsString().endsWith("?"));
            if (p == null) return false;
            JsonObject n = p.getAsJsonObject("nfa");
            JsonArray e = new JsonArray();
            e.add(n.get("start").getAsInt());
            e.add(n.get("final").getAsInt());
            n.getAsJsonArray("eps").add(e);
            return true;
        }));
        ops.add(new Op("nfa-renumber (preserving)", true, c -> {
            JsonObject p = randomPlan(c, x -> x.has("nfa"));
            if (p == null) return false;
            JsonObject n = p.getAsJsonObject("nfa");
            int k = n.get("states").getAsInt();
            List<Integer> perm = new ArrayList<>();
            for (int i = 0; i < k; i++) perm.add(i);
            Collections.shuffle(perm, R);
            n.addProperty("start", perm.get(n.get("start").getAsInt()));
            n.addProperty("final", perm.get(n.get("final").getAsInt()));
            for (JsonElement e : n.getAsJsonArray("eps")) { JsonArray a = e.getAsJsonArray(); a.set(0, new com.google.gson.JsonPrimitive(perm.get(a.get(0).getAsInt()))); a.set(1, new com.google.gson.JsonPrimitive(perm.get(a.get(1).getAsInt()))); }
            for (JsonElement e : n.getAsJsonArray("trans")) { JsonArray a = e.getAsJsonArray(); a.set(0, new com.google.gson.JsonPrimitive(perm.get(a.get(0).getAsInt()))); a.set(3, new com.google.gson.JsonPrimitive(perm.get(a.get(3).getAsInt()))); }
            return true;
        }));
        ops.add(new Op("nfa-redundant-epsilon (preserving)", true, c -> {
            JsonObject p = randomPlan(c, x -> x.has("nfa"));
            if (p == null) return false;
            JsonObject n = p.getAsJsonObject("nfa");
            JsonArray e = new JsonArray();
            e.add(n.get("start").getAsInt());
            e.add(n.get("start").getAsInt());
            n.getAsJsonArray("eps").add(e);
            return true;
        }));
        ops.add(new Op("nfa-dead-sink (language-preserving, not trim)", false, c -> {
            // the sink of a complete DFA: reachable, cannot reach final; language unchanged, PathCover precision lost
            JsonObject p = randomPlan(c, x -> x.has("nfa"));
            if (p == null) return false;
            JsonObject n = p.getAsJsonObject("nfa");
            int k = n.get("states").getAsInt();
            n.addProperty("states", k + 1);
            JsonArray t = n.getAsJsonArray("trans");
            JsonArray x = t.get(0).getAsJsonArray().deepCopy();
            x.set(0, new com.google.gson.JsonPrimitive(n.get("start").getAsInt()));
            x.set(3, new com.google.gson.JsonPrimitive(k));
            t.add(x);
            return true;
        }));
        ops.add(new Op("nfa-unreachable-state (language-preserving, not trim)", false, c -> {
            JsonObject p = randomPlan(c, x -> x.has("nfa"));
            if (p == null) return false;
            JsonObject n = p.getAsJsonObject("nfa");
            n.addProperty("states", n.get("states").getAsInt() + 1);
            return true;
        }));
        ops.add(new Op("nfa-final-as-array", false, c -> {
            JsonObject p = randomPlan(c, x -> x.has("nfa"));
            if (p == null) return false;
            JsonObject n = p.getAsJsonObject("nfa");
            JsonArray a = new JsonArray();
            a.add(n.get("final").getAsInt());
            a.add(n.get("start").getAsInt());
            n.add("final", a);
            return true;
        }));
        ops.add(new Op("nfa-state-as-float", false, c -> {
            JsonObject p = randomPlan(c, x -> x.has("nfa"));
            if (p == null) return false;
            JsonObject n = p.getAsJsonObject("nfa");
            n.addProperty("start", n.get("start").getAsInt() + 0.5);
            return true;
        }));
        ops.add(new Op("unknown-field", false, c -> { JsonObject p = randomPlan(c, x -> true); if (p == null) return false; p.addProperty("skipCover", true); return true; }));
        ops.add(new Op("qualified-sibling-drop", false, c -> {
            JsonObject p = randomPlan(c, x -> x.getAsJsonArray("components").toString().contains(",siblings=[\\\""));   // impl3: sibling list is a JSON array of keys
            if (p == null) return false;
            JsonArray a = p.getAsJsonArray("components");
            for (int i = 0; i < a.size(); i++) {
                String s = a.get(i).getAsString();
                int j = s.indexOf(",siblings=[");
                if (j >= 0 && !s.endsWith("[]")) { a.set(i, new com.google.gson.JsonPrimitive(s.substring(0, j) + ",siblings=[]")); return true; }
            }
            return false;
        }));
        return ops;
    }
}
