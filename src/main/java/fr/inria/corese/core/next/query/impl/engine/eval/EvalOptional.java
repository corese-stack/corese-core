package fr.inria.corese.core.next.query.impl.engine.eval;

import fr.inria.corese.core.next.query.impl.engine.pattern.Exp;
import fr.inria.corese.core.next.query.impl.engine.pattern.QueryPlan;
import fr.inria.corese.core.next.query.impl.engine.solution.Mapping;
import fr.inria.corese.core.next.query.impl.engine.solution.MappingSet;
import fr.inria.corese.core.next.query.impl.engine.solution.Mappings;
import fr.inria.corese.core.next.query.impl.engine.solution.Memory;

import fr.inria.corese.core.next.query.impl.engine.model.Node;
import fr.inria.corese.core.next.query.impl.engine.spi.Environment;
import fr.inria.corese.core.next.query.impl.engine.spi.Producer;
import fr.inria.corese.core.next.query.impl.engine.storage.StorageManagerProducer;

import java.util.Iterator;
import java.util.List;

import static fr.inria.corese.core.next.query.impl.engine.eval.Eval.STOP;

/**
 * @author corby
 */
public class EvalOptional {

    Eval engine;
    private volatile boolean stop = false;

    EvalOptional(Eval e) {
        engine = e;
    }

    /**
     * @return the stop
     */
    public boolean isStop() {
        return stop;
    }

    /**
     * @param stop the stop to set
     */
    public void setStop(boolean stop) {
        this.stop = stop;
    }

    /**
     * A optional B Filter F map1 = eval(A) ; map2 = eval(values Vb {
     * distinct(map1/Vb) } B) Vb = variables in-subscope in B, ie in-scope
     * except in right arg of an optional in B for m1 in map1: for m2 in map2:
     * if m1.compatible(m2): merge = m1.merge(m2) if eval(F(merge)) result +=
     * merge ...
     */
    @SuppressWarnings("java:S3776")
    int eval(Producer p, Node graphNode, Exp exp, Mappings data, Stack stack, int n) {
        int backtrack = n - 1;
        Memory env = engine.getMemory();
        Exp rest = exp.rest();

        // Full-streaming fast paths: when the left side (exp.first()) is a pure BGP,
        // stream it directly into Memory — avoiding Mapping allocation for every left row.
        // Eligibility pre-checks: StorageManagerProducer, no diagnostics, no inscope filter, not postponed.
        if (p instanceof StorageManagerProducer smpFull
                && !smpFull.hasDiagnostics()
                && exp.getInscopeFilter() == null
                && !exp.isPostpone()
                && smpFull.isEligibleForPureBGPStreaming(exp.first())) {

            List<Node> fromFull = getQuery().getFrom(graphNode);

            if (smpFull.isEligibleForPureBGPStreaming(rest)) {
                // FP-B: left=pure BGP, right=pure BGP → both sides streaming, zero intermediate Mapping allocations.
                return evalOptionalBothStreaming(smpFull, p, graphNode, exp, stack, n, env, fromFull, rest);
            }

            // FP-N: left=pure BGP, right=bare OPTIONAL{pure-BGP, pure-BGP} → 3-level streaming.
            // WhereCompiler.compileGroup wraps every OPTIONAL inside an AND single-child node,
            // so rest is typically AND[OPTIONAL(B, C)] rather than a bare OPTIONAL(B, C).
            // peelOptional() unwraps either form.
            //
            // Safety invariant: FP-N is only correct when innerRight does not introduce bindings
            // for a variable that is already bound by outerLeft but NOT by innerLeft.  Violation
            // creates the "not-well-designed" nested-optional semantic error: in the standard
            // materialization path the inner LeftJoin can bind that variable to a *different* value,
            // making the outer merge incompatible; in FP-N streaming that incompatibility is
            // invisible because the variable is already in Memory from the outer left.
            // Guard: vars(innerRight) ∩ vars(outerLeft) ⊆ vars(innerLeft).
            Exp peeled = peelOptional(rest);
            if (peeled != null
                    && peeled.getInscopeFilter() == null
                    && !peeled.isPostpone()
                    && peeled.rest() != null
                    && smpFull.isEligibleForPureBGPStreaming(peeled.first())
                    && smpFull.isEligibleForPureBGPStreaming(peeled.rest())
                    && isFpnSafe(exp.first(), peeled.first(), peeled.rest())) {
                return evalOptionalFullStreamingNestedRight(smpFull, p, graphNode, exp, stack, n, env, fromFull, peeled);
            }
        }

        Mappings map1 = engine.subEval(p, graphNode, null, exp.first(), exp, data);
        if (isStop()) {
            return STOP;
        }
        if (map1.isEmpty()) {
            return backtrack;
        }

        // Streaming fast path: when the OPTIONAL right side is a pure-BGP with no filters and no
        // nested OPTIONAL expressions, skip map2 materialization and Mapping.merge() allocations.
        // Push each left mapping into Memory, stream right results directly into Memory at the same
        // stack level n using visitFirst index probes (shared variable already bound → S+P lookup),
        // then invoke engine.eval without creating intermediate merge Mapping objects.
        if (p instanceof StorageManagerProducer smp
                && !smp.hasDiagnostics()
                && exp.getInscopeFilter() == null
                && !exp.isPostpone()
                && smp.isEligibleForPureBGPStreaming(rest)) {
            return evalOptionalStreaming(smp, p, graphNode, stack, n, map1, env, rest);
        }

        Mappings map2;
        MappingSet set1 = new MappingSet(map1);
        Mappings map = set1.prepareMappingsRest(rest);

        if (map != null && exp.getInscopeFilter() != null) {
            /*
             * Use case: BGP1 optional { filter(exp) BGP2} all var in
             * exp.getVariables() are inscope(BGP1, BGP2) and are bound in
             * Mappings map => select Mapping m in map where filter (exp)
             * succeed and skip Mapping m otherwise
             *
             */

            map = filter(graphNode, exp, env, p, map);
        }

        /*
         * Push bindings from map1 into rest when there is at least one variable
         * in-subscope of rest that is always bound in map1.
         * For example, with query patterns like ?x p ?y optional(?y q ?z),
         * if the variable is not bound in every map1, no values are generated.
         *
         * set1.getJoinMappings(): Mappings to be considered by rest, either
         * pushed into rest or stored in Memory to be used in eval(rest).
         */
        if (map != null && map.isEmpty()) {
            // Every Mapping fail filter, rest() will always fail: skip optional rest()
            map2 = Mappings.create(env.getQuery());
        } else {
            map2 = engine.subEval(p, graphNode, null, rest, exp, map);
        }

        engine.getVisitor().optional(engine, engine.getGraphNode(graphNode), exp, map1, map2);

        MappingSet set = new MappingSet(exp, set1,
                new MappingSet(map2));
        set.start();

        for (Mapping m1 : map1) {
            if (isStop()) {
                return STOP;
            }
            boolean success;
            int nbsuc = 0;

            for (Mapping m2 : set.getCandidateMappings(m1)) {
                if (isStop()) {
                    return STOP;
                }
                Mapping merge = m1.merge(m2);
                if (merge != null) {
                    success = filter(env, p, graphNode, merge, exp);
                    if (success) {
                        nbsuc++;
                        if (env.push(merge, n)) {
                            backtrack = engine.eval(p, graphNode, stack, n + 1);
                            env.pop(merge);
                            if (backtrack < n) {
                                return backtrack;
                            }
                        }
                    }
                }
            }

            if ((nbsuc == 0) && (env.push(m1, n))) {
                backtrack = engine.eval(p, graphNode, stack, n + 1);
                env.pop(m1);
                if (backtrack < n) {
                    return backtrack;
                }
            }
        }

        return backtrack;
    }

    /**
     * Remove Mapping that fail in-scope filter Use case: BGP1 optional {
     * filter(var) BGP2 } var memberOf in-scope(BGP1, BGP2) Mappings map = eval
     * (BGP1) skip binding Mapping m when it fail filter(var) Remove such
     * Mapping m from map before binding BGP2 with map
     */
    Mappings filter(Node gNode, Exp exp, Environment memory, Producer p, Mappings map) {
        Iterator<Mapping> it = map.iterator();
        while (it.hasNext()) {
            Mapping m = it.next();
            m.setQuery(memory.getQuery());
            m.setMap(memory.getMap());
            m.setBind(memory.getBind());
            m.setEval(engine);
            boolean suc = true;

            for (Exp ft : exp.getInscopeFilter()) {
                boolean b = engine.test(gNode, ft.getFilter(), m, p);
                if (!b) {
                    suc = false;
                    break;
                }
            }

            if (!suc) {
                it.remove();
            }
        }
        return map;
    }


    boolean filter(Environment memory, Producer p, Node gNode, Mapping map, Exp exp) {
        if (exp.isPostpone()) {
            // A optional B
            // filters of B must be evaluated now
            for (Exp f : exp.getPostpone()) {
                map.setQuery(memory.getQuery());
                map.setMap(memory.getMap());
                map.setBind(memory.getBind());
                map.setEval(engine);
                boolean b = engine.test(gNode, f.getFilter(), map, p);
                if (engine.hasFilter()) {
                    b = engine.getVisitor().filter(engine, gNode, f.getFilter().getExp(), b);
                }
                if (!b) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * FP-B: Both left and right sides are pure filter-free BGPs.
     *
     * <p>Streams the left BGP directly into Memory (no {@link Mapping} allocation per left row),
     * then for each left result probes the right BGP in the same Memory environment.
     * If no right match exists the left-only binding is emitted (OPTIONAL semantics).</p>
     */
    private int evalOptionalBothStreaming(StorageManagerProducer smp, Producer p,
            Node graphNode, Exp exp, Stack stack, int n, Memory env,
            List<Node> from, Exp rest) {
        int[] backtrack = {n - 1};
        smp.forEachBGPSolutionIntoMemory(graphNode, from, exp.first(), env, n, () -> {
            if (isStop()) return true;
            int[] rightSuc = {0};
            smp.forEachBGPSolutionIntoMemory(graphNode, from, rest, env, n, () -> {
                rightSuc[0]++;
                backtrack[0] = engine.eval(p, graphNode, stack, n + 1);
                return backtrack[0] < n;
            });
            if (rightSuc[0] > 0 && backtrack[0] < n) return true;
            if (rightSuc[0] == 0) {
                backtrack[0] = engine.eval(p, graphNode, stack, n + 1);
                return backtrack[0] < n;
            }
            return false;
        });
        if (isStop()) return STOP;
        return backtrack[0];
    }

    /**
     * FP-N: Left side is a pure BGP; right side is {@code {pureBGP1 OPTIONAL {pureBGP2}}}.
     *
     * <p>Three-level streaming: streams the left BGP, then for each left result streams
     * {@code pureBGP1} (optional outer), then for each of those results streams {@code pureBGP2}
     * (optional inner). All three levels are probed directly in Memory — zero intermediate
     * {@link Mapping} allocations. OPTIONAL semantics are preserved at each level.</p>
     *
     * <p>Typical use case: nested optional person attributes, e.g.
     * {@code ?person :name ?n . OPTIONAL { ?person :birth ?b . OPTIONAL { ?person :death ?d . }}}</p>
     */
    private int evalOptionalFullStreamingNestedRight(StorageManagerProducer smp, Producer p,
            Node graphNode, Exp exp, Stack stack, int n, Memory env,
            List<Node> from, Exp nestedOpt) {
        int[] backtrack = {n - 1};
        Exp innerLeft = nestedOpt.first();
        Exp innerRight = nestedOpt.rest();
        smp.forEachBGPSolutionIntoMemory(graphNode, from, exp.first(), env, n, () -> {
            if (isStop()) return true;
            int[] outerSuc = {0};
            smp.forEachBGPSolutionIntoMemory(graphNode, from, innerLeft, env, n, () -> {
                outerSuc[0]++;
                int[] innerSuc = {0};
                smp.forEachBGPSolutionIntoMemory(graphNode, from, innerRight, env, n, () -> {
                    innerSuc[0]++;
                    backtrack[0] = engine.eval(p, graphNode, stack, n + 1);
                    return backtrack[0] < n;
                });
                if (innerSuc[0] > 0 && backtrack[0] < n) return true;
                if (innerSuc[0] == 0) {
                    backtrack[0] = engine.eval(p, graphNode, stack, n + 1);
                    return backtrack[0] < n;
                }
                return false;
            });
            if (outerSuc[0] > 0 && backtrack[0] < n) return true;
            if (outerSuc[0] == 0) {
                backtrack[0] = engine.eval(p, graphNode, stack, n + 1);
                return backtrack[0] < n;
            }
            return false;
        });
        if (isStop()) return STOP;
        return backtrack[0];
    }

    /**
     * Streaming OPTIONAL evaluation for pure-BGP, filter-free right sides.
     *
     * <p>For each left mapping in {@code map1}: pushes it into Memory at stack level {@code n},
     * streams the right-side BGP solutions directly into Memory via
     * {@link StorageManagerProducer#forEachBGPSolutionIntoMemory} (Memory serves as the outer
     * lookup environment so shared variables resolve to index probes), then calls
     * {@link Eval#eval} once per combined solution. If no right-side solution matches, the
     * left-only mapping is emitted (standard OPTIONAL semantics). No {@link Mapping#merge}
     * objects or right-side {@link Mappings} collection are allocated.</p>
     */
    private int evalOptionalStreaming(StorageManagerProducer smp, Producer p,
            Node graphNode, Stack stack, int n,
            Mappings map1, Memory env, Exp rest) {
        int[] backtrack = {n - 1};
        List<Node> from = getQuery().getFrom(graphNode);

        for (Mapping m1 : map1) {
            if (isStop()) return STOP;
            if (!env.push(m1, n)) continue;

            int[] nbsuc = {0};
            smp.forEachBGPSolutionIntoMemory(graphNode, from, rest, env, n, () -> {
                nbsuc[0]++;
                backtrack[0] = engine.eval(p, graphNode, stack, n + 1);
                return backtrack[0] < n; // stop if early-stop (LIMIT/STOP) requested
            });

            // Only propagate early-stop if the lambda was actually invoked (nbsuc > 0).
            // When nbsuc == 0 the lambda was never called so backtrack[0] still holds the
            // previous iteration's value (or the initial n-1), which must not be misread
            // as an early-stop signal from the right-side streaming.
            if (nbsuc[0] > 0 && backtrack[0] < n) {
                env.pop(m1);
                return backtrack[0];
            }

            if (nbsuc[0] == 0) {
                // No right-side match: emit left-only result (OPTIONAL semantics)
                backtrack[0] = engine.eval(p, graphNode, stack, n + 1);
                if (backtrack[0] < n) {
                    env.pop(m1);
                    return backtrack[0];
                }
            }

            env.pop(m1);
        }
        return backtrack[0];
    }

    /**
     * FP-N safety guard: returns {@code true} when streaming innerRight directly into Memory
     * is semantically equivalent to materialising the inner LeftJoin first.
     *
     * <p>The unsafe case arises when innerRight would bind a variable ?x that is already bound
     * by outerLeft but is NOT also bound by innerLeft.  In the standard materialisation path the
     * inner LeftJoin can bind ?x to a different value, making the outer merge incompatible and
     * suppressing a row.  FP-N streaming misses this because ?x is already in Memory from the
     * outer-left probe, so innerRight sees it as a constraint rather than producing a conflicting
     * binding.</p>
     *
     * <p>Formal condition: {@code vars(innerRight) ∩ vars(outerLeft) ⊆ vars(innerLeft)}.</p>
     */
    private static boolean isFpnSafe(Exp outerLeft, Exp innerLeft, Exp innerRight) {
        List<Node> outerVars = outerLeft.getNodes();
        if (outerVars.isEmpty()) return true;
        List<Node> innerLeftVars = innerLeft.getNodes();
        for (Node v : innerRight.getNodes()) {
            if (outerVars.contains(v) && !innerLeftVars.contains(v)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns the bare OPTIONAL node when {@code exp} is either a bare OPTIONAL or
     * an AND node with a single OPTIONAL child (WhereCompiler wrapping pattern).
     * Returns {@code null} for anything else.
     */
    private static Exp peelOptional(Exp exp) {
        if (exp.isOptional()) {
            return exp;
        }
        if (exp.isAnd() && exp.size() == 1 && exp.get(0).isOptional()) {
            return exp.get(0);
        }
        return null;
    }

    QueryPlan getQuery() {
        return engine.getMemory().getQuery();
    }
}
