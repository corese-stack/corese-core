package fr.inria.corese.core.next.data.impl.io.serializer.ntriples;

import fr.inria.corese.core.next.data.impl.io.serializer.option.AbstractNFamilyOptions;
import fr.inria.corese.core.next.data.api.io.option.IOOptions;

/**
 * Configuration for N-Triples serialization format.
 * This class extends {@link AbstractNFamilyOptions} and provides specific defaults
 * and options tailored for N-Triples, which is a simple, line-oriented format.
 *
 * <p>Use the {@link Builder} class to create instances of {@code NTriplesSerializerOptions}.
 * A predefined default configuration is available via {@link #defaultConfig()}.</p>
 */
public class NTriplesSerializerOptions extends AbstractNFamilyOptions {

    /**
     * Protected constructor to be used by the {@link Builder}.
     *
     * @param builder The builder instance containing the desired configuration values.
     */
    protected NTriplesSerializerOptions(Builder builder) {
        super(builder);
    }

    /**
     * Public Builder for {@link NTriplesSerializerOptions}.
     * Provides a fluent API for constructing {@code NTriplesSerializerOptions} instances with default values
     * specific to the N-Triples format.
     */
    public static final class Builder extends AbstractNFamilyOptions.AbstractNFamilyBuilder<Builder> {
        /**
         * Default constructor initializes all options with their default values for N-Triples.
         */
        public Builder() {

            includeContext(false);
        }

        /** Copies shared options while retaining NTriples syntax defaults. */
        public Builder(IOOptions options) {
            super(options);
            includeContext(false);
        }

        /**
         * Builds and returns a new {@link NTriplesSerializerOptions} instance with the current builder settings.
         *
         * @return A new {@code NTriplesSerializerOptions} instance.
         */
        @Override
        public NTriplesSerializerOptions build() {
            return new NTriplesSerializerOptions(this);
        }
    }

    /**
     * Returns a default configuration suitable for N-Triples serialization.
     * This provides a convenient way to get a standard N-Triples configuration without
     * manually building it.
     *
     * @return A {@code NTriplesSerializerOptions} instance with default settings.
     */
    public static NTriplesSerializerOptions defaultConfig() {
        return new Builder().build();
    }

    /**
     * Returns a new builder instance for {@link NTriplesSerializerOptions}.
     * This allows for fluent construction of custom N-Triples configurations.
     *
     * @return A new {@code Builder} instance.
     */
    public static NTriplesSerializerOptions.Builder builder() {
        return new NTriplesSerializerOptions.Builder();
    }
}
