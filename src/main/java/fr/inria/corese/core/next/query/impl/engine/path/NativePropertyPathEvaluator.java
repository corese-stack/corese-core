package fr.inria.corese.core.next.query.impl.engine.path;

import fr.inria.corese.core.next.query.impl.engine.model.Edge;
import fr.inria.corese.core.next.query.impl.engine.model.Node;
import fr.inria.corese.core.next.query.impl.engine.spi.Environment;
import fr.inria.corese.core.next.query.impl.engine.spi.Producer;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Collections;

/**
 * Evaluates SPARQL 1.1 paths in the active graph through the producer SPI.
 * Sequences and alternatives preserve bags. Repetition uses an iterative ALP
 * visited set, shared by all first steps of a plus, to terminate on cycles.
 * All adjacency and traversal state belongs to a single evaluation.
 */
public final class NativePropertyPathEvaluator {
    private final Map<Node, List<Edge>> outgoing = new LinkedHashMap<>();
    private final Map<Node, List<Edge>> incoming = new LinkedHashMap<>();
    private final Set<Node> nodes = new LinkedHashSet<>();

    /**
     * Cache key for the per-evaluator transitive-closure cache.
     * Keyed by path operand structure, includeZero flag, and traversal direction so
     * that {@code +} and {@code *} (and forward vs inverse) each get their own TC map.
     */
    private record TCKey(PropertyPath operand, boolean includeZero, boolean reverse) {}

    /**
     * Lazily-computed transitive-closure maps, non-null only when this evaluator is
     * shared across multiple {@code matches()} calls (i.e. retrieved from the
     * query-scoped {@code pathEvaluatorCache}).  {@code null} for single-use
     * evaluators so that uncached paths (e.g. {@code *}) pay no extra overhead.
     */
    private final Map<TCKey, Map<Node, List<Node>>> tcCache;

    private NativePropertyPathEvaluator(Iterable<Edge> edges, boolean shared) {
        for (Edge edge : edges) {
            Node subject = edge.getNode(0);
            Node object = edge.getNode(1);
            outgoing.computeIfAbsent(subject, key -> new ArrayList<>()).add(edge);
            incoming.computeIfAbsent(object, key -> new ArrayList<>()).add(edge);
            nodes.add(subject);
            nodes.add(object);
        }
        this.tcCache = shared ? new HashMap<>() : null;
    }

    public static Iterable<Edge> evaluate(Producer producer, Node graph, List<Node> from,
            PropertyPathEdge pattern, Environment environment) {
        return evaluate(producer, graph, from, pattern, environment, null);
    }

    /**
     * Evaluates the path, optionally sharing a query-scoped evaluator cache.
     * When {@code cache} is non-null, the adjacency maps built from the storage
     * scan are reused across repeated calls with the same predicate set, graph
     * and FROM clause — avoiding redundant storage scans for each bound variable.
     */
    public static Iterable<Edge> evaluate(Producer producer, Node graph, List<Node> from,
            PropertyPathEdge pattern, Environment environment,
            Map<PathCacheKey, NativePropertyPathEvaluator> cache) {
        Set<Node> predicates = extractPredicates(pattern.path());
        NativePropertyPathEvaluator evaluator;
        if (cache != null && predicates != null) {
            PathCacheKey key = new PathCacheKey(predicates, graph, from);
            evaluator = cache.computeIfAbsent(key,
                    k -> new NativePropertyPathEvaluator(
                            materialize(loadEdges(producer, graph, from, predicates, environment)), true));
        } else {
            evaluator = new NativePropertyPathEvaluator(
                    loadEdges(producer, graph, from, predicates, environment), false);
        }
        return evaluator.matches(pattern, resolve(graph, environment), environment);
    }

    /** Eagerly materializes an iterable into a List so it can be iterated multiple times. */
    private static List<Edge> materialize(Iterable<Edge> edges) {
        List<Edge> result = new ArrayList<>();
        for (Edge edge : edges) {
            result.add(edge);
        }
        return result;
    }

    /** Cache key for the query-scoped evaluator cache. */
    public record PathCacheKey(Set<Node> predicates, Node graph, List<Node> from) {}

    /**
     * Loads only the edges relevant to the path. When all predicates in the path
     * are concrete IRIs, issues one filtered scan per predicate rather than a
     * full graph scan. Negated paths require a full scan (returns null predicates).
     */
    private static Iterable<Edge> loadEdges(Producer producer, Node graph, List<Node> from,
            Set<Node> predicates, Environment environment) {
        if (predicates == null) {
            // Negated path or unknown: full scan required
            return producer.getEdges(graph, from, new ScanEdge(null), environment);
        }
        if (predicates.size() == 1) {
            return producer.getEdges(graph, from, new ScanEdge(predicates.iterator().next()), environment);
        }
        List<Edge> result = new ArrayList<>();
        for (Node predicate : predicates) {
            for (Edge edge : producer.getEdges(graph, from, new ScanEdge(predicate), environment)) {
                result.add(edge);
            }
        }
        return result;
    }

    /**
     * Extracts all concrete predicate nodes referenced by a path.
     * Returns {@code null} when a full scan is required (negated paths).
     * Inverse paths use the same predicate scanned from the opposite direction.
     */
    private static Set<Node> extractPredicates(PropertyPath path) {
        return switch (path) {
            case PropertyPath.Predicate(Node p) -> Collections.singleton(p);
            case PropertyPath.Inverse(PropertyPath operand) -> extractPredicates(operand);
            case PropertyPath.Alternative p -> mergePredicates(extractPredicates(p.left()), extractPredicates(p.right()));
            case PropertyPath.Sequence p -> mergePredicates(extractPredicates(p.left()), extractPredicates(p.right()));
            case PropertyPath.Repetition(var operand, boolean includeZero, var recursive) ->
                // Zero-length paths (*, ?) require all graph nodes as potential starts;
                // skip predicate filtering to keep the nodes set complete.
                includeZero ? null : extractPredicates(operand);
            case PropertyPath.Negated ignored -> null;
        };
    }

    private static Set<Node> mergePredicates(Set<Node> a, Set<Node> b) {
        if (a == null || b == null) {
            return null;
        }
        Set<Node> merged = new LinkedHashSet<>(a);
        merged.addAll(b);
        return merged;
    }

    private List<Edge> matches(PropertyPathEdge pattern, Node graph, Environment environment) {
        Node subject = resolve(pattern.subject(), environment);
        Node object = resolve(pattern.object(), environment);
        boolean reverse = isReverse(pattern, subject, object);
        Node fixed = reverse ? object : subject;
        Iterable<Node> starts = starts(pattern, fixed);
        List<Edge> matches = new ArrayList<>();
        for (Node start : starts) {
            for (Node end : walk(pattern.path(), start, reverse)) {
                Node source = reverse ? end : start;
                Node target = reverse ? start : end;
                if (compatible(object, target) && compatible(subject, source)) {
                    matches.add(new PropertyPathEdge(source, pattern.path(), target, graph));
                }
            }
        }
        return matches;
    }

    private static boolean isReverse(PropertyPathEdge pattern, Node subject, Node object) {
        return pattern.object().isConstant() && !pattern.subject().isConstant()
                || subject == null && object != null;
    }

    private Iterable<Node> starts(PropertyPathEdge pattern, Node fixed) {
        if (fixed == null) {
            return nodes;
        }
        // A joined binding is not a syntactic constant: variable-variable paths
        // range over nodes(G), even when VALUES binds a term absent from G.
        if (pattern.subject().isVariable() && pattern.object().isVariable() && !nodes.contains(fixed)) {
            return List.of();
        }
        return List.of(fixed);
    }

    private static boolean compatible(Node expected, Node actual) {
        return expected == null || expected.same(actual);
    }

    private static Node resolve(Node node, Environment environment) {
        if (node == null || node.isConstant()) {
            return node;
        }
        return environment.getNode(node);
    }

    private List<Node> walk(PropertyPath path, Node start, boolean reverse) {
        return switch (path) {
            case PropertyPath.Predicate(Node predicate) -> step(start, reverse, predicate, List.of());
            case PropertyPath.Inverse(PropertyPath operand) -> walk(operand, start, !reverse);
            case PropertyPath.Sequence p -> sequence(p, start, reverse);
            case PropertyPath.Alternative p -> alternative(p, start, reverse);
            case PropertyPath.Repetition p -> repetition(p, start, reverse);
            case PropertyPath.Negated p -> negated(p, start, reverse);
        };
    }

    private List<Node> sequence(PropertyPath.Sequence path, Node start, boolean reverse) {
        PropertyPath first = reverse ? path.right() : path.left();
        PropertyPath second = reverse ? path.left() : path.right();
        List<Node> result = new ArrayList<>();
        for (Node intermediate : walk(first, start, reverse)) {
            result.addAll(walk(second, intermediate, reverse));
        }
        return result;
    }

    private List<Node> alternative(PropertyPath.Alternative path, Node start, boolean reverse) {
        List<Node> result = new ArrayList<>(walk(path.left(), start, reverse));
        result.addAll(walk(path.right(), start, reverse));
        return result;
    }

    private List<Node> repetition(PropertyPath.Repetition path, Node start, boolean reverse) {
        if (tcCache == null) {
            // Single-use evaluator (e.g. * paths): skip cache overhead, BFS directly.
            return bfsFrom(start, path.operand(), path.includeZero(), path.recursive(), reverse);
        }
        // Shared evaluator: cache BFS results per start node so repeated calls are O(1).
        TCKey key = new TCKey(path.operand(), path.includeZero(), reverse);
        Map<Node, List<Node>> nodeCache = tcCache.computeIfAbsent(key, k -> new HashMap<>());
        List<Node> cached = nodeCache.get(start);
        if (cached != null) return cached;
        List<Node> result = bfsFrom(start, path.operand(), path.includeZero(), path.recursive(), reverse);
        nodeCache.put(start, result);
        return result;
    }

    /**
     * BFS from a single start node under the given repetition parameters.
     * Result is immutable and stored in the per-shape node cache by the caller.
     */
    private List<Node> bfsFrom(
            Node start, PropertyPath operand, boolean includeZero, boolean recursive, boolean reverse) {
        Set<Node> visited = new LinkedHashSet<>();
        if (includeZero) visited.add(start);
        Deque<Node> pending = new ArrayDeque<>(walk(operand, start, reverse));
        while (!pending.isEmpty()) {
            Node next = pending.removeFirst();
            if (visited.add(next) && recursive) {
                pending.addAll(walk(operand, next, reverse));
            }
        }
        return List.copyOf(visited);
    }

    private List<Node> negated(PropertyPath.Negated path, Node start, boolean reverse) {
        List<Node> result = new ArrayList<>();
        if (!path.forward().isEmpty() || path.backward().isEmpty()) {
            result.addAll(step(start, reverse, null, path.forward()));
        }
        if (!path.backward().isEmpty()) {
            result.addAll(step(start, !reverse, null, path.backward()));
        }
        return result;
    }

    private List<Node> step(Node start, boolean reverse, Node predicate, List<Node> excluded) {
        Map<Node, List<Edge>> adjacency = reverse ? incoming : outgoing;
        List<Node> result = new ArrayList<>();
        for (Edge edge : adjacency.getOrDefault(start, List.of())) {
            Node property = edge.getEdgeNode();
            if (compatible(predicate, property) && excluded.stream().noneMatch(property::same)) {
                result.add(edge.getNode(reverse ? 0 : 1));
            }
        }
        return result;
    }

    /**
     * Minimal edge used as a storage scan pattern.
     * Subject and object are always null (wildcard). The predicate is null for a
     * full graph scan, or a concrete node to restrict the scan to one predicate.
     */
    private record ScanEdge(Node predicate) implements Edge {
        @Override
        public Node getNode(int index) {
            return null;
        }

        @Override
        public Node getProperty() {
            return predicate;
        }

        @Override
        public String getEdgeLabel() {
            return "";
        }

        @Override
        public Node getGraph() {
            return null;
        }

        @Override
        public Edge getEdge() {
            return this;
        }
    }
}
