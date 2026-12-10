package shivm.shapes;

import java.util.ArrayList;
import java.util.List;
import org.apache.jena.graph.Node;

/** A parsed node or property shape. */
public final class Shape {
    public final int id;
    public final Node node;
    /** Canonical identity: "<iri>" or "_:" + content hash for blank-node shapes. */
    public String key;
    public int keyId = -1;
    public Path path;
    public PathNfa nfa;
    public int pathId = -1;
    public boolean deactivated;
    public int severity;
    public int messages = -1;
    public final List<Target> targets = new ArrayList<>();
    public final List<Component> components = new ArrayList<>();
    public int[] properties = new int[0];
    /** Shapes whose conformance this shape consults (node/not/and/or/xone/qualified). */
    public int[] conformanceRefs = new int[0];
    /** Why this shape (or something it depends on) is outside the maintained language; null if supported. */
    public String unsupported;
    /** True when some other shape asks for conformance to this shape (gets a conformance cache). */
    public boolean referenced;

    public Shape(int id, Node node) { this.id = id; this.node = node; }

    public boolean isNodeShape() { return path == null; }

    /** A top shape produces report results for its own targets. */
    /** Has a SHACL-AF custom target (sh:target); such a shape is a top shape and is delegated. */
    public boolean customTarget;

    public boolean isTop() { return !deactivated && (!targets.isEmpty() || customTarget); }

    @Override public String toString() { return key != null ? key : node.toString(); }
}
