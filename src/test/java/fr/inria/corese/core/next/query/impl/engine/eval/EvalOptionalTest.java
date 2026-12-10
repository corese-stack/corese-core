package fr.inria.corese.core.next.query.impl.engine.eval;

import fr.inria.corese.core.next.query.Repositories;
import org.junit.jupiter.api.Test;

import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration-level correctness tests for EvalOptional streaming fast paths:
 * <ul>
 *   <li><b>FP-B</b> ({@code evalOptionalBothStreaming}): both left and right sides are pure BGPs.</li>
 *   <li><b>FP-N</b> ({@code evalOptionalFullStreamingNestedRight}): left = pure BGP,
 *       right = {@code {pureBGP OPTIONAL {pureBGP}}}.</li>
 * </ul>
 *
 * <p>Each test asserts the same semantics as the standard materialized path:
 * bound when a triple exists, unbound when it does not.</p>
 */
class EvalOptionalTest {

    // -------------------------------------------------------------------------
    // FP-B: both sides pure BGP  →  ?s :A ?a OPTIONAL { ?s :B ?b }
    // -------------------------------------------------------------------------

    /** All subjects have B → every row has B bound. */
    @Test
    void fpB_allSubjectsHaveOptionalProperty() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "<urn:s0> <urn:A> <urn:a0> ; <urn:B> <urn:b0> . " +
                    "<urn:s1> <urn:A> <urn:a1> ; <urn:B> <urn:b1> . }");

            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:A> ?a OPTIONAL { ?s <urn:B> ?b } }")) {
                var rows = result.stream().toList();
                assertEquals(2, rows.size());
                rows.forEach(r -> assertNotNull(r.getValue("b"),
                        "Every subject has B — ?b must be bound for " + r.getValue("s")));
            }
        }
    }

    /** No subject has B → every row has B unbound (left-only emit). */
    @Test
    void fpB_noSubjectHasOptionalProperty() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "<urn:s0> <urn:A> <urn:a0> . " +
                    "<urn:s1> <urn:A> <urn:a1> . }");

            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:A> ?a OPTIONAL { ?s <urn:B> ?b } }")) {
                var rows = result.stream().toList();
                assertEquals(2, rows.size());
                rows.forEach(r -> assertNull(r.getValue("b"),
                        "No subject has B — ?b must be unbound for " + r.getValue("s")));
            }
        }
    }

    /** Mixed data: some subjects have B, others do not. */
    @Test
    void fpB_mixedOptionalBinding() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "<urn:s0> <urn:A> <urn:a0> ; <urn:B> <urn:b0> . " +
                    "<urn:s1> <urn:A> <urn:a1> . " +
                    "<urn:s2> <urn:A> <urn:a2> ; <urn:B> <urn:b2> . " +
                    "<urn:s3> <urn:A> <urn:a3> . }");

            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:A> ?a OPTIONAL { ?s <urn:B> ?b } }")) {
                var bySubject = result.stream().collect(Collectors.toMap(
                        r -> r.getValue("s").stringValue(),
                        r -> r));
                assertEquals(4, bySubject.size());
                assertNotNull(bySubject.get("urn:s0").getValue("b"), "s0 has B");
                assertNull(bySubject.get("urn:s1").getValue("b"),    "s1 has no B");
                assertNotNull(bySubject.get("urn:s2").getValue("b"), "s2 has B");
                assertNull(bySubject.get("urn:s3").getValue("b"),    "s3 has no B");
            }
        }
    }

    /** LIMIT applies correctly when FP-B is active — no extra rows emitted. */
    @Test
    void fpB_limitIsRespected() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "<urn:s0> <urn:A> <urn:a0> ; <urn:B> <urn:b0> . " +
                    "<urn:s1> <urn:A> <urn:a1> ; <urn:B> <urn:b1> . " +
                    "<urn:s2> <urn:A> <urn:a2> ; <urn:B> <urn:b2> . }");

            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:A> ?a OPTIONAL { ?s <urn:B> ?b } } LIMIT 2")) {
                assertEquals(2, result.stream().count());
            }
        }
    }

    // -------------------------------------------------------------------------
    // FP-N: left = pure BGP, right = { pureBGP OPTIONAL { pureBGP } }
    //   Query:  ?s :A ?a OPTIONAL { ?s :B ?b OPTIONAL { ?s :C ?c } }
    // -------------------------------------------------------------------------

    /** All subjects have A, B, and C → all three vars bound for every row. */
    @Test
    void fpN_allThreeLevelsBound() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "<urn:s0> <urn:A> <urn:a0> ; <urn:B> <urn:b0> ; <urn:C> <urn:c0> . " +
                    "<urn:s1> <urn:A> <urn:a1> ; <urn:B> <urn:b1> ; <urn:C> <urn:c1> . }");

            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:A> ?a " +
                    "OPTIONAL { ?s <urn:B> ?b OPTIONAL { ?s <urn:C> ?c } } }")) {
                var rows = result.stream().toList();
                assertEquals(2, rows.size());
                rows.forEach(r -> {
                    assertNotNull(r.getValue("b"), "B must be bound: " + r.getValue("s"));
                    assertNotNull(r.getValue("c"), "C must be bound: " + r.getValue("s"));
                });
            }
        }
    }

    /** Subjects have A and B but not C → B bound, C unbound. */
    @Test
    void fpN_middleLevelBoundInnerAbsent() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "<urn:s0> <urn:A> <urn:a0> ; <urn:B> <urn:b0> . " +
                    "<urn:s1> <urn:A> <urn:a1> ; <urn:B> <urn:b1> . }");

            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:A> ?a " +
                    "OPTIONAL { ?s <urn:B> ?b OPTIONAL { ?s <urn:C> ?c } } }")) {
                var rows = result.stream().toList();
                assertEquals(2, rows.size());
                rows.forEach(r -> {
                    assertNotNull(r.getValue("b"), "B must be bound");
                    assertNull(r.getValue("c"),    "C must be unbound — no C triple exists");
                });
            }
        }
    }

    /** Mixed 5-entity dataset covering all combinations. */
    @Test
    void fpN_mixedThreeLevelOptional() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    // s0: A+B+C  → b bound, c bound
                    "<urn:s0> <urn:A> <urn:a0> ; <urn:B> <urn:b0> ; <urn:C> <urn:c0> . " +
                    // s1: A+B    → b bound, c unbound
                    "<urn:s1> <urn:A> <urn:a1> ; <urn:B> <urn:b1> . " +
                    // s2: A only → b unbound, c unbound
                    "<urn:s2> <urn:A> <urn:a2> . " +
                    // s3: A+C (no B) → b unbound, c unbound (B failed — C check skipped)
                    "<urn:s3> <urn:A> <urn:a3> ; <urn:C> <urn:c3> . " +
                    // s4: A+B+C  → b bound, c bound
                    "<urn:s4> <urn:A> <urn:a4> ; <urn:B> <urn:b4> ; <urn:C> <urn:c4> . }");

            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:A> ?a " +
                    "OPTIONAL { ?s <urn:B> ?b OPTIONAL { ?s <urn:C> ?c } } }")) {
                var bySubject = result.stream().collect(Collectors.toMap(
                        r -> r.getValue("s").stringValue(), r -> r));
                assertEquals(5, bySubject.size());

                // s0: A+B+C
                assertNotNull(bySubject.get("urn:s0").getValue("b"), "s0: B bound");
                assertNotNull(bySubject.get("urn:s0").getValue("c"), "s0: C bound");
                // s1: A+B
                assertNotNull(bySubject.get("urn:s1").getValue("b"), "s1: B bound");
                assertNull(bySubject.get("urn:s1").getValue("c"),    "s1: C unbound");
                // s2: A only
                assertNull(bySubject.get("urn:s2").getValue("b"),    "s2: B unbound");
                assertNull(bySubject.get("urn:s2").getValue("c"),    "s2: C unbound");
                // s3: A+C (B absent → outer optional fails → C never checked)
                assertNull(bySubject.get("urn:s3").getValue("b"),    "s3: B unbound");
                assertNull(bySubject.get("urn:s3").getValue("c"),    "s3: C unbound (B gate)");
                // s4: A+B+C
                assertNotNull(bySubject.get("urn:s4").getValue("b"), "s4: B bound");
                assertNotNull(bySubject.get("urn:s4").getValue("c"), "s4: C bound");
            }
        }
    }

    /** B matches multiple times per subject — each B result independently probes C. */
    @Test
    void fpN_multipleRightSolutionsPerSubject() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    // s0 has two B values, one C value
                    "<urn:s0> <urn:A> <urn:a0> ; <urn:B> <urn:b0a> ; <urn:B> <urn:b0b> ; <urn:C> <urn:c0> . }");

            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:A> ?a " +
                    "OPTIONAL { ?s <urn:B> ?b OPTIONAL { ?s <urn:C> ?c } } }")) {
                // 2 B values × 1 C value each = 2 rows (both with C bound)
                var rows = result.stream().toList();
                assertEquals(2, rows.size(), "Two B matches yield two rows");
                rows.forEach(r -> assertNotNull(r.getValue("c"), "C bound for each B solution"));
            }
        }
    }

    /** Empty data — no results. */
    @Test
    void fpN_emptyDataset() {
        try (var repo = Repositories.create()) {
            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:A> ?a " +
                    "OPTIONAL { ?s <urn:B> ?b OPTIONAL { ?s <urn:C> ?c } } }")) {
                assertEquals(0, result.stream().count());
            }
        }
    }

    /** LIMIT applies correctly when FP-N is active. */
    @Test
    void fpN_limitIsRespected() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "<urn:s0> <urn:A> <urn:a0> ; <urn:B> <urn:b0> ; <urn:C> <urn:c0> . " +
                    "<urn:s1> <urn:A> <urn:a1> ; <urn:B> <urn:b1> ; <urn:C> <urn:c1> . " +
                    "<urn:s2> <urn:A> <urn:a2> ; <urn:B> <urn:b2> ; <urn:C> <urn:c2> . }");

            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:A> ?a " +
                    "OPTIONAL { ?s <urn:B> ?b OPTIONAL { ?s <urn:C> ?c } } } LIMIT 2")) {
                assertEquals(2, result.stream().count());
            }
        }
    }

    /** FP-N result count equals standard query without OPTIONAL (when all data is complete). */
    @Test
    void fpN_rowCountMatchesExpectation() {
        try (var repo = Repositories.create()) {
            // 3 subjects each with A+B+C, plus 2 subjects with only A
            repo.update("INSERT DATA { " +
                    "<urn:s0> <urn:A> <urn:a0> ; <urn:B> <urn:b0> ; <urn:C> <urn:c0> . " +
                    "<urn:s1> <urn:A> <urn:a1> ; <urn:B> <urn:b1> ; <urn:C> <urn:c1> . " +
                    "<urn:s2> <urn:A> <urn:a2> ; <urn:B> <urn:b2> ; <urn:C> <urn:c2> . " +
                    "<urn:s3> <urn:A> <urn:a3> . " +
                    "<urn:s4> <urn:A> <urn:a4> . }");

            try (var result = repo.select(
                    "SELECT * WHERE { ?s <urn:A> ?a " +
                    "OPTIONAL { ?s <urn:B> ?b OPTIONAL { ?s <urn:C> ?c } } }")) {
                assertEquals(5, result.stream().count(), "One row per subject");
            }
        }
    }
}
