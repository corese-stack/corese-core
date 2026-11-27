package fr.inria.corese.core.next.io;

import fr.inria.corese.core.next.data.api.io.format.RDFFormat;
import fr.inria.corese.core.next.data.api.io.serializer.RDFSerializerOptions;
import fr.inria.corese.core.next.data.api.io.serializer.option.BlankNodeStyle;
import fr.inria.corese.core.next.data.impl.io.serializer.trig.TriGSerializerOptions;
import fr.inria.corese.core.next.query.impl.result.CoreseStatementResult;
import java.io.StringReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;

class SerializationOptionsRegressionTest {
    static Stream<RDFFormat> graphFormats() {
        return Stream.of(RDFFormat.TURTLE, RDFFormat.TRIG, RDFFormat.NTRIPLES,
                RDFFormat.NQUADS, RDFFormat.RDFXML);
    }

    @ParameterizedTest
    @MethodSource("graphFormats")
    void preservesUnicodeAndLiteralTerms(RDFFormat format) {
        var model = CoreseIO.read(new StringReader("""
                <http://example.org/😀> <http://example.org/p> "line\\n😀"^^<http://example.org/type> .
                <http://example.org/s> <http://example.org/p> "bonjour"@fr .
                """), RDFFormat.NTRIPLES);
        var options = SerializationProfile.SORTED.toOptions();
        String output = CoreseIO.writeToString(model, format, options);
        var restored = CoreseIO.read(new StringReader(output), format);
        assertEquals(CoreseIO.writeToString(model, RDFFormat.RDFC_1_0),
                CoreseIO.writeToString(restored, RDFFormat.RDFC_1_0), output);
    }

    @ParameterizedTest
    @MethodSource("graphFormats")
    void sortedObjectsAreIndependentOfInsertionOrder(RDFFormat format) {
        String first = "<http://example.org/s> <http://example.org/p> \"z\" .\n";
        String second = "<http://example.org/s> <http://example.org/p> \"a\" .\n";
        var left = CoreseIO.read(new StringReader(first + second), RDFFormat.NTRIPLES);
        var right = CoreseIO.read(new StringReader(second + first), RDFFormat.NTRIPLES);
        var options = SerializationProfile.SORTED.toOptions();
        assertEquals(CoreseIO.writeToString(left, format, options),
                CoreseIO.writeToString(right, format, options));
    }

    @Test
    void stableIdsMustNotConsumeStreamingResultsBeforeWriting() {
        var model = CoreseIO.read(new StringReader("<http://example.org/s> <http://example.org/p> <http://example.org/o> ."), RDFFormat.NTRIPLES);
        try (var result = new CoreseStatementResult(model.stream(), () -> {})) {
            var options = RDFSerializerOptions.builder().stableBlankNodeIds(true).build();
            var output = CoreseIO.writeToString(result, RDFFormat.NTRIPLES, options);
            assertTrue(output.contains("<http://example.org/s>"), output);
        }
    }

    @Test
    void sortedTriGMustSortObjectsRegardlessOfInsertionOrder() {
        String first = "<http://example.org/s> <http://example.org/p> <http://example.org/z> <http://example.org/g> .\n";
        String second = "<http://example.org/s> <http://example.org/p> <http://example.org/a> <http://example.org/g> .\n";
        var left = CoreseIO.read(new StringReader(first + second), RDFFormat.NQUADS);
        var right = CoreseIO.read(new StringReader(second + first), RDFFormat.NQUADS);
        assertEquals(CoreseIO.writeToString(left, RDFFormat.TRIG, SerializationProfile.SORTED.toOptions()),
                CoreseIO.writeToString(right, RDFFormat.TRIG, SerializationProfile.SORTED.toOptions()));
    }

    @Test
    void triGCopyBuilderMustPreserveExplicitBlankNodeStyle() {
        var options = RDFSerializerOptions.builder().blankNodeStyle(BlankNodeStyle.ANONYMOUS).build();
        assertEquals(BlankNodeStyle.ANONYMOUS, new TriGSerializerOptions.Builder(options).build().getBlankNodeStyle());
    }

    @Test
    void publicPrefixOptionMustReachRdfXml() {
        var model = CoreseIO.read(new StringReader("<http://example.org/s> <http://example.org/p> <http://example.org/o> ."), RDFFormat.NTRIPLES);
        var options = RDFSerializerOptions.builder().usePrefixes(false).build();
        var output = CoreseIO.writeToString(model, RDFFormat.RDFXML, options);
        assertTrue(output.contains("<p xmlns=\"http://example.org/\""), output);
    }
}
