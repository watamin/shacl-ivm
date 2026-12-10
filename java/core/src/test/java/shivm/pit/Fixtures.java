package shivm.pit;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFLanguages;
import org.apache.jena.riot.RDFParser;

/** Fixture access for the PIT oracles (directory given by -Dpit.fixtures, written by harness PitFixtures). */
final class Fixtures {
    private Fixtures() {}

    record Case(String id, byte[] raw, Lang lang, String base) {
        org.apache.jena.graph.Graph graph() { return RDFParser.source(new ByteArrayInputStream(raw)).lang(lang).base(base).toGraph(); }
    }

    /** Maintainer options for the maintenance oracles: -Dpit.router selects the router (default = Options()). */
    static shivm.ivm.Maintainer.Options opts() {
        shivm.ivm.Maintainer.Options o = new shivm.ivm.Maintainer.Options();
        String r = System.getProperty("pit.router");
        if (r != null && !r.isEmpty()) o.router = shivm.ivm.Maintainer.Router.valueOf(r);
        return o;
    }

    static Path root() {
        String p = System.getProperty("pit.fixtures");
        return p == null ? null : Path.of(p);
    }

    static List<Case> verifierCases() throws Exception {
        List<Case> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(root().resolve("verifier"))) {
            for (Path p : s.filter(x -> x.toString().endsWith(".raw")).sorted().toList()) {
                String id = p.getFileName().toString().replace(".raw", "");
                String[] meta = Files.readString(p.resolveSibling(id + ".meta")).split("\t");
                out.add(new Case(id, Files.readAllBytes(p), RDFLanguages.nameToLang(meta[0]), meta[1]));
            }
        }
        return out;
    }

    static List<Path> maintCases() throws Exception {
        try (Stream<Path> s = Files.list(root().resolve("maint"))) { return s.sorted().toList(); }
    }
}
