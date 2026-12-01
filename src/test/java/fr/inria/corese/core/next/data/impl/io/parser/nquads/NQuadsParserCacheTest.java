package fr.inria.corese.core.next.data.impl.io.parser.nquads;

import fr.inria.corese.core.next.data.api.exception.ParsingException;
import fr.inria.corese.core.next.data.api.factory.ValueFactory;
import fr.inria.corese.core.next.data.api.model.Model;
import fr.inria.corese.core.next.data.api.term.IRI;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.StringReader;

import static org.mockito.Mockito.*;

/**
 * Tests for the IRI caching optimisations in NQuadsParser:
 * <ul>
 *   <li>Predicate cache — {@code predicateIri()} with {@code tryMatchIriInBuffer}</li>
 *   <li>Graph-label cache — {@code graphLabelIri()} with {@code tryMatchIriInBuffer}</li>
 *   <li>General IRI cache — {@code iri()} with {@code termEquals}</li>
 * </ul>
 *
 * <p>Each test verifies both correctness (the right IRI instance reaches the model)
 * and efficiency (the value factory is called at most once per unique IRI string).</p>
 */
@ExtendWith(MockitoExtension.class)
class NQuadsParserCacheTest {

    @Mock
    private Model mockModel;

    @Mock
    private ValueFactory mockValueFactory;

    private NQuadsParser parser;

    /** Registers a stub so {@code createIRI(uri)} returns a fresh dedicated mock. */
    private IRI stubIri(String uri) {
        IRI iri = mock(IRI.class);
        lenient().when(mockValueFactory.createIRI(uri)).thenReturn(iri);
        return iri;
    }

    @BeforeEach
    void setUp() {
        parser = new NQuadsParser(mockModel, mockValueFactory);
        // createTrustedIRI is a default interface method; Mockito does not call default methods
        // on mocks automatically, so we stub it explicitly to delegate to the stubbed createIRI.
        lenient().when(mockValueFactory.createTrustedIRI(anyString())).thenAnswer(invocation ->
                mockValueFactory.createIRI(invocation.getArgument(0)));
    }

    // -------------------------------------------------------------------------
    // Predicate cache (predicateIri + tryMatchIriInBuffer)
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("Predicate cache: factory called once when same predicate repeats on consecutive quads")
    void testPredicateCacheHitReducesFactoryCalls() throws ParsingException {
        IRI pred = stubIri("http://example.org/predicate");
        IRI s1   = stubIri("http://example.org/s1");
        IRI s2   = stubIri("http://example.org/s2");
        IRI s3   = stubIri("http://example.org/s3");
        IRI obj  = stubIri("http://example.org/object");
        IRI g    = stubIri("http://example.org/graph");

        String input =
                """
                        <http://example.org/s1> <http://example.org/predicate> <http://example.org/object> <http://example.org/graph> .
                        <http://example.org/s2> <http://example.org/predicate> <http://example.org/object> <http://example.org/graph> .
                        <http://example.org/s3> <http://example.org/predicate> <http://example.org/object> <http://example.org/graph> .""";

        parser.parse(new StringReader(input));

        // Predicate factory call: exactly 1 (tryMatchIriInBuffer hits on lines 2 and 3)
        verify(mockValueFactory, times(1)).createIRI("http://example.org/predicate");

        // All 3 statements reach the model with the same predicate IRI instance
        verify(mockModel).add(s1, pred, obj, g);
        verify(mockModel).add(s2, pred, obj, g);
        verify(mockModel).add(s3, pred, obj, g);
    }

    @Test
    @DisplayName("Predicate cache: different predicates each get their own IRI from the factory")
    void testPredicateCacheDistinctPredicatesAreResolvedSeparately() throws ParsingException {
        IRI pred1 = stubIri("http://example.org/pred1");
        IRI pred2 = stubIri("http://example.org/pred2");
        IRI subj  = stubIri("http://example.org/subject");
        IRI obj   = stubIri("http://example.org/object");
        IRI g     = stubIri("http://example.org/graph");

        String input =
                "<http://example.org/subject> <http://example.org/pred1> <http://example.org/object> <http://example.org/graph> .\n" +
                "<http://example.org/subject> <http://example.org/pred2> <http://example.org/object> <http://example.org/graph> .";

        parser.parse(new StringReader(input));

        // Factory called once for each distinct predicate
        verify(mockValueFactory, times(1)).createIRI("http://example.org/pred1");
        verify(mockValueFactory, times(1)).createIRI("http://example.org/pred2");

        verify(mockModel).add(subj, pred1, obj, g);
        verify(mockModel).add(subj, pred2, obj, g);
    }

    @Test
    @DisplayName("Predicate cache: cache invalidates when predicate changes, then re-warms correctly")
    void testPredicateCacheInvalidatesOnChange() throws ParsingException {
        IRI pred1 = stubIri("http://example.org/pred1");
        IRI pred2 = stubIri("http://example.org/pred2");
        IRI subj  = stubIri("http://example.org/subject");
        IRI obj   = stubIri("http://example.org/object");
        IRI g     = stubIri("http://example.org/graph");

        // pred1 — pred2 — pred1: third occurrence of pred1 hits the iris HashMap (not factory)
        String input =
                """
                        <http://example.org/subject> <http://example.org/pred1> <http://example.org/object> <http://example.org/graph> .
                        <http://example.org/subject> <http://example.org/pred2> <http://example.org/object> <http://example.org/graph> .
                        <http://example.org/subject> <http://example.org/pred1> <http://example.org/object> <http://example.org/graph> .""";

        parser.parse(new StringReader(input));

        // Factory called only once per unique predicate (iris HashMap caches the second encounter)
        verify(mockValueFactory, times(1)).createIRI("http://example.org/pred1");
        verify(mockValueFactory, times(1)).createIRI("http://example.org/pred2");

        // Model receives the correct IRI instance every time
        verify(mockModel, times(2)).add(subj, pred1, obj, g);
        verify(mockModel, times(1)).add(subj, pred2, obj, g);
    }

    // -------------------------------------------------------------------------
    // Graph-label cache (graphLabelIri + tryMatchIriInBuffer)
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("Graph cache: factory called once when same graph label repeats on consecutive quads")
    void testGraphLabelCacheHitReducesFactoryCalls() throws ParsingException {
        IRI pred = stubIri("http://example.org/predicate");
        IRI s1   = stubIri("http://example.org/s1");
        IRI s2   = stubIri("http://example.org/s2");
        IRI s3   = stubIri("http://example.org/s3");
        IRI obj  = stubIri("http://example.org/object");
        IRI g    = stubIri("http://example.org/graph");

        String input =
                """
                        <http://example.org/s1> <http://example.org/predicate> <http://example.org/object> <http://example.org/graph> .
                        <http://example.org/s2> <http://example.org/predicate> <http://example.org/object> <http://example.org/graph> .
                        <http://example.org/s3> <http://example.org/predicate> <http://example.org/object> <http://example.org/graph> .""";

        parser.parse(new StringReader(input));

        // Graph factory call: exactly 1 (tryMatchIriInBuffer hits on lines 2 and 3)
        verify(mockValueFactory, times(1)).createIRI("http://example.org/graph");

        // All 3 statements reach the model with the same graph IRI instance
        verify(mockModel).add(s1, pred, obj, g);
        verify(mockModel).add(s2, pred, obj, g);
        verify(mockModel).add(s3, pred, obj, g);
    }

    @Test
    @DisplayName("Graph cache: second occurrence of a graph after a different graph still returns the correct IRI")
    void testGraphCacheCorrectAfterDifferentGraph() throws ParsingException {
        IRI pred   = stubIri("http://example.org/predicate");
        IRI subj   = stubIri("http://example.org/subject");
        IRI obj    = stubIri("http://example.org/object");
        IRI graphA = stubIri("http://example.org/graphA");
        IRI graphB = stubIri("http://example.org/graphB");

        // graphA → graphB → graphA: third occurrence hits the iris HashMap
        String input =
                """
                        <http://example.org/subject> <http://example.org/predicate> <http://example.org/object> <http://example.org/graphA> .
                        <http://example.org/subject> <http://example.org/predicate> <http://example.org/object> <http://example.org/graphB> .
                        <http://example.org/subject> <http://example.org/predicate> <http://example.org/object> <http://example.org/graphA> .""";

        parser.parse(new StringReader(input));

        // Factory called only once per unique graph
        verify(mockValueFactory, times(1)).createIRI("http://example.org/graphA");
        verify(mockValueFactory, times(1)).createIRI("http://example.org/graphB");

        // Model receives the correct graph IRI every time
        verify(mockModel, times(2)).add(subj, pred, obj, graphA);
        verify(mockModel, times(1)).add(subj, pred, obj, graphB);
    }

    // -------------------------------------------------------------------------
    // General IRI cache (iri() — subject/object — termEquals + iris HashMap)
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("IRI cache: same subject on consecutive triples is not re-created by the factory")
    void testSubjectIriCacheHitReducesFactoryCalls() throws ParsingException {
        IRI pred = stubIri("http://example.org/predicate");
        IRI subj = stubIri("http://example.org/subject");
        IRI o1   = stubIri("http://example.org/o1");
        IRI o2   = stubIri("http://example.org/o2");
        IRI o3   = stubIri("http://example.org/o3");

        String input =
                """
                        <http://example.org/subject> <http://example.org/predicate> <http://example.org/o1> .
                        <http://example.org/subject> <http://example.org/predicate> <http://example.org/o2> .
                        <http://example.org/subject> <http://example.org/predicate> <http://example.org/o3> .""";

        parser.parse(new StringReader(input));

        // Subject created only once (iris HashMap hit on 2nd and 3rd triples)
        verify(mockValueFactory, times(1)).createIRI("http://example.org/subject");

        verify(mockModel).add(subj, pred, o1);
        verify(mockModel).add(subj, pred, o2);
        verify(mockModel).add(subj, pred, o3);
    }

    @Test
    @DisplayName("IRI cache: same IRI reused as both subject and object is created only once")
    void testIriCacheSharedBetweenSubjectAndObject() throws ParsingException {
        IRI pred     = stubIri("http://example.org/predicate");
        IRI sharedIri = stubIri("http://example.org/shared");
        IRI other    = stubIri("http://example.org/other");

        // shared used as subject on first triple, then as object on second triple
        String input =
                "<http://example.org/shared> <http://example.org/predicate> <http://example.org/other> .\n" +
                "<http://example.org/other>  <http://example.org/predicate> <http://example.org/shared> .";

        parser.parse(new StringReader(input));

        // Each unique IRI created exactly once regardless of subject vs object position
        verify(mockValueFactory, times(1)).createIRI("http://example.org/shared");
        verify(mockValueFactory, times(1)).createIRI("http://example.org/other");

        verify(mockModel).add(sharedIri, pred, other);
        verify(mockModel).add(other, pred, sharedIri);
    }
}
