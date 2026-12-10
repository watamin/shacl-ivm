package shivm.harness;

import java.io.BufferedWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Synthetic stress workloads for cover behaviour (RQ4). Writes data.nt, shapes.ttl and a
 * stream (same format as StreamGen) into an output directory.
 *   chain    : targets with path ex:p/ex:q, out-degree k; updates toggle random p and q edges
 *   hub      : like chain, but q-edges hang off H hubs that receive most p-edges
 *   star     : path ex:p* (zeroOrMore) over a random graph with out-degree k; minCount on reachable typed nodes
 *   taxonomy : class tree of depth D and fan-out F; sh:targetClass root + sh:class leaf checks; updates edit rdfs:subClassOf and rdf:type
 *   knows    : path ex:knows* from targets that lie in a small separate component (100 nodes); updates edit knows edges
 *              of a large strongly connected component (a ring of n nodes plus k random out-edges per node, ring kept),
 *              so every cover is empty but each backward search visits the whole large component
 * Usage: StressGen kind outDir nodes k batches batchSize seed
 */
public final class StressGen {
    static final String EX = "http://ex.org/";

    public static void main(String[] args) throws Exception {
        String kind = args[0];
        Path dir = Path.of(args[1]);
        Files.createDirectories(dir);
        int n = Integer.parseInt(args[2]), k = Integer.parseInt(args[3]), batches = Integer.parseInt(args[4]), bs = Integer.parseInt(args[5]);
        Random r = new Random(Long.parseLong(args[6]));
        List<String> data = new ArrayList<>();
        List<String> pool = new ArrayList<>();
        String shapes;
        List<String> mutable = null;   // triples the stream may delete (default: all data)
        String type = "<http://www.w3.org/1999/02/22-rdf-syntax-ns#type>";
        String sub = "<http://www.w3.org/2000/01/rdf-schema#subClassOf>";
        switch (kind) {
            case "chain", "hub" -> {
                int hubs = Math.max(1, n / 1000);
                for (int i = 0; i < n; i++) {
                    data.add(nt(node(i), type, iri("T")));
                    for (int j = 0; j < k; j++) {
                        int t = kind.equals("hub") && r.nextInt(10) < 9 ? r.nextInt(hubs) : r.nextInt(n);
                        data.add(nt(node(i), iri("p"), node(t)));
                    }
                    if (r.nextInt(3) > 0) data.add(nt(node(i), iri("q"), lit(r.nextInt(5))));
                }
                for (int i = 0; i < n; i++) pool.add(nt(node(r.nextInt(n)), iri(r.nextBoolean() ? "q" : "p"), r.nextBoolean() ? lit(r.nextInt(5)) : node(r.nextInt(n))));
                shapes = """
                        @prefix sh: <http://www.w3.org/ns/shacl#> . @prefix ex: <http://ex.org/> . @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
                        ex:S a sh:NodeShape ; sh:targetClass ex:T ;
                          sh:property [ sh:path ( ex:p ex:q ) ; sh:minCount 1 ; sh:datatype xsd:integer ; sh:maxInclusive 3 ] .
                        """;
            }
            case "star" -> {
                for (int i = 0; i < n; i++) {
                    if (i % 10 == 0) data.add(nt(node(i), type, iri("T")));
                    for (int j = 0; j < k; j++) data.add(nt(node(i), iri("p"), node(r.nextInt(n))));
                    if (r.nextInt(4) == 0) data.add(nt(node(i), iri("label"), lit(r.nextInt(5))));
                }
                for (int i = 0; i < n; i++) pool.add(nt(node(r.nextInt(n)), iri("p"), node(r.nextInt(n))));
                shapes = """
                        @prefix sh: <http://www.w3.org/ns/shacl#> . @prefix ex: <http://ex.org/> .
                        ex:S a sh:NodeShape ; sh:targetClass ex:T ;
                          sh:property [ sh:path [ sh:zeroOrMorePath ex:p ] ; sh:maxCount 5000 ] ;
                          sh:property [ sh:path ( [ sh:zeroOrMorePath ex:p ] ex:label ) ; sh:minCount 1 ] .
                        """;
            }
            case "taxonomy" -> {
                // class tree: depth k, fan-out 4; instances typed with leaf classes
                List<String> classes = new ArrayList<>();
                classes.add(iri("C"));
                List<String> frontier = new ArrayList<>(classes);
                for (int d = 0; d < k; d++) {
                    List<String> next = new ArrayList<>();
                    for (String c : frontier) for (int f = 0; f < 4; f++) {
                        String cc = iri("C" + classes.size());
                        classes.add(cc);
                        next.add(cc);
                        data.add(nt(cc, sub, c));
                    }
                    frontier = next;
                }
                for (int i = 0; i < n; i++) {
                    data.add(nt(node(i), type, frontier.get(r.nextInt(frontier.size()))));
                    data.add(nt(node(i), iri("ref"), node(r.nextInt(n))));
                }
                for (int i = 0; i < n; i++) {
                    if (r.nextInt(50) == 0) pool.add(nt(classes.get(1 + r.nextInt(classes.size() - 1)), sub, classes.get(r.nextInt(classes.size()))));
                    else pool.add(nt(node(r.nextInt(n)), type, frontier.get(r.nextInt(frontier.size()))));
                }
                shapes = """
                        @prefix sh: <http://www.w3.org/ns/shacl#> . @prefix ex: <http://ex.org/> .
                        ex:S a sh:NodeShape ; sh:targetClass ex:C ;
                          sh:property [ sh:path ex:ref ; sh:class ex:C1 ] .
                        """;
            }
            case "knows" -> {
                int m = 100;   // fixed: recomputation cost does not depend on n
                mutable = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    data.add(nt(node(i), iri("knows"), node((i + 1) % n)));
                    for (int j = 0; j < k; j++) {
                        String t = nt(node(i), iri("knows"), node(r.nextInt(n)));
                        data.add(t);
                        mutable.add(t);
                    }
                }
                for (int i = 0; i < m; i++) {
                    data.add(nt(node(n + i), type, iri("T")));
                    data.add(nt(node(n + i), iri("knows"), node(n + (i + 1) % m)));
                    data.add(nt(node(n + i), iri("knows"), node(n + r.nextInt(m))));
                    if (r.nextInt(4) == 0) data.add(nt(node(n + i), iri("label"), lit(r.nextInt(5))));
                }
                for (int i = 0; i < n; i++) pool.add(nt(node(r.nextInt(n)), iri("knows"), node(r.nextInt(n))));
                shapes = """
                        @prefix sh: <http://www.w3.org/ns/shacl#> . @prefix ex: <http://ex.org/> .
                        ex:S a sh:NodeShape ; sh:targetClass ex:T ;
                          sh:property [ sh:path [ sh:zeroOrMorePath ex:knows ] ; sh:maxCount 5000 ] ;
                          sh:property [ sh:path ( [ sh:zeroOrMorePath ex:knows ] ex:label ) ; sh:minCount 1 ] .
                        """;
            }
            default -> throw new IllegalArgumentException(kind);
        }
        Files.write(dir.resolve("data.nt"), data);
        Files.writeString(dir.resolve("shapes.ttl"), shapes);
        // stream: half deletions of current data triples, half insertions from the pool
        List<String> present = new ArrayList<>(mutable != null ? mutable : data);
        try (BufferedWriter w = Files.newBufferedWriter(dir.resolve("stream.patch"))) {
            w.write("PRELUDE\nEND\n");
            for (int b = 0; b < batches; b++) {
                w.write("TX\n");
                for (int i = 0; i < bs; i++) {
                    if (r.nextBoolean() && !present.isEmpty()) {
                        int idx = r.nextInt(present.size());
                        String t = present.get(idx);
                        present.set(idx, present.get(present.size() - 1));
                        present.remove(present.size() - 1);
                        w.write("D " + t + "\n");
                        pool.add(t);
                    } else {
                        String t = pool.remove(r.nextInt(pool.size()));
                        w.write("A " + t + "\n");
                        present.add(t);
                    }
                }
                w.write("TC\n");
            }
        }
        System.out.printf("%s: %d data triples -> %s%n", kind, data.size(), dir);
    }

    static String node(int i) { return "<" + EX + "n" + i + ">"; }
    static String iri(String l) { return "<" + EX + l + ">"; }
    static String lit(int v) { return "\"" + v + "\"^^<http://www.w3.org/2001/XMLSchema#integer>"; }
    static String nt(String s, String p, String o) { return s + " " + p + " " + o + " ."; }
}
