package shivm.rdf;

import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;

/** IRIs used by the SHACL Core engine. */
public final class Vocab {
    private Vocab() {}

    public static final String SH = "http://www.w3.org/ns/shacl#";
    public static final String RDF = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
    public static final String RDFS = "http://www.w3.org/2000/01/rdf-schema#";
    public static final String XSD = "http://www.w3.org/2001/XMLSchema#";

    public static Node sh(String local) { return NodeFactory.createURI(SH + local); }
    public static Node rdf(String local) { return NodeFactory.createURI(RDF + local); }
    public static Node rdfs(String local) { return NodeFactory.createURI(RDFS + local); }

    public static final Node RDF_TYPE = rdf("type");
    public static final Node RDF_FIRST = rdf("first");
    public static final Node RDF_REST = rdf("rest");
    public static final Node RDF_NIL = rdf("nil");
    public static final Node RDFS_SUBCLASS_OF = rdfs("subClassOf");
    public static final Node RDFS_CLASS = rdfs("Class");

    public static final Node NODE_SHAPE = sh("NodeShape");
    public static final Node PROPERTY_SHAPE = sh("PropertyShape");
    public static final Node PATH = sh("path");
    public static final Node TARGET_NODE = sh("targetNode");
    public static final Node TARGET_CLASS = sh("targetClass");
    public static final Node TARGET_SUBJECTS_OF = sh("targetSubjectsOf");
    public static final Node TARGET_OBJECTS_OF = sh("targetObjectsOf");
    public static final Node DEACTIVATED = sh("deactivated");
    public static final Node SEVERITY = sh("severity");
    public static final Node MESSAGE = sh("message");
    public static final Node VIOLATION = sh("Violation");

    public static final Node INVERSE_PATH = sh("inversePath");
    public static final Node ALTERNATIVE_PATH = sh("alternativePath");
    public static final Node ZERO_OR_MORE_PATH = sh("zeroOrMorePath");
    public static final Node ONE_OR_MORE_PATH = sh("oneOrMorePath");
    public static final Node ZERO_OR_ONE_PATH = sh("zeroOrOnePath");

    public static final Node CLASS = sh("class");
    public static final Node DATATYPE = sh("datatype");
    public static final Node NODE_KIND = sh("nodeKind");
    public static final Node MIN_COUNT = sh("minCount");
    public static final Node MAX_COUNT = sh("maxCount");
    public static final Node MIN_EXCLUSIVE = sh("minExclusive");
    public static final Node MIN_INCLUSIVE = sh("minInclusive");
    public static final Node MAX_EXCLUSIVE = sh("maxExclusive");
    public static final Node MAX_INCLUSIVE = sh("maxInclusive");
    public static final Node MIN_LENGTH = sh("minLength");
    public static final Node MAX_LENGTH = sh("maxLength");
    public static final Node PATTERN = sh("pattern");
    public static final Node FLAGS = sh("flags");
    public static final Node LANGUAGE_IN = sh("languageIn");
    public static final Node UNIQUE_LANG = sh("uniqueLang");
    public static final Node EQUALS = sh("equals");
    public static final Node DISJOINT = sh("disjoint");
    public static final Node LESS_THAN = sh("lessThan");
    public static final Node LESS_THAN_OR_EQUALS = sh("lessThanOrEquals");
    public static final Node NOT = sh("not");
    public static final Node AND = sh("and");
    public static final Node OR = sh("or");
    public static final Node XONE = sh("xone");
    public static final Node NODE = sh("node");
    public static final Node PROPERTY = sh("property");
    public static final Node QUALIFIED_VALUE_SHAPE = sh("qualifiedValueShape");
    public static final Node QUALIFIED_MIN_COUNT = sh("qualifiedMinCount");
    public static final Node QUALIFIED_MAX_COUNT = sh("qualifiedMaxCount");
    public static final Node QUALIFIED_DISJOINT = sh("qualifiedValueShapesDisjoint");
    public static final Node CLOSED = sh("closed");
    public static final Node IGNORED_PROPERTIES = sh("ignoredProperties");
    public static final Node HAS_VALUE = sh("hasValue");
    public static final Node IN = sh("in");

    public static final Node SPARQL = sh("sparql");

    public static final Node NK_IRI = sh("IRI");
    public static final Node NK_BLANK = sh("BlankNode");
    public static final Node NK_LITERAL = sh("Literal");
    public static final Node NK_BLANK_OR_IRI = sh("BlankNodeOrIRI");
    public static final Node NK_BLANK_OR_LITERAL = sh("BlankNodeOrLiteral");
    public static final Node NK_IRI_OR_LITERAL = sh("IRIOrLiteral");
}
