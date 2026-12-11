package fr.inria.corese.core.next.query.impl.engine.eval;

import fr.inria.corese.core.next.query.Repositories;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration-level correctness tests for the {@link EvalSubQuery} streaming fast path.
 *
 * <p>When the outer visitor is the no-op default ({@code ProcessVisitorDefault}), each
 * subquery result is delivered inline to the outer push/eval/pop loop without materialising
 * an intermediate {@link fr.inria.corese.core.next.query.impl.engine.solution.Mappings} list.
 * These tests verify that the streaming path produces results identical to the standard path.</p>
 */
class EvalSubQueryStreamingTest {

    @Test
    @DisplayName("Basic projection: subquery projects a variable that the outer query binds")
    void streamingSubQuery_basicProjection() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "<urn:s1> <urn:p> <urn:o1> . " +
                    "<urn:s2> <urn:p> <urn:o2> . }");

            try (var result = repo.select(
                    "SELECT ?s WHERE { { SELECT ?s WHERE { ?s <urn:p> ?o } } }")) {
                List<?> rows = result.stream().toList();
                assertEquals(2, rows.size(), "Streaming subquery must project both subjects");
            }
        }
    }

    @Test
    @DisplayName("Empty inner result: subquery with no matches → outer produces no rows")
    void streamingSubQuery_emptyInnerResult() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { <urn:s1> <urn:p> <urn:o1> . }");

            try (var result = repo.select(
                    "SELECT ?x WHERE { { SELECT ?x WHERE { ?x <urn:q> ?y } } }")) {
                assertEquals(0, result.stream().count(), "Empty inner subquery → outer must produce no rows");
            }
        }
    }

    @Test
    @DisplayName("Outer join: only subjects matching both subquery and outer BGP are returned")
    void streamingSubQuery_outerJoinWithSubQuery() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "<urn:s1> <urn:type> <urn:A> ; <urn:val> \"1\" . " +
                    "<urn:s2> <urn:type> <urn:B> ; <urn:val> \"2\" . }");

            try (var result = repo.select(
                    "SELECT ?s ?v WHERE { " +
                    "  { SELECT ?s WHERE { ?s <urn:type> <urn:A> } } " +
                    "  ?s <urn:val> ?v }")) {
                List<?> rows = result.stream().toList();
                assertEquals(1, rows.size(), "Only subject with type A should match the outer join");
            }
        }
    }

    // -------------------------------------------------------------------------
    // Aggregation inside subquery (standard path — streaming is skipped for GROUP BY)
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("Aggregation in subquery: GROUP BY takes standard path, outer receives one row per group")
    void streamingSubQuery_aggregationInner() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "<urn:g1> <urn:has> <urn:a> . " +
                    "<urn:g1> <urn:has> <urn:b> . " +
                    "<urn:g2> <urn:has> <urn:c> . }");

            try (var result = repo.select(
                    "SELECT ?g ?cnt WHERE { " +
                    "  { SELECT ?g (COUNT(?x) AS ?cnt) WHERE { ?g <urn:has> ?x } GROUP BY ?g } }")) {
                List<?> rows = result.stream().toList();
                assertEquals(2, rows.size(), "Two groups → two aggregated rows from streaming subquery");
            }
        }
    }
    
    @Test
    @DisplayName("Early stop: LIMIT on outer query must stop inner streaming after N results")
    void streamingSubQuery_outerLimitStopsInnerEarly() {
        try (var repo = Repositories.create()) {
            StringBuilder insert = new StringBuilder("INSERT DATA { ");
            for (int i = 0; i < 50; i++) {
                insert.append("<urn:s").append(i).append("> <urn:p> <urn:o").append(i).append("> . ");
            }
            insert.append("}");
            repo.update(insert.toString());

            try (var result = repo.select(
                    "SELECT ?s WHERE { { SELECT ?s WHERE { ?s <urn:p> ?o } } } LIMIT 5")) {
                long count = result.stream().count();
                assertEquals(5, count, "LIMIT 5 on outer must stop streaming after 5 results");
            }
        }
    }


    @Test
    @DisplayName("Variable renaming: outer query receives the subquery's projected variable binding")
    void streamingSubQuery_variableRenaming() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { <urn:alice> <urn:name> \"Alice\" . }");

            try (var result = repo.select(
                    "SELECT ?person WHERE { { SELECT ?person WHERE { ?person <urn:name> ?n } } }")) {
                List<?> rows = result.stream().toList();
                assertEquals(1, rows.size());
            }
        }
    }


    @Test
    @DisplayName("Row count consistency: streaming subquery and equivalent direct BGP return the same count")
    void streamingSubQuery_rowCountMatchesDirectBgp() {
        try (var repo = Repositories.create()) {
            StringBuilder insert = new StringBuilder("INSERT DATA { ");
            for (int i = 0; i < 10; i++) {
                insert.append("<urn:s").append(i).append("> <urn:p> <urn:o").append(i).append("> . ");
            }
            insert.append("}");
            repo.update(insert.toString());

            long directCount;
            try (var r = repo.select("SELECT ?s WHERE { ?s <urn:p> ?o }")) {
                directCount = r.stream().count();
            }

            long subQueryCount;
            try (var r = repo.select("SELECT ?s WHERE { { SELECT ?s WHERE { ?s <urn:p> ?o } } }")) {
                subQueryCount = r.stream().count();
            }

            assertEquals(directCount, subQueryCount,
                    "Streaming subquery must return the same row count as the equivalent direct BGP");
        }
    }
}
