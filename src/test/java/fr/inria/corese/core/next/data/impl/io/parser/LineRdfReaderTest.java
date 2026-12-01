package fr.inria.corese.core.next.data.impl.io.parser;

import fr.inria.corese.core.next.data.Models;
import fr.inria.corese.core.next.data.Values;
import fr.inria.corese.core.next.data.api.exception.ParsingException;
import fr.inria.corese.core.next.data.api.factory.NativeValueFactory;
import fr.inria.corese.core.next.data.api.io.format.RDFFormat;
import fr.inria.corese.core.next.data.api.io.parser.RDFParser;
import fr.inria.corese.core.next.data.api.model.Model;
import fr.inria.corese.core.next.data.api.term.BNode;
import fr.inria.corese.core.next.data.api.term.IRI;
import fr.inria.corese.core.next.data.impl.io.parser.nquads.NQuadsParser;
import fr.inria.corese.core.next.data.impl.io.parser.nquads.NQuadsParserOptions;
import fr.inria.corese.core.next.data.impl.io.parser.ntriples.NTriplesParser;
import fr.inria.corese.core.next.data.impl.io.parser.ntriples.NTriplesParserOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.StringReader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LineRdfReaderTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void enforcesIriLengthLimit(boolean quads) {
        RDFFormat format = quads ? RDFFormat.NQUADS : RDFFormat.NTRIPLES;
        Model model = Models.create();
        RDFParser parser = parser(format, model, false);
        String maxLengthIri = "urn:" + "ab".repeat(1022);

        parser.parse(new StringReader("<" + maxLengthIri + "> <urn:p> <urn:o> ."), null);
        assertEquals(1, model.size());
        StringReader oversized = new StringReader("<" + maxLengthIri + "a> <urn:p> <urn:o> .");
        assertThrows(ParsingException.class, () -> parser.parse(oversized, null));
    }

    @Test
    void usesOverriddenCreateIriOnNativeFactorySubclass() {
        Model model = Models.create();
        var factory = new NativeValueFactory() {
            @Override
            public IRI createIRI(String iri) {
                return super.createIRI(iri.equals("urn:s") ? "urn:rewritten" : iri);
            }
        };
        var parser = new NTriplesParser(model, factory, new NTriplesParserOptions.Builder().build());

        parser.parse(new StringReader("<urn:s> <urn:p> <urn:o> ."), null);

        assertEquals(factory.createIRI("urn:rewritten"), model.iterator().next().getSubject());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void acceptsUnderscoresInBlankNodeLabels(boolean quads) {
        RDFFormat format = quads ? RDFFormat.NQUADS : RDFFormat.NTRIPLES;
        Model model = Models.create();
        String tail = format == RDFFormat.NQUADS ? " _:a_b." : ".";
        parser(format, model, false).parse(new StringReader("_:a_b <urn:p> _:a_b" + tail), null);

        assertEquals(1, model.size());
        var statement = model.iterator().next();
        assertInstanceOf(BNode.class, statement.getSubject());
        assertEquals(statement.getSubject(), statement.getObject());
        if (format == RDFFormat.NQUADS) {
            assertEquals(statement.getSubject(), statement.getContext());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r", "\r\n"})
    void resumesAfterUnterminatedIris(String newline) {
        for (RDFFormat format : new RDFFormat[]{RDFFormat.NTRIPLES, RDFFormat.NQUADS}) {
            Model model = Models.create();
            String input = String.join(newline,
                    "<urn:unclosed",
                    "<urn:s1> <urn:p> <urn:o> .",
                    "<urn:s> <urn:p> <urn:unclosed\\",
                    "<urn:s2> <urn:p> _:a_b.",
                    "<urn:s> <urn:p> \"label\"^^<urn:unclosed\\u12",
                    "<urn:s3> <urn:p> <urn:o> .");
            parser(format, model, true).parse(new StringReader(input), null);

            assertEquals(3, model.size(), format.toString());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void leniencyDoesNotSuppressStatementErrors(boolean quads) {
        RDFFormat format = quads ? RDFFormat.NQUADS : RDFFormat.NTRIPLES;
        Model model = Models.create();
        String input = "_:a_b. <urn:p> <urn:o> .\n<urn:s> <urn:p> <urn:o> .";
        RDFParser parser = parser(format, model, true);

        StringReader reader = new StringReader(input);
        ParsingException failure = assertThrows(ParsingException.class,
                () -> parser.parse(reader, null));

        assertTrue(failure.getMessage().contains("Expected predicate IRI"));
        assertTrue(model.isEmpty());
    }

    private static RDFParser parser(RDFFormat format, Model model, boolean lenient) {
        if (format == RDFFormat.NQUADS) {
            return new NQuadsParser(model, Values.factory(),
                    new NQuadsParserOptions.Builder().lenientIriValidation(lenient).build());
        }
        return new NTriplesParser(model, Values.factory(),
                new NTriplesParserOptions.Builder().lenientIriValidation(lenient).build());
    }
}
