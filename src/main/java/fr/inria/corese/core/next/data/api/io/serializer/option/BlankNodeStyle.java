package fr.inria.corese.core.next.data.api.io.serializer.option;

/** Blank node presentation in Turtle and TriG. */
public enum BlankNodeStyle {
    /** Use [] or a property list when references and graph membership are preserved. */
    ANONYMOUS,
    /** Use explicit labels; stableBlankNodeIds controls whether they are reassigned. */
    NAMED
}
