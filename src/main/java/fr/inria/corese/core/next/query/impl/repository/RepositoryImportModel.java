package fr.inria.corese.core.next.query.impl.repository;

import fr.inria.corese.core.next.data.api.factory.ValueFactory;
import fr.inria.corese.core.next.data.api.model.Model;
import fr.inria.corese.core.next.data.api.model.Statement;
import fr.inria.corese.core.next.data.api.namespace.Namespace;
import fr.inria.corese.core.next.data.api.term.BNode;
import fr.inria.corese.core.next.data.api.term.IRI;
import fr.inria.corese.core.next.data.api.term.Resource;
import fr.inria.corese.core.next.data.api.term.Value;
import fr.inria.corese.core.next.data.spi.model.AbstractModel;
import fr.inria.corese.core.next.storage.api.operations.MutationOperations;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Parser-local model view that scopes source blank nodes and redirects writes to
 * optional target contexts. No statement collection or blank-node dictionary is
 * retained. Reads and namespace operations delegate to the live backing model.
 * Instances are confined to the thread and lifetime of one import.
 */
@SuppressWarnings("java:S2160") // Inherit RDF set equality; adapter configuration is not part of statement equality.
final class RepositoryImportModel extends AbstractModel {
    private final Model target;
    private final ValueFactory factory;
    private final Resource[] contexts;
    private final String blankNodePrefix;
    // Batch path only; null on the per-triple path.
    private final MutationOperations bulkSink;
    private final List<Statement> buffer;
    // Tracks distinct graph labels seen in the current buffer (batch path only); null on per-triple path.
    private final Set<Resource> bufferedGraphs;

    /**
     * Creates a per-triple view for one import.
     *
     * @param target live model over the importing connection's storage
     * @param factory RDF value factory
     * @param contexts non-null target contexts; empty preserves document contexts
     */
    RepositoryImportModel(Model target, ValueFactory factory, Resource[] contexts) {
        this.target = target;
        this.factory = factory;
        this.contexts = contexts.clone();
        String scope = factory.createBNode().getID();
        this.blankNodePrefix = scope.length() + "-" + scope + "-";
        this.bulkSink = null;
        this.buffer = null;
        this.bufferedGraphs = null;
    }

    /** Maximum statements buffered before an intermediate flush to bound heap usage. */
    private static final int FLUSH_THRESHOLD = 5_000_000;
    /**
     * Maximum distinct named graphs accumulated in the buffer before an intermediate flush.
     * Files with many unique graph labels (e.g. N-Quads with per-triple provenance) create
     * one StagedPartition per graph in addAll(), each with its own TripleIndex. Beyond this
     * limit the heap pressure and GC overhead outweigh batching gains.
     */
    private static final int GRAPH_FLUSH_THRESHOLD = 50_000;

    /**
     * Creates a batch-buffering view for one import. Statements are accumulated in
     * memory and flushed periodically (every {@value #FLUSH_THRESHOLD} statements)
     * and once more at the end via {@link #flush()}, bounding heap usage while
     * replacing per-triple {@code synchronized} and atomic overhead with batched
     * lock acquisitions and index builds.
     *
     * @param target   live model over the importing connection's storage
     * @param factory  RDF value factory
     * @param contexts non-null target contexts; empty preserves document contexts
     * @param bulkSink storage mutation endpoint for each intermediate batch publish
     */
    RepositoryImportModel(Model target, ValueFactory factory, Resource[] contexts, MutationOperations bulkSink) {
        this.target = target;
        this.factory = factory;
        this.contexts = contexts.clone();
        String scope = factory.createBNode().getID();
        this.blankNodePrefix = scope.length() + "-" + scope + "-";
        this.bulkSink = bulkSink;
        this.buffer = new ArrayList<>(FLUSH_THRESHOLD);
        this.bufferedGraphs = new HashSet<>();
    }

    /**
     * Flushes the statement buffer to storage via a single atomic batch insert.
     * No-op when this model was created without a bulk sink.
     */
    void flush() {
        if (bulkSink != null && buffer != null && !buffer.isEmpty()) {
            bulkSink.addAll(buffer);
            buffer.clear();
            bufferedGraphs.clear();
        }
    }

    @Override
    public boolean add(Resource subject, IRI predicate, Value object, Resource... sourceContexts) {
        Resource scopedSubject = scope(subject);
        Value scopedObject = object instanceof BNode blank ? scope(blank) : object;
        if (buffer != null) {
            // Batch path: accumulate scoped statements; deduplication happens in addAll().
            if (contexts.length != 0) {
                for (Resource ctx : contexts) {
                    buffer.add(factory.createStatement(scopedSubject, predicate, scopedObject, ctx));
                    bufferedGraphs.add(ctx);
                }
            } else if (sourceContexts == null || sourceContexts.length == 0) {
                buffer.add(factory.createStatement(scopedSubject, predicate, scopedObject));
            } else {
                for (Resource ctx : sourceContexts) {
                    Resource scopedCtx = scope(ctx);
                    buffer.add(factory.createStatement(scopedSubject, predicate, scopedObject, scopedCtx));
                    bufferedGraphs.add(scopedCtx);
                }
            }
            if (buffer.size() >= FLUSH_THRESHOLD || bufferedGraphs.size() >= GRAPH_FLUSH_THRESHOLD) {
                flush();
            }
            return true;
        }
        // Per-triple path.
        if (contexts.length != 0) {
            return target.add(scopedSubject, predicate, scopedObject, contexts);
        }
        if (sourceContexts == null || sourceContexts.length == 0) {
            return target.add(scopedSubject, predicate, scopedObject);
        }
        boolean changed = false;
        for (Resource context : sourceContexts) {
            changed |= target.add(scopedSubject, predicate, scopedObject, scope(context));
        }
        return changed;
    }

    private Resource scope(Resource resource) {
        return resource instanceof BNode blank
                ? factory.createBNode(blankNodePrefix + blank.getID()) : resource;
    }

    @Override
    public boolean contains(Resource subject, IRI predicate, Value object, Resource... selected) {
        return target.contains(subject, predicate, object, selected);
    }

    @Override
    public boolean remove(Resource subject, IRI predicate, Value object, Resource... selected) {
        return target.remove(subject, predicate, object, selected);
    }

    @Override
    public Model filter(Resource subject, IRI predicate, Value object, Resource... selected) {
        return target.filter(subject, predicate, object, selected);
    }

    @Override
    public void removeTermIteration(Iterator<Statement> iterator, Resource subject, IRI predicate,
            Value object, Resource... selected) {
        target.remove(subject, predicate, object, selected);
    }

    @Override
    public Iterator<Statement> iterator() {
        return target.iterator();
    }

    @Override
    public int size() {
        return target.size();
    }

    @Override
    public Set<Namespace> getNamespaces() {
        return target.getNamespaces();
    }

    @Override
    public void setNamespace(Namespace namespace) {
        target.setNamespace(namespace);
    }

    @Override
    public Optional<Namespace> removeNamespace(String prefix) {
        return target.removeNamespace(prefix);
    }
}
