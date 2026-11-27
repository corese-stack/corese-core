package fr.inria.corese.core.next.data.api.io.serializer.option;

/**
 * Interface for the options of serializer allowing for pretty printing.
 */
public interface PrettyPrintOptions {

    /**
     * Returns the string used for indentation when pretty-printing.
     *
     * @return The indentation string.
     */
    String getIndent();

    /**
     * Checks if human-readable formatting (pretty-printing) is enabled.
     *
     * @return {@code true} if pretty-printing is enabled, {@code false} otherwise.
     */
    boolean prettyPrint();

    /**
     * Orders subjects by term kind and lexical form.
     *
     * @return {@code true} if subject sorting is enabled, {@code false} otherwise.
     */
    boolean sortSubjects();

    /**
     * Orders predicates lexically within each subject.
     *
     * @return {@code true} if predicate sorting is enabled, {@code false} otherwise.
     */
    boolean sortPredicates();

    /**
     * Orders objects by term kind, lexical form, language and datatype.
     * Sorting preserves RDF terms; it does not compare numeric values.
     *
     * @return {@code true} if object sorting is enabled, {@code false} otherwise.
     */
    boolean sortObjects();

    /**
     * Returns the policy for ordering prefix declarations.
     *
     * @return The {@link PrefixOrdering} for prefix ordering.
     */
    PrefixOrdering getPrefixOrdering();
}
