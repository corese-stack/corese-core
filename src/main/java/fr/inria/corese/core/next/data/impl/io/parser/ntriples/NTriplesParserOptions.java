package fr.inria.corese.core.next.data.impl.io.parser.ntriples;

import fr.inria.corese.core.next.data.spi.io.AbstractIOOptions;
import fr.inria.corese.core.next.data.api.io.option.RDFParsingOptions;

/**
 * Options used to configure a NTriples parser
 */
public class NTriplesParserOptions extends AbstractIOOptions implements RDFParsingOptions {

    private final boolean lenientIriValidation;

    protected NTriplesParserOptions(boolean lenientIriValidation) {
        this.lenientIriValidation = lenientIriValidation;
    }

    protected NTriplesParserOptions() {
        this(false);
    }

    /**
     * Returns whether lenient IRI validation is enabled.
     * When true, triples with IRIs containing forbidden characters (such as spaces)
     * are silently skipped instead of causing a parsing error.
     */
    public boolean isLenientIriValidation() {
        return lenientIriValidation;
    }

    public static class Builder extends AbstractIOOptions.Builder<NTriplesParserOptions> {

        private boolean lenientIriValidation = false;

        /**
         * When set to {@code true}, triples whose subject, predicate, or object IRI
         * contains a character forbidden by the N-Triples grammar (e.g. ASCII space)
         * are silently skipped instead of aborting the parse.
         *
         * @param lenient {@code true} to skip invalid-IRI triples
         * @return this builder
         */
        public Builder lenientIriValidation(boolean lenient) {
            this.lenientIriValidation = lenient;
            return this;
        }

        @Override
        public NTriplesParserOptions build() {
            return new NTriplesParserOptions(lenientIriValidation);
        }
    }
}
