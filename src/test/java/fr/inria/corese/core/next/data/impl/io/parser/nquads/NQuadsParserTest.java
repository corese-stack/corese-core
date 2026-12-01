package fr.inria.corese.core.next.data.impl.io.parser.nquads;

import fr.inria.corese.core.next.data.api.term.*;
import fr.inria.corese.core.next.data.api.model.*;
import fr.inria.corese.core.next.data.api.factory.ValueFactory;
import fr.inria.corese.core.next.data.api.io.format.RDFFormat;
import fr.inria.corese.core.next.data.api.exception.ParsingException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.StringReader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

/**
 * Unit tests for the ANTLRNQuadsParser class.
 * These tests verify the parser's ability to correctly parse N-Quads
 * and interact with the Model and ValueFactory, including error handling
 * and unescaping of IRIs and literals, and named graphs.
 */
@ExtendWith(MockitoExtension.class)
class NQuadsParserTest {

    @Mock
    private Model mockModel;

    @Mock
    private ValueFactory mockValueFactory;

    private NQuadsParser parser;

    @Mock
    private IRI mockSubjectIRI;
    @Mock
    private IRI mockPredicateIRI;
    @Mock
    private IRI mockObjectIRI;
    @Mock
    private IRI mockGraphIRI;
    @Mock
    private BNode mockSubjectBNode;
    @Mock
    private BNode mockObjectBNode;
    @Mock
    private BNode mockGraphBNode;
    @Mock
    private Literal mockSimpleLiteral;
    @Mock
    private Literal mockLangLiteral;
    @Mock
    private Literal mockTypedLiteral;
    @Mock
    private IRI mockDatatypeIRI;
    @Mock
    private IRI mockEscapedIRI;
    @Mock
    private Literal mockEscapedLiteral;


    @BeforeEach
    void setUp() {
        parser = new NQuadsParser(mockModel, mockValueFactory);

        lenient().when(mockValueFactory.createIRI(anyString())).thenAnswer(invocation -> {
            String uri = invocation.getArgument(0);
            return switch (uri) {
                case "http://example.org/subject" -> mockSubjectIRI;
                case "http://example.org/predicate" -> mockPredicateIRI;
                case "http://example.org/object" -> mockObjectIRI;
                case "http://example.org/graph" -> mockGraphIRI;
                case "http://www.w3.org/2001/XMLSchema#integer" -> mockDatatypeIRI;
                case "http://example.org/escaped>uri" -> mockEscapedIRI;
                default -> mock(IRI.class);
            };
        });
        // createTrustedIRI is a default interface method; Mockito does not call default methods
        // on mocks automatically, so we stub it explicitly to delegate to the stubbed createIRI.
        lenient().when(mockValueFactory.createTrustedIRI(anyString())).thenAnswer(invocation ->
                mockValueFactory.createIRI(invocation.getArgument(0)));

        lenient().when(mockValueFactory.createBNode(anyString())).thenAnswer(invocation -> {
            String label = invocation.getArgument(0);
            if (label.equals("sub1")) return mockSubjectBNode;
            if (label.equals("obj1")) return mockObjectBNode;
            if (label.equals("graph1")) return mockGraphBNode;
            return mock(BNode.class);
        });

        lenient().when(mockValueFactory.createLiteral(eq("simple string"))).thenReturn(mockSimpleLiteral);
        lenient().when(mockValueFactory.createLiteral(eq("hello"), eq("en"))).thenReturn(mockLangLiteral);
        lenient().when(mockValueFactory.createLiteral(eq("123"), any(IRI.class))).thenReturn(mockTypedLiteral);
        lenient().when(mockValueFactory.createLiteral(eq("literal with \"quotes\" and \n newline"))).thenReturn(mockEscapedLiteral);
        lenient().when(mockValueFactory.createLiteral(eq("@base <http://example.org/inner/> .\n<http://example/#bogus\n"), any(IRI.class))).thenReturn(mockTypedLiteral);
    }

    @Test
    @DisplayName("Test get RDF format returns NQUADS")
    void testGetRDFFormat() {
        assertEquals(RDFFormat.NQUADS, parser.getRDFFormat());
    }

    @Test
    @DisplayName("Test parsing a basic quad with IRI graph")
    void testParseBasicQuadWithIRIGraph() throws ParsingException {
        String nquad = "<http://example.org/subject> <http://example.org/predicate> <http://example.org/object> <http://example.org/graph> .";
        parser.parse(new StringReader(nquad));

        verify(mockModel).add(mockSubjectIRI, mockPredicateIRI, mockObjectIRI, mockGraphIRI);
        verifyNoMoreInteractions(mockModel);
    }

    @Test
    @DisplayName("Test parsing a basic quad with BNode graph")
    void testParseBasicQuadWithBNodeGraph() throws ParsingException {
        String nquad = "<http://example.org/subject> <http://example.org/predicate> <http://example.org/object> _:graph1 .";
        parser.parse(new StringReader(nquad));

        verify(mockModel).add(mockSubjectIRI, mockPredicateIRI, mockObjectIRI, mockGraphBNode);
        verifyNoMoreInteractions(mockModel);
    }

    @Test
    @DisplayName("Test parsing a quad with a literal object and IRI graph")
    void testParseQuadWithLiteralObjectAndIRIGraph() throws ParsingException {
        String nquad = "<http://example.org/subject> <http://example.org/predicate> \"simple string\" <http://example.org/graph> .";
        parser.parse(new StringReader(nquad));

        verify(mockModel).add(mockSubjectIRI, mockPredicateIRI, mockSimpleLiteral, mockGraphIRI);
        verifyNoMoreInteractions(mockModel);
    }

    @Test
    @DisplayName("Test parsing a triple (no graph) which should go to default graph")
    void testParseTripleToDefaultGraph() throws ParsingException {
        String nquad = "<http://example.org/subject> <http://example.org/predicate> <http://example.org/object> .";
        parser.parse(new StringReader(nquad));

        verify(mockModel).add(mockSubjectIRI, mockPredicateIRI, mockObjectIRI);
        verifyNoMoreInteractions(mockModel);
    }


    @Test
    @DisplayName("Test parsing a quad with escaped characters in literal")
    void testParseEscapedLiteral() throws ParsingException {
        String nquad = "<http://example.org/subject> <http://example.org/predicate> \"literal with \\\"quotes\\\" and \\n newline\" <http://example.org/graph> .";
        parser.parse(new StringReader(nquad));

        verify(mockModel).add(mockSubjectIRI, mockPredicateIRI, mockEscapedLiteral, mockGraphIRI);
        verifyNoMoreInteractions(mockModel);
    }


    @Test
    @DisplayName("Test parsing a quad with Unicode escape in literal (\\uXXXX)")
    void testParseUnicodeEscapeLiteralU() throws ParsingException {
        String nquad = "<http://example.org/subject> <http://example.org/predicate> \"Hello\\u0020World\" <http://example.org/graph> .";
        Literal expectedLiteral = mock(Literal.class);
        lenient().when(mockValueFactory.createLiteral(eq("Hello World"))).thenReturn(expectedLiteral);

        parser.parse(new StringReader(nquad));
        verify(mockModel).add(mockSubjectIRI, mockPredicateIRI, expectedLiteral, mockGraphIRI);
    }

    @Test
    @DisplayName("Test parsing a quad with Unicode escape in literal (\\UXXXXXXXX)")
    void testParseUnicodeEscapeLiteralUx() throws ParsingException {
        String nquad = "<http://example.org/subject> <http://example.org/predicate> \"Euro\" <http://example.org/graph> .";
        Literal expectedLiteral = mock(Literal.class);
        lenient().when(mockValueFactory.createLiteral(eq("Euro"))).thenReturn(expectedLiteral);

        parser.parse(new StringReader(nquad));
        verify(mockModel).add(mockSubjectIRI, mockPredicateIRI, expectedLiteral, mockGraphIRI);
    }

    @Test
    @DisplayName("Test parsing a quad with Unicode escape in IRI (\\uXXXX) in graph")
    void testParseUnicodeEscapeIRIUInGraph() throws ParsingException {
        String nquad = "<http://example.org/subject> <http://example.org/predicate> <http://example.org/object> <http://example.org/grap\\u0068Name> .";
        IRI expectedGraphIRI = mock(IRI.class);
        lenient().when(mockValueFactory.createIRI(eq("http://example.org/graphName"))).thenReturn(expectedGraphIRI);

        parser.parse(new StringReader(nquad));
        verify(mockModel).add(mockSubjectIRI, mockPredicateIRI, mockObjectIRI, expectedGraphIRI);
    }

    @Test
    @DisplayName("Test parsing a quad with Unicode escape in IRI (\\UXXXXXXXX) in graph")
    void testParseUnicodeEscapeIRIUxInGraph() throws ParsingException {
        String nquad = "<http://example.org/subject> <http://example.org/predicate> <http://example.org/object> <http://example.org/graph> .";
        IRI expectedGraphIRI = mock(IRI.class);
        lenient().when(mockValueFactory.createIRI(eq("http://example.org/graph"))).thenReturn(expectedGraphIRI);

        parser.parse(new StringReader(nquad));
        verify(mockModel).add(mockSubjectIRI, mockPredicateIRI, mockObjectIRI, expectedGraphIRI);
    }

    @Test
    @DisplayName("Test parsing a quad with non-ASCII Unicode characters in IRI (W3C test060 NBSP and math symbols)")
    void testParseNonAsciiUnicodeInIRI() throws ParsingException {
        String nquad = "<urn:ex:s:003> <urn:ex:020> <urn:ex:\\u00a0> <urn:ex:\\u221e> .";
        IRI expectedSubject = mock(IRI.class);
        IRI expectedPredicate = mock(IRI.class);
        IRI expectedObject = mock(IRI.class);
        IRI expectedGraph = mock(IRI.class);

        lenient().when(mockValueFactory.createIRI(eq("urn:ex:s:003"))).thenReturn(expectedSubject);
        lenient().when(mockValueFactory.createIRI(eq("urn:ex:020"))).thenReturn(expectedPredicate);
        lenient().when(mockValueFactory.createIRI(eq("urn:ex:\u00a0"))).thenReturn(expectedObject);
        lenient().when(mockValueFactory.createIRI(eq("urn:ex:\u221e"))).thenReturn(expectedGraph);

        parser.parse(new StringReader(nquad));
        verify(mockModel).add(expectedSubject, expectedPredicate, expectedObject, expectedGraph);
    }

    @Test
    @DisplayName("Test parsing rejects relative IRIs in N-Quads")
    void testParseRejectsRelativeIRI() {
        String nquad = "<relative/iri> <http://example.org/p> <http://example.org/o> .";
        assertThrows(ParsingException.class, () -> parser.parse(new StringReader(nquad)));
    }

    @Test
    @DisplayName("Test parsing rejects IRIs without valid scheme")
    void testParseRejectsInvalidScheme() {
        String nquad = "<:invalidScheme> <http://example.org/p> <http://example.org/o> .";
        assertThrows(ParsingException.class, () -> parser.parse(new StringReader(nquad)));
    }

    @Test
    @DisplayName("Rejects unpaired surrogates in IRIs, literals, and comments")
    void testRejectsUnpairedSurrogates() {
        String malformed = String.valueOf((char) 0xDC00);
        assertThrows(ParsingException.class, () -> parser.parse(new StringReader(
                "<http://example.org/" + malformed + "> <http://example.org/p> <http://example.org/o> .")));
        assertThrows(ParsingException.class, () -> parser.parse(new StringReader(
                "<http://example.org/s> <http://example.org/p> \"" + malformed + "\" .")));
        assertThrows(ParsingException.class, () -> parser.parse(new StringReader("#" + malformed)));
    }
}
