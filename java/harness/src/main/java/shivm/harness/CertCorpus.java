package shivm.harness;

import java.io.ByteArrayInputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFLanguages;
import org.apache.jena.riot.RDFParser;
import shivm.cert.Certificate;
import shivm.rdf.Dict;
import shivm.shapes.Shape;
import shivm.shapes.ShapesModel;
import shivm.verifier.Verifier;

/**
 * Certificate experiment over every census file: compile the certificate from the raw bytes,
 * verify the exact bytes with the independent verifier, check the byte binding, and record
 * acceptance, reason codes, times, certificate size and automaton sizes.
 * Files are selected exactly as in Census (RIOT language by extension, regular file, at most 200 MB).
 * Every file is processed twice; the first pass warms up the JIT and only the second pass is timed
 * and written.
 * Usage: CertCorpus out.tsv label=dir [label=dir ...]
 */
public final class CertCorpus {
    public static void main(String[] args) throws Exception {
        List<String[]> jobs = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            String label = a.substring(0, a.indexOf('=')), dir = a.substring(a.indexOf('=') + 1);
            List<Path> files;
            try (Stream<Path> s = Files.walk(Path.of(dir))) {
                files = s.filter(p -> { var l = RDFLanguages.filenameToLang(p.toString()); return l != null && Files.isRegularFile(p); }).sorted().toList();
            }
            for (Path f : files) if (Files.size(f) <= 200_000_000L) jobs.add(new String[]{label, f.toString()});
        }
        System.err.println("files: " + jobs.size());
        for (String[] j : jobs) run(j[0], Path.of(j[1]), null);   // warm-up pass
        try (PrintStream out = new PrintStream(args[0], "UTF-8")) {
            out.println("corpus\tfile\tbytes\tparsed\tshapes\ttopShapes\tivmTop\tdelegateTop\trejectTop\tplans\tautomata\tcertBytes\tparseMs\tcompileMs\tverifyMs\taccepted\tbound\tcodes\tmaxCertNfaStates\tmaxDfaStates\tmaxPairs\tfirstReason");
            int k = 0;
            for (String[] j : jobs) {
                run(j[0], Path.of(j[1]), out);
                if (++k % 500 == 0) System.err.println(k + " done");
            }
        }
    }

    static void run(String label, Path f, PrintStream out) {
        byte[] raw;
        try { raw = Files.readAllBytes(f); } catch (Exception e) { return; }
        Lang lang = RDFLanguages.filenameToLang(f.toString());
        String base = f.toUri().toString();
        long t0 = System.nanoTime();
        org.apache.jena.graph.Graph g;
        try { g = RDFParser.source(new ByteArrayInputStream(raw)).lang(lang).base(base).toGraph(); }
        catch (Exception e) {
            if (out != null) out.printf("%s\t%s\t%d\tfalse\t\t\t\t\t\t\t\t\t\t\t\t\t\t\t\t\t\t%s%n", label, f, raw.length, clean(e.toString()));
            return;
        }
        long t1 = System.nanoTime();
        ShapesModel m;
        String cert;
        try {
            m = ShapesModel.parse(g, new Dict());
            cert = Certificate.compile(m, raw, base);
        } catch (Exception e) {
            if (out != null) out.printf("%s\t%s\t%d\ttrue\t\t\t\t\t\t\t\t\t\t\t\t\t\tCOMPILER_EXCEPTION\t\t\t\t%s%n", label, f, raw.length, clean(e.toString()));
            return;
        }
        long t2 = System.nanoTime();
        byte[] certBytes = Certificate.utf8(cert);
        Verifier.Outcome o = Verifier.verify(raw, lang, certBytes);
        long t3 = System.nanoTime();
        boolean bound = false;
        if (o.accepted()) {
            try { Certificate.checkBinding(m, new Certificate.Binding(raw, base, o.certificateSha256())); bound = true; }
            catch (Certificate.BindingException e) { bound = false; }
        }
        if (out == null) return;
        int top = m.top.size(), ivm = 0, del = 0, rej = 0, plans = 0;
        for (Shape s : m.top) switch (Certificate.route(s)) { case "IVM" -> ivm++; case "DELEGATE" -> del++; default -> rej++; }
        for (Shape s : m.shapes) if (s.unsupported == null) plans++;
        out.printf(Locale.ROOT, "%s\t%s\t%d\ttrue\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%.3f\t%.3f\t%.3f\t%b\t%b\t%s\t%d\t%d\t%d\t%s%n",
                label, f, raw.length, m.shapes.size(), top, ivm, del, rej, plans, o.stats().automata, certBytes.length,
                (t1 - t0) / 1e6, (t2 - t1) / 1e6, (t3 - t2) / 1e6, o.accepted(), bound, String.join(",", o.codes()),
                o.stats().maxCertStates, o.stats().maxDfaStates, o.stats().maxPairs,
                o.reasons().isEmpty() ? "" : clean(o.reasons().get(0)));
    }

    static String clean(String s) {
        s = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
        return s.length() > 300 ? s.substring(0, 300) : s;
    }
}
