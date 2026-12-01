package fr.inria.corese.core.next.data.impl.io.parser.nquads;

import fr.inria.corese.core.next.data.spi.io.AbstractIOOptions;
import fr.inria.corese.core.next.data.api.io.option.RDFParsingOptions;

/**
 * Options used to configure a NQuads parser
 */
public class NQuadsParserOptions extends AbstractIOOptions implements RDFParsingOptions {

    private final boolean lenientIriValidation;

    protected NQuadsParserOptions(boolean lenientIriValidation) {
        this.lenientIriValidation = lenientIriValidation;
    }

    protected NQuadsParserOptions() {
        this(false);
    }

    /**
     * Returns whether lenient IRI validation is enabled.
     * When true, quads with IRIs containing forbidden characters (such as spaces)
     * are silently skipped instead of causing a parsing error.
     */
    public boolean isLenientIriValidation() {
        return lenientIriValidation;
    }

    public static class Builder extends AbstractIOOptions.Builder<NQuadsParserOptions> {

        private boolean lenientIriValidation = false;

        /**
         * When set to {@code true}, quads whose subject, predicate, object, or graph IRI
         * contains a character forbidden by the N-Quads grammar (e.g. ASCII space)
         * are silently skipped instead of aborting the parse.
         *
         * @param lenient {@code true} to skip invalid-IRI quads
         * @return this builder
         */
        public Builder lenientIriValidation(boolean lenient) {
            this.lenientIriValidation = lenient;
            return this;
        }

        @Override
        public NQuadsParserOptions build() {
            return new NQuadsParserOptions(lenientIriValidation);
        }
    }
}
