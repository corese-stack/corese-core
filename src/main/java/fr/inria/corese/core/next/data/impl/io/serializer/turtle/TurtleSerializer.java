package fr.inria.corese.core.next.data.impl.io.serializer.turtle;

import java.io.IOException;
import java.io.Writer;
import java.util.Objects;

import fr.inria.corese.core.next.data.api.io.format.RDFFormat;
import fr.inria.corese.core.next.data.api.io.option.IOOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import fr.inria.corese.core.next.data.api.model.Model;
import fr.inria.corese.core.next.data.api.model.Statement;
import fr.inria.corese.core.next.data.impl.io.serializer.support.AbstractGraphSerializer;

/** Serializes RDF statements as Turtle. Turtle output omits named graph labels. */
public class TurtleSerializer extends AbstractGraphSerializer {

    private static final Logger logger = LoggerFactory.getLogger(TurtleSerializer.class);

    /**
     * Constructs a new {@code TurtleSerializer} instance with the specified model and default configuration.
     * The default configuration is returned by {@link TurtleSerializerOptions#defaultConfig()}.
     *
     * @param model the {@link Model} to serialize. Must not be null.
     * @throws NullPointerException if the provided model is null.
     */
    public TurtleSerializer(Model model) {
        this(model, TurtleSerializerOptions.defaultConfig());
    }

    /**
     * Constructs a new {@code TurtleSerializer} instance with the specified model and custom configuration.
     *
     * @param model  the {@link Model} to serialize. Must not be null.
     * @param config the {@link TurtleSerializerOptions} to use for serialization. Must not be null.
     * @throws NullPointerException if the provided model or configuration is null.
     */
    public TurtleSerializer(Model model, IOOptions config) {
        super(model, config instanceof TurtleSerializerOptions
                ? config : new TurtleSerializerOptions.Builder(Objects.requireNonNull(config, "config")).build());
    }

    /**
     * Retrieves the RDF format supported by this serializer, which is Turtle
     *
     * @return {@link RDFFormat#TURTLE}.
     */
    @Override
    public RDFFormat getFormat() {
        return RDFFormat.TURTLE;
    }

    /**
     * Implements the main statement writing logic for the Turtle format.
     * Turtle does not support named graphs, so this method handles the serialization
     * of simple or optimized triples.
     *
     * @param writer the {@link Writer} to which the statements will be written.
     * @throws IOException if an I/O error occurs.
     */
    @Override
    protected void doWriteStatements(Writer writer) throws IOException {
        writeModelStatements(writer);
    }

    /**
     * Logs a warning if a context (named graph) is present in a statement,
     * as the Turtle format does not support named graphs.
     *
     * @param stmt The statement to check.
     */
    private void logContextWarning(Statement stmt) {
        if (stmt.getContext() != null && logger.isWarnEnabled()) {
            logger.warn("Turtle format does not support named graphs. Context '{}' will be ignored for statement: {}",
                    stmt.getContext().stringValue(), stmt);
        }
    }

    @Override
    protected void writeStatement(Writer writer, Statement stmt, String indent) throws IOException {
        super.writeStatement(writer, stmt, indent);
        logContextWarning(stmt);
    }
}
