package fr.inria.corese.core.next.query.impl.repository;

import fr.inria.corese.core.next.data.api.factory.ValueFactory;
import fr.inria.corese.core.next.data.api.model.Statement;
import fr.inria.corese.core.next.data.api.io.format.RDFFormat;
import fr.inria.corese.core.next.data.api.io.parser.RDFParser;
import fr.inria.corese.core.next.data.api.io.serializer.RDFSerializer;
import fr.inria.corese.core.next.data.api.exception.SerializationException;
import fr.inria.corese.core.next.data.api.io.parser.RDFParserFactory;
import fr.inria.corese.core.next.data.api.io.serializer.RDFSerializerFactory;
import fr.inria.corese.core.next.data.impl.io.parser.DefaultRDFParserFactory;
import fr.inria.corese.core.next.data.impl.io.serializer.DefaultRDFSerializerFactory;
import fr.inria.corese.core.next.storage.StorageModels;
import fr.inria.corese.core.next.data.api.term.IRI;
import fr.inria.corese.core.next.data.api.term.Resource;
import fr.inria.corese.core.next.data.api.term.Value;
import fr.inria.corese.core.next.query.api.BooleanQuery;
import fr.inria.corese.core.next.query.api.GraphQuery;
import fr.inria.corese.core.next.query.api.Query;
import fr.inria.corese.core.next.query.api.TupleQuery;
import fr.inria.corese.core.next.query.api.Update;
import fr.inria.corese.core.next.query.api.dataset.Dataset;
import fr.inria.corese.core.next.query.api.exception.QuerySyntaxException;
import fr.inria.corese.core.next.query.api.exception.RepositoryException;
import fr.inria.corese.core.next.query.api.repository.Repository;
import fr.inria.corese.core.next.query.api.repository.RepositoryConnection;
import fr.inria.corese.core.next.query.api.result.StatementResult;
import fr.inria.corese.core.next.query.impl.result.CoreseStatementResult;
import fr.inria.corese.core.next.query.impl.sparql.parser.SparqlParser;
import fr.inria.corese.core.next.query.impl.query.CoreseBooleanQuery;
import fr.inria.corese.core.next.query.impl.query.CoreseGraphQuery;
import fr.inria.corese.core.next.query.impl.query.CoreseTupleQuery;
import fr.inria.corese.core.next.query.impl.query.CoreseUpdate;
import fr.inria.corese.core.next.query.impl.sparql.ast.AskQueryAst;
import fr.inria.corese.core.next.query.impl.sparql.ast.ConstructQueryAst;
import fr.inria.corese.core.next.query.impl.sparql.ast.DescribeQueryAst;
import fr.inria.corese.core.next.query.impl.sparql.ast.QueryAst;
import fr.inria.corese.core.next.query.impl.sparql.ast.SelectQueryAst;
import fr.inria.corese.core.next.query.impl.sparql.ast.UpdateRequestAst;
import fr.inria.corese.core.next.query.impl.sparql.execution.PreparedQueryPlan;
import fr.inria.corese.core.next.query.impl.sparql.execution.SparqlQueryExecutor;
import fr.inria.corese.core.next.query.impl.sparql.update.UpdateTransaction;
import fr.inria.corese.core.next.storage.api.StorageManager;
import fr.inria.corese.core.next.storage.api.exception.StorageException;
import fr.inria.corese.core.next.storage.api.model.StatementPattern;
import fr.inria.corese.core.next.storage.api.transaction.Transaction;
import fr.inria.corese.core.next.storage.api.transaction.TransactionManager;

import fr.inria.corese.core.next.data.api.io.option.RDFParsingOptions;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.function.Consumer;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.OutputStream;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Connection to a Corese repository.
 *
 * <p>Validates query syntax at preparation time and hides the internal pipeline
 * (parser, AST, bridge, KGRAM) behind the public {@link RepositoryConnection} API.
 * Users only interact with {@link TupleQuery}, {@link BooleanQuery},
 * {@link GraphQuery}, and {@link Update} interfaces.</p>
 */
public final class CoreseRepositoryConnection implements RepositoryConnection {

    private static final String PARAM_DESTINATION = "destination";
    private static final String PARAM_SOURCE = "source";
    private static final String PARAM_FORMAT = "format";
    private static final RDFParserFactory RDF_PARSER_FACTORY = new DefaultRDFParserFactory();
    private static final RDFSerializerFactory RDF_SERIALIZER_FACTORY = new DefaultRDFSerializerFactory();

    private final Repository repository;
    private final StorageManager storage;
    private final SparqlQueryExecutor executor;
    private final SparqlParser parser;
    private final int importFlushThreshold;
    private Dataset connectionDataset;
    private Transaction transaction;
    private boolean open = true;
    // LRU cache: avoids re-parsing and re-compiling repeated queries on the same connection.
    @SuppressWarnings("java:S2160") // LinkedHashMap override for removeEldestEntry
    private final Map<String, PreparedQueryPlan> planCache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, PreparedQueryPlan> eldest) {
            return size() > 128;
        }
    };

    CoreseRepositoryConnection(Repository repository, StorageManager storage) {
        this(repository, storage, RepositoryImportModel.FLUSH_THRESHOLD);
    }

    CoreseRepositoryConnection(Repository repository, StorageManager storage, int importFlushThreshold) {
        this.repository = repository;
        this.importFlushThreshold = importFlushThreshold;
        this.storage = storage;
        this.executor = new SparqlQueryExecutor(storage);
        this.parser = new SparqlParser();
    }

    @Override
    public Repository getRepository() {
        return repository;
    }

    @Override
    public ValueFactory getValueFactory() {
        return repository.getValueFactory();
    }

    @Override
    public void add(Statement statement) throws RepositoryException {
        checkOpen();
        Statement checkedStatement = Objects.requireNonNull(statement, "statement");
        try {
            storage.mutations().add(checkedStatement);
        } catch (StorageException | UnsupportedOperationException e) {
            throw new RepositoryException("Could not add statement", e);
        }
    }

    @Override
    public void add(Iterable<? extends Statement> statements) throws RepositoryException {
        checkOpen();
        try {
            storage.mutations().addAll(Objects.requireNonNull(statements, "statements"));
        } catch (StorageException | UnsupportedOperationException e) {
            throw new RepositoryException("Could not add statements", e);
        }
    }

    @Override
    public void load(InputStream source, RDFFormat format, String baseIRI, Resource... contexts) {
        Objects.requireNonNull(source, PARAM_SOURCE);
        importData(format, null, contexts, rdfParser -> rdfParser.parse(source, baseIRI));
    }

    @Override
    public void load(Reader source, RDFFormat format, String baseIRI, Resource... contexts) {
        Objects.requireNonNull(source, PARAM_SOURCE);
        importData(format, null, contexts, rdfParser -> rdfParser.parse(source, baseIRI));
    }

    @Override
    public void load(Path source, RDFFormat format, RDFParsingOptions options, Resource... contexts) {
        Objects.requireNonNull(source, PARAM_SOURCE);
        Objects.requireNonNull(format, PARAM_FORMAT);
        Objects.requireNonNull(options, "options");
        try (InputStream input = Files.newInputStream(source)) {
            String baseIRI = source.toAbsolutePath().normalize().toUri().toString();
            importData(format, options, contexts, rdfParser -> rdfParser.parse(input, baseIRI));
        } catch (IOException failure) {
            throw new RepositoryException("Could not read RDF from " + source, failure);
        }
    }

    private void importData(RDFFormat format, RDFParsingOptions options, Resource[] contexts,
                            Consumer<RDFParser> action) {
        checkOpen();
        Objects.requireNonNull(format, PARAM_FORMAT);
        Objects.requireNonNull(contexts, "contexts");
        RepositoryImportModel target = new RepositoryImportModel(
                StorageModels.create(storage), getValueFactory(), contexts, storage.mutations(), importFlushThreshold);
        RDFParser rdfParser = options == null
                ? RDF_PARSER_FACTORY.createRDFParser(format, target, getValueFactory())
                : RDF_PARSER_FACTORY.createRDFParser(format, target, getValueFactory(), options);
        if (isActive()) {
            parseAndPublish(target, rdfParser, action, true);
        } else {
            inTransaction(connection -> parseAndPublish(target, rdfParser, action, false));
        }
    }

    @SuppressWarnings("java:S1181") // Preserve the original failure even if publishing the partial import throws.
    private static void parseAndPublish(RepositoryImportModel target, RDFParser parser,
                                        Consumer<RDFParser> action, boolean publishPartial) {
        try {
            action.accept(parser);
        } catch (RuntimeException | Error failure) {
            if (publishPartial) {
                try {
                    target.flush();
                } catch (RuntimeException | Error flushFailure) {
                    if (failure != flushFailure) {
                        failure.addSuppressed(flushFailure);
                    }
                }
            }
            throw failure;
        }
        target.flush();
    }

    @Override
    public void export(Path destination, RDFFormat format, Resource... contexts) {
        Objects.requireNonNull(destination, PARAM_DESTINATION);
        exportData(format, contexts, serializer -> serializer.write(destination));
    }

    @Override
    public void export(OutputStream destination, RDFFormat format, Resource... contexts) {
        Objects.requireNonNull(destination, PARAM_DESTINATION);
        exportData(format, contexts, serializer -> serializer.write(destination));
    }

    @Override
    public void export(Writer destination, RDFFormat format, Resource... contexts) {
        Objects.requireNonNull(destination, PARAM_DESTINATION);
        exportData(format, contexts, serializer -> serializer.write(destination));
    }

    private void exportData(RDFFormat format, Resource[] contexts, Consumer<RDFSerializer> action) {
        checkOpen();
        Objects.requireNonNull(format, PARAM_FORMAT);
        Objects.requireNonNull(contexts, "contexts");
        try (StatementResult statements = getStatements(null, null, null, contexts)) {
            Iterable<Statement> source = format.supportsNamedGraphs()
                    ? statements : requireDefaultGraph(statements, format);
            action.accept(RDF_SERIALIZER_FACTORY.createSerializer(format, source));
        }
    }

    private static Iterable<Statement> requireDefaultGraph(StatementResult statements, RDFFormat format) {
        return () -> new Iterator<>() {
            @Override
            public boolean hasNext() {
                return statements.hasNext();
            }

            @Override
            public Statement next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                Statement statement = statements.next();
                if (statement.getContext() != null) {
                    throw new SerializationException("Cannot preserve named graphs in " + format.getName(), format);
                }
                return statement;
            }
        };
    }

    @Override
    public void add(Resource subject, IRI predicate, Value object, Resource... contexts)
            throws RepositoryException {
        checkOpen();
        Resource checkedSubject = Objects.requireNonNull(subject, "subject");
        IRI checkedPredicate = Objects.requireNonNull(predicate, "predicate");
        Value checkedObject = Objects.requireNonNull(object, "object");
        if (contexts == null || contexts.length == 0) {
            add(getValueFactory().createStatement(checkedSubject, checkedPredicate, checkedObject));
            return;
        }
        for (Resource context : contexts) {
            add(getValueFactory().createStatement(
                    checkedSubject, checkedPredicate, checkedObject, context));
        }
    }

    @Override
    public void remove(Statement statement) throws RepositoryException {
        checkOpen();
        Statement checkedStatement = Objects.requireNonNull(statement, "statement");
        try {
            // Removing a statement that is not present is intentionally a no-op.
            storage.mutations().remove(checkedStatement);
        } catch (StorageException | UnsupportedOperationException e) {
            throw new RepositoryException("Could not remove statement", e);
        }
    }

    @Override
    public void remove(Iterable<? extends Statement> statements) throws RepositoryException {
        checkOpen();
        try {
            storage.mutations().removeAll(Objects.requireNonNull(statements, "statements"));
        } catch (StorageException | UnsupportedOperationException e) {
            throw new RepositoryException("Could not remove statements", e);
        }
    }

    @Override
    public void remove(Resource subject, IRI predicate, Value object, Resource... contexts)
            throws RepositoryException {
        checkOpen();
        try {
            storage.mutations().remove(
                    StatementPattern.of(subject, predicate, object, contexts));
        } catch (StorageException | UnsupportedOperationException e) {
            throw new RepositoryException("Could not remove statements", e);
        }
    }

    @Override
    public void clear(Resource... contexts) throws RepositoryException {
        checkOpen();
        try {
            storage.mutations().clear(contexts);
        } catch (StorageException | UnsupportedOperationException e) {
            throw new RepositoryException("Could not clear repository data", e);
        }
    }

    @Override
    public boolean hasStatement(
            Resource subject, IRI predicate, Value object, Resource... contexts)
            throws RepositoryException {
        checkOpen();
        try {
            return storage.queries()
                    .contains(StatementPattern.of(subject, predicate, object, contexts));
        } catch (StorageException | UnsupportedOperationException e) {
            throw new RepositoryException("Could not test repository statements", e);
        }
    }

    @Override
    public long size(Resource... contexts) throws RepositoryException {
        checkOpen();
        try {
            return storage.queries()
                    .count(StatementPattern.of(null, null, null, contexts));
        } catch (StorageException | UnsupportedOperationException e) {
            throw new RepositoryException("Could not count repository statements", e);
        }
    }

    @Override
    public StatementResult getStatements(
            Resource subject, IRI predicate, Value object, Resource... contexts)
            throws RepositoryException {
        checkOpen();
        try {
            return new CoreseStatementResult(
                    storage.queries()
                            .find(StatementPattern.of(subject, predicate, object, contexts)),
                    this::checkOpen);
        } catch (StorageException | UnsupportedOperationException e) {
            throw new RepositoryException("Could not read repository statements", e);
        }
    }

    @Override
    public boolean isOpen() {
        return open && repository.isOpen();
    }

    @Override
    public void close() throws RepositoryException {
        if (!open) {
            return;
        }
        try {
            if (transaction != null && transaction.isActive()) {
                transaction.close();
            }
        } catch (StorageException | IllegalStateException e) {
            throw new RepositoryException("Could not roll back the active transaction", e);
        } finally {
            transaction = null;
            open = false;
        }
    }

    private static final String PARAM_QUERY_STRING = "queryString";

    @Override
    public TupleQuery prepareTupleQuery(String queryString)
            throws QuerySyntaxException, RepositoryException {
        return prepareTupleQuery(queryString, null);
    }

    @Override
    public TupleQuery prepareTupleQuery(String queryString, String baseIRI) {
        checkOpen();
        String source = requireSource(queryString, PARAM_QUERY_STRING);
        SparqlQueryExecutor exec = executorFor(baseIRI);
        // Cache plans only for the common baseIRI == null case, where the executor is shared.
        PreparedQueryPlan plan;
        if (baseIRI == null) {
            plan = planCache.computeIfAbsent(source, s -> {
                QueryAst ast = parser.parse(s, null);
                if (!(ast instanceof SelectQueryAst)) {
                    throw new QuerySyntaxException(
                            "Expected a SELECT query, got: " + ast.getClass().getSimpleName());
                }
                return exec.prepare(s, ast);
            });
        } else {
            QueryAst ast = parser.parse(source, baseIRI);
            if (!(ast instanceof SelectQueryAst select)) {
                throw new QuerySyntaxException(
                        "Expected a SELECT query, got: " + ast.getClass().getSimpleName());
            }
            plan = exec.prepare(source, select);
        }
        CoreseTupleQuery q = new CoreseTupleQuery(source, plan, exec, this::checkOpen);
        applyConnectionDataset(q);
        return q;
    }

    @Override
    public GraphQuery prepareGraphQuery(String queryString)
            throws QuerySyntaxException, RepositoryException {
        return prepareGraphQuery(queryString, null);
    }

    @Override
    public GraphQuery prepareGraphQuery(String queryString, String baseIRI) {
        checkOpen();
        String source = requireSource(queryString, PARAM_QUERY_STRING);
        QueryAst ast = parser.parse(source, baseIRI);
        if (!(ast instanceof ConstructQueryAst) && !(ast instanceof DescribeQueryAst)) {
            throw new QuerySyntaxException(
                    "Expected a CONSTRUCT or DESCRIBE query, got: " + ast.getClass().getSimpleName());
        }
        CoreseGraphQuery q = new CoreseGraphQuery(source, ast, executorFor(baseIRI), this::checkOpen);
        applyConnectionDataset(q);
        return q;
    }

    @Override
    public BooleanQuery prepareBooleanQuery(String queryString)
            throws QuerySyntaxException, RepositoryException {
        return prepareBooleanQuery(queryString, null);
    }

    @Override
    public BooleanQuery prepareBooleanQuery(String queryString, String baseIRI) {
        checkOpen();
        String source = requireSource(queryString, PARAM_QUERY_STRING);
        QueryAst ast = parser.parse(source, baseIRI);
        if (!(ast instanceof AskQueryAst ask)) {
            throw new QuerySyntaxException(
                    "Expected an ASK query, got: " + ast.getClass().getSimpleName());
        }
        CoreseBooleanQuery q = new CoreseBooleanQuery(source, ask, executorFor(baseIRI), this::checkOpen);
        applyConnectionDataset(q);
        return q;
    }

    @Override
    public Update prepareUpdate(String updateString)
            throws QuerySyntaxException, RepositoryException {
        checkOpen();
        String source = requireSource(updateString, "updateString");
        QueryAst ast = parse(source);
        if (!(ast instanceof UpdateRequestAst)) {
            throw new QuerySyntaxException(
                    "Expected a SPARQL UPDATE request, got: " + ast.getClass().getSimpleName());
        }
        return new CoreseUpdate(source, storage, parser, this::checkOpen, this::executeUpdate);
    }

    @Override
    public void setDataset(Dataset dataset) {
        checkOpen();
        this.connectionDataset = dataset;
    }

    @Override
    public Dataset getDataset() {
        checkOpen();
        return connectionDataset;
    }

    @Override
    public boolean supportsTransactions() {
        checkOpen();
        return transactionManager().supportsTransactions();
    }

    @Override
    public boolean isActive() {
        checkOpen();
        return transaction != null && transaction.isActive();
    }

    @Override
    public void begin() throws RepositoryException {
        checkOpen();
        if (isActive()) {
            throw new RepositoryException("A transaction is already active on this connection.");
        }
        TransactionManager manager = transactionManager();
        if (!manager.supportsTransactions()) {
            throw new RepositoryException("Transactions are not supported by this repository.");
        }
        try {
            transaction = manager.beginTransaction();
        } catch (StorageException | UnsupportedOperationException e) {
            throw new RepositoryException("Could not begin transaction", e);
        }
    }

    @Override
    public void commit() throws RepositoryException {
        try (Transaction active = requireActiveTransaction()) {
            try {
                active.commit();
            } catch (StorageException | IllegalStateException e) {
                throw new RepositoryException("Could not commit transaction", e);
            } finally {
                if (!active.isActive()) {
                    transaction = null;
                }
            }
        }
    }

    @Override
    public void rollback() throws RepositoryException {
        try (Transaction active = requireActiveTransaction()) {
            try {
                active.rollback();
            } catch (StorageException | IllegalStateException e) {
                throw new RepositoryException("Could not roll back transaction", e);
            } finally {
                if (!active.isActive()) {
                    transaction = null;
                }
            }
        }
    }

    private void executeUpdate(Runnable action) {
        if (isActive()) {
            UpdateTransaction.executeWithSavepoint(storage, action);
        } else {
            UpdateTransaction.execute(storage, action);
        }
    }

    private Transaction requireActiveTransaction() {
        checkOpen();
        if (!isActive()) {
            throw new RepositoryException("No transaction is active on this connection.");
        }
        return transaction;
    }

    private TransactionManager transactionManager() {
        return storage.transactions();
    }

    private void checkOpen() {
        if (!isOpen()) {
            throw new RepositoryException("This connection is closed.");
        }
    }

    /**
     * Applies the connection-level dataset to an operation as its initial dataset,
     * only when no query-level dataset has been set yet.
     * The user can still override it by calling {@link Query#setDataset(Dataset)}
     * on the returned operation.
     */
    private void applyConnectionDataset(Query<?> operation) {
        if (connectionDataset != null && operation.getDataset() == null) {
            operation.setDataset(connectionDataset);
        }
    }

    /**
     * Parses the query string, throwing {@link QuerySyntaxException} on any syntax error.
     */
    private QueryAst parse(String queryString) throws QuerySyntaxException {
        return parser.parse(queryString);
    }

    private SparqlQueryExecutor executorFor(String baseIRI) {
        return baseIRI == null ? executor : new SparqlQueryExecutor(storage, baseIRI);
    }

    private String requireSource(String source, String parameterName) {
        String checkedSource = Objects.requireNonNull(source, parameterName);
        if (checkedSource.isBlank()) {
            throw new QuerySyntaxException("SPARQL source must not be blank.");
        }
        return checkedSource;
    }

}
