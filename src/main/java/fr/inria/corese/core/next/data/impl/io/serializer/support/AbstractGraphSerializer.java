package fr.inria.corese.core.next.data.impl.io.serializer.support;

import fr.inria.corese.core.next.data.api.term.*;
import fr.inria.corese.core.next.data.api.model.*;
import fr.inria.corese.core.next.data.api.io.option.IOOptions;
import fr.inria.corese.core.next.data.api.io.option.BaseIRIOptions;
import fr.inria.corese.core.next.data.api.io.serializer.*;
import fr.inria.corese.core.next.data.api.io.serializer.option.*;
import fr.inria.corese.core.next.data.impl.namespace.PrefixHandler;
import fr.inria.corese.core.next.data.spi.term.IRIUtils;
import fr.inria.corese.core.next.data.api.vocabulary.RDF;
import fr.inria.corese.core.next.data.api.exception.SerializationException;
import fr.inria.corese.core.next.data.impl.io.serializer.option.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Writer;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

/** Shared Turtle and TriG formatting for terms, prefixes and statement groups. */
public abstract class AbstractGraphSerializer implements RDFSerializer {

    /**
     * Logger for this class, used to log potential issues or information during serialization.
     */
    protected static final Logger logger = LoggerFactory.getLogger(AbstractGraphSerializer.class);

    protected final Model model;
    protected IOOptions option;
    protected PrefixHandler prefixHandler;
    /** Namespaces actually written as {@code @prefix} declarations in the header. */
    protected Set<String> declaredNamespaces = Set.of();
    private BlankNodePlan blankNodes = BlankNodePlan.EMPTY;
    private final Map<Resource, String> blankNodeIds = new HashMap<>();

    /**
     * Constructs a new abstract TriG/Turtle serializer instance.
     *
     * @param model  the {@link Model} to serialize. Must not be null.
     * @param config the {@link AbstractSerializerOptions} to use for serialization. Must not be null.
     * @throws NullPointerException if the provided model or configuration is null.
     */
    protected AbstractGraphSerializer(Model model, IOOptions config) {
        this.model = Objects.requireNonNull(model, "The model cannot be null");
        Objects.requireNonNull(config, "The configuration cannot be null");
        this.option = config;
        this.prefixHandler = new PrefixHandler(false);
        if (config instanceof UsesPrefixOptions usesPrefixOptions) {
            initializePrefixHandler(usesPrefixOptions);
        }
    }

    /**
     * Initializes the serializer prefix registry from the model and any explicitly configured mappings.
     * Model namespaces are only loaded when auto-declaration is enabled, so autoDeclarePrefixes(false)
     * still prevents dangling QNames without a matching header declaration.
     */
    protected void initializePrefixHandler(UsesPrefixOptions options) {
        if (!options.usePrefixes()) {
            return;
        }

        this.prefixHandler.copyFrom(options.getPrefixMapping());
        prefixHandler.getPrefixes().stream()
                .filter(prefix -> !TurtleNames.isPrefix(prefix))
                .forEach(prefixHandler::removePrefix);
        if (options.autoDeclarePrefixes()) {
            model.getNamespaces().forEach(ns -> registerPrefix(ns.getPrefix(), ns.getNamespace()));
        }
        options.getPrefixMapping().getExplicitPrefixMap().forEach(this::registerPrefix);
    }

    private void registerPrefix(String prefix, String namespace) {
        if (TurtleNames.isPrefix(prefix)) {
            prefixHandler.setPrefix(prefix, namespace);
        }
    }

    /**
     * Writes the model to the given writer in the specific format.
     *
     * @param writer the {@link Writer} to which the output will be written.
     * @throws SerializationException if an I/O error occurs during writing or if invalid data is encountered.
     */
    @Override
    @SuppressWarnings("java:S2093") // Closing the buffer would close the caller-owned writer.
    public void write(Writer writer) throws SerializationException {
        Objects.requireNonNull(writer, "writer");
        Writer bufferedWriter = new BufferedWriter(writer);
        try {
            writeHeader(bufferedWriter);

            if (option instanceof AbstractTFamilyOptions options) {
                blankNodes = BlankNodePlan.create(model, options.getBlankNodeStyle() == BlankNodeStyle.ANONYMOUS,
                        options.useCollections());
            }

            doWriteStatements(bufferedWriter);

            bufferedWriter.flush();
        } catch (IOException e) {
            throw new SerializationException("Failed to write to stream for format " + getFormatName(), getFormatName(), e);
        } catch (IllegalArgumentException e) {
            throw new SerializationException("Invalid data for format " + getFormatName() + ": " + e.getMessage(), getFormatName(), e);
        } finally {
            blankNodes = BlankNodePlan.EMPTY;
            blankNodeIds.clear();
        }
    }

    /**
     * Abstract method for the main statement writing,
     * to be implemented by subclasses to handle format-specific details.
     *
     * @param writer the {@link Writer} to which the statements will be written.
     * @throws IOException            if an I/O error occurs.
     * @throws SerializationException if a format-specific serialization error occurs.
     */
    protected abstract void doWriteStatements(Writer writer) throws IOException, SerializationException;

    /**
     * Writes the document header, including base IRI declaration and prefixes.
     *
     * @param writer the {@link Writer} to which the header will be written.
     * @throws IOException if an I/O error occurs.
     */
    protected void writeHeader(Writer writer) throws IOException {
        if (option instanceof BaseIRIOptions baseIRIOptions
                && option instanceof LineEndingOptions lineEndingOptions
                && baseIRIOptions.getBaseIRI() != null) {
            writer.write("@base <" + baseIRIOptions.getBaseIRI() + "> ." + lineEndingOptions.getLineEnding());
        }

        Set<String> actuallyUsedNamespaces = Set.of();
        if (option instanceof UsesPrefixOptions prefixOptions && prefixOptions.usePrefixes()) {
            actuallyUsedNamespaces = prefixOptions.autoDeclarePrefixes()
                    ? collectUsedNamespaces() : collectUsedNamespaces(false);
        }

        declaredNamespaces = Set.of();
        writePrefixDeclarations(writer, actuallyUsedNamespaces);
    }

    /**
     * Collects used namespaces and automatically generates missing prefixes.
     *
     * @return namespaces used by the model
     */
    protected Set<String> collectUsedNamespaces() {
        return collectUsedNamespaces(true);
    }

    /**
     * Collects all namespaces used in the model that have a known prefix.
     * When {@code autoGenerate} is true, also auto-generates prefixes for unmapped namespaces.
     * When {@code autoGenerate} is false, only namespaces already mapped (from model or config)
     * are returned — preventing QName shortening without a corresponding {@code @prefix} declaration.
     */
    protected Set<String> collectUsedNamespaces(boolean autoGenerate) {
        Set<String> namespaces = new LinkedHashSet<>();
        try (var statements = model.stream()) {
            statements.forEach(stmt -> {
                collectNamespaces(stmt.getSubject(), autoGenerate, namespaces);
                collectNamespaces(stmt.getPredicate(), autoGenerate, namespaces);
                collectNamespaces(stmt.getObject(), autoGenerate, namespaces);
                collectNamespaces(stmt.getContext(), autoGenerate, namespaces);
                if (stmt.getObject() instanceof Literal literal) {
                    collectNamespaces(literal.getDatatype(), autoGenerate, namespaces);
                }
            });
        }
        return namespaces;
    }

    private void collectNamespaces(Value value, boolean autoGenerate, Set<String> namespaces) {
        if (!(value instanceof IRI iri)) {
            return;
        }
        String iriString = iri.stringValue();
        String namespace = IRIUtils.guessNamespace(iriString);
        if (autoGenerate && !namespace.isEmpty()) {
            if (!prefixHandler.hasNamespace(namespace)) {
                addPrefixMapping(namespace, getSuggestedPrefix(namespace));
            } else if (!prefixHandler.getExplicitPrefixMap().containsValue(namespace)) {
                // Built-in fallback: namespace is used by the data, promote it to explicit.
                prefixHandler.setPrefix(prefixHandler.getPrefix(namespace), namespace);
            }
        }
        prefixHandler.getExplicitPrefixMap().values().stream().filter(iriString::startsWith).forEach(namespaces::add);
    }

    /**
     * Writes prefix declarations to the writer, sorted if configured.
     *
     * @param writer the {@link Writer} to which prefixes will be written.
     * @throws IOException if an I/O error occurs.
     */
    protected void writePrefixDeclarations(Writer writer, Set<String> actuallyUsedNamespaces) throws IOException {
        if(this.option instanceof UsesPrefixOptions prefixOptions
                && this.option instanceof LineEndingOptions lineEndingOptions
                && this.option instanceof BaseIRIOptions baseIRIOptions
                && prefixOptions.usePrefixes()) {
            List<String> prefixes = new ArrayList<>(actuallyUsedNamespaces.stream().map(namespace -> this.prefixHandler.getPrefix(namespace)).toList());

            if (prefixOptions.getPrefixOrdering() == PrefixOrdering.ALPHABETICAL) {
                Collections.sort(prefixes);
            }

            for (String prefix : prefixes) {
                writer.write(String.format("@prefix %s: <%s> .%s",
                        prefix,
                        this.prefixHandler.getNamespace(prefix),
                        lineEndingOptions.getLineEnding()));
            }

            if (!prefixes.isEmpty() || baseIRIOptions.getBaseIRI() != null) {
                writer.write(lineEndingOptions.getLineEnding());
            }

            declaredNamespaces = Set.copyOf(actuallyUsedNamespaces);
        }
    }

    /**
     * Writes the prefix header for an empty set of used namespaces.
     *
     * @param writer the destination writer
     * @throws IOException if the header cannot be written
     */
    protected void writePrefixDeclarations(Writer writer) throws IOException {
        writePrefixDeclarations(writer, Set.of());
    }

    protected void writeModelStatements(Writer writer) throws IOException {
        if (groupStatements() || sortStatements()) {
            try (var statements = model.stream()) {
                writeStatements(writer, statements::iterator, indentation());
            }
        } else {
            writeStatements(writer, model, indentation());
        }
    }

    protected void writeStatements(Writer writer, Iterable<Statement> statements, String indent) throws IOException {
        if (groupStatements()) {
            writeGroupedStatements(writer, statements, indent);
            return;
        }

        Iterable<Statement> ordered = statements;
        if (sortStatements()) {
            ordered = StreamSupport.stream(statements.spliterator(), false)
                    .sorted(statementOrder())
                    .toList();
        }
        for (Statement statement : ordered) {
            if (!isConsumed(statement.getSubject())) {
                writeStatement(writer, statement, indent);
                writer.write(lineEnding());
            }
        }
    }

    protected boolean sortStatements() {
        return option instanceof PrettyPrintOptions pretty
                && (pretty.sortSubjects() || pretty.sortPredicates() || pretty.sortObjects());
    }

    private boolean groupStatements() {
        return option instanceof AbstractTFamilyOptions options
                && options.useCompactTriples() && options.groupBySubject();
    }

    private Comparator<Statement> statementOrder() {
        PrettyPrintOptions pretty = (PrettyPrintOptions) option;
        Comparator<Statement> order = (left, right) -> 0;
        if (pretty.sortSubjects()) {
            order = order.thenComparing(Statement::getSubject, RdfTermOrder.TERMS);
        }
        if (pretty.sortPredicates()) {
            order = order.thenComparing(Statement::getPredicate, RdfTermOrder.TERMS);
        }
        if (pretty.sortObjects()) {
            order = order.thenComparing(RdfTermOrder.OBJECTS);
        }
        return order;
    }

    protected void writeStatement(Writer writer, Statement stmt, String indent) throws IOException {
        writer.write(indent);

        // Subject
        writeValue(writer, stmt.getSubject());
        writer.write(SerializationConstants.SPACE);

        // Predicate
        writePredicate(writer, stmt.getPredicate());
        writer.write(SerializationConstants.SPACE);

        // Object
        writeValue(writer, stmt.getObject());

        writer.write(SerializationConstants.SPACE);
        writer.write(SerializationConstants.POINT);
    }

    /**
     * Writes the predicate to the writer, using the 'a' shortcut if configured and applicable.
     *
     * @param writer    the {@link Writer} to which the predicate will be written.
     * @param predicate the {@link Value} representing the predicate.
     * @throws IOException if an I/O error occurs.
     */
    protected void writePredicate(Writer writer, Value predicate) throws IOException {
        if (this.option instanceof AbstractTFamilyOptions tFamilyOptions
                && tFamilyOptions.useRdfTypeShortcut()
                && predicate.equals(RDF.type.getIRI())) {
            writer.write(SerializationConstants.RDF_TYPE_SHORTCUT);
        } else {
            writeValue(writer, predicate);
        }
    }

    /**
     * Writes a single {@link Value} to the writer.
     * Handles literals, blank nodes, and IRIs.
     * This is the entry point for serializing nested blank nodes and lists.
     *
     * @param writer the {@link Writer} to which the value will be written.
     * @param value  the {@link Value} to write.
     * @throws IOException              if an I/O error occurs.
     * @throws IllegalArgumentException if the provided value is null or of an unsupported type.
     */
    protected void writeValue(Writer writer, Value value) throws IOException {
        validateValue(value);

        if (value.isIRI()) {
            writeIRI(writer, (IRI) value);
        } else if (value.isLiteral()) {
            writeLiteral(writer, (Literal) value);
        } else if (value.isBNode()) {
            writeBlankNode(writer, (Resource) value);
        } else {
            throw new SerializationException("Unsupported value type serialization: " + value.getClass().getName(), this.getFormatName());
        }
    }


    /**
     * Writes an {@link IRI} to the writer.
     * Attempts to use a prefixed name if possible, otherwise writes the full IRI in angle brackets.
     *
     * @param writer the {@link Writer} to which the IRI will be written.
     * @param iri    the {@link IRI} to write.
     * @throws IOException if an I/O error occurs.
     */
    protected void writeIRI(Writer writer, IRI iri) throws IOException {
        if (this.option instanceof AbstractSerializerOptions abstractSerializerOptions && abstractSerializerOptions.isStrictMode() && abstractSerializerOptions.validateURIs()) {
            validateIRI(iri);
        }

        String prefixed = null;
        if (option instanceof UsesPrefixOptions prefixOptions && prefixOptions.usePrefixes()) {
            prefixed = getPrefixedName(iri.stringValue());
        }


        if (prefixed != null) {
            writer.write(prefixed);
        } else {
            writer.write("<" + escapeIRIString(iri.stringValue()) + ">");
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
        String value = literal.stringValue();

        boolean useTripleQuotes = false;
        if (option instanceof AbstractTFamilyOptions tFamilyOptions) {
            useTripleQuotes = tFamilyOptions.useMultilineLiterals() &&
                    (value.contains(SerializationConstants.LINE_FEED) || value.contains(SerializationConstants.CARRIAGE_RETURN) || value.contains("\"\"\""));
        }

        if (useTripleQuotes) {
            writer.write(String.format("\"\"\"%s\"\"\"", escapeMultilineLiteralString(value)));
        } else {
            writer.write(String.format("\"%s\"", escapeLiteralString(value)));
        }

        literal.getLanguage().ifPresent(lang -> {
            try {
                writer.write(SerializationConstants.AT + lang);
            } catch (IOException e) {
                throw new SerializationException("Error writing language tag to stream", this.getFormatName(), e);
            }
        });

        writeDatatype(writer, literal);
    }

    /**
     * Writes the datatype of a literal if the configured datatype policy allows it.
     *
     * @param writer  the {@link Writer} to which the datatype will be written.
     * @param literal the {@link Literal} whose datatype is to be written.
     * @throws IOException if an I/O error occurs.
     */
    protected void writeDatatype(Writer writer, Literal literal) throws IOException {
        IRI datatype = literal.getDatatype();
        if (shouldWriteDatatype(literal)) {
            writer.write(SerializationConstants.DATATYPE_SEPARATOR);
            writeIRI(writer, datatype);
        }
    }

    /**
     * Determines if a literal's datatype should be written based on the configuration.
     *
     * @param literal the {@link Literal} to check.
     * @return {@code true} if the datatype should be written, {@code false} otherwise.
     */
    protected boolean shouldWriteDatatype(Literal literal) {
        return option instanceof DatatypePolicyOptions datatype
                && datatype.getLiteralDatatypePolicy().writesDatatype(literal);
    }

    private void writeInlineBlankNode(Writer writer, List<Statement> properties) throws IOException {
        writer.write(SerializationConstants.BLANK_NODE_START);
        if (!properties.isEmpty()) {
            String indent = indentation();
            writer.write(separator("", indent.repeat(2)));
            writePredicateGroups(writer, properties, indent);
            writer.write(separator("", indent));
        }
        writer.write(SerializationConstants.BLANK_NODE_END);
    }

    protected String indentation() {
        return option instanceof PrettyPrintOptions pretty && pretty.prettyPrint() ? pretty.getIndent() : "";
    }

    private void writeGroupedStatements(Writer writer, Iterable<Statement> statements, String indent) throws IOException {
        Map<Resource, List<Statement>> bySubject = option instanceof PrettyPrintOptions pretty && pretty.sortSubjects()
                ? new TreeMap<>(RdfTermOrder.TERMS) : new LinkedHashMap<>();
        for (Statement statement : statements) {
            if (!isConsumed(statement.getSubject())) {
                bySubject.computeIfAbsent(statement.getSubject(), key -> new ArrayList<>()).add(statement);
            }
        }

        for (var subject : bySubject.entrySet()) {
            writer.write(indent);
            writeValue(writer, subject.getKey());
            writer.write(SerializationConstants.SPACE);
            writePredicateGroups(writer, subject.getValue(), indent);
            writer.write(" ." + lineEnding());
        }
    }

    private void writePredicateGroups(Writer writer, List<Statement> statements, String indent) throws IOException {
        Map<IRI, List<Statement>> byPredicate = option instanceof PrettyPrintOptions pretty && pretty.sortPredicates()
                ? new TreeMap<>(RdfTermOrder.TERMS) : new LinkedHashMap<>();
        statements.forEach(stmt -> byPredicate.computeIfAbsent(stmt.getPredicate(), key -> new ArrayList<>()).add(stmt));

        String continuationIndent = indentation();
        String predicateSeparator = separator(";", indent + continuationIndent);
        String objectSeparator = separator(",", indent + continuationIndent.repeat(2));
        boolean firstPredicate = true;
        for (var predicate : byPredicate.entrySet()) {
            if (!firstPredicate) {
                writer.write(predicateSeparator);
            }
            firstPredicate = false;
            writePredicate(writer, predicate.getKey());
            writer.write(SerializationConstants.SPACE);
            writeObjects(writer, predicate.getValue(), objectSeparator);
        }
    }

    private void writeObjects(Writer writer, List<Statement> statements, String separator) throws IOException {
        if (option instanceof PrettyPrintOptions pretty && pretty.sortObjects()) {
            statements.sort(RdfTermOrder.OBJECTS);
        }
        boolean firstObject = true;
        for (Statement statement : statements) {
            if (!firstObject) {
                writer.write(separator);
            }
            firstObject = false;
            writeValue(writer, statement.getObject());
        }
    }

    private String separator(String punctuation, String indent) {
        return option instanceof PrettyPrintOptions pretty && pretty.prettyPrint()
                ? punctuation + lineEnding() + indent : punctuation + " ";
    }

    protected String lineEnding() {
        return option instanceof LineEndingOptions lines ? lines.getLineEnding() : "";
    }

    private void writeBlankNode(Writer writer, Resource node) throws IOException {
        var collection = blankNodes.collections().get(node);
        if (collection != null) {
            writer.write("(");
            for (Value item : collection) {
                writer.write(" ");
                writeValue(writer, item);
            }
            writer.write(" )");
            return;
        }
        var properties = blankNodes.properties().get(node);
        if (properties != null) {
            writeInlineBlankNode(writer, properties);
            return;
        }
        String label = option instanceof BlankNodeIdGenerationOptions ids && ids.stableBlankNodeIds()
                ? blankNodeIds.computeIfAbsent(node, key -> "b" + blankNodeIds.size())
                : node.stringValue();
        writer.write(SerializationConstants.BLANK_NODE_PREFIX + label);
    }

    protected boolean isConsumed(Value value) {
        return value.isBNode() && blankNodes.subjects().contains(value);
    }

    /**
     * Adds a prefix-namespace URI mapping to the internal mappings.
     * Handles potential conflicts to ensure uniqueness.
     *
     * @param namespaceURI The namespace URI.
     * @param prefix       The associated prefix.
     */
    protected void addPrefixMapping(String namespaceURI, String prefix) {
        if (this.prefixHandler.hasNamespace(namespaceURI)) {
            if (logger.isWarnEnabled() && !this.prefixHandler.getPrefix(namespaceURI).equals(prefix)) {
                logger.warn("Namespace URI '{}' is already mapped to prefix '{}'. Cannot map to new prefix '{}'.",
                        namespaceURI, this.prefixHandler.getPrefix(namespaceURI), prefix);
            }
            return;
        }

        if (this.prefixHandler.hasPrefix(prefix)) {
            if (logger.isWarnEnabled() && !this.prefixHandler.getNamespace(prefix).equals(namespaceURI)) {
                String originalNamespace = this.prefixHandler.getNamespace(prefix);
                logger.warn("Prefix '{}' is already mapped to namespace '{}'. Cannot map to new namespace '{}'. " +
                                "A new unique prefix will be generated for '{}'.",
                        prefix, originalNamespace, namespaceURI, namespaceURI);
            }
            return;
        }

        this.prefixHandler.setPrefix(prefix, namespaceURI);
    }

    /**
     * Attempts to find a prefixed name for an IRI from existing mappings.
     *
     * @param iriString The full IRI.
     * @return The prefixed name (e.g., "ex:someResource") or null if no suitable prefix is found.
     */
    protected String getPrefixedName(String iriString) {
        List<String> matchingNamespaces = declaredNamespaces.stream()
                .filter(iriString::startsWith)
                .sorted(Comparator.comparingInt(String::length).reversed())
                .toList();

        for (String namespace : matchingNamespaces) {
            String prefix = this.prefixHandler.getPrefix(namespace);
            if (prefix == null) {
                continue;
            }

            String localName = iriString.substring(namespace.length());
            if (localName.isEmpty()) {
                return prefix.isEmpty() ? SerializationConstants.COLON : prefix + SerializationConstants.COLON;
            }

            if (isTurtleLocalName(localName)) {
                return prefix + SerializationConstants.COLON + localName;
            }
        }
        return null;
    }

    /**
     * Returns true if the given string is a valid Turtle PN_LOCAL (no escaping needed).
     * Validates both character set AND positional rules:
     * <ul>
     *   <li>First character: ASCII letter, digit, or '_'</li>
     *   <li>Middle characters: ASCII letters, digits, '_', '-', or '.'</li>
     *   <li>Last character: ASCII letter, digit, '_', or '-'</li>
     * </ul>
     * Falls back to full {@code <IRI>} form if any rule is violated.
     */
    private static boolean isTurtleLocalName(String localName) {
        if (localName.isEmpty()) {
            return true;
        }
        // First char: '-' and '.' are not allowed
        int firstCp = localName.codePointAt(0);
        if (firstCp == '-' || firstCp == '.') {
            return false;
        }
        if (isInvalidTurtleLocalNameChar(firstCp)) {
            return false;
        }
        // Last char: '.' is not allowed
        int lastCp = localName.codePointBefore(localName.length());
        if (lastCp == '.') {
            return false;
        }
        return localName.codePoints().noneMatch(AbstractGraphSerializer::isInvalidTurtleLocalNameChar);
    }

    private static boolean isInvalidTurtleLocalNameChar(int cp) {
        // Restrict to a conservative ASCII subset; non-ASCII names use full IRIs.
        return !((cp >= 'A' && cp <= 'Z')
                || (cp >= 'a' && cp <= 'z')
                || (cp >= '0' && cp <= '9')
                || cp == '_' || cp == '-' || cp == '.');
    }

    /**
     * Suggests a prefix for a given namespace URI.
     * Attempts to derive a meaningful prefix or generates a unique one.
     *
     * @param namespace The namespace URI.
     * @return A suggested prefix, or null if suggestion is not possible.
     */
    protected String getSuggestedPrefix(String namespace) {
        String base = namespace;
        if (base.endsWith(SerializationConstants.HASH) || base.endsWith(SerializationConstants.SLASH)) {
            base = base.substring(0, base.length() - 1);
        }
        int lastSlash = base.lastIndexOf(SerializationConstants.SLASH);
        int lastHash = base.lastIndexOf(SerializationConstants.HASH);
        int lastSegmentStart = Math.max(lastSlash, lastHash);
        if (lastSegmentStart != -1) {
            base = base.substring(lastSegmentStart + 1);
        }

        if (base.isEmpty()) {
            try {
                URI uri = new URI(namespace);
                base = uri.getHost().replace(SerializationConstants.POINT, SerializationConstants.EMPTY_STRING);
            } catch (URISyntaxException e) {
                logger.warn("Malformed URI encountered while suggesting prefix: {}", namespace, e);
                base = "p";
            }
        }

        base = base.replaceAll("[^a-zA-Z0-9]", SerializationConstants.EMPTY_STRING).toLowerCase();
        if (base.isEmpty()) base = "p";
        if (!TurtleNames.isPrefix(base)) base = "p" + base;

        String candidatePrefix = base;
        int i = 0;

        while (this.prefixHandler.hasPrefix(candidatePrefix) && !this.prefixHandler.getNamespace(candidatePrefix).equals(namespace)) {
            candidatePrefix = base + (++i);
        }
        return candidatePrefix;
    }


    /**
     * Escapes an IRI for Turtle or TriG.
     *
     * @param iri The IRI to escape.
     * @return The escaped IRI.
     */
    protected String escapeIRIString(String iri) {
        return RdfEscapes.iri(iri, escapeUnicode());
    }

    /**
     * Escapes a single-line Turtle or TriG literal.
     *
     * @param value The string value of the literal to escape.
     * @return The escaped string.
     */
    protected String escapeLiteralString(String value) {
        return RdfEscapes.literal(value, escapeUnicode());
    }

    private boolean escapeUnicode() {
        return option instanceof AbstractSerializerOptions options && options.escapeUnicode();
    }

    /**
     * Escapes a triple-quoted literal while preserving its line feeds.
     *
     * @param value The string value of the literal to escape.
     * @return The escaped string.
     */
    protected String escapeMultilineLiteralString(String value) {
        return Arrays.stream(value.split("\n", -1))
                .map(this::escapeLiteralString)
                .collect(Collectors.joining("\n"));
    }

    /**
     * Validates RDF values before serialization.
     * Called only if strictMode is enabled.
     *
     * @param value The {@link Value} to validate.
     * @throws SerializationException if the value is null or invalid according to strict rules.
     */
    protected void validateValue(Value value) {
        if (value == null) {
            logger.warn("Null value encountered where a non-null value was expected for {} serialization. This will lead to an IllegalArgumentException if strict mode is enabled.", getFormatName());
            throw new SerializationException("Value cannot be null in {} format when strictMode is enabled.", getFormatName());
        }

        if (this.option instanceof AbstractSerializerOptions abstractSerializerOptions
                && abstractSerializerOptions.isStrictMode()
                && value.isLiteral()) {
            validateLiteral((Literal) value);
        }
    }

    /**
     * Validates a {@link Literal} to ensure it conforms to RDF/format rules.
     * Specifically checks for consistency between language tags and the rdf:langString datatype.
     * Called only if strictMode is enabled.
     *
     * @param literal The {@link Literal} to validate.
     * @throws SerializationException if the literal is invalid (e.g., language tag with wrong datatype,
     *                                  or rdf:langString literal without language tag).
     */
    protected void validateLiteral(Literal literal) {
        IRI datatype = literal.getDatatype();

        if (literal.getLanguage().isPresent()) {
            if (datatype == null || !datatype.equals(RDF.langString.getIRI())) {
                throw new SerializationException(
                        "A literal with a language tag must use the rdf:langString datatype. Found: " + (datatype != null ? datatype.stringValue() : "null"), this.getFormatName());
            }
        } else {
            if (datatype != null && datatype.equals(RDF.langString.getIRI())) {
                throw new SerializationException(
                        "An rdf:langString literal must have a language tag.", this.getFormatName());
            }
        }
    }

    /**
     * Validates an {@link IRI} to ensure it conforms to format rules.
     * Checks if the IRI string contains characters not allowed in unescaped form
     * within angle brackets (e.g., control characters, space).
     * Called only if strictMode and validateURIs are enabled.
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
            throw new SerializationException("IRI contains illegal characters (space, quotes, angle brackets) for the unescaped form : " + iriString, this.getFormatName());
        }
    }
}
