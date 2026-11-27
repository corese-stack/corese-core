package fr.inria.corese.core.next.data.impl.io.serializer.support;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Writer;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.stream.StreamSupport;

import fr.inria.corese.core.next.data.impl.io.serializer.option.AbstractSerializerOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import fr.inria.corese.core.next.data.api.term.IRI;
import fr.inria.corese.core.next.data.api.term.Literal;
import fr.inria.corese.core.next.data.api.term.Resource;
import fr.inria.corese.core.next.data.api.model.Statement;
import fr.inria.corese.core.next.data.api.term.Value;
import fr.inria.corese.core.next.data.api.io.serializer.RDFSerializer;
import fr.inria.corese.core.next.data.api.literal.RDFDatatype;
import fr.inria.corese.core.next.data.api.exception.SerializationException;
import fr.inria.corese.core.next.data.impl.io.serializer.option.AbstractNFamilyOptions;

/**
 * Base class for line-based RDF serializers (N-Triples, N-Quads).
 * Contains all the common logic for writing statements line by line.
 * Subclasses only need to implement how to handle the context part.
 */
public abstract class AbstractLineBasedSerializer implements RDFSerializer {

    /**
     * Logger for this class, used for logging potential issues or information during serialization.
     */
    private static final Logger logger = LoggerFactory.getLogger(AbstractLineBasedSerializer.class);

    protected final Iterable<Statement> statements;
    protected final AbstractSerializerOptions config;

    /** Maps original blank node IDs to stable sequential IDs when stableBlankNodeIds is enabled. */
    private Map<String, String> blankNodeIdMap = null;

    protected AbstractLineBasedSerializer(Iterable<Statement> statements, AbstractSerializerOptions config) {
        this.statements = Objects.requireNonNull(statements, "Statements cannot be null");
        this.config = Objects.requireNonNull(config, "Configuration cannot be null");
    }

    /**
     * Writes the model to the given writer.
     * Each statement in the model is written on a new line, terminated by a dot and a newline character.
     *
     * @param writer the {@link Writer} to which the output will be written.
     * @throws SerializationException if an I/O error occurs during writing or if invalid data is encountered.
     */
    @Override
    public void write(Writer writer) throws SerializationException {
        Objects.requireNonNull(writer, "writer");
        BufferedWriter bufferedWriter = new BufferedWriter(writer);
        try {
            Iterable<Statement> statementsToWrite = statements;
            if (config instanceof AbstractNFamilyOptions nOpts && nOpts.sortStatements()) {
                statementsToWrite = StreamSupport.stream(statements.spliterator(), false)
                        .sorted(buildSortComparator(nOpts))
                        .toList();
            }

            blankNodeIdMap = config.stableBlankNodeIds() ? new HashMap<>() : null;

            for (Statement stmt : statementsToWrite) {
                writeStatement(bufferedWriter, stmt);
            }
            bufferedWriter.flush();
        } catch (IOException e) {
            throw new SerializationException(getFormatName() + " serialization failed", getFormatName(), e);
        } catch (IllegalArgumentException e) {
            throw new SerializationException("Invalid " + getFormatName() + " data: " + e.getMessage(), getFormatName(), e);
        }
    }

    private static Comparator<Statement> buildSortComparator(AbstractNFamilyOptions options) {
        Comparator<Statement> order = (left, right) -> 0;
        if (options.sortSubjects()) {
            order = order.thenComparing(Statement::getSubject, RdfTermOrder.TERMS);
        }
        if (options.sortPredicates()) {
            order = order.thenComparing(Statement::getPredicate, RdfTermOrder.TERMS);
        }
        if (options.sortObjects()) {
            order = order.thenComparing(RdfTermOrder.OBJECTS);
        }
        return options.includeContext()
                ? order.thenComparing(Statement::getContext, RdfTermOrder.TERMS) : order;
    }

    /**
     * Handles writing the context part of a statement.
     * This is where N-Triples and N-Quads differ.
     *
     * @param writer the writer to write to
     * @param stmt the statement containing the context
     * @throws IOException if an I/O error occurs
     */
    protected abstract void writeContext(Writer writer, Statement stmt) throws IOException;

    /**
     * Writes a single {@link Statement} to the writer.
     * The statement is written as "$subject $predicate $object" followed by context handling.
     *
     * @param writer the {@link Writer} to which the statement will be written.
     * @param stmt   the {@link Statement} to write.
     * @throws IOException if an I/O error occurs.
     */
    private void writeStatement(Writer writer, Statement stmt) throws IOException {
        writeValue(writer, stmt.getSubject());
        writer.write(SerializationConstants.SPACE);
        writeValue(writer, stmt.getPredicate());
        writer.write(SerializationConstants.SPACE);
        writeValue(writer, stmt.getObject());

        // Let subclass handle the context
        writeContext(writer, stmt);

        if (config.trailingDot()) {
            writer.write(SerializationConstants.SPACE);
            writer.write(SerializationConstants.POINT);
        }

        writer.write(config.getLineEnding());
    }

    /**
     * Writes a single {@link Value} to the writer.
     * Handles literals, blank nodes, and IRIs.
     *
     * @param writer the {@link Writer} to which the value will be written.
     * @param value  the {@link Value} to write.
     * @throws IOException              if an I/O error occurs.
     * @throws SerializationException if the provided value is null or an unsupported type.
     */
    protected void writeValue(Writer writer, Value value) throws IOException {
        validateValue(value);

        if (value.isLiteral()) {
            writeLiteral(writer, (Literal) value);
        } else if (value.isResource()) {
            if (value.isIRI()) {
                writeIRI(writer, (IRI) value);
            } else if (value.isBNode()) {
                writeBlankNode(writer, (Resource) value);
            } else {
                throw new SerializationException("Unsupported resource type for serialization: " + value.getClass().getName(), this.getFormatName());
            }
        } else {
            throw new SerializationException("Unsupported value type for serialization: " + value.getClass().getName(), this.getFormatName());
        }
    }

    /**
     * Writes a {@link Literal} to the writer.
     * Applies escaping and datatype/language tag rules based on configuration.
     *
     * @param writer  the {@link Writer} to which the literal will be written.
     * @param literal the {@link Literal} to write.
     * @throws IOException if an I/O error occurs.
     */
    protected void writeLiteral(Writer writer, Literal literal) throws IOException {
        writer.write(SerializationConstants.QUOTE);
        writer.write(escapeLiteral(literal.stringValue()));
        writer.write(SerializationConstants.QUOTE);

        literal.getLanguage().ifPresent(lang -> {
            try {
                writer.write(SerializationConstants.AT + lang);
            } catch (IOException e) {
                throw new SerializationException("Error writing language tag to stream", this.getFormatName(), e);
            }
        });

        IRI datatype = literal.getDatatype();
        if (config.getLiteralDatatypePolicy().writesDatatype(literal)) {
            writer.write(SerializationConstants.DATATYPE_SEPARATOR);
            writeIRI(writer, datatype);
        }
    }

    /**
     * Writes an {@link IRI} to the writer.
     * The IRI's string representation must be enclosed in angle brackets.
     * Applies URI validation based on configuration.
     *
     * @param writer the {@link Writer} to which the IRI will be written.
     * @param iri    the {@link IRI} to write.
     * @throws IOException              if an I/O error occurs.
     */
    protected void writeIRI(Writer writer, IRI iri) throws IOException {
        if (config.isStrictMode() && config.validateURIs()) {
            validateIRI(iri);
        }
        writer.write(SerializationConstants.LT);
        writer.write(escapeIRI(iri.stringValue()));
        writer.write(SerializationConstants.GT);
    }

    /**
     * Writes a blank node to the writer.
     * When stableBlankNodeIds is enabled the original ID is replaced by a
     * sequential identifier (b0, b1, …) assigned in first-appearance order
     * during this write operation. This does not canonicalize a graph.
     *
     * @param writer    the {@link Writer} to which the blank node will be written.
     * @param blankNode the {@link Resource} representing the blank node.
     * @throws IOException if an I/O error occurs.
     */
    protected void writeBlankNode(Writer writer, Resource blankNode) throws IOException {
        writer.write(SerializationConstants.BLANK_NODE_PREFIX);
        String id = blankNode.stringValue();
        writer.write(blankNodeIdMap != null
                ? blankNodeIdMap.computeIfAbsent(id, key -> "b" + blankNodeIdMap.size())
                : id);
    }

    /**
     * Validates and potentially escapes an IRI string.
     * Throws an {@link IllegalArgumentException} if the IRI contains characters
     * that are not allowed in unescaped form (like spaces, quotes, angle brackets).
     * This method is called if strictMode and validateURIs are enabled.
     *
     * @param iri The string value of the IRI to validate and escape.
     * @return The validated and potentially escaped IRI string.
     * @throws IllegalArgumentException if the IRI string is invalid.
     */
    protected String escapeIRI(String iri) {
        if (iri.contains(SerializationConstants.SPACE) ||
                iri.contains(SerializationConstants.QUOTE) ||
                iri.contains(SerializationConstants.LT) ||
                iri.contains(SerializationConstants.GT)) {

            throw new SerializationException("Invalid IRI (contains illegal characters inside '<>'): " + iri, this.getFormatName());
        }

        return RdfEscapes.iri(iri, config.escapeUnicode());
    }

    /**
     * Escape special characters in string literals.
     * Handles backslash, double quote, and common control characters.
     * Unicode escape sequences are used for unprintable characters if `escapeUnicode` is true.
     *
     * @param value The string value of the literal to escape.
     * @return The escaped string suitable for literal.
     */
    protected String escapeLiteral(String value) {
        return RdfEscapes.literal(value, config.escapeUnicode());
    }

    /**
     * Validates RDF values before serialization to ensure they conform to rules.
     * Only called if strictMode is enabled.
     *
     * @param value The {@link Value} to validate.
     * @throws IllegalArgumentException if the value is null or invalid based on rules.
     */
    protected void validateValue(Value value) {
        if (value == null) {
            logger.warn("Encountered a null value where a non-null value was expected for {} serialization. This will result in an IllegalArgumentException if strict mode is enabled.", getFormatName());
            throw new SerializationException("Value cannot be null in " + getFormatName() + " format when strictMode is enabled.", this.getFormatName());
        }

        if (value.isLiteral()) {
            validateLiteral((Literal) value);
        } else if (value.isIRI()) {
            validateIRI((IRI) value);
        }
    }

    /**
     * Validates a {@link Literal} to ensure it conforms to RDF rules.
     * Specifically checks for consistency between language tags and the rdf:langString datatype.
     * Only called if strictMode is enabled.
     *
     * @param literal The {@link Literal} to validate.
     * @throws SerializationException if the literal is invalid (e.g., language tag with wrong datatype,
     * or rdf:langString literal missing a language tag).
     */
    protected void validateLiteral(Literal literal) {
        IRI datatype = literal.getDatatype();

        if (literal.getLanguage().isPresent()) {
            if (datatype == null || !datatype.stringValue().equals(RDFDatatype.LANGSTRING.getIRI().stringValue())) {
                throw new SerializationException(
                        "Literal with language tag must use rdf:langString datatype. Found: " + (datatype != null ? datatype.stringValue() : "null"), this.getFormatName());
            }
        } else {
            if (datatype != null && datatype.stringValue().equals(RDFDatatype.LANGSTRING.getIRI().stringValue())) {
                throw new SerializationException(
                        "rdf:langString literal must have a language tag.", this.getFormatName());
            }
        }
    }

    /**
     * Validates an {@link IRI} to ensure it conforms to rules.
     * Checks if the IRI string contains characters that are not allowed
     * unescaped form, such as spaces, quotes, or angle brackets.
     * Only called if strictMode and validateURIs are enabled.
     *
     * @param iri The {@link IRI} to validate.
     * @throws SerializationException if the IRI contains invalid characters.
     */
    protected void validateIRI(IRI iri) {
        String iriString = iri.stringValue();
        if (iriString.contains(SerializationConstants.SPACE) ||
                iriString.contains(SerializationConstants.QUOTE) ||
                iriString.contains(SerializationConstants.LT) ||
                iriString.contains(SerializationConstants.GT)) {
            throw new SerializationException("IRI contains illegal characters (space, quote, angle brackets) unescaped form: " + iriString, this.getFormatName());
        }
    }
}
