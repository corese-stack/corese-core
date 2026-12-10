package fr.inria.corese.core.next.query.impl.engine.storage;

import fr.inria.corese.core.next.query.impl.engine.model.NodeImpl;

import fr.inria.corese.core.next.data.api.model.Statement;
import fr.inria.corese.core.next.query.impl.engine.model.Edge;
import fr.inria.corese.core.next.query.impl.engine.model.Node;

import java.util.Objects;

/**
 * KGRAM edge view over a statement returned by the Corese-next storage layer.
 *
 * <p>KGRAM models a triple edge with the subject at {@code getNode(0)}, the object at
 * {@code getNode(1)}, and the predicate as the edge node. Keeping that contract here
 * lets the storage-backed producer feed regular SPO patterns into the next evaluator.</p>
 */
public final class StorageManagerEdge implements Edge {

    private final Statement statement;
    private final Node subject;
    private final Node predicate;
    private final Node object;
    private final Node graph;

    public StorageManagerEdge(Statement statement) {
        this.statement = Objects.requireNonNull(statement, "statement");
        this.subject = NodeImpl.forValue(statement.getSubject());
        this.predicate = NodeImpl.forValue(statement.getPredicate());
        this.object = NodeImpl.forValue(statement.getObject());
        this.graph = statement.getContext() == null ? null : NodeImpl.forValue(statement.getContext());
    }

    /**
     * Creates an edge with pre-computed KGRAM nodes. Used by
     * {@link StorageManagerProducer} to avoid redundant {@link NodeImpl#forValue} calls
     * when a per-query node cache is available.
     */
    StorageManagerEdge(Statement statement, Node subject, Node predicate, Node object, Node graph) {
        this.statement = Objects.requireNonNull(statement, "statement");
        this.subject = Objects.requireNonNull(subject, "subject");
        this.predicate = Objects.requireNonNull(predicate, "predicate");
        this.object = Objects.requireNonNull(object, "object");
        this.graph = graph;
    }

    public Statement getSourceStatement() {
        return statement;
    }

    /**
     * Storage already applied all bound-variable constraints when producing this edge,
     * so the evaluator's term-by-term match check is redundant and can be skipped.
     */
    @Override
    public boolean isStorageFiltered() {
        return true;
    }

    @Override
    public Node getNode(int i) {
        return switch (i) {
            case 0 -> subject;
            case 1 -> object;
            default -> throw new IndexOutOfBoundsException(
                    "Statement edge has nodes 0 (subject) and 1 (object), got: " + i);
        };
    }

    @Override
    public Node getProperty() {
        return predicate;
    }

    @Override
    public String getEdgeLabel() {
        return predicate.getLabel();
    }

    @Override
    public Node getGraph() {
        return graph;
    }

    @Override
    public boolean contains(Node node) {
        if (node == null) {
            return false;
        }
        return sameNode(subject, node) || sameNode(predicate, node) || sameNode(object, node);
    }

    @Override
    public Edge getEdge() {
        return this;
    }

    private static boolean sameNode(Node left, Node right) {
        return left == right || left.same(right);
    }
}
