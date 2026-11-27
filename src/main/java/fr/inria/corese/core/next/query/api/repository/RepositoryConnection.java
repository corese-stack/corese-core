package fr.inria.corese.core.next.query.api.repository;

import fr.inria.corese.core.next.data.api.factory.ValueFactory;
import fr.inria.corese.core.next.data.api.model.Statement;
import fr.inria.corese.core.next.data.api.io.format.RDFFormat;
import fr.inria.corese.core.next.data.api.term.IRI;
import fr.inria.corese.core.next.data.api.term.Resource;
import fr.inria.corese.core.next.data.api.term.Value;
import fr.inria.corese.core.next.query.api.BooleanQuery;
import fr.inria.corese.core.next.query.api.GraphQuery;
import fr.inria.corese.core.next.query.api.TupleQuery;
import fr.inria.corese.core.next.query.api.Update;
import fr.inria.corese.core.next.query.api.dataset.Dataset;
import fr.inria.corese.core.next.query.api.exception.QuerySyntaxException;
import fr.inria.corese.core.next.query.api.exception.RepositoryException;
import fr.inria.corese.core.next.query.api.result.StatementResult;

import java.io.InputStream;
import java.io.Reader;
import java.io.OutputStream;
import java.io.Writer;
import fr.inria.corese.core.next.data.api.io.option.RDFParsingOptions;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * A connection to a Corese {@link Repository}, providing access to query
 * evaluation and data updates.
 * <p>
 * A {@code RepositoryConnection} represents a lightweight session object:
 * it encapsulates the state needed to evaluate SPARQL queries, prepare updates,
 * manage datasets (FROM / FROM NAMED), and optionally participate in transactions.
 * </p>
 *
 * <p>Connections and their prepared operations are invalidated when either the
 * connection or their repository is closed. Closing a connection is idempotent
 * and never closes its repository.</p>
 *
 * <p>A connection is a mutable session and is not safe for concurrent use.</p>
 *
 * @see Repository
 * @see TupleQuery
 * @see GraphQuery
 * @see BooleanQuery
 * @see Update
 */
public interface RepositoryConnection extends AutoCloseable {

    /**
     * Returns the repository this connection is associated with.
     *
     * @return the parent {@link Repository}
     */
    Repository getRepository();

    /**
     * Returns the {@link ValueFactory} associated with this connection,
     * used to create IRIs, literals, blank nodes, and RDF triples.
     *
     * @return the value factory
     */
    ValueFactory getValueFactory();

    // --- RDF data access ---

    /**
     * Adds a statement to the repository. Adding an existing statement has no
     * effect.
     *
     * @param statement statement to add
     * @throws NullPointerException if {@code statement} is {@code null}
     * @throws RepositoryException if the operation fails or the connection is closed
     */
    void add(Statement statement) throws RepositoryException;

    /**
     * Adds every statement supplied by an iterable. This method consumes the
     * iterable progressively and does not retain it in memory.
     *
     * @param statements statements to add
     * @throws NullPointerException if the iterable or one of its statements is {@code null}
     * @throws RepositoryException if the operation fails or the connection is closed
     */
    void add(Iterable<? extends Statement> statements) throws RepositoryException;

    /**
     * Loads a file using its extension as the format hint and its URI as the base
     * IRI. The file opened by this method is closed before returning.
     *
     * @param source RDF file
     * @throws IllegalArgumentException if the extension is ambiguous or not recognized
     * @throws RepositoryException if the file cannot be read
     * @throws fr.inria.corese.core.next.data.api.exception.ParsingException if parsing fails
     */
    default void load(Path source) {
        Objects.requireNonNull(source, "source");
        load(source, RDFFormat.forPath(source).orElseThrow(
                () -> new IllegalArgumentException("Unknown or ambiguous RDF file extension: " + source)));
    }

    /**
     * Loads a file with an explicit format, using its URI as the base IRI.
     * Context and transaction semantics are those of
     * {@link #load(Reader, RDFFormat, String, Resource...)}.
     *
     * @param source RDF file, opened and closed by this method
     * @param format explicit format, independent of the file extension
     * @param contexts target graphs, or none to preserve source contexts
     * @throws RepositoryException if the file cannot be read
     * @throws fr.inria.corese.core.next.data.api.exception.ParsingException if parsing fails
     */
    default void load(Path source, RDFFormat format, Resource... contexts) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(format, "format");
        try (InputStream input = Files.newInputStream(source)) {
            load(input, format, source.toAbsolutePath().normalize().toUri().toString(), contexts);
        } catch (IOException failure) {
            throw new RepositoryException("Could not read RDF from " + source, failure);
        }
    }

    /**
     * Loads a file with an explicit format and parsing options. Unlike
     * {@link #load(Path, RDFFormat, Resource...)}, this overload does not wrap the
     * import in an implicit transaction: triples are written directly to the store,
     * matching the per-triple semantics of {@link #add(Statement)}. Callers that
     * need atomicity should start their own transaction before calling this method.
     *
     * <p>This overload is intended for high-throughput bulk imports where the
     * caller controls transaction boundaries and may need format-specific options
     * such as lenient IRI validation for N-Triples and N-Quads.</p>
     *
     * @param source   RDF file, opened and closed by this method
     * @param format   explicit format, independent of the file extension
     * @param options  format-specific parsing options (e.g. lenient IRI validation)
     * @param contexts target graphs, or none to preserve source contexts
     * @throws NullPointerException if any argument is {@code null}
     * @throws RepositoryException if the file cannot be read
     * @throws fr.inria.corese.core.next.data.api.exception.ParsingException if parsing fails
     */
    void load(Path source, RDFFormat format, RDFParsingOptions options, Resource... contexts);

    /**
     * Loads a caller-owned byte stream without an external base IRI.
     *
     * @param source input, never closed by this method
     * @param format RDF format
     * @param contexts target graphs, or none to preserve source contexts
     * @see #load(Reader, RDFFormat, String, Resource...)
     */
    default void load(InputStream source, RDFFormat format, Resource... contexts) {
        load(source, format, null, contexts);
    }

    /**
     * Loads a caller-owned byte stream with an external base IRI. Context and
     * transaction semantics are those of the reader overload.
     *
     * @param source input, never closed by this method
     * @param format RDF format
     * @param baseIRI external base IRI, or {@code null}
     * @param contexts target graphs, or none to preserve source contexts
     * @see #load(Reader, RDFFormat, String, Resource...)
     */
    void load(InputStream source, RDFFormat format, String baseIRI, Resource... contexts);

    /**
     * Loads a caller-owned reader without an external base IRI.
     *
     * @param source input, never closed by this method
     * @param format RDF format
     * @param contexts target graphs, or none to preserve source contexts
     * @see #load(Reader, RDFFormat, String, Resource...)
     */
    default void load(Reader source, RDFFormat format, Resource... contexts) {
        load(source, format, null, contexts);
    }

    /**
     * Parses directly into this connection without an intermediate statement
     * collection. N-Triples and N-Quads retain at most one physical line of parser
     * input; other formats may buffer the document. The stored data still consumes
     * memory proportional to its size.
     *
     * <p>With no active transaction, this method owns a transaction and rolls it
     * back on failure. Otherwise it participates in the caller's transaction,
     * without committing or rolling it back; a failure can leave an imported
     * prefix in that transaction, which the caller must roll back. Transactional
     * storage is required when this method needs to start a transaction.</p>
     *
     * <p>No contexts preserves source graph names; explicit contexts replace them
     * and replicate statements into each target. A {@code null} element selects
     * the default graph. Blank nodes are scoped to this invocation, including
     * blank graph names from the document. Prefix declarations are used during
     * parsing but are not persisted as repository metadata.</p>
     *
     * @param source input, never closed by this method
     * @param format RDF format
     * @param baseIRI external base IRI, or {@code null}
     * @param contexts target graphs, or none to preserve source contexts
     * @throws NullPointerException if the input, format, or contexts array is null
     * @throws RepositoryException if storage access or transaction handling fails
     * @throws fr.inria.corese.core.next.data.api.exception.ParsingException if parsing fails
     */
    void load(Reader source, RDFFormat format, String baseIRI, Resource... contexts);

    /**
     * Exports selected graphs to a UTF-8 file, closing the file opened here.
     * A failed write may leave a partial file.
     *
     * @param destination output file
     * @param format RDF format
     * @param contexts selected graphs, or none for every graph
     * @see #export(Writer, RDFFormat, Resource...)
     */
    void export(Path destination, RDFFormat format, Resource... contexts);

    /**
     * Exports selected graphs to a caller-owned byte stream without closing it.
     *
     * @param destination output stream
     * @param format RDF format
     * @param contexts selected graphs, or none for every graph
     * @see #export(Writer, RDFFormat, Resource...)
     */
    void export(OutputStream destination, RDFFormat format, Resource... contexts);

    /**
     * Serializes a captured statement traversal and always closes its storage
     * cursor, including on failure. N-Triples and N-Quads consume it progressively;
     * other formats may materialize the selected data. A format without named graph
     * support rejects named statements instead of silently discarding contexts.
     * Failures may leave partial output; caller-owned outputs are never closed.
     *
     * @param destination output writer
     * @param format RDF format
     * @param contexts selected graphs; none means every graph, a null element the default graph
     * @throws NullPointerException if a required argument or contexts array is null
     * @throws fr.inria.corese.core.next.data.api.exception.SerializationException if serialization
     *         fails or the format cannot preserve the selected contexts
     * @throws RepositoryException if storage access fails
     */
    void export(Writer destination, RDFFormat format, Resource... contexts);

    /**
     * Adds a statement assembled from RDF terms. With no context, the statement
     * is added to the default graph. With several contexts, one statement is
     * added to each graph; a {@code null} context denotes the default graph.
     *
     * @param subject statement subject
     * @param predicate statement predicate
     * @param object statement object
     * @param contexts target contexts, or none for the default graph
     * @throws NullPointerException if a required RDF term is {@code null}
     * @throws RepositoryException if the operation fails or the connection is closed
     */
    void add(Resource subject, IRI predicate, Value object, Resource... contexts)
            throws RepositoryException;

    /**
     * Removes a statement if it is present.
     *
     * @param statement statement to remove
     * @throws NullPointerException if {@code statement} is {@code null}
     * @throws RepositoryException if the operation fails or the connection is closed
     */
    void remove(Statement statement) throws RepositoryException;

    /**
     * Removes every supplied statement that is present.
     *
     * @param statements statements to remove
     * @throws NullPointerException if the iterable or one of its statements is {@code null}
     * @throws RepositoryException if the operation fails or the connection is closed
     */
    void remove(Iterable<? extends Statement> statements) throws RepositoryException;

    /**
     * Removes statements matching an RDF pattern. A {@code null} subject,
     * predicate, or object is a wildcard. No contexts means every graph; an
     * explicit {@code null} context selects only the default graph.
     *
     * @param subject subject to match, or {@code null}
     * @param predicate predicate to match, or {@code null}
     * @param object object to match, or {@code null}
     * @param contexts contexts to match, or none for every graph
     * @throws RepositoryException if the operation fails or the connection is closed
     */
    void remove(Resource subject, IRI predicate, Value object, Resource... contexts)
            throws RepositoryException;

    /**
     * Removes all statements from the selected contexts. No contexts clears the
     * whole repository; an explicit {@code null} context clears only the default
     * graph.
     *
     * @param contexts contexts to clear, or none to clear every graph
     * @throws RepositoryException if the operation fails or the connection is closed
     */
    void clear(Resource... contexts) throws RepositoryException;

    /**
     * Tests whether at least one statement matches an RDF pattern. A
     * {@code null} term is a wildcard. No contexts means every graph; an explicit
     * {@code null} context selects only the default graph.
     *
     * @param subject subject to match, or {@code null}
     * @param predicate predicate to match, or {@code null}
     * @param object object to match, or {@code null}
     * @param contexts contexts to match, or none for every graph
     * @return whether a matching statement exists
     * @throws RepositoryException if the operation fails or the connection is closed
     */
    boolean hasStatement(Resource subject, IRI predicate, Value object, Resource... contexts)
            throws RepositoryException;

    /**
     * Returns the number of statements in the selected contexts. No contexts
     * means every graph; an explicit {@code null} context selects only the
     * default graph.
     *
     * @param contexts contexts to count, or none for every graph
     * @return number of matching statements
     * @throws RepositoryException if the operation fails or the connection is closed
     */
    long size(Resource... contexts) throws RepositoryException;

    /**
     * Returns a progressive result containing statements matching an RDF
     * pattern. A {@code null} term is a wildcard. No contexts means every graph;
     * an explicit {@code null} context selects only the default graph.
     *
     * <p>The result depends on this connection and must be closed before the
     * connection is closed.</p>
     *
     * @param subject subject to match, or {@code null}
     * @param predicate predicate to match, or {@code null}
     * @param object object to match, or {@code null}
     * @param contexts contexts to match, or none for every graph
     * @return a closeable, single-use statement result
     * @throws RepositoryException if the operation fails or the connection is closed
     */
    StatementResult getStatements(
            Resource subject, IRI predicate, Value object, Resource... contexts)
            throws RepositoryException;

    /**
     * Indicates whether this connection is still open and usable.
     *
     * @return {@code true} if the connection is open, {@code false} otherwise
     */
    boolean isOpen();

    // --- SPARQL query preparation ---

    /**
     * Creates a prepared SPARQL SELECT query.
     *
     * @param queryString the textual query form
     * @return an executable {@link TupleQuery}
     * @throws QuerySyntaxException if the query string is syntactically invalid
     * @throws RepositoryException if the connection is closed
     */
    TupleQuery prepareTupleQuery(String queryString)
            throws QuerySyntaxException, RepositoryException;

    /**
     * Prepares a SELECT query using the source document's base IRI.
     * An explicit SPARQL BASE declaration takes precedence.
     *
     * @param queryString query text, left unchanged
     * @param baseIRI source base IRI, or {@code null} for the default
     * @return the prepared query
     */
    TupleQuery prepareTupleQuery(String queryString, String baseIRI);

    /**
     * Creates a prepared SPARQL CONSTRUCT or DESCRIBE query.
     *
     * @param queryString the textual query form
     * @return an executable {@link GraphQuery}
     * @throws QuerySyntaxException if the query string is syntactically invalid
     * @throws RepositoryException if the connection is closed
     */
    GraphQuery prepareGraphQuery(String queryString)
            throws QuerySyntaxException, RepositoryException;

    /**
     * Prepares a CONSTRUCT or DESCRIBE query with a source document base IRI.
     *
     * @param queryString query text, left unchanged
     * @param baseIRI source base IRI, overridden by an explicit BASE declaration
     * @return the prepared query
     */
    GraphQuery prepareGraphQuery(String queryString, String baseIRI);

    /**
     * Creates a prepared SPARQL ASK query.
     *
     * @param queryString the textual query form
     * @return an executable {@link BooleanQuery}
     * @throws QuerySyntaxException if the query string is syntactically invalid
     * @throws RepositoryException if the connection is closed
     */
    BooleanQuery prepareBooleanQuery(String queryString)
            throws QuerySyntaxException, RepositoryException;

    /**
     * Prepares an ASK query with a source document base IRI.
     *
     * @param queryString query text, left unchanged
     * @param baseIRI source base IRI, overridden by an explicit BASE declaration
     * @return the prepared query
     */
    BooleanQuery prepareBooleanQuery(String queryString, String baseIRI);

    /**
     * Creates a prepared SPARQL update request.
     *
     * @param updateString the textual update form
     * @return an executable {@link Update}
     * @throws QuerySyntaxException if the update string is syntactically invalid
     * @throws RepositoryException if the connection is closed
     */
    Update prepareUpdate(String updateString)
            throws QuerySyntaxException, RepositoryException;


    // --- Dataset for this connection (FROM / FROM NAMED) ---

    /**
     * Sets a connection-scoped dataset used for all queries prepared
     * by this connection. This overrides any dataset declared inside
     * the query itself.
     *
     * @param dataset the dataset to enforce, or {@code null} to clear it
     */
    void setDataset(Dataset dataset);

    /**
     * Returns the dataset associated with this connection, or {@code null}
     * if no explicit dataset has been set.
     *
     * @return the active {@link Dataset}, or {@code null}
     */
    Dataset getDataset();

    // --- Transactions (optional, depending on backend) ---

    /** Returns whether the backing storage supports transactions. */
    boolean supportsTransactions();

    /** Returns whether this connection currently owns an active transaction. */
    boolean isActive();

    /**
     * Begins a new transaction, if supported by the backend.
     *
     * @throws RepositoryException if transactions are not supported, if a transaction is already active,
     *                             or if the connection is closed
     */
    void begin() throws RepositoryException;

    /**
     * Commits the active transaction, making all changes permanent.
     *
     * @throws RepositoryException if commit fails, no transaction is active,
     *                             or the connection is closed
     */
    void commit() throws RepositoryException;

    /**
     * Rolls back the active transaction, discarding all uncommitted changes.
     *
     * @throws RepositoryException if rollback fails, no transaction is active,
     *                             or the connection is closed
     */
    void rollback() throws RepositoryException;

    /**
     * Executes a callback in a transaction owned by this method. Nested use is
     * rejected before invoking the callback. The callback must not close the
     * connection or manually end the transaction, and runs on the calling thread.
     * Callback and commit failures trigger rollback while the transaction is active;
     * a rollback failure is suppressed on the original exception.
     *
     * @param action work to execute
     * @throws NullPointerException if the callback is null
     * @throws RepositoryException if a transaction is active or transaction handling fails
     */
    default void inTransaction(Consumer<? super RepositoryConnection> action) {
        Objects.requireNonNull(action, "action");
        computeInTransaction(connection -> {
            action.accept(connection);
            return null;
        });
    }

    /**
     * Executes work and returns its value after a successful commit. The lifecycle
     * contract is the same as {@link #inTransaction(Consumer)}. Returned values must
     * not depend on a cursor or transaction ended by this method.
     *
     * @param action work to execute
     * @param <T> return value type
     * @return the callback's value after commit
     * @throws NullPointerException if the callback is null
     * @throws RepositoryException if a transaction is active or transaction handling fails
     */
    @SuppressWarnings("java:S1181") // Roll back on callback Errors too, then rethrow the original failure unchanged.
    default <T> T computeInTransaction(Function<? super RepositoryConnection, ? extends T> action) {
        Objects.requireNonNull(action, "action");
        begin();
        try {
            T result = action.apply(this);
            commit();
            return result;
        } catch (RuntimeException | Error failure) {
            try {
                if (isActive()) {
                    rollback();
                }
            } catch (RuntimeException | Error rollbackFailure) {
                if (failure != rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
            }
            throw failure;
        }
    }

    /**
     * Closes this connection and releases any resources it holds. Repeated calls
     * have no effect. An active transaction is rolled back before closing.
     *
     * @throws RepositoryException if closing the connection fails
     */
    @Override
    void close() throws RepositoryException;
}
