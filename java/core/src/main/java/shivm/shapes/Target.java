package shivm.shapes;

/** SHACL target declarations (implicit class targets are represented as ClassT). */
public sealed interface Target {
    record NodeT(int node) implements Target {}
    record ClassT(int cls) implements Target {}
    record SubjectsOfT(int p) implements Target {}
    record ObjectsOfT(int p) implements Target {}
}
