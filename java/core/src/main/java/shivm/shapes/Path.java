package shivm.shapes;

import java.util.List;
import java.util.stream.Collectors;
import shivm.rdf.Dict;

/** SHACL property path AST; predicates are data-dictionary ids. */
public sealed interface Path {
    record Pred(int p) implements Path {}
    record Inv(Path inner) implements Path {}
    record Seq(List<Path> parts) implements Path {}
    record Alt(List<Path> parts) implements Path {}
    record Star(Path inner) implements Path {}
    record Plus(Path inner) implements Path {}
    record Opt(Path inner) implements Path {}

    /** Canonical, engine-independent rendering used as the report's path identity. */
    static String canonical(Path p, Dict d) {
        return switch (p) {
            case Pred x -> "<" + d.node(x.p()).getURI() + ">";
            case Inv x -> "^(" + canonical(x.inner(), d) + ")";
            case Seq x -> x.parts().stream().map(q -> canonical(q, d)).collect(Collectors.joining("/", "(", ")"));
            case Alt x -> x.parts().stream().map(q -> canonical(q, d)).collect(Collectors.joining("|", "(", ")"));
            case Star x -> "(" + canonical(x.inner(), d) + ")*";
            case Plus x -> "(" + canonical(x.inner(), d) + ")+";
            case Opt x -> "(" + canonical(x.inner(), d) + ")?";
        };
    }
}
