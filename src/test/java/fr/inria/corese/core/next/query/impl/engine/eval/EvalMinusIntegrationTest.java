package fr.inria.corese.core.next.query.impl.engine.eval;

import fr.inria.corese.core.next.query.Repositories;
import org.junit.jupiter.api.Test;

import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration-level correctness tests for {@link EvalMinus} SPARQL MINUS evaluation.
 *
 * <p>Covers the three strategies selected by shared-variable count:</p>
 * <ul>
 *   <li>0 shared vars — all left mappings pass through.</li>
 *   <li>1 shared var — FP-2 per-binding EXISTS fast path with index-targeted lookup.</li>
 *   <li>2+ shared vars — per-mapping {@code tryBGPExists} or VALUES-injection fallback.</li>
 * </ul>
 */
class EvalMinusIntegrationTest {

    // -------------------------------------------------------------------------
    // 0 shared variables — SPARQL semantics: all left rows pass through
    // -------------------------------------------------------------------------

    /** No variables in common: MINUS has no effect — all left rows are returned. */
    @Test
    void zeroSharedVars_allLeftRowsPass() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "<urn:s0> <urn:type> <urn:X> . " +
                    "<urn:s1> <urn:type> <urn:X> . " +
                    "<urn:r0> <urn:other> <urn:Y> . }");

            // ?s and ?r share no variables → MINUS has no effect
            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:type> <urn:X> MINUS { ?r <urn:other> <urn:Y> } }")) {
                assertEquals(2, result.stream().count(), "0 shared vars: all left rows pass");
            }
        }
    }

    /** No variables in common, right side empty: all left rows still pass. */
    @Test
    void zeroSharedVars_emptyRightSide() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { <urn:s0> <urn:type> <urn:X> . }");

            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:type> <urn:X> MINUS { ?r <urn:absent> <urn:Y> } }")) {
                assertEquals(1, result.stream().count());
            }
        }
    }

    // -------------------------------------------------------------------------
    // 1 shared variable — FP-2 per-binding EXISTS fast path
    // -------------------------------------------------------------------------

    /** Shared var ?s: subjects that appear in the right BGP are excluded. */
    @Test
    void oneSharedVar_excludesMatchingSubjects() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "<urn:s0> <urn:type> <urn:X> . " +
                    "<urn:s1> <urn:type> <urn:X> . " +
                    "<urn:s2> <urn:type> <urn:X> . " +
                    // s0 and s1 appear in the exclusion pattern
                    "<urn:s0> <urn:excluded> <urn:yes> . " +
                    "<urn:s1> <urn:excluded> <urn:yes> . }");

            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:type> <urn:X> MINUS { ?s <urn:excluded> <urn:yes> } }")) {
                var subjects = result.stream()
                        .map(r -> r.getValue("s").stringValue())
                        .collect(Collectors.toSet());
                assertEquals(1, subjects.size(), "Only s2 survives MINUS");
                assertTrue(subjects.contains("urn:s2"));
            }
        }
    }

    /** Right side empty → no exclusions, all left rows returned. */
    @Test
    void oneSharedVar_emptyRightSide_allPass() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "<urn:s0> <urn:type> <urn:X> . " +
                    "<urn:s1> <urn:type> <urn:X> . }");

            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:type> <urn:X> MINUS { ?s <urn:absent> <urn:z> } }")) {
                assertEquals(2, result.stream().count(), "No exclusions when right is empty");
            }
        }
    }

    /** Right side matches all left subjects → empty result. */
    @Test
    void oneSharedVar_rightMatchesAll_emptyResult() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "<urn:s0> <urn:type> <urn:X> ; <urn:excluded> <urn:yes> . " +
                    "<urn:s1> <urn:type> <urn:X> ; <urn:excluded> <urn:yes> . }");

            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:type> <urn:X> MINUS { ?s <urn:excluded> <urn:yes> } }")) {
                assertEquals(0, result.stream().count(), "All subjects excluded");
            }
        }
    }

    /** MINUS with FILTER on the right side: only subjects where right FILTER holds are excluded. */
    @Test
    void oneSharedVar_rightWithFilter_selectiveExclusion() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "<urn:s0> <urn:type> <urn:X> . " +
                    "<urn:s1> <urn:type> <urn:X> . " +
                    "<urn:s0> <urn:score> \"10\"^^<http://www.w3.org/2001/XMLSchema#integer> . " +
                    "<urn:s1> <urn:score> \"5\"^^<http://www.w3.org/2001/XMLSchema#integer> . }");

            // Exclude subjects whose score > 7
            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:type> <urn:X> " +
                    "MINUS { ?s <urn:score> ?sc FILTER(?sc > 7) } }")) {
                var subjects = result.stream()
                        .map(r -> r.getValue("s").stringValue())
                        .collect(Collectors.toSet());
                assertEquals(1, subjects.size(), "s0 (score=10) excluded, s1 (score=5) kept");
                assertTrue(subjects.contains("urn:s1"));
            }
        }
    }

    // -------------------------------------------------------------------------
    // 2+ shared variables
    // -------------------------------------------------------------------------

    /** Two shared variables: exact pair must match to be excluded. */
    @Test
    void twoSharedVars_exactPairExclusion() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "<urn:s0> <urn:rel> <urn:o0> . " +
                    "<urn:s0> <urn:rel> <urn:o1> . " +
                    "<urn:s1> <urn:rel> <urn:o0> . " +
                    // Only the pair (s0, o0) is excluded
                    "<urn:s0> <urn:excluded> <urn:o0> . }");

            // ?s and ?o are both shared
            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:rel> ?o " +
                    "MINUS { ?s <urn:excluded> ?o } }")) {
                var pairs = result.stream()
                        .map(r -> r.getValue("s").stringValue() + "|" + r.getValue("o").stringValue())
                        .collect(Collectors.toSet());
                // (s0,o1) and (s1,o0) survive; (s0,o0) is excluded
                assertEquals(2, pairs.size());
                assertTrue(pairs.contains("urn:s0|urn:o1"), "(s0,o1) must survive");
                assertTrue(pairs.contains("urn:s1|urn:o0"), "(s1,o0) must survive");
            }
        }
    }

    // -------------------------------------------------------------------------
    // Edge cases
    // -------------------------------------------------------------------------

    /** Empty left side → empty result regardless of right side. */
    @Test
    void emptyLeftSide_emptyResult() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { <urn:r> <urn:other> <urn:y> . }");

            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:type> <urn:X> MINUS { ?s <urn:other> <urn:y> } }")) {
                assertEquals(0, result.stream().count());
            }
        }
    }

    /** Both sides empty → empty result. */
    @Test
    void bothSidesEmpty_emptyResult() {
        try (var repo = Repositories.create()) {
            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:type> <urn:X> MINUS { ?s <urn:absent> <urn:y> } }")) {
                assertEquals(0, result.stream().count());
            }
        }
    }

    /** LIMIT on a MINUS query is respected. */
    @Test
    void oneSharedVar_limitIsRespected() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "<urn:s0> <urn:type> <urn:X> . " +
                    "<urn:s1> <urn:type> <urn:X> . " +
                    "<urn:s2> <urn:type> <urn:X> . " +
                    "<urn:s3> <urn:type> <urn:X> . }");

            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:type> <urn:X> MINUS { ?s <urn:absent> <urn:y> } } LIMIT 2")) {
                assertEquals(2, result.stream().count());
            }
        }
    }
}
