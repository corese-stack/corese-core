package fr.inria.corese.core.next.query.impl.engine.storage;

import fr.inria.corese.core.next.data.Values;
import fr.inria.corese.core.next.data.api.model.DatatypeValue;
import fr.inria.corese.core.next.data.api.model.Statement;
import fr.inria.corese.core.next.data.api.term.IRI;
import fr.inria.corese.core.next.data.api.term.Resource;
import fr.inria.corese.core.next.data.api.term.Value;
import fr.inria.corese.core.next.query.impl.engine.model.Edge;
import fr.inria.corese.core.next.query.impl.engine.model.Filter;
import fr.inria.corese.core.next.query.impl.engine.model.Node;
import fr.inria.corese.core.next.query.impl.engine.model.NodeImpl;
import fr.inria.corese.core.next.query.impl.engine.path.NativePropertyPathEvaluator;
import fr.inria.corese.core.next.query.impl.engine.path.PropertyPathEdge;
import fr.inria.corese.core.next.query.impl.engine.pattern.Exp;
import fr.inria.corese.core.next.query.impl.engine.pattern.QueryPlan;
import fr.inria.corese.core.next.query.impl.engine.planning.QueryStatistics;
import fr.inria.corese.core.next.query.impl.engine.solution.Mapping;
import fr.inria.corese.core.next.query.impl.engine.solution.Memory;
import fr.inria.corese.core.next.query.impl.engine.solution.Mappings;
import fr.inria.corese.core.next.query.impl.engine.spi.Environment;
import fr.inria.corese.core.next.storage.api.StorageManager;
import fr.inria.corese.core.next.storage.api.exception.StorageException;
import fr.inria.corese.core.next.storage.api.model.PredicateStatistics;
import fr.inria.corese.core.next.storage.api.model.StorageStatistics;
import fr.inria.corese.core.next.storage.api.operations.StatementSpliterator;
import fr.inria.corese.core.next.storage.api.model.StatementPattern;
import fr.inria.corese.core.next.query.api.exception.QueryEvaluationException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.Spliterators;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * KGRAM producer backed by a Corese-next {@link StorageManager}.
 *
 * <p>The producer is responsible for translating KGRAM graph-pattern requests
 * into storage-layer {@link fr.inria.corese.core.next.storage.api.model.StatementPattern} queries,
 * then adapting returned RDF statements back into KGRAM edges. It does not decide the final RDF-term
 * matching policy; that remains the matcher responsibility.</p>
 */
public class StorageManagerProducer extends ProducerDefault implements QueryStatistics {

    private static final PredicateStatistics MISSING_PREDICATE_STATS =
            new PredicateStatistics(Values.factory().createIRI("urn:corese:internal:missing-stats"), 0, 0, 0);

    private final StorageManager storage;
    private final Map<IRI, PredicateStatistics> predicateStatsCache = new ConcurrentHashMap<>();
    private volatile StorageStatistics cachedStorageStats;
    private final Set<EdgeCursor> cursors = Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean closed;
    /**
     * Query-scoped node cache: maps canonical {@link DatatypeValue} instances (by identity) to their
     * KGRAM {@link Node} wrappers. Since the in-memory store shares canonical term objects across
     * statements, identity-equality is sufficient and avoids redundant hash/equals computations.
     * Eliminates repeated {@link NodeImpl#forValue} allocations for the same RDF values across
     * multiple statement matches (e.g., the same predicate IRI across thousands of triples).
     */
    private final IdentityHashMap<DatatypeValue, Node> nodeCache = new IdentityHashMap<>(2048);

    /**
     * Query-scoped property path evaluator cache. Shared across all {@link #getEdges} calls
     * within a single query execution so that adjacency maps built for a given predicate set
     * (e.g. {@code rdfs:subClassOf}) are reused across all bound-variable iterations
     * (e.g. each of 50 ProductType bindings in BSBM Q06) instead of being rebuilt from scratch.
     * Reset to {@code null} in {@link #finish} so the maps are GC'd after each query.
     */
    private Map<NativePropertyPathEvaluator.PathCacheKey, NativePropertyPathEvaluator> pathEvaluatorCache;


    /**
     * Creates a KGRAM producer backed by the given storage manager.
     *
     * @param storage storage manager queried by this producer
     */
    public StorageManagerProducer(StorageManager storage) {
        this.storage = Objects.requireNonNull(storage, "storage");
    }

    /**
     * Counts a pattern directly in the session-visible indexes. No cursor or
     * transaction is created. Complexity depends on the selected index prefix and
     * number of contexts; a merged default graph count is an upper bound because
     * identical triples in different graphs are counted separately.
     *
     * @param query query supplying dataset restrictions
     * @param graphNode enclosing graph, or {@code null} for the default graph
     * @param edge triple pattern to estimate
     * @return matching statement count, or unknown for paths and variable graphs
     */
    @Override
    public long estimateCardinality(QueryPlan query, Node graphNode, Edge edge) {
        if (edge instanceof PropertyPathEdge || graphNode != null && graphNode.isVariable()) {
            return UNKNOWN_CARDINALITY;
        }
        checkInterrupted();
        List<Node> contexts = query.getFrom(graphNode);
        if (query.isDatasetSpecified() && contexts.isEmpty()) {
            return 0;
        }
        var pattern = StoragePatternTranslator.translate(graphNode, contexts, edge, null);
        if (pattern.noMatch()) {
            return 0;
        }
        try {
            return storage.queries().count(pattern.statementPattern());
        } catch (UnsupportedOperationException unavailable) {
            return UNKNOWN_CARDINALITY;
        }
    }

    @Override
    public PredicateStatistics getPredicateStatistics(QueryPlan query, Node graphNode, IRI predicate) {
        if (predicate == null || closed) {
            return null;
        }
        checkInterrupted();
        PredicateStatistics stats = predicateStatsCache.computeIfAbsent(predicate, p -> {
            try {
                var meta = storage.metadata();
                PredicateStatistics resolved = meta == null ? null : meta.getPredicateStatistics(p);
                return resolved != null ? resolved : MISSING_PREDICATE_STATS;
            } catch (StorageException | UnsupportedOperationException | IllegalArgumentException unavailable) {
                return MISSING_PREDICATE_STATS;
            }
        });
        return stats == MISSING_PREDICATE_STATS ? null : stats;
    }

    @Override
    public StorageStatistics getStorageStatistics() {
        if (closed) {
            return null;
        }
        checkInterrupted();
        if (cachedStorageStats == null) {
            try {
                var meta = storage.metadata();
                cachedStorageStats = meta == null ? null : meta.getStatistics();
            } catch (StorageException | UnsupportedOperationException | IllegalArgumentException unavailable) {
                return null;
            }
        }
        return cachedStorageStats;
    }

    @Override
    public Iterable<Edge> getEdges(Node graphNode, List<Node> from, Edge queryEdge, Environment environment) {
        Objects.requireNonNull(queryEdge, "queryEdge");
        if (queryEdge instanceof PropertyPathEdge path) {
            if (pathEvaluatorCache == null) {
                pathEvaluatorCache = new HashMap<>();
            }
            return NativePropertyPathEvaluator.evaluate(this, graphNode, from, path, environment, pathEvaluatorCache);
        }

        StoragePatternTranslator.StorageQueryPattern queryPattern =
                StoragePatternTranslator.translate(graphNode, from, queryEdge, environment);
        if (queryPattern.noMatch()) {
            return List.of();
        }

        StatementPattern pattern = queryPattern.statementPattern();
        // Statements within one explicitly selected RDF graph already form a set.
        boolean deduplicate = graphNode == null && pattern.getContextCount() != 1;

        // Fast path: S+P both bound and no deduplication needed.
        // visitFirst() runs inside the database monitor without creating a per-call
        // PartitionState snapshot copy, avoiding LinkedHashMap allocation + reference
        // counting per lookup. For star-join BGPs this applies to every bound-subject
        // edge and typically reduces the allocation rate by ~4× for queries like LUBM Q04.
        if (!deduplicate && pattern.getSubject() != null && pattern.getPredicate() != null) {
            List<Edge> collected = new ArrayList<>(2);
            try {
                storage.queries().visitFirst(pattern, stmt -> {
                    collected.add(createEdge(stmt));
                    return false; // collect all; S+P bound → at most a handful of results
                });
            } catch (StorageException e) {
                throw new QueryEvaluationException("Edge lookup failed: " + e.getMessage(), e);
            }
            return collected;
        }

        return new EdgeIterable(pattern, deduplicate);
    }

    /**
     * Returns a cached KGRAM {@link Node} for the given RDF value, creating one on first access.
     * Uses identity equality (same object instance) so predicates and other shared canonical
     * terms are looked up without computing their string hash.
     */
    private Node nodeFor(DatatypeValue value) {
        Node cached = nodeCache.get(value);
        if (cached != null) return cached;
        Node node = NodeImpl.forValue(value);
        nodeCache.put(value, node);
        return node;
    }

    /**
     * Creates a {@link StorageManagerEdge} from a statement using the per-query node cache,
     * avoiding redundant {@link NodeImpl#forValue} allocations for repeated RDF values.
     */
    private StorageManagerEdge createEdge(Statement stmt) {
        Node subject = nodeFor(stmt.getSubject());
        Node predicate = nodeFor(stmt.getPredicate());
        Node object = nodeFor(stmt.getObject());
        Node graph = stmt.getContext() == null ? null : nodeFor(stmt.getContext());
        return new StorageManagerEdge(stmt, subject, predicate, object, graph);
    }

    /** Repeatable sequential iterable; each iteration owns one storage snapshot. */
    private final class EdgeIterable implements Iterable<Edge>, AutoCloseable {
        private final StatementPattern pattern;
        private final boolean deduplicate;
        private EdgeCursor cursor;

        private EdgeIterable(StatementPattern pattern, boolean deduplicate) {
            this.pattern = pattern;
            this.deduplicate = deduplicate;
        }

        @Override
        public Iterator<Edge> iterator() {
            close();
            synchronized (cursors) {
                checkInterrupted();
                if (closed) {
                    throw new QueryEvaluationException("QueryPlan producer is closed");
                }
                cursor = new EdgeCursor(storage.queries().find(pattern), deduplicate);
                cursors.add(cursor);
                return cursor;
            }
        }

        @Override
        public void close() {
            if (cursor != null) {
                cursor.close();
                cursor = null;
            }
        }
    }

    private final class EdgeCursor implements Iterator<Edge>, AutoCloseable {
        // volatile: written by close() from the timeout watchdog thread;
        // read by hasNext()/next() from the eval thread without a monitor.
        // Once set to null, the eval thread sees it on its next volatile read
        // and treats the cursor as exhausted — no further statements are consumed.
        private volatile Stream<Statement> stream;
        // statements/next are written and read exclusively from the eval thread
        // (hasNext → next sequence); only stream is shared with the watchdog.
        private Iterator<Statement> statements;
        private final Set<TripleKey> seen;
        private Statement next;

        // Release the owned snapshot before rethrowing a traversal setup failure unchanged.
        @SuppressWarnings("java:S1181")
        private EdgeCursor(Stream<Statement> stream, boolean deduplicate) {
            this.stream = stream;
            try {
                var source = stream.spliterator();
                // Read-version metadata, never a separate live metadata lookup:
                // a writer may change the graph registry while this cursor is open.
                boolean distinct = !deduplicate || source instanceof StatementSpliterator traversal
                        && traversal.hasDistinctTriples();
                this.seen = deduplicate && !distinct ? new HashSet<>() : null;
                statements = Spliterators.iterator(source);
            } catch (RuntimeException | Error failure) {
                closeAfterFailure(stream::close, failure);
                throw failure;
            }
        }

        // hasNext() and next() are only ever called from the single eval thread.
        // They are intentionally not synchronized — the monitor was an unnecessary
        // bottleneck on JDK 23+ where biased locking is gone (every acquire costs a CAS).
        // Thread-safety with the timeout watchdog is achieved via the volatile 'stream'
        // field: once close() nulls it out, the volatile read here returns null and we
        // stop immediately. The local capture of 'statements' is safe because it is only
        // written during construction (eval thread) and during close() — if close() fires
        // mid-iteration the volatile stream read on the next hasNext() call catches it.
        @Override
        @SuppressWarnings("java:S1181")
        public boolean hasNext() {
            if (stream == null) {   // volatile read — sees watchdog close()
                return false;
            }
            try {
                checkInterrupted();
                if (next != null) {
                    return true;
                }
                Iterator<Statement> stmts = statements; // local — avoids field re-reads
                while (stmts != null && stmts.hasNext()) {
                    Statement candidate = stmts.next();
                    // The merged default graph must match each RDF triple once.
                    if (seen == null || seen.add(new TripleKey(candidate.getSubject(),
                            candidate.getPredicate(), candidate.getObject()))) {
                        next = candidate;
                        return true;
                    }
                }
                close();
                return false;
            } catch (RuntimeException | Error failure) {
                closeAfterFailure(this::close, failure);
                throw failure;
            }
        }

        // Edge adaptation failure must also release the snapshot before propagation.
        // Callers must invoke hasNext() before next() per Iterator contract; we trust that.
        @Override
        @SuppressWarnings("java:S1181")
        public Edge next() {
            if (next == null) {
                throw new NoSuchElementException();
            }
            Statement statement = next;
            next = null;
            try {
                return createEdge(statement);
            } catch (RuntimeException | Error failure) {
                closeAfterFailure(this::close, failure);
                throw failure;
            }
        }

        @Override
        public synchronized void close() {
            Stream<Statement> current = stream;
            stream = null;      // volatile write — immediately visible to eval thread
            statements = null;
            next = null;
            if (seen != null) {
                seen.clear();
            }
            if (current != null) {
                try {
                    current.close();
                } finally {
                    synchronized (cursors) {
                        cursors.remove(this);
                    }
                }
            }
        }
    }

    /** Preserves the original traversal failure when a close callback also fails. */
    @SuppressWarnings("java:S1181") // Fatal failures retain their identity after resource cleanup.
    private static void closeAfterFailure(Runnable release, Throwable failure) {
        try {
            release.run();
        } catch (RuntimeException | Error cleanup) {
            if (cleanup != failure) failure.addSuppressed(cleanup);
        }
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new QueryEvaluationException("QueryPlan evaluation was interrupted");
        }
    }

    @Override
    public boolean evaluatesBGPWithEdges() {
        return true;
    }

    /**
     * Returns {@code true} when this producer is wrapped by a diagnostic observer that records
     * individual edge accesses. When {@code true}, the {@link fr.inria.corese.core.next.query.impl.engine.eval.Eval}
     * engine must run the full {@code existsEval} path so the observer can see auxiliary patterns —
     * the fast-path {@code collectBGPSharedValues} bypasses edge-level instrumentation.
     */
    public boolean hasDiagnostics() {
        return false;
    }

    @Override
    public void closeEdges(Iterable<Edge> edges) {
        if (edges instanceof StorageManagerProducer.EdgeIterable iterable) {
            iterable.close();
        }
    }

    /** Closes remaining cursors on completion, failure or cancellation. */
    private void closeCursors(boolean terminal) {
        List<EdgeCursor> pending;
        synchronized (cursors) {
            closed |= terminal;
            pending = new ArrayList<>(cursors);
            cursors.clear();
        }
        // Never acquire a cursor monitor while holding the registry monitor:
        // timeout cancellation may run concurrently with cursor traversal.
        RuntimeException failure = null;
        for (EdgeCursor cursor : pending) {
            try {
                cursor.close();
            } catch (RuntimeException exception) {
                if (failure == null) failure = exception;
                else failure.addSuppressed(exception);
            }
        }
        if (failure != null) throw failure;
    }

    @Override
    public void close() {
        closeCursors(true);
    }

    /**
     * Like but tolerates simple FILTER nodes (skips them)
     * so the caller can evaluate them separately via a filter callback.
     *
     * <p>Returns {@code false} for FILTER nodes that contain EXISTS or NOT EXISTS
     * sub-expressions, because those require a full query evaluation context (Eval instance
     * and WHERE-clause compiler) that is not available inside the storage iterator used by
     * {@link #tryBGPExists} and {@link #collectBGPSharedValues}. Callers that receive
     * {@code false} must fall back to the full evaluation path.</p>
     */
    private static boolean collectEdgesOnlyInto(Exp pattern, List<Exp> result) {
        if (pattern.isEdge()) {
            if (pattern.getEdge() instanceof PropertyPathEdge) return false;
            result.add(pattern);
            return true;
        }
        if (pattern.isFilter()) {
            // EXISTS / NOT EXISTS filters cannot be evaluated inside the storage iterator:
            // they require an active Eval context (Eval instance + WHERE compiler) that is
            // only available during a full SPARQL evaluation pass.
            Filter f = pattern.getFilter();
            if (f != null && f.isRecExist()) {
                return false;
            }
            return true; // simple filters handled by the caller's filterCallback
        }
        if (pattern.isBGP() || pattern.isBGPAnd()) {
            for (int i = 0; i < pattern.size(); i++) {
                if (!collectEdgesOnlyInto(pattern.get(i), result)) return false;
            }
            return true;
        }
        return false; // OPTIONAL, UNION, etc. — not eligible
    }

    @Override
    public Boolean tryBGPExists(Node graphNode, List<Node> from, Exp pattern, Environment env,
            Predicate<Environment> filterCallback) {
        List<Exp> edgeExps = new ArrayList<>();
        if (!collectEdgesOnlyInto(pattern, edgeExps)) {
            return null; // non-BGP/non-simple pattern — fall back to full Eval
        }
        checkInterrupted();
        StorageBindingSet bindings = new StorageBindingSet();
        // ONE environment wrapping the shared bindings; reused across all recursion levels
        // to avoid per-call allocation — safe because all levels share the same mutable bindings.
        StorageBindingEnvironment joinEnv = new StorageBindingEnvironment(env, bindings);
        return checkEdgesExist(graphNode, from, edgeExps, 0, joinEnv, bindings, filterCallback);
    }

    private boolean checkEdgesExist(Node graphNode, List<Node> from, List<Exp> edges,
                                     int idx, StorageBindingEnvironment env,
                                     StorageBindingSet bindings,
                                     Predicate<Environment> filterCallback) {
        if (idx >= edges.size()) {
            if (filterCallback == null) return true;
            return filterCallback.test(env);
        }
        Edge queryEdge = edges.get(idx).getEdge();
        // env already wraps bindings — no new allocation needed.
        StoragePatternTranslator.StorageQueryPattern qPattern =
                StoragePatternTranslator.translate(graphNode, from, queryEdge, env);
        if (qPattern.noMatch()) {
            return false;
        }
        checkInterrupted();
        final int savedSize = bindings.size();
        final int nextIdx = idx + 1;
        try {
            return storage.queries().visitFirst(qPattern.statementPattern(), stmt -> {
                bindings.truncate(savedSize);
                if (!bindings.bind(queryEdge.getNode(0), nodeFor(stmt.getSubject()))
                        || !bindings.bind(queryEdge.getNode(1), nodeFor(stmt.getObject()))) {
                    return false; // binding conflict with previously bound variable — try next match
                }
                return checkEdgesExist(graphNode, from, edges, nextIdx, env, bindings, filterCallback);
            });
        } catch (StorageException e) {
            return false;
        } finally {
            bindings.truncate(savedSize);
        }
    }

    /**
     * Collects all values the shared variable takes when {@code pattern} is satisfied
     * independently (no outer bindings). Uses lock-held traversal via
     * {@link fr.inria.corese.core.next.storage.api.operations.QueryOperations#visitFirst visitFirst}
     * to avoid creating any {@link fr.inria.corese.core.next.query.impl.engine.solution.Mapping}
     * objects — the key difference from {@code evalIndependent}.
     *
     * <p>Visiting all satisfying assignments is achieved by always returning {@code false}
     * from the {@code visitFirst} predicate: {@code anyMatch} then exhausts the stream.</p>
     *
     * @param graphNode     graph context, or {@code null} for the default graph
     * @param from          dataset from clause
     * @param pattern       right-side pattern (pure BGP with optional FILTERs)
     * @param sharedVarLabel label of the shared variable (with {@code ?} prefix)
     * @param collector     destination set for collected values
     * @param filterCallback optional post-match filter, or {@code null}
     * @return {@code true} if the pattern was eligible for this fast path;
     *         {@code false} means the caller must fall back to full evaluation
     */
    public boolean collectBGPSharedValues(
            Node graphNode, List<Node> from, Exp pattern, QueryPlan query, String sharedVarLabel,
            Set<Node> collector,
            Predicate<Environment> filterCallback) {
        List<Exp> edgeExps = new ArrayList<>();
        if (!collectEdgesOnlyInto(pattern, edgeExps)) {
            return false;
        }
        checkInterrupted();
        StorageBindingSet bindings = new StorageBindingSet();
        // ONE environment wrapping the shared bindings; reused across all recursion levels
        // to avoid per-call allocation — safe because all levels share the same mutable bindings.
        StorageBindingEnvironment env = new StorageBindingEnvironment(query, bindings);

        gatherEdgeValues(graphNode, from, edgeExps, 0, bindings, env, sharedVarLabel, collector, filterCallback);
        return true;
    }

    private void gatherEdgeValues(
            Node graphNode, List<Node> from, List<Exp> edges,
            int idx, StorageBindingSet bindings,
            StorageBindingEnvironment env,
            String sharedVarLabel, Set<Node> collector,
            Predicate<Environment> filterCallback) {
        if (idx >= edges.size()) {
            if (filterCallback != null && !filterCallback.test(env)) return;
            Node val = bindings.getByLabel(sharedVarLabel);
            if (val != null) collector.add(val);
            return;
        }
        // Early-exit: if the shared variable is already in the exclusion set, skip remaining
        // join levels and filter evaluation. Avoids redundant SPO lookups and BigDecimal parsing
        // for products that a previous offer has already excluded.
        if (idx > 0) {
            Node alreadyExcluded = bindings.getByLabel(sharedVarLabel);
            if (alreadyExcluded != null && collector.contains(alreadyExcluded)) return;
        }
        Edge queryEdge = edges.get(idx).getEdge();
        // env already wraps bindings — no new allocation needed.
        StoragePatternTranslator.StorageQueryPattern qPattern =
                StoragePatternTranslator.translate(graphNode, from, queryEdge, env);
        if (qPattern.noMatch()) {
            return;
        }
        checkInterrupted();
        final int savedSize = bindings.size();
        final int nextIdx = idx + 1;
        try {
            storage.queries().visitFirst(qPattern.statementPattern(), stmt -> {
                bindings.truncate(savedSize);
                if (!bindings.bind(queryEdge.getNode(0), nodeFor(stmt.getSubject()))
                        || !bindings.bind(queryEdge.getNode(1), nodeFor(stmt.getObject()))) {
                    return false; // binding conflict — try next statement
                }
                gatherEdgeValues(graphNode, from, edges, nextIdx, bindings, env, sharedVarLabel, collector, filterCallback);
                return false; // never stop early — visit all satisfying assignments
            });
        } catch (StorageException e) {
            // partial results are acceptable for anti-join
        } finally {
            bindings.truncate(savedSize);
        }
    }

    /**
     * Returns {@code true} if {@code pattern} is a pure BGP (no OPTIONAL/UNION/FILTER sub-trees)
     * eligible for streaming via {@link #forEachBGPSolution}. Use this to pre-check eligibility
     * before entering a streaming loop so the loop can safely be bypassed on ineligibility.
     *
     * <p><strong>Note:</strong> this uses {@link #collectEdgesOnlyInto} which silently skips
     * FILTER nodes; it is intended for use with {@link #collectBGPSharedValues} which passes a
     * separate filter callback. For {@link #forEachBGPSolution}, which has no filter callback
     * and cannot evaluate inline filters, use {@link #isEligibleForPureBGPStreaming} instead.</p>
     *
     * @param pattern pattern to test
     * @return {@code true} when streaming is possible; {@code false} otherwise
     */
    public boolean isEligibleForBGPStreaming(Exp pattern) {
        return collectEdgesOnlyInto(pattern, new ArrayList<>());
    }

    /**
     * Returns {@code true} if {@code pattern} is a <em>filter-free</em> pure BGP eligible for
     * {@link #forEachBGPSolution}. Unlike {@link #isEligibleForBGPStreaming}, this rejects
     * patterns that contain inline FILTER expressions — those cannot be evaluated by
     * {@code forEachBGPSolution} (which has no filter callback) and must fall back to
     * the general {@code subEval} path.
     *
     * @param pattern pattern to test
     * @return {@code true} when streaming via {@code forEachBGPSolution} is safe; {@code false} otherwise
     */
    public boolean isEligibleForPureBGPStreaming(Exp pattern) {
        return collectEdgesNoFilterInto(pattern, new ArrayList<>());
    }

    /**
     * Like {@link #collectEdgesOnlyInto} but rejects patterns that contain FILTER nodes.
     * Used to guard {@link #forEachBGPSolution} calls, which have no inline filter evaluation.
     */
    private static boolean collectEdgesNoFilterInto(Exp pattern, List<Exp> result) {
        if (pattern.isEdge()) {
            if (pattern.getEdge() instanceof PropertyPathEdge) return false;
            result.add(pattern);
            return true;
        }
        if (pattern.isFilter()) {
            return false; // no filter callback available — must use subEval
        }
        if (pattern.isBGP() || pattern.isBGPAnd()) {
            for (int i = 0; i < pattern.size(); i++) {
                if (!collectEdgesNoFilterInto(pattern.get(i), result)) return false;
            }
            return true;
        }
        return false;
    }

    /**
     * Streams BGP solutions for the left side of a MINUS pattern without materializing
     * {@link fr.inria.corese.core.next.query.impl.engine.solution.Mapping} objects into a
     * {@link fr.inria.corese.core.next.query.impl.engine.solution.Mappings} collection first.
     *
     * <p>Uses lock-held traversal via
     * {@link fr.inria.corese.core.next.storage.api.operations.QueryOperations#visitFirst visitFirst}
     * to avoid per-call snapshot copies. The consumer receives each solution as a
     * {@link fr.inria.corese.core.next.query.impl.engine.solution.Mapping} and returns
     * {@code true} to stop iteration early (e.g. backtrack signal from the evaluator).</p>
     *
     * @param graphNode graph context, or {@code null} for the default graph
     * @param from      dataset from clause
     * @param pattern   left-side pattern (pure BGP; OPTIONAL/UNION/FILTER makes this return {@code false})
     * @param consumer  called for each solution; return {@code true} to stop iteration early
     * @return {@code true} if the pattern was eligible for streaming;
     *         {@code false} means the caller must fall back to full sub-evaluation
     */
    public boolean forEachBGPSolution(Node graphNode, List<Node> from, Exp pattern,
            QueryPlan query,
            Predicate<Mapping> consumer) {
        List<Exp> edgeExps = new ArrayList<>();
        if (!collectEdgesOnlyInto(pattern, edgeExps)) {
            return false;
        }
        checkInterrupted();
        StorageBindingSet bindings = new StorageBindingSet();
        StorageBindingEnvironment env = new StorageBindingEnvironment(query, bindings);
        iterateBGPSolutions(graphNode, from, edgeExps, 0, bindings, env,
                sbs -> consumer.test(sbs.toMapping()));
        return true;
    }

    /**
     * Streams BGP solutions for a pattern with variables pre-bound from an existing
     * {@link fr.inria.corese.core.next.query.impl.engine.solution.Mapping}.
     *
     * <p>Pre-binding causes the first triple pattern that references a shared variable (e.g.
     * {@code ?person}) to receive the already-known IRI as a fixed subject/object in the storage
     * lookup, turning a full scan into an O(1) index probe. The {@link
     * fr.inria.corese.core.next.query.impl.engine.solution.Mapping} delivered to the consumer
     * contains <em>all</em> bindings — both the pre-bound ones and the new ones from the pattern —
     * so the caller can push it directly into
     * {@link fr.inria.corese.core.next.query.impl.engine.solution.Memory} without pushing the
     * outer {@code prebound} Mapping first.</p>
     *
     * @param graphNode graph context, or {@code null} for the default graph
     * @param from      dataset from clause
     * @param pattern   pattern to stream (pure BGP; OPTIONAL/UNION makes this return {@code false})
     * @param prebound  Mapping whose variable bindings are injected as initial constraints,
     *                  or {@code null} for no initial bindings (equivalent to the other overload)
     * @param consumer  called for each solution; return {@code true} to stop iteration early
     * @return {@code true} if the pattern was eligible for streaming;
     *         {@code false} means the caller must fall back to full sub-evaluation
     */
    public boolean forEachBGPSolution(Node graphNode, List<Node> from, Exp pattern,
            QueryPlan query,
            Mapping prebound,
            Predicate<Mapping> consumer) {
        List<Exp> edgeExps = new ArrayList<>();
        if (!collectEdgesOnlyInto(pattern, edgeExps)) {
            return false;
        }
        checkInterrupted();
        StorageBindingSet bindings = new StorageBindingSet();
        if (prebound != null) {
            for (Node qn : prebound.getQueryNodes()) {
                if (qn != null && qn.isVariable()) {
                    Node tn = prebound.getNodeValue(qn.getLabel());
                    if (tn != null) {
                        bindings.bind(qn, tn);
                    }
                }
            }
        }
        StorageBindingEnvironment env = new StorageBindingEnvironment(query, bindings);
        iterateBGPSolutions(graphNode, from, edgeExps, 0, bindings, env,
                sbs -> consumer.test(sbs.toMapping()));
        return true;
    }

    /**
     * Streams BGP solutions with variables pre-bound via an arbitrary lookup function.
     *
     * <p>Useful when bindings live in a {@link fr.inria.corese.core.next.query.impl.engine.solution.Memory}
     * rather than in a {@link fr.inria.corese.core.next.query.impl.engine.solution.Mapping}.
     * Pass {@code Memory::getNode} as {@code varLookup} to exploit storage index locality
     * for currently-bound variables (e.g. {@code ?student} bound in a surrounding GRAPH clause).</p>
     *
     * @param varLookup maps variable label → currently-bound target node, or {@code null} for no prebind
     * @param consumer  called for each solution; return {@code true} to stop iteration early
     * @return {@code true} if the pattern was eligible for streaming;
     *         {@code false} means the caller must fall back to full sub-evaluation
     */
    public boolean forEachBGPSolution(Node graphNode, List<Node> from, Exp pattern,
            QueryPlan query,
            Function<String, Node> varLookup,
            Predicate<Mapping> consumer) {
        List<Exp> edgeExps = new ArrayList<>();
        if (!collectEdgesOnlyInto(pattern, edgeExps)) {
            return false;
        }
        checkInterrupted();
        StorageBindingSet bindings = new StorageBindingSet();
        if (varLookup != null) {
            for (Exp edgeExp : edgeExps) {
                prebindEdge(edgeExp.getEdge(), varLookup, bindings);
            }
        }
        StorageBindingEnvironment env = new StorageBindingEnvironment(query, bindings);
        iterateBGPSolutions(graphNode, from, edgeExps, 0, bindings, env,
                sbs -> consumer.test(sbs.toMapping()));
        return true;
    }

    /**
     * Reusable context for BGP iteration over a fixed pattern in a tight loop.
     *
     * <p>Callers (e.g. EvalOptional inner lookups in FP-3/FP-4) that call
     * {@link #forEachBGPSolution} repeatedly over the <em>same</em> pattern with different
     * pre-bound values can create one {@code BGPIterationContext} before the loop — avoiding
     * repeated {@code ArrayList} allocation and {@code Exp}-tree traversal — then pass it to
     * {@link #forEachBGPSolution(Node, List, BGPIterationContext, Mapping,
     * java.util.function.Predicate)}.</p>
     *
     * <p>Instances are <em>not</em> thread-safe and must not be shared across concurrent
     * evaluation frames.</p>
     */
    public static final class BGPIterationContext {
        public final List<Exp> edges;
        final StorageBindingSet bindings;
        final StorageBindingEnvironment env;

        BGPIterationContext(List<Exp> edges, QueryPlan query) {
            this.edges = edges;
            this.bindings = new StorageBindingSet();
            this.env = new StorageBindingEnvironment(query, this.bindings);
        }
    }

    /**
     * Creates a reusable {@link BGPIterationContext} for the given pattern.
     *
     * @return a context for use with
     *         {@link #forEachBGPSolution(Node, List, BGPIterationContext, Mapping,
     *         java.util.function.Predicate)},
     *         or {@code null} if {@code pattern} is not a pure BGP
     */
    public BGPIterationContext createBGPContext(Exp pattern, QueryPlan query) {
        List<Exp> edges = new ArrayList<>();
        return collectEdgesOnlyInto(pattern, edges) ? new BGPIterationContext(edges, query) : null;
    }

    /**
     * Like {@link #forEachBGPSolution(Node, List, Exp, QueryPlan, Mapping,
     * java.util.function.Predicate)} but reuses the edge list and binding objects inside
     * {@code ctx}, avoiding per-call {@code ArrayList}, {@code StorageBindingSet}, and
     * {@code StorageBindingEnvironment} allocation.
     *
     * @param ctx      context from {@link #createBGPContext} — reset and mutated on each call
     * @param prebound initial bindings from a prior left-side solution, or {@code null}
     * @param consumer called for each solution; return {@code true} to stop early
     */
    public void forEachBGPSolution(Node graphNode, List<Node> from,
            BGPIterationContext ctx,
            Mapping prebound,
            Predicate<Mapping> consumer) {
        ctx.bindings.reset();
        if (prebound != null) {
            for (Node qn : prebound.getQueryNodes()) {
                if (qn != null && qn.isVariable()) {
                    Node tn = prebound.getNodeValue(qn.getLabel());
                    if (tn != null) {
                        ctx.bindings.bind(qn, tn);
                    }
                }
            }
        }
        checkInterrupted();
        iterateBGPSolutions(graphNode, from, ctx.edges, 0, ctx.bindings, ctx.env,
                sbs -> consumer.test(sbs.toMapping()));
    }

    /**
     * Like {@link #forEachBGPSolution(Node, List, BGPIterationContext, Mapping, Predicate)}
     * but reads pre-bound values from a variable-lookup function (e.g. {@code Memory::getNode})
     * rather than from a {@link Mapping}.  Useful when the caller has already-bound variables
     * in a {@link fr.inria.corese.core.next.query.impl.engine.solution.Memory} environment
     * rather than a materialised mapping.
     *
     * @param ctx       context from {@link #createBGPContext} — reset and mutated on each call
     * @param varLookup maps variable label → currently-bound node, or {@code null} for no prebind
     * @param consumer  called for each solution; return {@code true} to stop early
     */
    public void forEachBGPSolution(Node graphNode, List<Node> from,
            BGPIterationContext ctx,
            Function<String, Node> varLookup,
            Predicate<Mapping> consumer) {
        ctx.bindings.reset();
        if (varLookup != null) {
            for (Exp edgeExp : ctx.edges) {
                prebindEdge(edgeExp.getEdge(), varLookup, ctx.bindings);
            }
        }
        checkInterrupted();
        iterateBGPSolutions(graphNode, from, ctx.edges, 0, ctx.bindings, ctx.env,
                sbs -> consumer.test(sbs.toMapping()));
    }

    /**
     * Streams BGP solutions directly into {@code memory} without allocating intermediate
     * {@link fr.inria.corese.core.next.query.impl.engine.solution.Mapping} objects.
     *
     * <p>For each complete solution, the bindings from {@link StorageBindingSet} are pushed
     * directly into {@code memory} at index {@code stackLevel}, the {@code onSolution}
     * callback is invoked, then all bindings are removed.  This avoids the per-row
     * {@link fr.inria.corese.core.next.query.impl.engine.solution.Mapping#create} allocation
     * that the standard {@link #forEachBGPSolution} overloads incur via
     * {@link StorageBindingSet#toMapping}.</p>
     *
     * <p>Callers must ensure that the BGP variables in {@code pattern} are unbound in
     * {@code memory} on entry (or that any pre-existing binding is consistent).
     * The pattern must be filter-free (use {@link #isEligibleForPureBGPStreaming} to check).</p>
     *
     * @param memory     Memory to bind into; variables must be free on entry
     * @param stackLevel stack index {@code n} forwarded to {@link Memory#push(Node, Node, int)}
     * @param onSolution called per solution; return {@code true} to stop early
     * @return {@code true} if the pattern was eligible for streaming
     */
    public boolean forEachBGPSolutionIntoMemory(Node graphNode, List<Node> from,
            Exp pattern, QueryPlan query,
            Memory memory, int stackLevel,
            BooleanSupplier onSolution) {
        List<Exp> edgeExps = new ArrayList<>();
        if (!collectEdgesNoFilterInto(pattern, edgeExps)) return false;
        checkInterrupted();
        StorageBindingSet bindings = new StorageBindingSet();
        StorageBindingEnvironment env = new StorageBindingEnvironment(query, bindings);
        iterateBGPSolutions(graphNode, from, edgeExps, 0, bindings, env, sbs -> {
            if (bindSBSIntoMemory(sbs, memory, stackLevel)) {
                boolean stop = onSolution.getAsBoolean();
                unbindSBSFromMemory(sbs, memory);
                return stop;
            }
            return false;
        });
        return true;
    }

    /**
     * Like {@link #forEachBGPSolutionIntoMemory(Node, List, Exp, QueryPlan, Memory, int, BooleanSupplier)}
     * but uses an already-populated {@link Memory} as the outer lookup environment.
     *
     * <p>Variables currently bound in {@code outerMemory} (e.g. from a left-side mapping pushed
     * at the same stack level) are visible to the storage pattern translator, turning shared variables
     * into concrete index probes. New bindings produced by the BGP are pushed into the same
     * {@code outerMemory} at {@code stackLevel}.</p>
     *
     * <p>Used by {@link fr.inria.corese.core.next.query.impl.engine.eval.EvalOptional} to stream
     * OPTIONAL right-side results directly into Memory without materialising a separate right-side
     * {@link Mappings} collection or allocating {@link Mapping#merge} objects.</p>
     *
     * @param outerMemory memory serving as both the outer variable lookup and the destination for new bindings
     * @param stackLevel  stack index forwarded to {@link Memory#push(Node, Node, int)}
     * @param onSolution  called per complete solution; return {@code true} to stop early
     * @return {@code true} if the pattern was eligible for streaming
     */
    public boolean forEachBGPSolutionIntoMemory(Node graphNode, List<Node> from,
            Exp pattern, Memory outerMemory, int stackLevel,
            BooleanSupplier onSolution) {
        List<Exp> edgeExps = new ArrayList<>();
        if (!collectEdgesNoFilterInto(pattern, edgeExps)) return false;
        checkInterrupted();
        StorageBindingSet bindings = new StorageBindingSet();
        StorageBindingEnvironment env = new StorageBindingEnvironment(outerMemory, bindings);
        iterateBGPSolutions(graphNode, from, edgeExps, 0, bindings, env, sbs -> {
            if (bindSBSIntoMemory(sbs, outerMemory, stackLevel)) {
                boolean earlyStop = onSolution.getAsBoolean();
                unbindSBSFromMemory(sbs, outerMemory);
                return earlyStop;
            }
            return false;
        });
        return true;
    }

    /**
     * Like {@link #forEachBGPSolutionIntoMemory(Node, List, Exp, QueryPlan, Memory, int, BooleanSupplier)}
     * but reuses the edge list from {@code ctx} to avoid per-call {@link java.util.ArrayList} allocation.
     * The context's binding set is reset before each call.
     *
     * @param ctx        reusable iteration context from {@link #createBGPContext}
     * @param memory     Memory to push bindings into
     * @param stackLevel stack index forwarded to {@link Memory#push(fr.inria.corese.core.next.query.impl.engine.model.Node, fr.inria.corese.core.next.query.impl.engine.model.Node, int)}
     * @param onSolution called per complete solution; return {@code true} to stop early
     */
    public void forEachBGPSolutionIntoMemory(Node graphNode, List<Node> from,
            BGPIterationContext ctx,
            Memory memory, int stackLevel,
            BooleanSupplier onSolution) {
        ctx.bindings.reset();
        checkInterrupted();
        iterateBGPSolutions(graphNode, from, ctx.edges, 0, ctx.bindings, ctx.env, sbs -> {
            if (bindSBSIntoMemory(sbs, memory, stackLevel)) {
                boolean earlyStop = onSolution.getAsBoolean();
                unbindSBSFromMemory(sbs, memory);
                return earlyStop;
            }
            return false;
        });
    }

    /**
     * Like {@link #forEachBGPSolutionIntoMemory(Node, List, BGPIterationContext, Memory, int, BooleanSupplier)}
     * but pre-binds variables from {@code outerMemory} before iterating — turning shared join
     * variables (e.g. {@code ?student} bound in an outer GRAPH clause) into concrete index probes
     * rather than full scans, and pushing new bindings directly into {@code outerMemory} without
     * allocating intermediate {@link Mapping} objects.
     *
     * <p>Equivalent to
     * {@link #forEachBGPSolution(Node, List, BGPIterationContext, java.util.function.Function, java.util.function.Predicate)}
     * followed by {@code env.push(m2, stackLevel)} / {@code env.pop(m2)}, but without the
     * per-solution {@link StorageBindingSet#toMapping()} allocation.</p>
     *
     * @param ctx         reusable iteration context from {@link #createBGPContext}
     * @param outerMemory memory serving as both the variable-lookup source and the destination
     * @param stackLevel  stack index forwarded to {@link Memory#push(Node, Node, int)}
     * @param onSolution  called per complete solution; return {@code true} to stop early
     */
    public void forEachBGPSolutionIntoMemoryWithPrebind(Node graphNode, List<Node> from,
            BGPIterationContext ctx,
            Memory outerMemory, int stackLevel,
            BooleanSupplier onSolution) {
        ctx.bindings.reset();
        for (Exp edgeExp : ctx.edges) {
            prebindEdge(edgeExp.getEdge(), outerMemory::getNode, ctx.bindings);
        }
        checkInterrupted();
        iterateBGPSolutions(graphNode, from, ctx.edges, 0, ctx.bindings, ctx.env, sbs -> {
            if (bindSBSIntoMemory(sbs, outerMemory, stackLevel)) {
                boolean earlyStop = onSolution.getAsBoolean();
                unbindSBSFromMemory(sbs, outerMemory);
                return earlyStop;
            }
            return false;
        });
    }

    private static boolean bindSBSIntoMemory(StorageBindingSet sbs, Memory memory, int stackLevel) {
        int bound = 0;
        for (int i = 0; i < sbs.size(); i++) {
            if (!memory.push(sbs.getQueryNode(i), sbs.getTargetNode(i), stackLevel)) {
                for (int j = 0; j < bound; j++) {
                    memory.pop(sbs.getQueryNode(j));
                }
                return false;
            }
            bound++;
        }
        return true;
    }

    private static void unbindSBSFromMemory(StorageBindingSet sbs, Memory memory) {
        for (int i = 0; i < sbs.size(); i++) {
            memory.pop(sbs.getQueryNode(i));
        }
    }

    private static void prebindEdge(Edge edge,
            Function<String, Node> lookup, StorageBindingSet bindings) {
        prebindNode(edge.getNode(0), lookup, bindings);                              // subject
        prebindNode(StoragePatternTranslator.predicateQueryNode(edge), lookup, bindings); // predicate
        prebindNode(edge.getNode(1), lookup, bindings);                              // object
    }

    private static void prebindNode(Node qn,
            Function<String, Node> lookup, StorageBindingSet bindings) {
        if (qn != null && qn.isVariable()) {
            Node tn = lookup.apply(qn.getLabel());
            if (tn != null) {
                bindings.bind(qn, tn);
            }
        }
    }

    /**
     * Recursive BGP traversal for {@link #forEachBGPSolution}. Returns {@code true} when the
     * consumer signals early stop.
     *
     * <p>Two storage access strategies are selected based on how many terms are concrete:</p>
     * <ol>
     *   <li><b>FP-C (contains)</b>: S+P+O all concrete → boolean existence check,
     *       no stream and no snapshot copy.</li>
     *   <li><b>General (find)</b>: at least one wildcard → stream iteration; the monitor is
     *       released immediately after the snapshot copy so GC can run freely between rows.</li>
     * </ol>
     */
    private boolean iterateBGPSolutions(Node graphNode, List<Node> from, List<Exp> edges,
            int idx, StorageBindingSet bindings, StorageBindingEnvironment env,
            Predicate<StorageBindingSet> consumer) {
        if (idx >= edges.size()) {
            return consumer.test(bindings);
        }
        Edge queryEdge = edges.get(idx).getEdge();
        StoragePatternTranslator.StorageQueryPattern qPattern =
                StoragePatternTranslator.translate(graphNode, from, queryEdge, env);
        if (qPattern.noMatch()) {
            return false;
        }
        checkInterrupted();
        final int nextIdx = idx + 1;
        StatementPattern sp = qPattern.statementPattern();

        // FP-C: all three terms concrete → existence check, no stream allocation.
        // No new bindings needed: all were already bound in env (hence no wildcards).
        if (sp.getSubject() != null && sp.getPredicate() != null && sp.getObject() != null) {
            try {
                return storage.queries().contains(sp)
                        && iterateBGPSolutions(graphNode, from, edges, nextIdx, bindings, env, consumer);
            } catch (StorageException e) {
                return false;
            }
        }

        Node predicateVarNode = StoragePatternTranslator.predicateQueryNode(queryEdge);
        final int savedSize = bindings.size();

        // FP-V: S+P both concrete → collect matching nodes while briefly holding the monitor
        // (just nodeFor() calls, no consumer invocation), then invoke consumer outside the lock
        // so GC safepoints are not suppressed during recursive descent or the solution callback.
        // Applies to ALL edges (last and intermediate) with S+P bound: for a given (subject, predicate)
        // pair the result set is typically 1-3 objects so the Node[][] stays tiny.
        // Previously restricted to the last edge (nextIdx >= edges.size()) but intermediate S+P-bound
        // edges are equally safe — the recursive consumer is not user code and holds no external locks.
        if (sp.getSubject() != null && sp.getPredicate() != null) {
            Node[][] collected = new Node[8][];
            int[] cnt = {0};
            boolean[] overflow = {false};
            try {
                storage.queries().visitFirst(sp, stmt -> {
                    if (cnt[0] < collected.length) {
                        collected[cnt[0]++] = new Node[]{
                            nodeFor(stmt.getSubject()),
                            nodeFor(stmt.getPredicate()),
                            nodeFor(stmt.getObject())
                        };
                        return false;
                    }
                    overflow[0] = true;
                    return true; // buffer full — stop early, fall through to general path
                });
            } catch (StorageException e) {
                throw new QueryEvaluationException("BGP streaming failed: " + e.getMessage(), e);
            }
            if (!overflow[0]) {
                // Monitor released — consumer runs GC-safely outside the lock.
                try {
                    for (int i = 0; i < cnt[0]; i++) {
                        checkInterrupted();
                        bindings.truncate(savedSize);
                        Node[] t = collected[i];
                        if (bindings.bind(queryEdge.getNode(0), t[0])
                                && bindings.bind(predicateVarNode, t[1])
                                && bindings.bind(queryEdge.getNode(1), t[2])
                                && (nextIdx >= edges.size()
                                        ? consumer.test(bindings)
                                        : iterateBGPSolutions(graphNode, from, edges, nextIdx, bindings, env, consumer))) {
                            return true;
                        }
                    }
                } finally {
                    bindings.truncate(savedSize);
                }
                return false;
            }
            // Overflow: S+P maps to >8 objects — fall through to general stream path for correctness.
        }

        // FP-V-PO: P+O both concrete, S unbound → collect matching subjects while briefly holding
        // the monitor, then recurse outside the lock.  Reaching here implies S is null (otherwise
        // FP-C or FP-V would have fired).  Result sets for a given (predicate, object) pair on
        // inner BGP edges are typically tiny (1-3 subjects); if the buffer overflows we fall
        // through to the general path so correctness is never compromised.
        if (sp.getPredicate() != null && sp.getObject() != null) {
            Node[][] collected = new Node[8][];
            int[] cnt = {0};
            boolean[] overflow = {false};
            try {
                storage.queries().visitFirst(sp, stmt -> {
                    if (cnt[0] < collected.length) {
                        collected[cnt[0]++] = new Node[]{
                            nodeFor(stmt.getSubject()),
                            nodeFor(stmt.getPredicate()),
                            nodeFor(stmt.getObject())
                        };
                        return false;
                    }
                    overflow[0] = true;
                    return true; // buffer full — stop early, fall through to general path
                });
            } catch (StorageException e) {
                throw new QueryEvaluationException("BGP streaming failed: " + e.getMessage(), e);
            }
            if (!overflow[0]) {
                try {
                    for (int i = 0; i < cnt[0]; i++) {
                        checkInterrupted();
                        bindings.truncate(savedSize);
                        Node[] t = collected[i];
                        if (bindings.bind(queryEdge.getNode(0), t[0])
                                && bindings.bind(predicateVarNode, t[1])
                                && bindings.bind(queryEdge.getNode(1), t[2])
                                && (nextIdx >= edges.size()
                                        ? consumer.test(bindings)
                                        : iterateBGPSolutions(graphNode, from, edges, nextIdx, bindings, env, consumer))) {
                            return true;
                        }
                    }
                } finally {
                    bindings.truncate(savedSize);
                }
                return false;
            }
            // Overflow: fall through to general path
        }

        // General path: stream scan; monitor released after snapshot copy.
        // FP-last: when this is the last BGP edge the recursive call collapses to consumer.test()
        // which is a fast in-memory callback. visitFirst avoids Stream/snapshot-copy overhead at
        // the cost of holding the monitor briefly — safe because the callback does no I/O or lock.
        if (nextIdx >= edges.size()) {
            boolean[] earlyStop = {false};
            try {
                storage.queries().visitFirst(sp, stmt -> {
                    bindings.truncate(savedSize);
                    if (bindings.bind(queryEdge.getNode(0), nodeFor(stmt.getSubject()))
                            && bindings.bind(predicateVarNode, nodeFor(stmt.getPredicate()))
                            && bindings.bind(queryEdge.getNode(1), nodeFor(stmt.getObject()))
                            && consumer.test(bindings)) {
                        earlyStop[0] = true;
                        return true; // stop visitFirst
                    }
                    return false;
                });
            } catch (StorageException e) {
                throw new QueryEvaluationException("BGP streaming failed: " + e.getMessage(), e);
            } finally {
                bindings.truncate(savedSize);
            }
            return earlyStop[0];
        }
        try (Stream<Statement> stream = storage.queries().find(sp)) {
            for (Statement stmt : (Iterable<Statement>) stream::iterator) {
                checkInterrupted();
                bindings.truncate(savedSize);
                if (bindings.bind(queryEdge.getNode(0), nodeFor(stmt.getSubject()))
                        && bindings.bind(predicateVarNode, nodeFor(stmt.getPredicate()))
                        && bindings.bind(queryEdge.getNode(1), nodeFor(stmt.getObject()))
                        && iterateBGPSolutions(graphNode, from, edges, nextIdx, bindings, env, consumer)) {
                    return true; // consumer requested early stop
                }
            }
        } catch (StorageException e) {
            throw new QueryEvaluationException("BGP streaming failed: " + e.getMessage(), e);
        } finally {
            bindings.truncate(savedSize);
        }
        return false;
    }

    private record TripleKey(Resource subject, IRI predicate, Value object) { }

    @Override
    public Iterable<Node> getGraphNodes(Node graphNode, List<Node> from, Environment environment) {
        List<Node> namedGraphs = StoragePatternTranslator.isExplicitDataset(environment)
                ? environment.getQuery().getNamed()
                : from;
        if (StoragePatternTranslator.isExplicitDataset(environment) && (namedGraphs == null || namedGraphs.isEmpty())) {
            return List.of();
        }
        List<Node> nodes = new ArrayList<>();
        for (Resource context : storage.metadata().getContexts()) {
            Node node = NodeImpl.forValue(context);
            if (StoragePatternTranslator.matchesFrom(node, namedGraphs, environment)) {
                nodes.add(node);
            }
        }
        return nodes;
    }

    @Override
    public void start(QueryPlan query) {
        // Cursors are registered when their iterators are opened.
    }

    @Override
    public void finish(QueryPlan query) {
        closeCursors(false);
        pathEvaluatorCache = null;
    }

    @Override
    public Node getNode(Object value) {
        if (value instanceof Node node) {
            return node;
        }
        if (value instanceof DatatypeValue datatypeValue) {
            return NodeImpl.forValue(datatypeValue);
        }
        return null;
    }

    @Override
    public DatatypeValue getDatatypeValue(Object value) {
        if (value instanceof Node node) {
            return node.getDatatypeValue();
        }
        if (value instanceof DatatypeValue datatypeValue) {
            return datatypeValue;
        }
        return null;
    }

    @Override
    public DatatypeValue getValue(Object value) {
        return getDatatypeValue(value);
    }

    @Override
    public boolean isBindable(Node node) {
        return node != null && node.isVariable();
    }

    /**
     * Materializes mappings for basic graph patterns made of triple {@code EDGE} expressions.
     *
     * <p>Higher-level algebra remains handled by {@link fr.inria.corese.core.next.query.impl.engine.eval.Eval};
     * paths, services and values are explicit follow-ups.</p>
     */
    @Override
    public Mappings getMappings(Node graphNode, List<Node> from, Exp exp, Environment environment) {
        if (!exp.isBGP()) {
            throw new IllegalArgumentException("StorageManagerProducer can only materialize BGP expressions");
        }

        List<StorageBindingSet> bindings = new ArrayList<>();
        bindings.add(new StorageBindingSet());
        for (Exp element : exp) {
            if (!element.isEdge()) {
                throw new IllegalArgumentException(
                        "StorageManagerProducer can only materialize EDGE expressions inside BGP mappings");
            }
            bindings = join(graphNode, from, element.getEdge(), environment, bindings);
            if (bindings.isEmpty()) {
                break;
            }
        }

        Mappings mappings = Mappings.create(environment.getQuery());
        for (StorageBindingSet binding : bindings) {
            mappings.add(binding.toMapping());
        }
        return mappings;
    }

    /**
     * Extends partial bindings with the matches of one triple pattern.
     *
     * <p>Each input binding is exposed through a layered {@link StorageBindingEnvironment}, so already
     * bound variables are pushed into {@link StoragePatternTranslator#translate} before
     * querying storage.</p>
     *
     * @param graphNode active graph node
     * @param from active dataset restriction
     * @param queryEdge triple pattern to join
     * @param environment base KGRAM environment
     * @param inputBindings bindings produced by previous BGP edges
     * @return bindings extended with the matches of {@code queryEdge}
     */
    private List<StorageBindingSet> join(
            Node graphNode,
            List<Node> from,
            Edge queryEdge,
            Environment environment,
            List<StorageBindingSet> inputBindings) {
        List<StorageBindingSet> results = new ArrayList<>();
        for (StorageBindingSet binding : inputBindings) {
            Environment joinedEnvironment = new StorageBindingEnvironment(environment, binding);
            Iterable<Edge> edges = getEdges(graphNode, from, queryEdge, joinedEnvironment);
            try {
                for (Edge candidate : edges) {
                    StorageBindingSet next = binding.copy();
                    if (next.bind(queryEdge.getNode(0), candidate.getNode(0))
                            && next.bind(queryEdge.getNode(1), candidate.getNode(1))
                            && next.bind(queryEdge.getEdgeVariable(), candidate.getEdgeNode())) {
                        results.add(next);
                    }
                }
            } finally {
                closeEdges(edges);
            }
        }
        return results;
    }
}
