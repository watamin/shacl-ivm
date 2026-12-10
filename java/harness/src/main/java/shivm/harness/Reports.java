package shivm.harness;

import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import shivm.eval.ResultKey;
import shivm.rdf.Dict;
import shivm.shapes.Component;
import shivm.shapes.ShapesModel;

/** Rendering and comparison of normalized reports. */
public final class Reports {
    private Reports() {}

    /** Renders a result as a tab-separated tuple; blank nodes optionally anonymized. */
    public static String render(ResultKey r, Dict d, ShapesModel m, boolean anonBlank, boolean withMessages) {
        StringBuilder sb = new StringBuilder();
        sb.append(term(r.focus(), d, anonBlank)).append('\t');
        sb.append(r.path() < 0 ? "-" : m.strings.get(r.path())).append('\t');
        sb.append(r.value() < 0 ? "-" : term(r.value(), d, anonBlank)).append('\t');
        String key = m.strings.get(r.shape());
        sb.append(anonBlank && key.startsWith("_:") ? "_:shape" : key).append('\t');
        sb.append(Component.Kind.values()[r.comp()].iri).append('\t');
        sb.append(m.strings.get(r.sev()));
        if (withMessages) sb.append('\t').append(r.msg() < 0 ? "-" : m.strings.get(r.msg()));
        return sb.toString();
    }

    static String term(int id, Dict d, boolean anonBlank) {
        var n = d.node(id);
        if (anonBlank && n.isBlank()) return "_:b";
        return ShapesModel.nt(n);
    }

    public static Map<String, Integer> toStrings(Object2IntOpenHashMap<ResultKey> rep, Dict d, ShapesModel m, boolean anonBlank, boolean withMessages) {
        Map<String, Integer> out = new HashMap<>();
        for (Object2IntMap.Entry<ResultKey> e : rep.object2IntEntrySet())
            out.merge(render(e.getKey(), d, m, anonBlank, withMessages), e.getIntValue(), Integer::sum);
        return out;
    }

    /** Multiset difference description (empty when equal). */
    public static List<String> diff(Map<String, Integer> expected, Map<String, Integer> actual) {
        List<String> out = new ArrayList<>();
        for (var e : expected.entrySet()) {
            int a = actual.getOrDefault(e.getKey(), 0);
            if (a != e.getValue()) out.add("expected x" + e.getValue() + " got x" + a + "  " + e.getKey());
        }
        for (var e : actual.entrySet())
            if (!expected.containsKey(e.getKey())) out.add("unexpected x" + e.getValue() + "  " + e.getKey());
        Collections.sort(out);
        return out;
    }

    public static boolean sameReport(Object2IntOpenHashMap<ResultKey> a, Object2IntOpenHashMap<ResultKey> b) {
        if (a.size() != b.size()) return false;
        for (Object2IntMap.Entry<ResultKey> e : a.object2IntEntrySet())
            if (b.getInt(e.getKey()) != e.getIntValue()) return false;
        return true;
    }
}
