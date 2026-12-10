package shivm.eval;

/**
 * Normalized validation result: focus and value are data-dictionary ids (value -1 when
 * absent), path/shape/severity/message are ids in the shapes model's string table (-1 when
 * absent), comp is the ordinal of Component.Kind.
 */
public record ResultKey(int focus, int path, int value, int shape, int comp, int sev, int msg) {}
