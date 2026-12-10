package shivm.shapes;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import java.util.List;
import org.apache.jena.graph.Node;
import org.apache.jena.sparql.expr.RegexEngine;
import shivm.rdf.Vocab;

/** SHACL Core constraint components (one record per component instance). */
public sealed interface Component {

    enum Kind {
        CLASS("ClassConstraintComponent"), DATATYPE("DatatypeConstraintComponent"),
        NODE_KIND("NodeKindConstraintComponent"), MIN_COUNT("MinCountConstraintComponent"),
        MAX_COUNT("MaxCountConstraintComponent"), MIN_EXCLUSIVE("MinExclusiveConstraintComponent"),
        MIN_INCLUSIVE("MinInclusiveConstraintComponent"), MAX_EXCLUSIVE("MaxExclusiveConstraintComponent"),
        MAX_INCLUSIVE("MaxInclusiveConstraintComponent"), MIN_LENGTH("MinLengthConstraintComponent"),
        MAX_LENGTH("MaxLengthConstraintComponent"), PATTERN("PatternConstraintComponent"),
        LANGUAGE_IN("LanguageInConstraintComponent"), UNIQUE_LANG("UniqueLangConstraintComponent"),
        EQUALS("EqualsConstraintComponent"), DISJOINT("DisjointConstraintComponent"),
        LESS_THAN("LessThanConstraintComponent"), LESS_THAN_OR_EQUALS("LessThanOrEqualsConstraintComponent"),
        NOT("NotConstraintComponent"), AND("AndConstraintComponent"), OR("OrConstraintComponent"),
        XONE("XoneConstraintComponent"), NODE("NodeConstraintComponent"),
        QUALIFIED_MIN_COUNT("QualifiedMinCountConstraintComponent"),
        QUALIFIED_MAX_COUNT("QualifiedMaxCountConstraintComponent"), CLOSED("ClosedConstraintComponent"),
        HAS_VALUE("HasValueConstraintComponent"), IN("InConstraintComponent");

        public final String iri;
        Kind(String local) { this.iri = Vocab.SH + local; }

        public static Kind byIri(String iri) {
            for (Kind k : values()) if (k.iri.equals(iri)) return k;
            return null;
        }
    }

    record ClassC(int cls) implements Component {}
    record DatatypeC(String dt) implements Component {}
    /** mask bits: 1 = IRI, 2 = blank node, 4 = literal. */
    record NodeKindC(int mask) implements Component {}
    record MinCountC(long n) implements Component {}
    record MaxCountC(long n) implements Component {}
    /** kind is one of MIN_EXCLUSIVE, MIN_INCLUSIVE, MAX_EXCLUSIVE, MAX_INCLUSIVE. */
    record RangeC(Kind kind, Node bound) implements Component {}
    record MinLengthC(long n) implements Component {}
    record MaxLengthC(long n) implements Component {}
    record PatternC(String regex, String flags, RegexEngine engine) implements Component {}
    record LanguageInC(List<String> ranges) implements Component {}
    record UniqueLangC() implements Component {}
    /** kind is one of EQUALS, DISJOINT, LESS_THAN, LESS_THAN_OR_EQUALS; p is the compared predicate. */
    record PairC(Kind kind, int p) implements Component {}
    record NotC(int shape) implements Component {}
    record AndC(int[] shapes) implements Component {}
    record OrC(int[] shapes) implements Component {}
    record XoneC(int[] shapes) implements Component {}
    record NodeC(int shape) implements Component {}
    /** min/max are -1 when absent; siblings are used only when disjoint is true. */
    record QualifiedC(int shape, long min, long max, boolean disjoint, int[] siblings) implements Component {}
    record ClosedC(IntOpenHashSet allowed) implements Component {}
    record HasValueC(int term) implements Component {}
    record InC(IntOpenHashSet terms) implements Component {}
}
