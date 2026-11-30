package fr.inria.corese.core.next.data.impl.io.serializer.support;

import fr.inria.corese.core.next.data.api.model.Statement;
import fr.inria.corese.core.next.data.api.term.Resource;
import fr.inria.corese.core.next.data.api.term.Value;
import fr.inria.corese.core.next.data.api.vocabulary.RDF;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Blank nodes that can be abbreviated without changing their identity or graph membership. */
record BlankNodePlan(Map<Resource, List<Statement>> properties, Map<Resource, List<Value>> collections,
        Set<Resource> subjects) {

    static final BlankNodePlan EMPTY = new BlankNodePlan(Map.of(), Map.of(), Set.of());

    static BlankNodePlan create(Iterable<Statement> statements, boolean anonymous, boolean useCollections) {
        if (!anonymous && !useCollections) {
            return EMPTY;
        }

        var index = new BlankNodeIndex();
        statements.forEach(index::add);
        var plan = new BlankNodePlan(new HashMap<>(), new HashMap<>(), new HashSet<>());
        index.references.forEach((node, incoming) -> plan.add(node, incoming, index, anonymous, useCollections));
        return plan;
    }

    private void add(Resource node, List<Statement> incoming, BlankNodeIndex index,
            boolean anonymous, boolean useCollections) {
        // Each abbreviation is emitted once, as an object of an explicitly written subject.
        if (incoming.size() != 1 || !incoming.getFirst().getSubject().isIRI() || index.graphNames.contains(node)) {
            return;
        }
        Resource context = incoming.getFirst().getContext();
        if (useCollections && addCollection(node, context, index)) {
            return;
        }
        List<Statement> outgoing = index.properties.getOrDefault(node, List.of());
        // Keep the property list shallow, so every omitted subject has a visible owner.
        if (anonymous && outgoing.stream().allMatch(prop -> Objects.equals(context, prop.getContext())
                && !prop.getObject().isBNode())) {
            properties.put(node, outgoing);
            subjects.add(node);
        }
    }

    private boolean addCollection(Resource head, Resource context, BlankNodeIndex index) {
        Set<Resource> cells = new HashSet<>();
        List<Value> items = new ArrayList<>();
        Resource cell = head;
        while (cell.isBNode()) {
            if (!cells.add(cell) || index.graphNames.contains(cell)
                    || index.references.getOrDefault(cell, List.of()).size() != 1) {
                return false;
            }
            List<Statement> outgoing = index.properties.getOrDefault(cell, List.of());
            if (outgoing.size() != 2 || outgoing.stream().anyMatch(prop -> !Objects.equals(context, prop.getContext()))) {
                return false;
            }
            var first = outgoing.getFirst();
            var rest = outgoing.getLast();
            if (first.getPredicate().equals(RDF.rest.getIRI())) {
                first = outgoing.getLast();
                rest = outgoing.getFirst();
            }
            if (!first.getPredicate().equals(RDF.first.getIRI())
                    || !rest.getPredicate().equals(RDF.rest.getIRI())
                    || !(rest.getObject() instanceof Resource next)) {
                return false;
            }
            items.add(first.getObject());
            cell = next;
        }
        if (!cell.equals(RDF.nil.getIRI())) {
            return false;
        }
        subjects.addAll(cells);
        collections.put(head, items);
        return true;
    }

    private static final class BlankNodeIndex {
        private final Map<Resource, List<Statement>> properties = new HashMap<>();
        private final Map<Resource, List<Statement>> references = new HashMap<>();
        private final Set<Resource> graphNames = new HashSet<>();

        private void add(Statement statement) {
            Resource subject = statement.getSubject();
            if (subject.isBNode()) {
                properties.computeIfAbsent(subject, key -> new ArrayList<>()).add(statement);
            }
            if (statement.getObject() instanceof Resource object && object.isBNode()) {
                references.computeIfAbsent(object, key -> new ArrayList<>()).add(statement);
            }
            Resource context = statement.getContext();
            if (context != null && context.isBNode()) {
                graphNames.add(context);
            }
        }
    }
}
