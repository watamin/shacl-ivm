import java.nio.file.Path;
import java.util.*;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.RDFParser;
import shivm.eval.FullValidator;
import shivm.harness.Patch;
import shivm.harness.Reports;
import shivm.io.Loader;
import shivm.ivm.Maintainer;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.shapes.ShapesModel;

/**
 * Per-batch exactness check on a real stream: after every `every`-th batch (and after the last one) the maintained
 * report must equal recomputation (FullValidator), multiplicities included.
 * Usage: StepCheck shapes.ttl stream.patch data1[,data2] every cache|nocache [maxBatches]
 */
public class StepCheck {
    public static void main(String[] a) throws Exception {
        Dict d = new Dict();
        Graph g = new Graph();
        for (String f : a[2].split(",")) Loader.load(Path.of(f), d, g);
        Patch p = Patch.read(Path.of(a[1]));
        for (Triple t : p.prelude.deletes()) g.remove(d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject()));
        ShapesModel m = ShapesModel.parse(RDFParser.source(Path.of(a[0])).toGraph(), d);
        int every = Integer.parseInt(a[3]);
        Maintainer.Options o = new Maintainer.Options();
        o.conformanceCache = a[4].equals("cache");
        int nb = Math.min(p.batches.size(), a.length > 5 ? Integer.parseInt(a[5]) : Integer.MAX_VALUE);
        Maintainer mt = new Maintainer(g, d, m, o);
        mt.initialize();
        int checks = 0, mism = 0;
        long minR = Long.MAX_VALUE, maxR = 0;
        if (!Reports.sameReport(mt.report(), FullValidator.validate(g, d, m))) mism++;
        checks++;
        for (int b = 0; b < nb; b++) {
            Patch.Batch batch = p.batches.get(b);
            List<int[]> del = new ArrayList<>(), ins = new ArrayList<>();
            for (Triple t : batch.deletes()) del.add(new int[]{d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject())});
            for (Triple t : batch.inserts()) ins.add(new int[]{d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject())});
            mt.apply(del, ins);
            if ((b + 1) % every == 0 || b == nb - 1) {
                checks++;
                if (!Reports.sameReport(mt.report(), FullValidator.validate(g, d, m))) { mism++; System.out.println("MISMATCH after batch " + (b + 1)); }
                long r = mt.report().values().intStream().sum();
                minR = Math.min(minR, r); maxR = Math.max(maxR, r);
            }
        }
        System.out.printf("stepcheck shapes=%s stream=%s mode=%s batches=%d checks=%d mismatches=%d reportSizeRange=[%d,%d] topShapes=%d triples=%d%n",
                a[0], a[1], a[4], nb, checks, mism, minR, maxR, m.top.size(), g.size());
    }
}
