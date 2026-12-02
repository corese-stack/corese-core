package fr.inria.corese.core.next.data.impl.io.parser.ntriples;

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
 * Unit tests for the ANTLRNTriplesParser class.
 * These tests verify the parser's ability to correctly parse N-Triples
 * and interact with the Model and ValueFactory, including error handling
 * and unescaping of IRIs and literals.
 */
@ExtendWith(MockitoExtension.class)
class NTriplesParserTest {

    @Mock
    private Model mockModel;

    @Mock
    private ValueFactory mockValueFactory;

    private NTriplesParser parser;

    @Mock
    private IRI mockSubjectIRI;
    @Mock
    private IRI mockPredicateIRI;
    @Mock
    private IRI mockObjectIRI;
    @Mock
    private BNode mockSubjectBNode;
    @Mock
    private BNode mockObjectBNode;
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
        parser = new NTriplesParser(mockModel, mockValueFactory);

        lenient().when(mockValueFactory.createIRI(anyString())).thenAnswer(invocation -> {
            String uri = invocation.getArgument(0);
            return switch (uri) {
                case "http://example.org/subject" -> mockSubjectIRI;
                case "http://example.org/predicate" -> mockPredicateIRI;
                case "http://example.org/object" -> mockObjectIRI;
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
            return mock(BNode.class);
        });

        lenient().when(mockValueFactory.createLiteral(eq("simple string"))).thenReturn(mockSimpleLiteral);
        lenient().when(mockValueFactory.createLiteral(eq("hello"), eq("en"))).thenReturn(mockLangLiteral);
        lenient().when(mockValueFactory.createLiteral(eq("123"), any(IRI.class))).thenReturn(mockTypedLiteral);
        lenient().when(mockValueFactory.createLiteral(eq("literal with \"quotes\" and \n newline"))).thenReturn(mockEscapedLiteral);
    }

    @Test
    @DisplayName("Test get RDF format returns NTRIPLES")
    void testGetRDFFormat() {
        assertEquals(RDFFormat.NTRIPLES, parser.getRDFFormat());
    }

    @Test
    @DisplayName("Test parsing a basic triple with IRIs")
    void testParseBasicTriple() throws ParsingException {
        String ntriple = "<http://example.org/subject> <http://example.org/predicate> <http://example.org/object> .";
        parser.parse(new StringReader(ntriple));

        verify(mockModel).add(mockSubjectIRI, mockPredicateIRI, mockObjectIRI);
        verifyNoMoreInteractions(mockModel);
    }

    @Test
    @DisplayName("Test parsing a triple with a blank node subject")
    void testParseBlankNodeSubject() throws ParsingException {
        String ntriple = "_:sub1 <http://example.org/predicate> <http://example.org/object> .";
        parser.parse(new StringReader(ntriple));

        verify(mockModel).add(mockSubjectBNode, mockPredicateIRI, mockObjectIRI);
        verifyNoMoreInteractions(mockModel);
    }

    @Test
    @DisplayName("Test parsing a triple with a blank node object")
    void testParseBlankNodeObject() throws ParsingException {
        String ntriple = "<http://example.org/subject> <http://example.org/predicate> _:obj1 .";
        parser.parse(new StringReader(ntriple));

        verify(mockModel).add(mockSubjectIRI, mockPredicateIRI, mockObjectBNode);
        verifyNoMoreInteractions(mockModel);
    }

    @Test
    @DisplayName("Test parsing a triple with a simple literal object")
    void testParseSimpleLiteralObject() throws ParsingException {
        String ntriple = "<http://example.org/subject> <http://example.org/predicate> \"simple string\" .";
        parser.parse(new StringReader(ntriple));

        verify(mockModel).add(mockSubjectIRI, mockPredicateIRI, mockSimpleLiteral);
        verifyNoMoreInteractions(mockModel);
    }

    @Test
    @DisplayName("Test parsing a triple with a language-tagged literal object")
    void testParseLangLiteralObject() throws ParsingException {
        String ntriple = "<http://example.org/subject> <http://example.org/predicate> \"hello\"@en .";
        parser.parse(new StringReader(ntriple));

        verify(mockModel).add(mockSubjectIRI, mockPredicateIRI, mockLangLiteral);
        verifyNoMoreInteractions(mockModel);
    }

    @Test
    @DisplayName("Test parsing a triple with a typed literal object")
    void testParseTypedLiteralObject() throws ParsingException {
        String ntriple = "<http://example.org/subject> <http://example.org/predicate> \"123\"^^<http://www.w3.org/2001/XMLSchema#integer> .";
        parser.parse(new StringReader(ntriple));

        verify(mockModel).add(mockSubjectIRI, mockPredicateIRI, mockTypedLiteral);
        verifyNoMoreInteractions(mockModel);
    }


    @Test
    @DisplayName("Test parsing a triple with escaped characters in literal")
    void testParseEscapedLiteral() throws ParsingException {
        String ntriple = "<http://example.org/subject> <http://example.org/predicate> \"literal with \\\"quotes\\\" and \\n newline\" .";
        parser.parse(new StringReader(ntriple));

        verify(mockModel).add(mockSubjectIRI, mockPredicateIRI, mockEscapedLiteral);
        verifyNoMoreInteractions(mockModel);
    }


    @Test
    @DisplayName("Test parsing a triple with Unicode escape in literal (\\uXXXX)")
    void testParseUnicodeEscapeLiteralUxxxx() throws ParsingException {
        String ntriple = "<http://example.org/subject> <http://example.org/predicate> \"Hello\\u0020World\" .";

        Literal expectedLiteral = mock(Literal.class);
        lenient().when(mockValueFactory.createLiteral(eq("Hello World"))).thenReturn(expectedLiteral);

        parser.parse(new StringReader(ntriple));
        verify(mockModel).add(mockSubjectIRI, mockPredicateIRI, expectedLiteral);
    }

    @Test
    @DisplayName("Test parsing a triple with Unicode escape in literal (\\UXXXXXXXX)")
    void testParseUnicodeEscapeLiteral() throws ParsingException {
        String ntriple = "<http://example.org/subject> <http://example.org/predicate> \"Euro\\U000020AC\" .";

        Literal expectedLiteral = mock(Literal.class);
        lenient().when(mockValueFactory.createLiteral(eq("Euro€"))).thenReturn(expectedLiteral);

        parser.parse(new StringReader(ntriple));
        verify(mockModel).add(mockSubjectIRI, mockPredicateIRI, expectedLiteral);
    }

    @Test
    @DisplayName("Test parsing a triple with Unicode escape in IRI (\\uXXXX)")
    void testParseUnicodeEscapeIRIUxxxx() throws ParsingException {
        String ntriple = "<http://example.org/s\\u00E9ubject> <http://example.org/predicate> <http://example.org/object> .";
        IRI expectedSubjectIRI = mock(IRI.class);
        lenient().when(mockValueFactory.createIRI(eq("http://example.org/séubject"))).thenReturn(expectedSubjectIRI);

        parser.parse(new StringReader(ntriple));
        verify(mockModel).add(expectedSubjectIRI, mockPredicateIRI, mockObjectIRI);
    }

    @Test
    @DisplayName("Test parsing a triple with Unicode escape in IRI (\\UXXXXXXXX)")
    void testParseUnicodeEscapeIRIU() throws ParsingException {
        String ntriple = "<http://example.org/path/\\U000020AC> <http://example.org/predicate> <http://example.org/object> .";
        IRI expectedSubjectIRI = mock(IRI.class);
        lenient().when(mockValueFactory.createIRI(eq("http://example.org/path/€"))).thenReturn(expectedSubjectIRI);

        parser.parse(new StringReader(ntriple));
        verify(mockModel).add(expectedSubjectIRI, mockPredicateIRI, mockObjectIRI);
    }

    @Test
    @DisplayName("Test parsing a triple with non-ASCII Unicode characters in IRI (W3C test060 NBSP and math symbols)")
    void testParseNonAsciiUnicodeInIRI() throws ParsingException {
        String ntriple = "<urn:ex:s:003> <urn:ex:020> <urn:ex:\\u00a0> .";
        IRI expectedSubject = mock(IRI.class);
        IRI expectedPredicate = mock(IRI.class);
        IRI expectedObject = mock(IRI.class);

        lenient().when(mockValueFactory.createIRI(eq("urn:ex:s:003"))).thenReturn(expectedSubject);
        lenient().when(mockValueFactory.createIRI(eq("urn:ex:020"))).thenReturn(expectedPredicate);
        lenient().when(mockValueFactory.createIRI(eq("urn:ex:\u00a0"))).thenReturn(expectedObject);

        parser.parse(new StringReader(ntriple));
        verify(mockModel).add(expectedSubject, expectedPredicate, expectedObject);
    }

    @Test
    @DisplayName("Test parsing rejects relative IRIs in N-Triples")
    void testParseRejectsRelativeIRI() {
        String ntriple = "<relative/iri> <http://example.org/p> <http://example.org/o> .";
        assertThrows(ParsingException.class, () -> parser.parse(new StringReader(ntriple)));
    }

    @Test
    @DisplayName("Test parsing rejects IRIs without valid scheme in N-Triples")
    void testParseRejectsInvalidScheme() {
        String ntriple = "<:invalidScheme> <http://example.org/p> <http://example.org/o> .";
        assertThrows(ParsingException.class, () -> parser.parse(new StringReader(ntriple)));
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

    @Test
    @DisplayName("#656 - blank node label with 2+ digits accepted (e.g. _:12.)")
    void testBlankNodeLabelMultipleDigits() {
        // _:12. must be accepted: "12" is the label, "." is the statement terminator
        parser.parse(new StringReader("<x:s> <x:p> _:12."));
        verify(mockModel).add(any(), any(), any());
    }

    @Test
    @DisplayName("#656 - blank node label starting with digit, then mixed chars (e.g. _:1a2)")
    void testBlankNodeLabelDigitThenLetterDigit() {
        parser.parse(new StringReader("<x:s> <x:p> _:1a2 ."));
        verify(mockModel).add(any(), any(), any());
    }
}
