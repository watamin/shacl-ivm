package shivm.verifier;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Strict decoding of certificate bytes, so that the verifier and any other reader agree on
 * what the bytes mean: RFC 8259 syntax only (no lenient Gson extensions), no trailing data,
 * no duplicate keys (Gson's tree model keeps the last one silently), and a closed schema in
 * which every field has a fixed JSON type and unknown fields are rejected.
 */
final class StrictJson {
    private StrictJson() {}

    static final class SchemaError extends RuntimeException { SchemaError(String m) { super(m); } }

    static JsonObject parse(String text) throws IOException {
        JsonReader r = new JsonReader(new StringReader(text));
        r.setStrictness(Strictness.STRICT);
        JsonElement e = read(r, "$");
        if (r.peek() != JsonToken.END_DOCUMENT) throw new IOException("trailing data after the certificate");
        if (!e.isJsonObject()) throw new SchemaError("certificate is not a JSON object");
        return e.getAsJsonObject();
    }

    private static JsonElement read(JsonReader r, String at) throws IOException {
        switch (r.peek()) {
            case BEGIN_OBJECT -> {
                JsonObject o = new JsonObject();
                Set<String> seen = new HashSet<>();
                r.beginObject();
                while (r.hasNext()) {
                    String k = r.nextName();
                    if (!seen.add(k)) throw new SchemaError("duplicate key " + at + "." + k);
                    o.add(k, read(r, at + "." + k));
                }
                r.endObject();
                return o;
            }
            case BEGIN_ARRAY -> {
                JsonArray a = new JsonArray();
                r.beginArray();
                int i = 0;
                while (r.hasNext()) a.add(read(r, at + "[" + (i++) + "]"));
                r.endArray();
                return a;
            }
            case STRING -> { return new JsonPrimitive(r.nextString()); }
            case NUMBER -> { return new JsonPrimitive(new com.google.gson.internal.LazilyParsedNumber(r.nextString())); }
            case BOOLEAN -> { return new JsonPrimitive(r.nextBoolean()); }
            case NULL -> { r.nextNull(); return JsonNull.INSTANCE; }
            default -> throw new IOException("unexpected token " + r.peek() + " at " + at);
        }
    }

    // ------------------------------------------------------------------ closed schema

    enum T { STR, BOOL, INT, STR_ARRAY, OBJ_ARRAY, ARRAY, OBJ }

    static final Map<String, T> TOP = Map.of("base", T.STR, "schema", T.STR, "semantics", T.STR, "shapesSha256", T.STR,
            "routes", T.OBJ_ARRAY, "shapes", T.OBJ_ARRAY);
    static final Map<String, T> ROUTE = Map.of("route", T.STR, "shape", T.STR);
    static final Map<String, T> PLAN = Map.ofEntries(Map.entry("components", T.STR_ARRAY), Map.entry("conformanceRefs", T.STR_ARRAY),
            Map.entry("deactivated", T.BOOL), Map.entry("key", T.STR), Map.entry("kind", T.STR), Map.entry("messages", T.STR_ARRAY),
            Map.entry("nfa", T.OBJ), Map.entry("path", T.STR), Map.entry("properties", T.STR_ARRAY), Map.entry("referenced", T.BOOL),
            Map.entry("severity", T.STR), Map.entry("targets", T.STR_ARRAY));
    static final Set<String> PLAN_OPTIONAL = Set.of("nfa", "path");
    static final Map<String, T> NFA = Map.of("states", T.INT, "start", T.INT, "final", T.INT, "eps", T.ARRAY, "trans", T.ARRAY);

    /** Schema errors with reason codes (JSON_SCHEMA, or NFA_FORM for automaton fields); empty when well-formed. */
    static List<String> checkCertificate(JsonObject c) {
        List<String> out = new ArrayList<>();
        fields(c, TOP, Set.of(), "certificate", "JSON_SCHEMA", out);
        if (!out.isEmpty()) return out;
        for (JsonElement e : c.getAsJsonArray("routes")) fields(e.getAsJsonObject(), ROUTE, Set.of(), "route", "JSON_SCHEMA", out);
        for (JsonElement e : c.getAsJsonArray("shapes")) {
            JsonObject p = e.getAsJsonObject();
            fields(p, PLAN, PLAN_OPTIONAL, "plan", "JSON_SCHEMA", out);
            if (p.has("nfa") != p.has("path")) out.add("JSON_SCHEMA: plan has exactly one of nfa/path: " + p.get("key"));
            if (p.has("nfa") && p.get("nfa").isJsonObject()) fields(p.getAsJsonObject("nfa"), NFA, Set.of(), "nfa", "NFA_FORM", out);
        }
        return out;
    }

    static void fields(JsonObject o, Map<String, T> schema, Set<String> optional, String what, String code, List<String> out) {
        for (String k : o.keySet()) if (!schema.containsKey(k)) out.add(code + ": unknown field " + what + "." + k);
        for (var e : schema.entrySet()) {
            JsonElement v = o.get(e.getKey());
            if (v == null) { if (!optional.contains(e.getKey())) out.add(code + ": missing field " + what + "." + e.getKey()); continue; }
            if (!hasType(v, e.getValue())) out.add(code + ": field " + what + "." + e.getKey() + " is not of type " + e.getValue());
        }
    }

    static boolean hasType(JsonElement v, T t) {
        return switch (t) {
            case STR -> v.isJsonPrimitive() && v.getAsJsonPrimitive().isString();
            case BOOL -> v.isJsonPrimitive() && v.getAsJsonPrimitive().isBoolean();
            case INT -> v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber() && v.getAsString().matches("0|[1-9][0-9]{0,9}");
            case OBJ -> v.isJsonObject();
            case ARRAY -> v.isJsonArray();
            case STR_ARRAY -> { if (!v.isJsonArray()) yield false; for (JsonElement x : v.getAsJsonArray()) if (!hasType(x, T.STR)) yield false; yield true; }
            case OBJ_ARRAY -> { if (!v.isJsonArray()) yield false; for (JsonElement x : v.getAsJsonArray()) if (!x.isJsonObject()) yield false; yield true; }
        };
    }
}
