package fr.inria.corese.core.next.data.api.io.serializer.option;

/** Syntax preferences; formats apply only the settings their syntax supports. */
public interface GraphStyleOptions {

    /**
     * Enables abbreviated IRIs in Turtle/TriG and prefixed property names in RDF/XML.
     * Disabling this uses full IRIs in Turtle/TriG and inline default XML namespaces
     * for RDF/XML properties. The required rdf XML namespace remains declared.
     */
    boolean usePrefixes();

    /** Allows triple-quoted strings in Turtle and TriG. */
    boolean useMultilineLiterals();

    /** Prefers shorthand in Turtle/TriG where it preserves blank node identity. */
    BlankNodeStyle getBlankNodeStyle();
}
