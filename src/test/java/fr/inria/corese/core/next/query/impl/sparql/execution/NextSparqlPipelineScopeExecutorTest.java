package fr.inria.corese.core.next.query.impl.sparql.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import fr.inria.corese.core.next.data.api.term.BNode;
import fr.inria.corese.core.next.data.api.term.IRI;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Result-level regressions for blank-node scopes and SELECT projection sets. */
class NextSparqlPipelineScopeExecutorTest extends PipelineTestSupport {

    @ParameterizedTest
    @ValueSource(strings = { "?x ?x", "?x $x", "$x ?x" })
    void repeatedProjectionProducesOneColumn(String projection) {
        try (var result = executor.evaluateTuple("SELECT " + projection + " WHERE { VALUES ?x { 1 } }")) {
            assertEquals(List.of("x"), result.getBindingNames());
            assertTrue(result.hasNext());
            assertEquals("1", result.next().getValue("x").stringValue());
            assertFalse(result.hasNext());
        }
    }

    @Test
    void projectedAliasMayBeReferencedAgain() {
        try (var result = executor.evaluateTuple("SELECT (1 AS ?x) $x (?x + 1 AS ?y) WHERE {}")) {
            assertEquals(List.of("x", "y"), result.getBindingNames());
            assertTrue(result.hasNext());
            var row = result.next();
            assertEquals("1", row.getValue("x").stringValue());
            assertEquals("2", row.getValue("y").stringValue());
            assertFalse(result.hasNext());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "FILTER EXISTS { ?s <http://example.org/knows> ?o }",
            "FILTER NOT EXISTS { ?s <urn:missing> ?o }"
    })
    void blankNodeStillJoinsTriplesAcrossExistsFilter(String filter) {
        insert(iri(ALICE), iri(NAME), valueFactory.createLiteral("Alice"));
        insert(iri(BOB), iri(NAME), valueFactory.createLiteral("Bob"));
        try (var result = executor.evaluateTuple("""
                SELECT ?name WHERE {
                  _:a <http://example.org/knows> ?friend .
                  %s
                  _:a <http://example.org/name> ?name
                }
                """.formatted(filter))) {
            assertTrue(result.hasNext());
            assertEquals("Alice", result.next().getValue("name").stringValue());
            assertFalse(result.hasNext(), "The same blank-node label must join on the same subject");
        }
    }

    /**
     * dawg-optional-filter-005-simplified: SPARQL 1.1 §18.2.2 simplification collapses
     * OPTIONAL { { BGP FILTER } } into OPTIONAL { BGP FILTER }, so the FILTER can
     * reference outer variables at merge time.
     */
    @Test
    @DisplayName("FILTER inside nested OPTIONAL group uses outer variable after SPARQL 1.1 simplification")
    void filterInsideNestedOptionalGroupUsesOuterVarAfterSimplification() {
        IRI dcTitle = iri("http://purl.org/dc/elements/1.1/title");
        IRI xPrice = iri("http://example.org/ns#price");
        IRI book1 = iri("http://example.org/books#book1");
        IRI book2 = iri("http://example.org/books#book2");
        IRI book3 = iri("http://example.org/books#book3");

        insert(book1, dcTitle, valueFactory.createLiteral("TITLE 1"));
        insert(book1, xPrice, valueFactory.createLiteral(10));
        insert(book2, dcTitle, valueFactory.createLiteral("TITLE 2"));
        insert(book2, xPrice, valueFactory.createLiteral(20));
        insert(book3, dcTitle, valueFactory.createLiteral("TITLE 3"));

        try (var result = executor.evaluateTuple("""
                PREFIX dc: <http://purl.org/dc/elements/1.1/>
                PREFIX x:  <http://example.org/ns#>
                SELECT ?title ?price
                WHERE {
                  ?book dc:title ?title .
                  OPTIONAL {
                    { ?book x:price ?price .
                      FILTER (?title = "TITLE 2") . }
                  }
                }
                """)) {
            var rows = result.stream().toList();
            assertEquals(3, rows.size(), "All three titles must appear");
            var title2 = rows.stream()
                    .filter(r -> "TITLE 2".equals(r.getValue("title").stringValue()))
                    .findFirst().orElseThrow();
            assertEquals("20", title2.getValue("price").stringValue(),
                    "TITLE 2 must have price after SPARQL 1.1 simplification");
            rows.stream()
                    .filter(r -> !"TITLE 2".equals(r.getValue("title").stringValue()))
                    .forEach(r -> assertNull(r.getValue("price"),
                            "Non-TITLE-2 books must have no price"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{ ?s ?p ?o FILTER(?x = 1) } ?a ?b ?c",
            "?a ?b ?c { ?s ?p ?o FILTER(?x = 1) }",
            "{ { ?s ?p ?o FILTER(?x = 1) } ?a ?b ?c }"
    })
    void nestedOptionalFilterKeepsItsScopeAcrossSiblingPatterns(String pattern) {
        try (var result = executor.evaluateTuple("""
                SELECT * WHERE {
                  VALUES ?x { 1 }
                  OPTIONAL { %s }
                }
                """.formatted(pattern))) {
            var rows = result.stream().toList();
            assertEquals(1, rows.size());
            assertEquals("1", rows.get(0).getValue("x").stringValue());
            for (String variable : List.of("s", "p", "o", "a", "b", "c")) {
                assertNull(rows.get(0).getValue(variable),
                        "The nested filter cannot use the outer binding of ?x");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{ ?s ?p ?o FILTER(?x = 1) }",
            "{ { ?s ?p ?o FILTER(?x = 1) } }"
    })
    void nestedOptionalSimplifiesToAllowOuterBinding(String pattern) {
        // SPARQL 1.1 §18.2.2 simplification: extra braces around an OPTIONAL body are
        // folded away, so the FILTER can see the outer ?x binding at merge time.
        // For x=1 the triple alice-knows-bob satisfies the pattern and the filter passes;
        // for x=2 the filter fails and s/p/o remain unbound.
        try (var result = executor.evaluateTuple("""
                SELECT * WHERE {
                  VALUES ?x { 1 2 }
                  OPTIONAL { %s }
                }
                """.formatted(pattern))) {
            var rows = result.stream().toList();
            assertEquals(2, rows.size());
            var x1 = rows.stream().filter(r -> "1".equals(r.getValue("x").stringValue()))
                    .findFirst().orElseThrow();
            assertEquals(iri(ALICE), x1.getValue("s"),
                    "x=1: OPTIONAL body matched, s must be bound");
            var x2 = rows.stream().filter(r -> "2".equals(r.getValue("x").stringValue()))
                    .findFirst().orElseThrow();
            assertNull(x2.getValue("s"), "x=2: filter fails, s must be unbound");
        }
    }

    @Test
    void directOptionalFilterCanUseOuterBindings() {
        try (var result = executor.evaluateTuple("""
                SELECT * WHERE {
                  VALUES ?x { 1 2 }
                  OPTIONAL { ?s ?p ?o FILTER(?x = 1) }
                }
                """)) {
            var rows = result.stream().toList();
            assertEquals(2, rows.size());
            var matching = rows.stream().filter(r -> "1".equals(r.getValue("x").stringValue()))
                    .findFirst().orElseThrow();
            assertEquals(iri(ALICE), matching.getValue("s"));
            assertEquals(iri(KNOWS), matching.getValue("p"));
            assertEquals(iri(BOB), matching.getValue("o"));
            var nonMatching = rows.stream().filter(r -> "2".equals(r.getValue("x").stringValue()))
                    .findFirst().orElseThrow();
            assertNull(nonMatching.getValue("s"));
        }
    }

    @Test
    void constructLabelCreatesAFreshNodeInsteadOfReusingTheWhereBinding() {
        try (var result = executor.evaluateGraph("""
                CONSTRUCT { _:a <urn:friend> ?friend }
                WHERE { _:a <http://example.org/knows> ?friend }
                """)) {
            assertTrue(result.hasNext());
            var triple = result.next();
            assertInstanceOf(BNode.class, triple.getSubject());
            assertEquals(iri("urn:friend"), triple.getPredicate());
            assertEquals(iri(BOB), triple.getObject());
            assertFalse(result.hasNext());
        }
    }
}
