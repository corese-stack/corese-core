package fr.inria.corese.core.next.data.impl.io.serializer.trig;

import java.io.IOException;
import java.io.Writer;
import java.util.Objects;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import fr.inria.corese.core.next.data.api.model.Model;
import fr.inria.corese.core.next.data.api.term.Resource;
import fr.inria.corese.core.next.data.api.model.Statement;
import fr.inria.corese.core.next.data.api.io.format.RDFFormat;
import fr.inria.corese.core.next.data.api.io.option.IOOptions;
import fr.inria.corese.core.next.data.impl.io.serializer.support.AbstractGraphSerializer;
import fr.inria.corese.core.next.data.impl.io.serializer.option.AbstractTFamilyOptions;
import fr.inria.corese.core.next.data.impl.io.serializer.support.SerializationConstants;
import fr.inria.corese.core.next.data.impl.io.serializer.support.RdfTermOrder;

/** Serializes RDF datasets as TriG, retaining graph labels when includeContext is enabled. */
public class TriGSerializer extends AbstractGraphSerializer {

    /**
     * Constructs a new {@code TriGSerializer} instance with the specified model and default configuration.
     * The default configuration is returned by {@link TriGSerializerOptions#defaultConfig()}.
     *
     * @param model the {@link Model} to serialize. Must not be null.
     * @throws NullPointerException if the provided model is null.
     */
    public TriGSerializer(Model model) {
        this(model, TriGSerializerOptions.defaultConfig());
    }

    /**
     * Constructs a new {@code TriGSerializer} instance with the specified model and custom configuration.
     *
     * @param model  the {@link Model} to serialize. Must not be null.
     * @param config the {@link TriGSerializerOptions} to use for serialization. Must not be null.
     *               This config object should be an instance of {@code TriGConfig} or a subclass thereof.
     * @throws NullPointerException if the provided model or configuration is null.
     */
    public TriGSerializer(Model model, IOOptions config) {
        super(model, config instanceof TriGSerializerOptions
                ? config : new TriGSerializerOptions.Builder(Objects.requireNonNull(config, "config")).build());
    }

    /**
     * Implements the main statement writing logic for the TriG format.
     * Handles the serialization of named graphs.
     *
     * @param writer the {@link Writer} to which the statements will be written.
     * @throws IOException if an I/O error occurs.
     */
    @Override
    protected void doWriteStatements(Writer writer) throws IOException {
        if (option instanceof AbstractTFamilyOptions config && config.includeContext()) {
            writeStatementsWithContext(writer);
        } else {
            writeModelStatements(writer);
        }
    }

    /**
     * Serializes statements, grouping them by named graph context.
     * Statements without a context are considered part of the default graph.
     * This method is used when {@code includeContext} is true.
     *
     * @param writer the {@link Writer} to which the statements will be written.
     * @throws IOException if an I/O error occurs.
     */
    private void writeStatementsWithContext(Writer writer) throws IOException {
        Map<Resource, List<Statement>> byContext = sortStatements()
                ? new TreeMap<>(RdfTermOrder.TERMS) : new LinkedHashMap<>();
        try (var statements = model.stream()) {
            statements.filter(stmt -> !isConsumed(stmt.getSubject()))
                    .forEach(stmt -> byContext.computeIfAbsent(stmt.getContext(), key -> new ArrayList<>()).add(stmt));
        }

        String lineEnding = lineEnding();
        for (var entry : byContext.entrySet()) {
            Resource context = entry.getKey();
            if (context != null) {
                writeValue(writer, context);
                writer.write(SerializationConstants.SPACE + SerializationConstants.OPEN_BRACE + lineEnding);
            }
            writeStatements(writer, entry.getValue(), context == null ? "" : indentation());
            if (context != null) {
                writer.write(SerializationConstants.CLOSE_BRACE + lineEnding);
            }
            writer.write(lineEnding);
        }
    }

    /**
     * Retrieves the RDF format supported by this serializer, which is Trig.
     *
     * @return {@link RDFFormat#TRIG}.
     */
    @Override
    public RDFFormat getFormat() {
        return RDFFormat.TRIG;
    }
}
