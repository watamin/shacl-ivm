package shivm.harness;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFLanguages;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.out.NodeFmtLib;
import shivm.cert.Certificate;
import shivm.eval.FullValidator;
import shivm.ivm.Maintainer;
import shivm.rdf.Dict;
import shivm.rdf.Graph;
import shivm.shapes.ShapesModel;
import shivm.verifier.Verifier;

/**
 * Writes the fixtures of the PIT experiment (tests in core/src/test/java/shivm/pit), computed with the
 * unmutated compiler:
 *  verifier/NNNN.raw + NNNN.meta (lang, base): shapes graphs whose genuine certificate is accepted
 *    (W3C core tests, random worlds of the std/chain/qual families, a sample of corpus files);
 *  maint/NNNN/{shapes.ttl, base, data.nt, updates, expected}: random worlds with an update stream and the
 *    expected normalized report (blank data nodes anonymized) after initialization and after every update.
 * Usage: PitFixtures outDir w3cCoreDir certCorporaTsv corpusPerLabel worldsPerFamily maintWorldsPerFamily steps
 */
public final class PitFixtures {
    public static void main(String[] args) throws Exception {
        Path out = Path.of(args[0]);
        Path w3c = Path.of(args[1]);
        Path corpTsv = Path.of(args[2]);
        int perLabel = Integer.parseInt(args[3]), worlds = Integer.parseInt(args[4]), maintWorlds = Integer.parseInt(args[5]), steps = Integer.parseInt(args[6]);
        Path vdir = out.resolve("verifier"), mdir = out.resolve("maint");
        Files.createDirectories(vdir);
        Files.createDirectories(mdir);
        int[] n = {0};
        // W3C core
        try (Stream<Path> s = Files.walk(w3c)) {
            for (Path p : s.filter(x -> x.toString().endsWith(".ttl") && !x.getFileName().toString().equals("manifest.ttl")).sorted().toList())
                addVerifierCase(vdir, n, Files.readAllBytes(p), "TTL", p.toUri().toString());
        }
        int w3cCount = n[0];
        // random worlds
        for (String fam : List.of("std", "chain", "qual"))
            for (long seed = 1; seed <= worlds; seed++) {
                RandomWorld w = world(seed, fam);
                addVerifierCase(vdir, n, MaintFaults.turtle(w.sg), "TTL", "http://ex.org/world/" + seed);
            }
        int worldCount = n[0] - w3cCount;
        // corpus sample: per corpus label the first perLabel parsed files (sorted by path) with a certificate under 256 KB
        Map<String, Integer> taken = new TreeMap<>();
        List<String> lines = Files.readAllLines(corpTsv);
        for (String line : lines.subList(1, lines.size())) {
            String[] c = line.split("\t", -1);
            if (!c[3].equals("true") || c[11].isEmpty() || Integer.parseInt(c[11]) > 256 * 1024 || c[0].equals("w3c-core")) continue;
            if (taken.getOrDefault(c[0], 0) >= perLabel) continue;
            Path f = Path.of(c[1]);
            Lang lang = RDFLanguages.filenameToLang(f.toString());
            if (addVerifierCase(vdir, n, Files.readAllBytes(f), lang.getName(), f.toUri().toString())) taken.merge(c[0], 1, Integer::sum);
        }
        System.out.println("verifier fixtures: " + n[0] + " (w3c " + w3cCount + ", worlds " + worldCount + ", corpus " + taken + ")");
        // maintenance fixtures
        int m = 0;
        for (String fam : List.of("std", "chain", "qual"))
            for (long seed = 1; seed <= maintWorlds; seed++) {
                RandomWorld w = world(seed, fam);
                byte[] raw = MaintFaults.turtle(w.sg);
                String base = "http://ex.org/world/" + seed;
                List<Triple> data = w.randomGraph(10 + w.r.nextInt(30));
                Dict d = new Dict();
                ShapesModel sm = ShapesModel.parse(MaintFaults.parse(raw, base), d);
                if (sm.shapes.stream().anyMatch(x -> x.unsupported != null)) continue;
                Graph g = new Graph();
                Set<Triple> cur = new LinkedHashSet<>(data);
                for (Triple t : cur) g.add(d.intern(t.getSubject()), d.intern(t.getPredicate()), d.intern(t.getObject()));
                StringBuilder exp = new StringBuilder(), upd = new StringBuilder(), dat = new StringBuilder();
                for (Triple t : cur) dat.append(nt(t)).append('\n');
                exp.append("STEP 0\n").append(render(FullValidator.validate(g, d, sm), d, sm));
                Maintainer mt = new Maintainer(g, d, sm, new Maintainer.Options());
                mt.initialize();
                for (int i = 1; i <= steps; i++) {
                    List<Triple>[] u = w.randomUpdate(new ArrayList<>(cur), 5);
                    upd.append("TX\n");
                    for (Triple t : u[0]) upd.append("D ").append(nt(t)).append('\n');
                    for (Triple t : u[1]) upd.append("A ").append(nt(t)).append('\n');
                    upd.append("TC\n");
                    List<int[]> del = new ArrayList<>(), ins = new ArrayList<>();
                    for (Triple t : u[0]) del.add(DiffTest.enc(d, t));
                    for (Triple t : u[1]) ins.add(DiffTest.enc(d, t));
                    mt.apply(del, ins);
                    exp.append("STEP ").append(i).append('\n').append(render(FullValidator.validate(g, d, sm), d, sm));
                    if (!Reports.sameReport(mt.report(), FullValidator.validate(g, d, sm))) throw new IllegalStateException("unmutated maintainer differs");
                }
                Path dir = mdir.resolve(String.format("%04d", m++));
                Files.createDirectories(dir);
                Files.write(dir.resolve("shapes.ttl"), raw);
                Files.writeString(dir.resolve("base"), base);
                Files.writeString(dir.resolve("data.nt"), dat.toString());
                Files.writeString(dir.resolve("updates"), upd.toString());
                Files.writeString(dir.resolve("expected"), exp.toString());
            }
        System.out.println("maintenance fixtures: " + m + " worlds x " + steps + " updates");
    }

    static RandomWorld world(long seed, String fam) {
        RandomWorld w = new RandomWorld(seed, 8, 4, 4, 2);
        if (fam.equals("std")) w.randomShapes(1 + w.r.nextInt(4), 1 + w.r.nextInt(3));
        else w.randomShapes(3 + w.r.nextInt(4), 1 + w.r.nextInt(3));
        if (fam.equals("chain")) MaintFaults.addChain(w);
        if (fam.equals("qual")) MaintFaults.addQualified(w);
        return w;
    }

    static boolean addVerifierCase(Path dir, int[] n, byte[] raw, String lang, String base) throws Exception {
        Lang l = RDFLanguages.nameToLang(lang);
        try {
            var g = RDFParser.source(new ByteArrayInputStream(raw)).lang(l).base(base).toGraph();
            ShapesModel m = ShapesModel.parse(g, new Dict());
            if (!Verifier.verify(raw, l, Certificate.utf8(Certificate.compile(m, raw, base))).accepted()) return false;
        } catch (Exception e) { return false; }
        String id = String.format("%04d", n[0]++);
        Files.write(dir.resolve(id + ".raw"), raw);
        Files.writeString(dir.resolve(id + ".meta"), lang + "\t" + base);
        return true;
    }

    static String nt(Triple t) {
        return NodeFmtLib.strNT(t.getSubject()) + " " + NodeFmtLib.strNT(t.getPredicate()) + " " + NodeFmtLib.strNT(t.getObject()) + " .";
    }

    /** Sorted "count<TAB>tuple" lines; the same rendering is implemented independently in the PIT test. */
    static String render(it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap<shivm.eval.ResultKey> rep, Dict d, ShapesModel m) {
        Map<String, Integer> s = Reports.toStrings(rep, d, m, true, true);
        List<String> l = new ArrayList<>();
        for (var e : s.entrySet()) l.add(e.getValue() + "\t" + e.getKey());
        Collections.sort(l);
        StringBuilder sb = new StringBuilder();
        for (String x : l) sb.append(x.replace("\n", "\\n")).append('\n');
        return sb.toString();
    }

    static { if (StandardCharsets.UTF_8 == null) throw new IllegalStateException(); }
}
