package fr.inria.corese.core.next.io;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import fr.inria.corese.core.next.data.api.io.format.RDFFormat;
import fr.inria.corese.core.next.data.api.io.serializer.RDFSerializer;
import fr.inria.corese.core.next.data.api.io.serializer.RDFSerializerOptions;
import fr.inria.corese.core.next.data.api.io.serializer.option.BlankNodeStyle;
import fr.inria.corese.core.next.data.api.model.Model;
import fr.inria.corese.core.next.data.impl.io.serializer.rdfxml.RDFXMLSerializer;
import fr.inria.corese.core.next.data.impl.io.serializer.trig.TriGSerializer;
import fr.inria.corese.core.next.data.impl.io.serializer.trig.TriGSerializerOptions;
import fr.inria.corese.core.next.data.impl.io.serializer.turtle.TurtleSerializer;
import fr.inria.corese.core.next.data.impl.io.serializer.turtle.TurtleSerializerOptions;
import java.io.StringReader;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class SerializerConstructorRegressionTest {
    private static Stream<Arguments> syntaxOptions() {
        return Stream.of(RDFFormat.TURTLE, RDFFormat.TRIG)
                .flatMap(format -> Stream.of(false, true).map(escape -> Arguments.of(format, escape)));
    }

    @ParameterizedTest
    @MethodSource("syntaxOptions")
    void unicodeAndControlsRoundTrip(RDFFormat format, boolean escapeUnicode) {
        Model model = read("<http://example.org/😀> <urn:p> \"😀\\u0001\\u007F\" .", RDFFormat.NTRIPLES);
        var options = format.equals(RDFFormat.TURTLE)
                ? new TurtleSerializerOptions.Builder().escapeUnicode(escapeUnicode).useMultilineLiterals(false).build()
                : new TriGSerializerOptions.Builder().escapeUnicode(escapeUnicode).useMultilineLiterals(false).build();
        String output = CoreseIO.serializer(model, format, options).writeToString();
        assertTrue(output.contains(escapeUnicode ? "\\U0001F600" : "😀"), output);
        assertTrue(output.contains("\\u0001") && output.contains("\\u007F"), output);
        assertFalse(output.contains("\\uD83D") || output.contains("\\uDE00"), output);
        assertEquals(model, read(output, format));
    }

    private static Stream<Arguments> publicOptions() {
        return Stream.of(RDFFormat.TURTLE, RDFFormat.TRIG, RDFFormat.RDFXML)
                .flatMap(format -> Stream.of(false, true).map(prefixes -> Arguments.of(format, prefixes)));
    }

    @ParameterizedTest
    @MethodSource("publicOptions")
    void directConstructorsApplyTheSameOptionsAsCoreseIo(RDFFormat format, boolean prefixes) {
        Model model = read("""
                @prefix ex: <http://example.org/> .
                ex:g { ex:s ex:p [ ex:q "first\\nlast" ] . }
                """, RDFFormat.TRIG);
        var options = RDFSerializerOptions.builder().usePrefixes(prefixes)
                .useMultilineLiterals(true).blankNodeStyle(BlankNodeStyle.ANONYMOUS).build();
        RDFSerializer direct;
        if (format.equals(RDFFormat.TURTLE)) {
            direct = new TurtleSerializer(model, options);
        } else if (format.equals(RDFFormat.TRIG)) {
            direct = new TriGSerializer(model, options);
        } else {
            direct = new RDFXMLSerializer(model, options);
        }
        assertEquals(CoreseIO.writeToString(model, format, options), direct.writeToString());
    }

    @Test
    void triGCopyRetainsExplicitContextSetting() {
        var options = new TriGSerializerOptions.Builder().includeContext(false).build();
        var copy = new TriGSerializerOptions.Builder(options).build();
        assertFalse(copy.includeContext());
        Model model = read("<urn:g> { <urn:s> <urn:p> <urn:o> . }", RDFFormat.TRIG);
        String output = new TriGSerializer(model, copy).writeToString();
        assertFalse(output.contains("{"), output);
        assertEquals(read("<urn:s> <urn:p> <urn:o> .", RDFFormat.TURTLE), read(output, RDFFormat.TURTLE));
    }

    private static Model read(String input, RDFFormat format) {
        return CoreseIO.read(new StringReader(input), format);
    }
}
