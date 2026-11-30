package fr.inria.corese.core.next.io;

import fr.inria.corese.core.next.data.api.io.serializer.RDFSerializerOptions;
import fr.inria.corese.core.next.data.api.io.serializer.option.BlankNodeStyle;
import fr.inria.corese.core.next.data.api.io.serializer.option.LiteralDatatypePolicy;

/**
 * Presets for Turtle, TriG, N-Triples, N-Quads and RDF/XML.
 *
 * <pre>{@code
 * String turtle = CoreseIO.writeToString(model, RDFFormat.TURTLE, SerializationProfile.SORTED.toOptions());
 * }</pre>
 */
public enum SerializationProfile {

    /** Suppresses optional indentation. */
    COMPACT(RDFSerializerOptions.builder().prettyPrint(false)),

    /** Adds indentation and enables multiline literals and blank node shorthand in Turtle and TriG. */
    PRETTY(RDFSerializerOptions.builder()
            .indent("  ")
            .useMultilineLiterals(true)
            .blankNodeStyle(BlankNodeStyle.ANONYMOUS)),

    /**
     * Orders statements by their RDF terms and avoids prefixes where supported.
     * Ordering uses the input blank node labels. Use RDFC-1.0 when the output
     * must be identical across isomorphic datasets with different blank node labels.
     */
    SORTED(RDFSerializerOptions.builder()
            .prettyPrint(false)
            .sortSubjects(true)
            .sortPredicates(true)
            .sortObjects(true)
            .usePrefixes(false)
            .literalDatatypePolicy(LiteralDatatypePolicy.ALWAYS_TYPED));

    private final RDFSerializerOptions options;

    SerializationProfile(RDFSerializerOptions.Builder options) {
        this.options = options.build();
    }

    /** Returns the immutable options for this profile. */
    public RDFSerializerOptions toOptions() {
        return options;
    }
}
