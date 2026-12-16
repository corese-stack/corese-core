package fr.inria.corese.core.next.query.impl.engine.eval;

import fr.inria.corese.core.next.query.impl.engine.pattern.Exp;
import fr.inria.corese.core.next.query.impl.engine.pattern.QueryPlan;
import fr.inria.corese.core.next.query.impl.engine.solution.Mapping;
import fr.inria.corese.core.next.query.impl.engine.solution.Mappings;
import fr.inria.corese.core.next.query.impl.engine.solution.Memory;
import fr.inria.corese.core.next.query.impl.engine.storage.StorageManagerProducer;
import fr.inria.corese.core.next.query.impl.engine.storage.StorageManagerProducer.BGPIterationContext;

import fr.inria.corese.core.next.query.impl.engine.model.Edge;
import fr.inria.corese.core.next.query.impl.engine.model.Node;
import fr.inria.corese.core.next.query.impl.engine.spi.Matcher;
import fr.inria.corese.core.next.query.impl.engine.spi.Producer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * @author corby
 */
public class EvalGraph {

    Eval engine;
    volatile boolean stop = false;

    // Per-query caches to avoid repeated isEligibleForPureBGPStreaming + isNamedGraph checks
    // and per-call ArrayList/StorageBindingSet/StorageBindingEnvironment allocation when the
    // same GRAPH pattern body is evaluated in a tight loop (e.g. inner GRAPH clause called
    // once per outer-GRAPH solution in a cross-graph join like Q14).
    // IdentityHashMap is correct here because Exp objects in the query plan are shared across calls.
    private final Map<Exp, BGPIterationContext> bgpCtxCache = new IdentityHashMap<>();
    private final Set<Exp> ineligibleExps = Collections.newSetFromMap(new IdentityHashMap<>());

    EvalGraph(Eval e) {
        engine = e;
    }

    void setStop() {
        stop = true;
    }

    /**
     * gNode is possible named graphURI stemming from evaluation context
     * It is not the named graph at stake here
     */
    int eval(Producer p, Node gNode, Exp exp, Mappings data, Stack stack, int n) {
        int backtrack = n - 1;
        Node graphNode = exp.getGraphName();
        Node graph = engine.getNode(p, graphNode);

        if (graph == null) {
            // Stream one named graph at a time: avoids accumulating all named-graph
            // solutions into a single Mappings object before iteration, which for large
            // datasets (e.g. GRAPH ?g { ?s ?p ?o } over 100k triples) would force O(N)
            // peak Mapping allocations and GC pressure before any solution is processed.
            return evalNamedGraphs(p, gNode, exp, data, stack, n);
        }

        Memory env = engine.getMemory();

        // Fast path: stream body solutions directly when body is a pure filter-free BGP.
        // Avoids building an intermediate Mappings object via graph() → subEval().
        // Uses a per-Exp BGPIterationContext cache so repeated calls for the same GRAPH body
        // (e.g. inner GRAPH clause evaluated once per outer-GRAPH solution in a cross-graph join)
        // skip isEligibleForPureBGPStreaming + isNamedGraph and avoid re-allocating
        // ArrayList/StorageBindingSet/StorageBindingEnvironment on every call.
        if (!engine.isFederate(exp) && p instanceof StorageManagerProducer smp) {
            BGPIterationContext ctx = getOrComputeContext(smp, p, exp, graphNode, graph);
            if (ctx != null) {
                List<Node> from = engine.getQuery().getFrom(graphNode);
                int[] bt = {n - 1};
                boolean[] earlyStop = {false};

                // Look-ahead: if the next stack element is also a concrete-graph pure-BGP GRAPH
                // pattern, fuse the two iterations — eliminates K1 engine.eval(n+1) dispatch
                // calls where K1 = number of solutions from the first GRAPH (e.g. ~3000 for Q14).
                if (n + 1 < stack.size()) {
                    Exp nextExp = stack.get(n + 1);
                    if (!engine.isFederate(nextExp) && nextExp.isGraph()) {
                        Node nextGraphName = nextExp.getGraphName();
                        Node nextGraph = engine.getNode(p, nextGraphName);
                        if (nextGraph != null) {
                            BGPIterationContext ctx2 = getOrComputeContext(smp, p, nextExp, nextGraphName, nextGraph);
                            if (ctx2 != null) {
                                List<Node> from2 = engine.getQuery().getFrom(nextGraphName);

                                // Hash join: build on GRAPH1, probe GRAPH2 via per-key index lookups.
                                // Avoids a full GRAPH2 scan: for each distinct join-key value collected
                                // from GRAPH1, forEachBGPSolutionIntoMemoryWithPrebind binds the key
                                // variable before entering GRAPH2, letting FP-V / FP-V-PO fire an O(1)
                                // index probe instead of streaming every GRAPH2 triple.
                                // Prerequisite: exactly one shared unbound variable (the join key).
                                // nodeFor() within one producer is canonical → IdentityHashMap probe is O(1).
                                String joinVar = singleJoinVarLabel(ctx, ctx2, env);
                                if (joinVar != null) {
                                    IdentityHashMap<Node, List<Mapping>> hashTable = new IdentityHashMap<>(512);
                                    smp.forEachBGPSolution(graph, from, ctx, env::getNode, m1 -> {
                                        Node key = m1.getNodeValue(joinVar);
                                        if (key != null) hashTable.computeIfAbsent(key, k -> new ArrayList<>()).add(m1);
                                        return false;
                                    });
                                    if (!hashTable.isEmpty()) {
                                        final String fJoinVar = joinVar;
                                        for (Map.Entry<Node, List<Mapping>> entry : hashTable.entrySet()) {
                                            if (earlyStop[0]) break;
                                            Node keyNode = entry.getKey();
                                            List<Mapping> outerList = entry.getValue();
                                            // Bind the join key so GRAPH2 uses an index probe (FP-V / FP-V-PO).
                                            Function<String, Node> probeLookup = v -> fJoinVar.equals(v) ? keyNode : env.getNode(v);
                                            smp.forEachBGPSolution(nextGraph, from2, ctx2, probeLookup, m2 -> {
                                                if (stop) { bt[0] = Eval.STOP; earlyStop[0] = true; return true; }
                                                if (!env.push(m2, n + 1)) return false;
                                                if (!env.push(nextGraphName, nextGraph)) { env.pop(m2); return false; }
                                                for (Mapping m1 : outerList) {
                                                    if (stop) { bt[0] = Eval.STOP; earlyStop[0] = true; break; }
                                                    if (!env.push(m1, n)) continue;
                                                    if (!env.push(graphNode, graph)) { env.pop(m1); continue; }
                                                    bt[0] = engine.eval(p, gNode, stack, n + 2);
                                                    env.pop(graphNode);
                                                    env.pop(m1);
                                                    if (bt[0] < n) { earlyStop[0] = true; break; }
                                                }
                                                env.pop(nextGraphName);
                                                env.pop(m2);
                                                return earlyStop[0];
                                            });
                                        }
                                        return bt[0];
                                    }
                                }
                                // Fall through to nested-loop when hash join is inapplicable.
                                smp.forEachBGPSolution(graph, from, ctx, env::getNode, m1 -> {
                                    if (stop) { bt[0] = Eval.STOP; earlyStop[0] = true; return true; }
                                    if (!env.push(m1, n)) return false;
                                    if (!env.push(graphNode, graph)) { env.pop(m1); return false; }
                                    smp.forEachBGPSolutionIntoMemoryWithPrebind(nextGraph, from2, ctx2, env, n + 1, () -> {
                                        if (stop) { bt[0] = Eval.STOP; earlyStop[0] = true; return true; }
                                        if (!env.push(nextGraphName, nextGraph)) return false;
                                        bt[0] = engine.eval(p, gNode, stack, n + 2);
                                        env.pop(nextGraphName);
                                        if (bt[0] < n) { earlyStop[0] = true; }
                                        return earlyStop[0];
                                    });
                                    env.pop(graphNode);
                                    env.pop(m1);
                                    if (bt[0] < n) { earlyStop[0] = true; return true; }
                                    return earlyStop[0];
                                });
                                return bt[0];
                            }
                        }
                    }
                }

                smp.forEachBGPSolution(graph, from, ctx, env::getNode, m -> {
                    if (stop) { bt[0] = Eval.STOP; earlyStop[0] = true; return true; }
                    if (!env.push(m, n)) return false;
                    if (!env.push(graphNode, graph)) { env.pop(m); return false; }
                    bt[0] = engine.eval(p, gNode, stack, n + 1);
                    env.pop(graphNode);
                    env.pop(m);
                    if (bt[0] < n) { earlyStop[0] = true; return true; }
                    return false;
                });
                return bt[0];
            }
        }

        Mappings res;
        if (p.isProducer(graph) || isNamedGraph(p, graphNode, graph)) {
            res = graph(p, graph, exp, data);
        } else {
            return backtrack;
        }

        if (res == null) {
            return backtrack;
        }

        for (Mapping m : res) {
            if (stop) {
                return Eval.STOP;
            }

            if (!pushGraphMapping(env, graphNode, m, n)) {
                continue;
            }

            backtrack = engine.eval(p, gNode, stack, n + 1);
            env.pop(graphNode);
            env.pop(m);

            if (backtrack < n) {
                return backtrack;
            }
        }

        return backtrack;
    }

    /**
     * Processes GRAPH-pattern solutions one named graph at a time, avoiding the
     * O(∑N) combined {@link Mappings} accumulation of the old path.
     * Each named graph's intermediate {@link Mappings} is eligible for GC before the
     * next graph is evaluated.
     */
    private int evalNamedGraphs(Producer p, Node gNode, Exp exp, Mappings data, Stack stack, int n) {
        int backtrack = n - 1;
        Memory env = engine.getMemory();
        QueryPlan qq = engine.getQuery();
        Matcher mm = engine.getMatcher();
        Node name = exp.getGraphName();
        Exp body = exp.rest();

        Iterable<Node> graphNodes = namedGraphsFor(p, data, qq, env, name);

        // Fast path: stream body solutions directly into Memory (no intermediate Mapping per row)
        // when body is a pure filter-free BGP, using a cached BGPIterationContext for the body
        // to avoid per-graph ArrayList/SBS/SBE allocation when iterating multiple named graphs.
        // For GRAPH ?g { ?s ?p ?o } COUNT(*) GROUP BY ?g (Q15), this eliminates O(N) peak
        // Mapping allocations where N = total triples across all named graphs.
        if (!engine.isFederate(exp) && p instanceof StorageManagerProducer smp
                && smp.isEligibleForPureBGPStreaming(body)) {
            List<Node> from = qq.getFrom(name);
            int[] bt = {n - 1};
            boolean[] earlyStop = {false};
            BGPIterationContext bodyCtx = bgpCtxCache.computeIfAbsent(body,
                    b -> smp.createBGPContext(b, qq));
            for (Node namedGraph : graphNodes) {
                if (!mm.match(name, namedGraph, env)) continue;
                env.pop(name);  // undo mm.match — only needed for compatibility check
                smp.forEachBGPSolutionIntoMemory(namedGraph, from, bodyCtx, env, n, () -> {
                    if (stop) { earlyStop[0] = true; return true; }
                    if (!env.push(name, namedGraph)) return false;
                    bt[0] = engine.eval(p, gNode, stack, n + 1);
                    env.pop(name);
                    if (bt[0] < n) { earlyStop[0] = true; }
                    return earlyStop[0];
                });
                backtrack = bt[0];
                if (earlyStop[0]) return backtrack;
            }
            return backtrack;
        }

        for (Node namedGraph : graphNodes) {
            if (!mm.match(name, namedGraph, env)) {
                continue;
            }
            Mappings res = graph(p, namedGraph, exp, data);
            env.pop(name);
            if (res == null) {
                continue;
            }
            for (Mapping m : res) {
                if (stop) {
                    return Eval.STOP;
                }
                if (!pushGraphMapping(env, name, m, n)) {
                    continue;
                }
                backtrack = engine.eval(p, gNode, stack, n + 1);
                env.pop(name);
                env.pop(m);
                if (backtrack < n) {
                    return backtrack;
                }
            }
        }
        return backtrack;
    }

    private Iterable<Node> namedGraphsFor(Producer p, Mappings data,
                                           QueryPlan qq, Memory env, Node name) {
        if (data != null && data.inScope(name)) {
            List<Node> list = data.aggregate(name);
            if (!list.isEmpty()) {
                return list;
            }
        }
        return p.getGraphNodes(name, qq.getFrom(name), env);
    }

    private boolean pushGraphMapping(Memory environment, Node graphNode, Mapping mapping, int index) {
        Node boundGraph = graphNode.isVariable() ? mapping.getNode(graphNode) : null;
        if (boundGraph != null && !boundGraph.equals(mapping.getNamedGraph())) {
            return false;
        }
        if (!environment.push(mapping, index)) {
            return false;
        }
        if (environment.push(graphNode, mapping.getNamedGraph())) {
            return true;
        }
        environment.pop(mapping);
        return false;
    }

    /**
     * Returns a cached {@link BGPIterationContext} for the body of {@code exp}, computing and
     * caching it on first call.  Returns {@code null} if the body is not a pure BGP or the
     * graph is not a valid named graph for this producer.
     */
    private BGPIterationContext getOrComputeContext(StorageManagerProducer smp, Producer p,
            Exp exp, Node graphNode, Node graph) {
        BGPIterationContext ctx = bgpCtxCache.get(exp);
        if (ctx != null) return ctx;
        if (ineligibleExps.contains(exp)) return null;
        if (!smp.isEligibleForPureBGPStreaming(exp.rest())
                || (!p.isProducer(graph) && !isNamedGraph(p, graphNode, graph))) {
            ineligibleExps.add(exp);
            return null;
        }
        ctx = smp.createBGPContext(exp.rest(), engine.getQuery());
        bgpCtxCache.put(exp, ctx);
        return ctx;
    }

    /**
     * Returns the label of the single shared unbound variable between two BGP contexts,
     * or {@code null} if there is not exactly one such variable.
     * Used to decide whether a hash join is applicable for the fused GRAPH-GRAPH path.
     */
    private static String singleJoinVarLabel(BGPIterationContext ctx, BGPIterationContext ctx2, Memory env) {
        Set<String> leftVars = variableLabels(ctx.edges);
        Set<String> rightVars = variableLabels(ctx2.edges);
        leftVars.retainAll(rightVars);
        leftVars.removeIf(v -> env.getNode(v) != null);
        return leftVars.size() == 1 ? leftVars.iterator().next() : null;
    }

    /** Collects the labels of all variable nodes (subject and object) across a list of edge Exps. */
    private static Set<String> variableLabels(List<Exp> edges) {
        Set<String> vars = new HashSet<>();
        for (Exp edgeExp : edges) {
            Edge edge = edgeExp.getEdge();
            Node s = edge.getNode(0);
            Node o = edge.getNode(1);
            if (s != null && s.isVariable()) vars.add(s.getLabel());
            if (o != null && o.isVariable()) vars.add(o.getLabel());
        }
        return vars;
    }

    private boolean isNamedGraph(Producer producer, Node graphNode, Node graph) {
        for (Node candidate : producer.getGraphNodes(
                graphNode, engine.getQuery().getFrom(graphNode), engine.getMemory())) {
            if (candidate.same(graph)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Node graph: graph URI or Node graph pointer or Node path pointer
     * Exp exp: graph name { BGP }
     */
    private Mappings graph(Producer p, Node graph, Exp exp, Mappings map) {
        boolean external = false;
        Producer np = p;
        if (graph != null && p.isProducer(graph)) {
            // Named graph pattern in GraphStore
            np = p.getProducer(graph, engine.getMemory());
            np.setGraphNode(graph);  // the new gNode
            external = true;
        }

        Exp body = exp.rest();
        Mappings res;
        Node varNode = null;
        Node target = null;

        if (!external) {
            target = graph;
        }

        if (engine.isFederate(exp)) {
            res = engine.subEval(np, target, varNode, body, exp, map, null, false, external);
        } else {
            Exp ee = body;
            Mappings data = null;

            if (graph != null && graph.getPath() == null) {
                // not a path pointer
                if (engine.isParameterGraphMappings()) {
                    // engine graph body with parameter map
                    // pro: if body is optional, engine it with parameter map
                    data = map;
                } else {
                    // engine graph body with values(map)
                    ee = body.complete(map);
                }
            }

            res = engine.subEval(np, target, varNode, ee, exp, data, null, false, external);
        }
        res.setNamedGraph(graph);

        engine.getVisitor().graph(engine, graph, exp, res);
        return res;
    }


}
