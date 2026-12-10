package shivm.rdf;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.ArrayList;
import org.apache.jena.graph.Node;

/** Dictionary encoding of RDF terms as dense int ids (RDF term equality). */
public final class Dict {
    private final Object2IntOpenHashMap<Node> ids = new Object2IntOpenHashMap<>();
    private final ArrayList<Node> nodes = new ArrayList<>();

    public Dict() { ids.defaultReturnValue(-1); }

    public int intern(Node n) {
        int id = ids.getInt(n);
        if (id >= 0) return id;
        id = nodes.size();
        nodes.add(n);
        ids.put(n, id);
        return id;
    }

    /** Returns the id of {@code n} or -1 when it was never interned. */
    public int lookup(Node n) { return ids.getInt(n); }

    public Node node(int id) { return nodes.get(id); }

    public int size() { return nodes.size(); }

    public boolean isLiteral(int id) { return nodes.get(id).isLiteral(); }
    public boolean isBlank(int id) { return nodes.get(id).isBlank(); }
    public boolean isIri(int id) { return nodes.get(id).isURI(); }
}
