package fr.inria.corese.core.next.io;

import fr.inria.corese.core.next.data.api.io.format.RDFFormat;
import fr.inria.corese.core.next.data.api.model.Model;
import java.io.StringReader;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SerializationProfileTest {

    @ParameterizedTest
    @MethodSource("sortedFormats")
    void sortedOutputIsIndependentOfStatementInsertionOrder(RDFFormat format) {
        List<String> lines = List.of(
                "<https://example.org/s/b> <https://example.org/p/a> <https://example.org/o/a> .",
                "<https://example.org/s/a> <https://example.org/p/b> <https://example.org/o/a> .",
                "<https://example.org/s/a> <https://example.org/p/a> <https://example.org/o/b> .",
                "<https://example.org/s/a> <https://example.org/p/a> <https://example.org/o/a> .");
        Model model = read(String.join("\n", lines), RDFFormat.NTRIPLES);
        Model reversed = read(String.join("\n", lines.reversed()), RDFFormat.NTRIPLES);

        String output = CoreseIO.writeToString(model, format, SerializationProfile.SORTED.toOptions());
        assertEquals(CoreseIO.writeToString(reversed, format, SerializationProfile.SORTED.toOptions()), output);
        assertEquals(model, read(output, format));
        assertTrue(output.indexOf("https://example.org/s/a") < output.indexOf("https://example.org/s/b"), output);
    }

    private static Stream<RDFFormat> sortedFormats() {
        return Stream.of(RDFFormat.TURTLE, RDFFormat.TRIG, RDFFormat.NTRIPLES, RDFFormat.NQUADS, RDFFormat.RDFXML);
    }

    @Test
    void sortedNTriplesOrdersBySubjectThenPredicateThenObject() {
        List<String> expected = List.of(
                "<urn:s:a> <urn:p:a> <urn:o:a> .",
                "<urn:s:a> <urn:p:a> <urn:o:b> .",
                "<urn:s:a> <urn:p:b> <urn:o:a> .",
                "<urn:s:b> <urn:p:a> <urn:o:a> .");
        Model model = read(String.join("\n", expected.reversed()), RDFFormat.NTRIPLES);

        String output = CoreseIO.writeToString(model, RDFFormat.NTRIPLES, SerializationProfile.SORTED.toOptions());
        assertEquals(expected, output.lines().toList());
    }

    @Test
    void sortedRetainsBlankNodeLabelsWhileRdfcIgnoresThem() {
        Model first = read("""
                _:a <urn:p> <urn:o:one> .
                _:b <urn:p> <urn:o:two> .
                """, RDFFormat.NTRIPLES);
        Model renamed = read("""
                _:b <urn:p> <urn:o:one> .
                _:a <urn:p> <urn:o:two> .
                """, RDFFormat.NTRIPLES);
        var options = SerializationProfile.SORTED.toOptions();

        assertNotEquals(CoreseIO.writeToString(first, RDFFormat.NTRIPLES, options),
                CoreseIO.writeToString(renamed, RDFFormat.NTRIPLES, options));
        assertEquals(CoreseIO.writeToString(first, RDFFormat.RDFC_1_0),
                CoreseIO.writeToString(renamed, RDFFormat.RDFC_1_0));
    }

    @Test
    void prettyAndCompactTurtlePreserveMultilineLiteralWithDifferentLayouts() {
        Model model = read("""
                @prefix ex: <https://example.org/> .
                ex:s ex:p "first\\nsecond" ; ex:q ex:o .
                """, RDFFormat.TURTLE);

        String pretty = CoreseIO.writeToString(model, RDFFormat.TURTLE, SerializationProfile.PRETTY.toOptions());
        String compact = CoreseIO.writeToString(model, RDFFormat.TURTLE, SerializationProfile.COMPACT.toOptions());
        assertTrue(pretty.contains("\"\"\"first\nsecond\"\"\""), pretty);
        assertFalse(compact.contains("\"\"\""), compact);
        assertTrue(compact.contains("\"first\\nsecond\""), compact);
        assertTrue(pretty.lines().anyMatch(line -> line.startsWith("  ")), pretty);
        assertFalse(compact.lines().anyMatch(line -> line.startsWith("  ")), compact);
        assertEquals(model, read(pretty, RDFFormat.TURTLE));
        assertEquals(model, read(compact, RDFFormat.TURTLE));
    }

    @Test
    void turtleCanKeepOrSuppressPrefixAbbreviations() {
        Model model = read("""
                @prefix ex: <https://example.org/> .
                ex:s ex:p ex:o .
                """, RDFFormat.TURTLE);

        String pretty = CoreseIO.writeToString(model, RDFFormat.TURTLE, SerializationProfile.PRETTY.toOptions());
        String sorted = CoreseIO.writeToString(model, RDFFormat.TURTLE, SerializationProfile.SORTED.toOptions());
        assertTrue(pretty.contains("@prefix ex: <https://example.org/>"), pretty);
        assertTrue(pretty.contains("ex:s ex:p ex:o"), pretty);
        assertFalse(sorted.contains("@prefix"), sorted);
        assertTrue(sorted.contains("<https://example.org/s> <https://example.org/p> <https://example.org/o>"), sorted);
        assertEquals(model, read(pretty, RDFFormat.TURTLE));
        assertEquals(model, read(sorted, RDFFormat.TURTLE));
    }

    private static Model read(String source, RDFFormat format) {
        return CoreseIO.read(new StringReader(source), format);
    }
}
