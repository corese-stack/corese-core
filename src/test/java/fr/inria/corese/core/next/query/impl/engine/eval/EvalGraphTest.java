package fr.inria.corese.core.next.query.impl.engine.eval;

import fr.inria.corese.core.next.query.Repositories;
import org.junit.jupiter.api.Test;

import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration-level correctness tests for {@link EvalGraph} SPARQL GRAPH evaluation.
 *
 * <p>Covers both the streaming fast path (pure-BGP body, named graph) and the
 * standard materialized path, verifying correct graph isolation and variable binding.</p>
 */
class EvalGraphTest {

    private static final String G1 = "urn:g1";
    private static final String G2 = "urn:g2";

    // -------------------------------------------------------------------------
    // GRAPH ?g { } — variable graph node
    // -------------------------------------------------------------------------

    /** Variable GRAPH node enumerates all named graphs and their triples. */
    @Test
    void variableGraph_enumeratesAllNamedGraphs() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "GRAPH <" + G1 + "> { <urn:s0> <urn:p> <urn:o0> } " +
                    "GRAPH <" + G2 + "> { <urn:s1> <urn:p> <urn:o1> } }");

            try (var result = repo.select(
                    "SELECT ?g ?s WHERE { GRAPH ?g { ?s <urn:p> ?o } }")) {
                var graphs = result.stream()
                        .map(r -> r.getValue("g").stringValue())
                        .collect(Collectors.toSet());
                assertEquals(2, graphs.size(), "Both named graphs must appear");
                assertTrue(graphs.contains(G1));
                assertTrue(graphs.contains(G2));
            }
        }
    }

    /** Variable GRAPH with no named graphs → empty result. */
    @Test
    void variableGraph_noNamedGraphs_emptyResult() {
        try (var repo = Repositories.create()) {
            // Data in the default graph only
            repo.update("INSERT DATA { <urn:s> <urn:p> <urn:o> }");

            try (var result = repo.select(
                    "SELECT * WHERE { GRAPH ?g { ?s ?p ?o } }")) {
                assertEquals(0, result.stream().count(), "No named graphs → no results");
            }
        }
    }

    /** Variable GRAPH isolates triples per graph — no cross-graph leakage. */
    @Test
    void variableGraph_isolatesTriplesByGraph() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "GRAPH <" + G1 + "> { <urn:s> <urn:p> <urn:o1> } " +
                    "GRAPH <" + G2 + "> { <urn:s> <urn:p> <urn:o2> } }");

            try (var result = repo.select(
                    "SELECT ?g ?o WHERE { GRAPH ?g { <urn:s> <urn:p> ?o } }")) {
                var byGraph = result.stream().collect(Collectors.toMap(
                        r -> r.getValue("g").stringValue(),
                        r -> r.getValue("o").stringValue()));
                assertEquals(2, byGraph.size());
                assertEquals("urn:o1", byGraph.get(G1), "G1 must bind o1");
                assertEquals("urn:o2", byGraph.get(G2), "G2 must bind o2");
            }
        }
    }

    // -------------------------------------------------------------------------
    // GRAPH <iri> { } — concrete graph node
    // -------------------------------------------------------------------------

    /** Concrete GRAPH IRI restricts results to that graph only. */
    @Test
    void concreteGraph_restrictsToConcretGraph() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "GRAPH <" + G1 + "> { <urn:s0> <urn:p> <urn:o0> } " +
                    "GRAPH <" + G2 + "> { <urn:s1> <urn:p> <urn:o1> } }");

            try (var result = repo.select(
                    "SELECT * WHERE { GRAPH <" + G1 + "> { ?s <urn:p> ?o } }")) {
                var subjects = result.stream()
                        .map(r -> r.getValue("s").stringValue())
                        .collect(Collectors.toSet());
                assertEquals(1, subjects.size(), "Only G1 triples returned");
                assertTrue(subjects.contains("urn:s0"));
            }
        }
    }

    /** Concrete GRAPH IRI that doesn't exist → empty result. */
    @Test
    void concreteGraph_nonExistentGraph_emptyResult() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { GRAPH <" + G1 + "> { <urn:s> <urn:p> <urn:o> } }");

            try (var result = repo.select(
                    "SELECT * WHERE { GRAPH <urn:absent> { ?s ?p ?o } }")) {
                assertEquals(0, result.stream().count(), "Non-existent graph → no results");
            }
        }
    }

    // -------------------------------------------------------------------------
    // GRAPH with joins
    // -------------------------------------------------------------------------

    /** Cross-graph join: combine triples from two named graphs via shared variable. */
    @Test
    void crossGraphJoin_sharedVariable() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "GRAPH <" + G1 + "> { <urn:s0> <urn:name> \"Alice\" } " +
                    "GRAPH <" + G2 + "> { <urn:s0> <urn:age> \"30\"^^<http://www.w3.org/2001/XMLSchema#integer> } }");

            try (var result = repo.select(
                    "SELECT ?name ?age WHERE { " +
                    "GRAPH <" + G1 + "> { ?s <urn:name> ?name } " +
                    "GRAPH <" + G2 + "> { ?s <urn:age> ?age } }")) {
                var rows = result.stream().toList();
                assertEquals(1, rows.size(), "One joined row");
                assertEquals("Alice", rows.getFirst().getValue("name").stringValue());
                assertEquals("30", rows.getFirst().getValue("age").stringValue());
            }
        }
    }

    /** GRAPH inside OPTIONAL — graph triples are optional. */
    @Test
    void graphInsideOptional_optionalGraphTriples() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "<urn:s0> <urn:type> <urn:X> . " +
                    "<urn:s1> <urn:type> <urn:X> . " +
                    // Only s0 has data in G1
                    "GRAPH <" + G1 + "> { <urn:s0> <urn:detail> <urn:d0> } }");

            try (var result = repo.select(
                    "SELECT ?s ?d WHERE { ?s <urn:type> <urn:X> " +
                    "OPTIONAL { GRAPH <" + G1 + "> { ?s <urn:detail> ?d } } }")) {
                var rows = result.stream().toList();
                assertEquals(2, rows.size());
                var s0 = rows.stream().filter(r -> r.getValue("s").stringValue().equals("urn:s0")).findFirst().orElseThrow();
                var s1 = rows.stream().filter(r -> r.getValue("s").stringValue().equals("urn:s1")).findFirst().orElseThrow();
                assertNotNull(s0.getValue("d"), "s0 has detail in G1");
                assertNull(s1.getValue("d"),    "s1 has no detail in G1");
            }
        }
    }

    // -------------------------------------------------------------------------
    // GRAPH with variable ?g bound externally
    // -------------------------------------------------------------------------

    /** ?g bound from outer pattern restricts GRAPH to that graph. */
    @Test
    void variableGraph_boundFromOuterPattern() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "<urn:meta> <urn:hasGraph> <" + G1 + "> . " +
                    "GRAPH <" + G1 + "> { <urn:s0> <urn:p> <urn:o0> } " +
                    "GRAPH <" + G2 + "> { <urn:s1> <urn:p> <urn:o1> } }");

            try (var result = repo.select(
                    "SELECT ?g ?s WHERE { " +
                    "<urn:meta> <urn:hasGraph> ?g . " +
                    "GRAPH ?g { ?s <urn:p> ?o } }")) {
                var rows = result.stream().toList();
                assertEquals(1, rows.size(), "Only G1 — bound by outer pattern");
                assertEquals(G1, rows.getFirst().getValue("g").stringValue());
                assertEquals("urn:s0", rows.getFirst().getValue("s").stringValue());
            }
        }
    }

    // -------------------------------------------------------------------------
    // LIMIT
    // -------------------------------------------------------------------------

    /** LIMIT is respected when streaming GRAPH results. */
    @Test
    void variableGraph_limitIsRespected() {
        try (var repo = Repositories.create()) {
            repo.update("INSERT DATA { " +
                    "GRAPH <" + G1 + "> { " +
                    "  <urn:s0> <urn:p> <urn:o0> . " +
                    "  <urn:s1> <urn:p> <urn:o1> . " +
                    "  <urn:s2> <urn:p> <urn:o2> . } }");

            try (var result = repo.select(
                    "SELECT * WHERE { GRAPH ?g { ?s <urn:p> ?o } } LIMIT 2")) {
                assertEquals(2, result.stream().count());
            }
        }
    }
}
