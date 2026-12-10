package fr.inria.corese.core.next.query.impl.sparql.bridge;

import fr.inria.corese.core.next.data.Values;
import fr.inria.corese.core.next.data.api.exception.IncorrectOperationException;
import fr.inria.corese.core.next.query.api.exception.QueryTypeErrorException;
import fr.inria.corese.core.next.query.impl.engine.model.Node;
import fr.inria.corese.core.next.query.impl.engine.model.NodeImpl;
import fr.inria.corese.core.next.query.impl.engine.pattern.Exp;
import fr.inria.corese.core.next.query.impl.engine.pattern.QueryPlan;
import fr.inria.corese.core.next.query.impl.engine.solution.Mapping;
import fr.inria.corese.core.next.query.impl.engine.solution.Mappings;
import fr.inria.corese.core.next.query.impl.engine.solution.Memory;
import fr.inria.corese.core.next.query.impl.engine.spi.Evaluator;
import fr.inria.corese.core.next.query.impl.engine.spi.Producer;
import fr.inria.corese.core.next.query.impl.sparql.ast.AggregateAst;
import fr.inria.corese.core.next.query.impl.sparql.ast.AggregateFunction;
import fr.inria.corese.core.next.query.impl.sparql.ast.VarAst;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Streaming GROUP BY aggregation that accumulates directly from {@link Memory}
 * during BGP evaluation, avoiding O(N) intermediate {@link Mapping} allocations.
 *
 * <p>For each solution row in the BGP traversal, {@link #accumulate(Memory)} extracts
 * the GROUP BY key values and aggregate variable values directly from the current
 * memory bindings, updating compact per-group accumulators without materialising a
 * full {@link Mapping}.  After the BGP completes, {@link #finish} writes one
 * representative {@link Mapping} per group into the result set.</p>
 *
 * <p>Eligibility mirrors {@link DirectGroupAggregation} with the addition of
 * {@code COUNT(DISTINCT …)} support and optional HAVING evaluation.  When HAVING is
 * present and contains only {@code COUNT(DISTINCT …)} predicates, the final HAVING
 * check is performed against a compact distinct-value set rather than the full
 * materialised group.</p>
 *
 * <p>Instances are confined to a single evaluation thread.</p>
 */
public final class StreamingGroupAccumulator {

    private final Node[] groupByQueryNodes;
    private final AggSpec[] aggSpecs;
    private final HashMap<GroupKey, GroupState> groups = new HashMap<>();
    // Mutable probe key: shared buffer + reusable wrapper — avoids per-row GroupKey allocation.
    private final Node[] probeValues;
    private final MutableProbeKey probeKey;

    private StreamingGroupAccumulator(Node[] groupByQueryNodes, AggSpec[] aggSpecs) {
        this.groupByQueryNodes = groupByQueryNodes;
        this.aggSpecs = aggSpecs;
        this.probeValues = new Node[groupByQueryNodes.length];
        this.probeKey = new MutableProbeKey(probeValues);
    }

    // -------------------------------------------------------------------------
    // Factory and eligibility
    // -------------------------------------------------------------------------

    /**
     * Creates a {@code StreamingGroupAccumulator} for the given query, or returns
     * {@code null} when the query is not eligible for streaming accumulation.
     */
    public static StreamingGroupAccumulator createIfEligible(QueryPlan query) {
        if (!isEligible(query)) {
            return null;
        }
        Node[] groupByQueryNodes = query.getGroupBy().stream()
                .map(Exp::getNode).toArray(Node[]::new);
        List<AggSpec> specs = new ArrayList<>();
        for (Exp projection : query.getSelectFun()) {
            if (projection.isAggregate()) {
                AggregateAst agg = simpleAggregate(projection);
                if (agg == null) {
                    return null; // should not happen after isEligible check
                }
                String argVar = agg.expression() instanceof VarAst v ? v.name() : null;
                // Capture the query node for the aggregate source variable; used for
                // O(1) Memory.getNode(Node) lookups and to reconstruct mini-Mappings
                // when HAVING references COUNT(DISTINCT …).
                Node argQueryNode = argVar != null
                        ? query.getProperAndSubSelectNode(argVar) : null;
                specs.add(new AggSpec(
                        projection.getNode(), agg.function(), argQueryNode, agg.distinct()));
            }
        }
        return new StreamingGroupAccumulator(groupByQueryNodes, specs.toArray(AggSpec[]::new));
    }

    /**
     * Returns {@code true} when the query can be fully handled by streaming accumulation.
     *
     * <p>Queries with HAVING are eligible only when every aggregate in HAVING is a
     * {@code COUNT(DISTINCT …)} on a plain variable — the same aggregate must also
     * appear in the SELECT clause so that its distinct set is tracked during streaming.</p>
     */
    public static boolean isEligible(QueryPlan query) {
        if (!query.isSelect()
                || (query.isDistinct() && !query.isDistinctRedundantWithGroupBy())
                || query.isListGroup()
                || query.getGroupBy().isEmpty()
                || !query.getOrderBy().isEmpty()) {
            return false;
        }
        if (!query.getGroupBy().stream().allMatch(StreamingGroupAccumulator::isPlainGroup)) {
            return false;
        }
        if (!eligibleProjections(query)) {
            return false;
        }
        // HAVING is allowed only when every aggregate it references is COUNT(DISTINCT var)
        // and the same aggregate appears in SELECT (so we track its distinct set).
        return query.getHaving() == null || havingOnlyTrackedDistinctCounts(query);
    }

    private static boolean isPlainGroup(Exp expression) {
        return expression.getNode() != null && expression.getNode().isVariable()
                && expression.getFilter() == null && !expression.isExpGroupBy();
    }

    private static boolean eligibleProjections(QueryPlan query) {
        boolean hasAggregate = false;
        for (Exp projection : query.getSelectFun()) {
            if (projection.isExpGroupBy() || projection.getNode() == null) {
                return false;
            }
            if (projection.isAggregate()) {
                if (simpleAggregate(projection) == null) {
                    return false;
                }
                hasAggregate = true;
            } else if (projection.getFilter() != null) {
                return false;
            }
        }
        return hasAggregate;
    }

    /**
     * Accepts aggregates that are COUNT, SUM, AVG, MIN, or MAX on a simple variable
     * argument (or COUNT(*) with a {@code null} expression), including DISTINCT variants.
     */
    static AggregateAst simpleAggregate(Exp projection) {
        if (projection.getFilter() == null
                || !(projection.getFilter().getExp() instanceof AstBackedExpr expression)
                || !(expression.sourceAst().orElse(null) instanceof AggregateAst aggregate)) {
            return null;
        }
        boolean supported = switch (aggregate.function()) {
            case COUNT, SUM, AVG, MIN, MAX -> true;
            default -> false;
        };
        boolean simpleArgument = aggregate.expression() instanceof VarAst
                || aggregate.function() == AggregateFunction.COUNT && aggregate.expression() == null;
        return supported && simpleArgument ? aggregate : null;
    }

    /**
     * Returns {@code true} when every aggregate in the HAVING clause is a
     * {@code COUNT(DISTINCT var)} whose variable is tracked by a streaming accumulator
     * in the SELECT clause.  Uses a lightweight string-scan rather than full AST
     * traversal: if the HAVING filter text contains no aggregate other than
     * {@code COUNT(DISTINCT …)}, the check passes.
     */
    private static boolean havingOnlyTrackedDistinctCounts(QueryPlan query) {
        // Collect the set of variable names for which we track distinct sets in SELECT.
        Set<String> trackedDistinctVars = new HashSet<>();
        for (Exp projection : query.getSelectFun()) {
            if (projection.isAggregate()) {
                AggregateAst agg = simpleAggregate(projection);
                if (agg != null && agg.distinct() && agg.expression() instanceof VarAst v) {
                    trackedDistinctVars.add(v.name());
                }
            }
        }
        if (trackedDistinctVars.isEmpty()) {
            return false; // HAVING with no tracked distinct aggregates → not eligible
        }
        // Verify HAVING expression only references aggregate functions that are
        // COUNT(DISTINCT var) for some var in trackedDistinctVars.
        // We rely on the expression implementing AstBackedExpr for introspection.
        return havingExprOnlyDistinctCounts(query.getHaving(), trackedDistinctVars);
    }

    private static boolean havingExprOnlyDistinctCounts(Exp having, Set<String> trackedVars) {
        if (having == null || having.getFilter() == null) {
            return true;
        }
        // Walk the expression tree; if we encounter an aggregate that is NOT a
        // COUNT(DISTINCT var) over a tracked variable, the query is ineligible.
        return walkExprForHaving(having.getFilter().getExp(), trackedVars);
    }

    /**
     * Recursively inspects {@code expr} for aggregates.
     * Returns {@code true} iff every aggregate sub-expression is a
     * {@code COUNT(DISTINCT var)} over a tracked variable.
     */
    private static boolean walkExprForHaving(
            fr.inria.corese.core.next.query.impl.engine.model.Expr expr,
            Set<String> trackedVars) {
        if (expr == null) {
            return true;
        }
        // If this node is backed by an AggregateAst, verify it is COUNT(DISTINCT var).
        if (expr instanceof AstBackedExpr astBacked) {
            if (astBacked.sourceAst().orElse(null) instanceof AggregateAst agg) {
                if (!agg.distinct() || !(agg.expression() instanceof VarAst v)) {
                    return false;
                }
                if (!trackedVars.contains(v.name())) {
                    return false;
                }
                return true; // leaf aggregate — OK
            }
        }
        // Recurse into sub-expressions.
        for (fr.inria.corese.core.next.query.impl.engine.model.Expr sub : expr.getExpList()) {
            if (!walkExprForHaving(sub, trackedVars)) {
                return false;
            }
        }
        return true;
    }

    // -------------------------------------------------------------------------
    // Hot path: accumulation
    // -------------------------------------------------------------------------

    /**
     * Accumulates the current memory bindings into the appropriate group state.
     * This is called from {@link fr.inria.corese.core.next.query.impl.engine.eval.Eval}
     * in lieu of materialising a full {@link Mapping}.
     */
    public void accumulate(Memory memory) {
        // Fill probe buffer with current GROUP BY values (O(1) node index lookup each).
        final Node[] probe = probeValues;
        final Node[] gbNodes = groupByQueryNodes;
        for (int i = 0; i < gbNodes.length; i++) {
            probe[i] = memory.getNode(gbNodes[i]);
        }
        probeKey.updateHash();

        // Fast path: existing group — look up using the reusable probe (zero extra allocation).
        GroupState state = groups.get(probeKey);
        if (state == null) {
            // New group: allocate a stable GroupKey (clones the probe buffer).
            GroupKey stableKey = new GroupKey(probe, probeKey.hashCode());
            state = new GroupState(stableKey.values, aggSpecs);
            groups.put(stableKey, state);
        }
        state.add(memory, aggSpecs);
    }

    // -------------------------------------------------------------------------
    // Finish: emit final Mappings
    // -------------------------------------------------------------------------

    /**
     * Writes the final aggregated Mappings into {@code results}.
     * When no HAVING is present, only {@code query}, {@code results} are needed.
     * When HAVING is present, the caller must also supply a live {@link Memory},
     * {@link Evaluator}, and {@link Producer} for filter evaluation.
     */
    public void finish(QueryPlan query, Mappings results) {
        finish(query, results, null, null, null);
    }

    /**
     * Writes the final aggregated Mappings into {@code results}, evaluating HAVING
     * when {@code memory}, {@code evaluator}, and {@code producer} are non-null.
     */
    public void finish(QueryPlan query, Mappings results,
                       Memory memory, Evaluator evaluator, Producer producer) {
        boolean hasHaving = query.getHaving() != null
                && memory != null && evaluator != null && producer != null;
        for (GroupState state : groups.values()) {
            if (hasHaving && !passesHaving(state, query, memory, evaluator, producer)) {
                continue;
            }
            Mapping rep = state.buildRepresentative(query, groupByQueryNodes, aggSpecs);
            if (rep != null) {
                results.add(rep);
            }
        }
    }

    // -------------------------------------------------------------------------
    // HAVING evaluation
    // -------------------------------------------------------------------------

    /**
     * Evaluates the HAVING clause for one group by constructing a compact
     * mini-{@link Mappings} from the tracked distinct-value sets and delegating
     * to the standard expression evaluator.
     */
    private boolean passesHaving(GroupState state, QueryPlan query,
                                  Memory memory, Evaluator evaluator, Producer producer) {
        Mapping rep = state.buildRepresentative(query, groupByQueryNodes, aggSpecs);
        if (rep == null) {
            return false;
        }
        Mappings miniGroup = buildMiniGroupForHaving(state, query);
        // Push representative into memory and set the mini-group so that aggregate
        // expressions in HAVING iterate the compact distinct-value set.
        memory.push(rep, -1);
        memory.setGroup(miniGroup);
        try {
            return evalHaving(query.getHaving(), memory, evaluator, producer);
        } finally {
            memory.pop(rep);
            memory.setGroup(null);
        }
    }

    private boolean evalHaving(Exp havingExp, Memory memory,
                                 Evaluator evaluator, Producer producer) {
        try {
            return havingExp.getFilter().getExp().test(
                    evaluator, memory.getBind(), memory, producer);
        } catch (QueryTypeErrorException ignored) {
            return false;
        }
    }

    /**
     * Builds a mini {@link Mappings} for HAVING evaluation.
     * For each {@code COUNT(DISTINCT var)} accumulator, one {@link Mapping} per
     * distinct value is emitted with that variable bound.  When the HAVING evaluator
     * calls {@code COUNT(DISTINCT var)} over this mini-Mappings it recovers the
     * correct distinct count without materialising the full group.
     */
    private Mappings buildMiniGroupForHaving(GroupState state, QueryPlan query) {
        Mappings mini = Mappings.create(query, false);
        for (int i = 0; i < aggSpecs.length; i++) {
            AggSpec spec = aggSpecs[i];
            if (!spec.distinct() || spec.argQueryNode() == null) {
                continue;
            }
            Accumulator acc = state.accumulators[i];
            if (acc.distinctSet == null) {
                continue;
            }
            for (var dv : acc.distinctSet) {
                mini.add(Mapping.create(spec.argQueryNode(),
                        NodeImpl.forValue(dv)));
            }
        }
        return mini;
    }

    // =========================================================================
    // Supporting types
    // =========================================================================

    private record AggSpec(
            Node targetNode,       // result projection node (?evaluationCount)
            AggregateFunction function,
            Node argQueryNode,     // query Node for argVar; null for COUNT(*)
            boolean distinct       // COUNT(DISTINCT …)?
    ) {}

    // -------------------------------------------------------------------------

    private static final class GroupKey {
        final Node[] values;
        private final int hash;

        /** Stable key: clones the values array so it is safe to store in the map. */
        GroupKey(Node[] values, int precomputedHash) {
            this.values = values.clone();
            this.hash = precomputedHash;
        }

        static int computeHash(Node[] values) {
            int h = 1;
            for (Node v : values) {
                h = 31 * h + (v == null ? 0 : v.hashCode());
            }
            return h;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            Node[] ov = o instanceof GroupKey gk ? gk.values
                       : o instanceof MutableProbeKey mp ? mp.values
                       : null;
            if (ov == null || values.length != ov.length) {
                return false;
            }
            return nodesEqual(values, ov);
        }

        static boolean nodesEqual(Node[] a, Node[] b) {
            for (int i = 0; i < a.length; i++) {
                Node na = a[i];
                Node nb = b[i];
                if (na == nb) {
                    continue;
                }
                if (na == null || nb == null || na.compare(nb) != 0) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * Mutable probe key that reuses a shared {@code Node[]} buffer without ever
     * cloning it.  One instance is kept per accumulator and updated in-place for
     * every {@link #accumulate} call, so the common case (existing group) performs
     * zero per-row allocations.  Never inserted into the map.
     */
    private static final class MutableProbeKey {
        final Node[] values; // shared buffer — intentionally mutable
        private int hash;

        MutableProbeKey(Node[] sharedBuffer) {
            this.values = sharedBuffer;
        }

        void updateHash() {
            this.hash = GroupKey.computeHash(values);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            Node[] ov = o instanceof GroupKey gk ? gk.values
                       : o instanceof MutableProbeKey mp ? mp.values
                       : null;
            if (ov == null || values.length != ov.length) {
                return false;
            }
            return GroupKey.nodesEqual(values, ov);
        }
    }

    // -------------------------------------------------------------------------

    private static final class GroupState {
        final Node[] keyValues;        // GROUP BY values for this group
        final Accumulator[] accumulators;

        GroupState(Node[] keyValues, AggSpec[] specs) {
            this.keyValues = keyValues;
            this.accumulators = new Accumulator[specs.length];
            for (int i = 0; i < specs.length; i++) {
                accumulators[i] = new Accumulator(specs[i]);
            }
        }

        void add(Memory memory, AggSpec[] specs) {
            for (int i = 0; i < accumulators.length; i++) {
                accumulators[i].add(memory, specs[i].argQueryNode());
            }
        }

        /**
         * Constructs the final representative {@link Mapping} from the accumulated
         * state.  The projection order follows the query's SELECT clause.
         */
        Mapping buildRepresentative(QueryPlan query, Node[] groupByQueryNodes, AggSpec[] specs) {
            List<Node> qnodes = new ArrayList<>();
            List<Node> vnodes = new ArrayList<>();
            int aggIdx = 0;
            for (Exp projection : query.getSelectFun()) {
                Node projNode = projection.getNode();
                if (projection.isAggregate()) {
                    qnodes.add(projNode);
                    vnodes.add(accumulators[aggIdx++].result());
                } else {
                    // GROUP BY variable — look up its value from the group key.
                    Node keyValue = findKeyValue(projNode, groupByQueryNodes);
                    qnodes.add(projNode);
                    vnodes.add(keyValue);
                }
            }
            Mapping rep = Mapping.create(qnodes, vnodes);
            // Set GROUP BY nodes so that downstream ORDER BY / GROUP BY markers are correct.
            Node[] gbNodes = new Node[groupByQueryNodes.length];
            for (int i = 0; i < groupByQueryNodes.length; i++) {
                gbNodes[i] = keyValues[i];
            }
            rep.setGroupBy(gbNodes);
            rep.setOrderBy(new Node[query.getOrderBy().size()]);
            return rep;
        }

        private Node findKeyValue(Node projNode, Node[] groupByQueryNodes) {
            for (int i = 0; i < groupByQueryNodes.length; i++) {
                Node gbNode = groupByQueryNodes[i];
                if (gbNode == projNode || gbNode.getLabel().equals(projNode.getLabel())) {
                    return keyValues[i];
                }
            }
            return null;
        }
    }

    // -------------------------------------------------------------------------

    private static final class Accumulator {
        private final AggregateFunction function;
        private final boolean distinct;
        // COUNT (non-distinct and distinct via size of distinctSet)
        private long count;
        Set<fr.inria.corese.core.next.data.api.model.DatatypeValue> distinctSet;
        // SUM / AVG
        private NativeAggregateEvaluator.NumericAccumulator numeric;
        // MIN / MAX
        private Node best;
        private boolean error;

        Accumulator(AggSpec spec) {
            this.function = spec.function();
            this.distinct = spec.distinct();
            if (distinct) {
                distinctSet = new HashSet<>();
            }
            if (function == AggregateFunction.SUM || function == AggregateFunction.AVG) {
                numeric = new NativeAggregateEvaluator.NumericAccumulator();
            }
        }

        void add(Memory memory, Node argQueryNode) {
            // Use Node-based O(1) array lookup instead of String linear scan.
            Node valueNode = argQueryNode != null ? memory.getNode(argQueryNode) : null;
            if (function == AggregateFunction.COUNT) {
                if (argQueryNode == null) {
                    count++; // COUNT(*)
                } else if (valueNode != null) {
                    if (!distinct) {
                        count++;
                    } else {
                        var dv = valueNode.getDatatypeValue();
                        if (dv != null && distinctSet.add(dv)) {
                            count++;
                        }
                    }
                }
                return;
            }
            if (valueNode == null || error) {
                return;
            }
            try {
                switch (function) {
                    case SUM, AVG -> numeric.add(valueNode.getDatatypeValue());
                    case MIN, MAX -> updateBest(valueNode);
                    default -> throw new IllegalStateException("Unsupported: " + function);
                }
            } catch (QueryTypeErrorException | IncorrectOperationException
                     | ArithmeticException | NumberFormatException e) {
                error = true;
            }
        }

        private void updateBest(Node value) {
            if (best == null) {
                best = value;
                return;
            }
            int cmp = value.compare(best);
            if (function == AggregateFunction.MIN ? cmp < 0 : cmp > 0) {
                best = value;
            }
        }

        Node result() {
            if (error) {
                return null;
            }
            return switch (function) {
                case COUNT -> NodeImpl.forValue(
                        Values.factory().createLiteral(BigInteger.valueOf(count)));
                case SUM -> numeric.hasValues()
                        ? NodeImpl.forValue(numeric.toSumLiteral(Values.factory()))
                        : NodeImpl.forValue(Values.factory().createLiteral(BigInteger.ZERO));
                case AVG -> numeric.hasValues()
                        ? NodeImpl.forValue(numeric.toAvgLiteral(Values.factory()))
                        : null;
                case MIN, MAX -> best;
                default -> throw new IllegalStateException("Unsupported: " + function);
            };
        }
    }
}
