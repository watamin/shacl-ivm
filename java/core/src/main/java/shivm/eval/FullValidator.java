package shivm.eval;

import it.unimi.dsi.fastutil.ints.IntIterator;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.shapes.Shape;
import shivm.shapes.ShapesModel;

/** Recomputation from scratch: the reference against which maintenance is checked. */
public final class FullValidator {
    private FullValidator() {}

    public static Object2IntOpenHashMap<ResultKey> validate(Graph g, Dict d, ShapesModel m) {
        Evaluator ev = new Evaluator(g, d, m, true);
        Object2IntOpenHashMap<ResultKey> rep = new Object2IntOpenHashMap<>();
        for (Shape s : m.top) {
            if (s.unsupported != null) continue;
            IntIterator it = ev.targets(s).iterator();
            while (it.hasNext()) ev.eval(s, it.nextInt(), r -> rep.addTo(r, 1));
        }
        return rep;
    }
}
