package fr.inria.corese.core.next.query.impl.engine.eval;

import fr.inria.corese.core.next.data.api.model.DatatypeValue;
import fr.inria.corese.core.next.query.api.exception.QueryTypeErrorException;
import fr.inria.corese.core.next.query.impl.engine.model.Filter;
import fr.inria.corese.core.next.query.impl.engine.model.Node;
import fr.inria.corese.core.next.query.impl.engine.pattern.Exp;
import fr.inria.corese.core.next.query.impl.engine.solution.Mapping;
import fr.inria.corese.core.next.query.impl.engine.solution.MappingSet;
import fr.inria.corese.core.next.query.impl.engine.solution.Mappings;
import fr.inria.corese.core.next.query.impl.engine.solution.Memory;
import fr.inria.corese.core.next.query.impl.engine.spi.Environment;
import fr.inria.corese.core.next.query.impl.engine.spi.Producer;
import fr.inria.corese.core.next.query.impl.engine.storage.StorageManagerProducer;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static fr.inria.corese.core.next.query.impl.engine.eval.Eval.STOP;

/**
 * Evaluates SPARQL {@code MINUS} pattern operations for {@link Eval}.
 *
 * <p>Strategy by shared-variable count:</p>
 * <ul>
 *   <li>0 shared vars — all left mappings pass through (SPARQL MINUS semantics).</li>
 *   <li>1 shared var — per-binding EXISTS fast path (FP-2): stream the left side and for
 *       each left binding call {@code tryBGPExists} on the right with the shared var bound.
 *       This exploits storage index locality: the right-side POS index is targeted at the
 *       specific bound value, returning only relevant bindings (e.g. 9 offers per product
 *       instead of 8000 globally), with early exit after the first qualifying match.
 *       Falls back to global hash anti-join (FP-1) if right cardinality is small.</li>
 *   <li>2+ shared vars — try {@code tryBGPExists} per left mapping (index-exploiting, early exit);
 *       fall back to VALUES-injection if the pattern is not eligible.</li>
 * </ul>
 */
final class EvalMinus {

    private static final Logger logger = LoggerFactory.getLogger(EvalMinus.class);

    private final Eval engine;

    EvalMinus(Eval engine) {
        this.engine = engine;
    }

    int eval(Producer p, Node graphNode, Exp exp, Mappings data, Stack stack, int n) {
        int backtrack = n - 1;
        Memory env = engine.getMemory();

        Exp rest = exp.rest();

        // Determine shared variables between left and right sides of MINUS.
        List<String> sharedVars = getSharedVarLabels(exp.first(), rest);
        List<Node> from = engine.getQuery().getFrom(graphNode);

        // Single shared variable fast paths: when both sides are streamable BGPs (+ optional FILTERs),
        // stream the left side via forEachBGPSolution (no Memory/Eval copy, no Mappings collection).
        if (sharedVars.size() == 1 && p instanceof StorageManagerProducer smp) {
            String sv = sharedVars.getFirst();
            List<Filter> minusFilters = Eval.collectFiltersFromPattern(rest);
            Predicate<Environment> filterCb = minusFilters.isEmpty() ? null
                    : (fe) -> evalMinusFilters(minusFilters, fe, p);

            // FP-1: global hash anti-join (preferred when no FILTER on the right side).
            // Scans the right side once to collect the excluded values for the shared variable,
            // then checks each left binding against the set in O(1).  This mirrors what
            // FILTER NOT EXISTS does via buildAntiJoinSet() / collectBGPSharedValues(): one
            // sequential right-side scan is more cache-friendly than N per-binding index lookups.
            //
            // Skip FP-1 when the right side has FILTER expressions: the filter must then be
            // evaluated for every right-side triple in a full scan, which is expensive.
            // FP-2 (per-binding indexed EXISTS) is faster in this case because it restricts
            // the scan to right-side triples that match the specific bound shared-variable value
            // (e.g. ~9 offers per product instead of 8000 offers globally).
            Set<Node> excluded = new HashSet<>();
            if (minusFilters.isEmpty() && smp.collectBGPSharedValues(graphNode, from, rest, engine.getQuery(), sv, excluded, filterCb)) {
                if (logger.isTraceEnabled()) {
                    logger.trace("MINUS FP-1 (global anti-join): shared-var={} excluded-size={} filters={}",
                            sv, excluded.size(), minusFilters.size());
                }
                engine.getVisitor().minus(engine, engine.getGraphNode(graphNode), exp, null, null);
                int[] bt = {n - 1};
                boolean leftEligible = smp.forEachBGPSolution(graphNode, from, exp.first(), engine.getQuery(), map -> {
                    if (engine.getState().isStopped()) {
                        bt[0] = STOP;
                        return true;
                    }
                    Node leftVal = map.getNodeValue(sv);
                    if (excluded.contains(leftVal)) return false;
                    if (!env.push(map, n)) return false;
                    bt[0] = engine.eval(p, graphNode, stack, n + 1);
                    env.pop(map);
                    return bt[0] < n;
                });
                if (leftEligible) return bt[0];
                if (logger.isDebugEnabled()) {
                    logger.debug("MINUS FP-1 skip: left side not eligible for streaming");
                }
            }

            // FP-2: per-binding EXISTS fast path.
            // For each left binding, call tryBGPExists with the shared variable already bound.
            // The storage POS index then targets only the triples relevant to that specific binding
            // (e.g. ~9 offers for one product) instead of scanning the entire right side globally.
            // Early exit after the first qualifying right-side triple minimises work further.
            //
            // FP-2b (preferred): when the left side is a pure BGP (no FILTERs), push left-side
            // bindings directly into Memory via forEachBGPSolutionIntoMemory — no Mapping allocation
            // per left binding. tryBGPExists then resolves the shared variable from Memory directly.
            //
            // FP-2 (fallback): when the left side has inline FILTERs, fall back to forEachBGPSolution
            // which creates a Mapping per left binding but can skip filter-bearing edge groups.
            if (smp.isEligibleForBGPStreaming(rest)) {
                int[] bt = {n - 1};
                boolean leftEligible;
                if (smp.isEligibleForPureBGPStreaming(exp.first())) {
                    // FP-2b: left-side bindings go straight into Memory — no Mapping allocation.
                    leftEligible = smp.forEachBGPSolutionIntoMemory(graphNode, from, exp.first(), engine.getQuery(), env, n, () -> {
                        if (engine.getState().isStopped()) {
                            bt[0] = STOP;
                            return true;
                        }
                        Boolean rightExists = smp.tryBGPExists(graphNode, from, rest, env, filterCb);
                        if (Boolean.TRUE.equals(rightExists)) return false; // excluded by MINUS
                        bt[0] = engine.eval(p, graphNode, stack, n + 1);
                        return bt[0] < n;
                    });
                } else {
                    // FP-2: left side has FILTERs — use Mapping-per-binding path.
                    leftEligible = smp.forEachBGPSolution(graphNode, from, exp.first(), engine.getQuery(), map -> {
                        if (engine.getState().isStopped()) {
                            bt[0] = STOP;
                            return true;
                        }
                        Boolean rightExists = smp.tryBGPExists(graphNode, from, rest, map, filterCb);
                        if (Boolean.TRUE.equals(rightExists)) return false; // excluded by MINUS
                        if (!env.push(map, n)) return false;
                        bt[0] = engine.eval(p, graphNode, stack, n + 1);
                        env.pop(map);
                        return bt[0] < n;
                    });
                }
                if (leftEligible) {
                    if (logger.isTraceEnabled()) {
                        logger.trace("MINUS FP-2 (per-binding EXISTS): shared-var={} filters={}",
                                sv, minusFilters.size());
                    }
                    engine.getVisitor().minus(engine, engine.getGraphNode(graphNode), exp, null, null);
                    return bt[0];
                }
                if (logger.isDebugEnabled()) {
                    logger.debug("MINUS FP-2 skip: left side not eligible for forEachBGPSolution");
                }
            }
            // Fall through to subEval-based path.
        }

        // General path: materialise the left side.
        Mappings map1 = engine.subEval(p, graphNode, null, exp.first(), exp, data);
        if (engine.getState().isStopped()) {
            return STOP;
        }
        if (map1.isEmpty()) {
            return backtrack;
        }

        if (sharedVars.isEmpty()) {
            if (logger.isTraceEnabled()) {
                logger.trace("MINUS no-shared-vars: pass-through {} left mappings", map1.size());
            }
            // No shared variables: SPARQL MINUS semantics keep all left mappings.
            for (Mapping map : map1) {
                if (engine.getState().isStopped()) return STOP;
                if (env.push(map, n)) {
                    backtrack = engine.eval(p, graphNode, stack, n + 1);
                    env.pop(map);
                    if (backtrack < n) return backtrack;
                }
            }
            return backtrack;
        }

        // 1+ shared variables: compute filters once for all fast paths.
        List<Filter> minusFilters = Eval.collectFiltersFromPattern(rest);
        Predicate<Environment> filterCb = minusFilters.isEmpty() ? null
                : (fe) -> evalMinusFilters(minusFilters, fe, p);

        // Single shared variable: hash anti-join fallback when left is not a pure BGP.
        // Right side is re-evaluated here because collectBGPSharedValues may not have been tried.
        if (sharedVars.size() == 1) {
            String sv = sharedVars.getFirst();
            Set<Node> excluded = new HashSet<>();
            if (p instanceof StorageManagerProducer smp
                    && smp.collectBGPSharedValues(graphNode, from, rest, engine.getQuery(), sv, excluded, filterCb)) {
                engine.getVisitor().minus(engine, engine.getGraphNode(graphNode), exp, map1, null);
            } else {
                Mappings rightMappings = engine.evalIndependent(p, graphNode, rest);
                if (engine.getState().isStopped()) return STOP;
                for (Mapping m : rightMappings) {
                    Node val = m.getNodeValue(sv);
                    if (val != null) excluded.add(val);
                }
                engine.getVisitor().minus(engine, engine.getGraphNode(graphNode), exp, map1, rightMappings);
            }
            for (Mapping map : map1) {
                if (engine.getState().isStopped()) return STOP;
                Node leftVal = map.getNodeValue(sv);
                if (!excluded.contains(leftVal) && env.push(map, n)) {
                    backtrack = engine.eval(p, graphNode, stack, n + 1);
                    env.pop(map);
                    if (backtrack < n) return backtrack;
                }
            }
            return backtrack;
        }

        // Multiple shared variables: try per-mapping tryBGPExists first.
        // With all shared variables bound in each mapping, the right-side scan is indexed
        // (early exit after first match) — this is efficient when left is small or selectivity is high.
        if (logger.isDebugEnabled()) {
            logger.debug("MINUS multi-shared-vars: left-size={} shared-vars={}", map1.size(), sharedVars);
        }
        List<Mapping> allMappings = map1.getList();
        Mapping firstMap = allMappings.getFirst();
        Boolean probeResult = p.tryBGPExists(graphNode, from, rest, firstMap, filterCb);
        if (probeResult != null) {
            engine.getVisitor().minus(engine, engine.getGraphNode(graphNode), exp, map1, null);
            boolean ok = !probeResult;
            if (ok && env.push(firstMap, n)) {
                backtrack = engine.eval(p, graphNode, stack, n + 1);
                env.pop(firstMap);
                if (backtrack < n) return backtrack;
            }
            for (int i = 1; i < allMappings.size(); i++) {
                if (engine.getState().isStopped()) return STOP;
                Mapping map = allMappings.get(i);
                Boolean hasRight = p.tryBGPExists(graphNode, from, rest, map, filterCb);
                ok = (hasRight == null || !hasRight);
                if (ok && env.push(map, n)) {
                    backtrack = engine.eval(p, graphNode, stack, n + 1);
                    env.pop(map);
                    if (backtrack < n) return backtrack;
                }
            }
            return backtrack;
        }

        // tryBGPExists not eligible (non-simple pattern): VALUES-injection path.
        if (logger.isDebugEnabled()) {
            logger.debug("MINUS VALUES-injection fallback: left-size={} right-type={}", map1.size(), rest.type());
        }
        MappingSet set1 = new MappingSet(map1);
        Mappings minusMappings = set1.prepareMappingsRest(rest);

        Mappings map2 = engine.subEval(p, graphNode, null, rest, exp, minusMappings);

        engine.getVisitor().minus(engine, engine.getGraphNode(graphNode), exp, map1, map2);

        MappingSet set = new MappingSet(exp, set1, new MappingSet(map2));
        set.start();

        for (Mapping map : map1) {
            if (engine.getState().isStopped()) {
                return STOP;
            }
            boolean ok = !set.minusCompatible(map);
            if (ok && env.push(map, n)) {
                backtrack = engine.eval(p, graphNode, stack, n + 1);
                env.pop(map);
                if (backtrack < n) {
                    return backtrack;
                }
            }
        }
        return backtrack;
    }

    /**
     * Returns the labels of variables shared between the left and right sides of a MINUS
     * expression. Used to decide whether a hash anti-join is applicable.
     */
    private static List<String> getSharedVarLabels(Exp left, Exp right) {
        List<String> leftVars = new ArrayList<>();
        left.getVariables(leftVars);
        if (leftVars.isEmpty()) return List.of();
        List<String> rightVars = new ArrayList<>();
        right.getVariables(rightVars);
        Set<String> rightSet = new HashSet<>(rightVars);
        List<String> shared = new ArrayList<>();
        for (String v : leftVars) {
            if (rightSet.contains(v)) shared.add(v);
        }
        return shared;
    }

    private boolean evalMinusFilters(List<Filter> filters, Environment fe, Producer p) {
        for (Filter f : filters) {
            try {
                DatatypeValue result = engine.eval(f, fe, p);
                if (result == null || !result.isTrue()) return false;
            } catch (QueryTypeErrorException e) {
                return false;
            }
        }
        return true;
    }
}
