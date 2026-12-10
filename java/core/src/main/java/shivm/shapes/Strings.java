package shivm.shapes;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.ArrayList;

/** Interning table for strings that appear in normalized results (keys, paths, severities, messages). */
public final class Strings {
    private final Object2IntOpenHashMap<String> ids = new Object2IntOpenHashMap<>();
    private final ArrayList<String> values = new ArrayList<>();

    public Strings() { ids.defaultReturnValue(-1); }

    public int id(String s) {
        int i = ids.getInt(s);
        if (i >= 0) return i;
        i = values.size();
        values.add(s);
        ids.put(s, i);
        return i;
    }

    public int lookup(String s) { return ids.getInt(s); }

    public String get(int id) { return id < 0 ? null : values.get(id); }
}
