package fr.inria.corese.core.next.data.impl.io.serializer.turtle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import fr.inria.corese.core.next.data.api.io.format.RDFFormat;
import fr.inria.corese.core.next.data.api.io.serializer.RDFSerializerOptions;
import fr.inria.corese.core.next.data.api.io.serializer.option.BlankNodeStyle;
import fr.inria.corese.core.next.data.api.model.Model;
import fr.inria.corese.core.next.data.impl.io.serializer.trig.TriGSerializerOptions;
import fr.inria.corese.core.next.io.CoreseIO;
import java.io.StringReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GraphSerializerRoundTripTest {

    private static final String PREFIX = "@prefix ex: <http://example.org/> .\n";
    private static final RDFSerializerOptions ANONYMOUS = RDFSerializerOptions.builder()
            .blankNodeStyle(BlankNodeStyle.ANONYMOUS)
            .build();

    @Test
    void turtleInlinesSingleReferenceAndPreservesSharedAndCyclicNodes() {
        var model = read(PREFIX + """
                ex:s ex:p [ ex:q "inline" ], _:shared, _:cycle .
                ex:t ex:p _:shared .
                _:shared ex:q "shared" .
                _:cycle ex:p _:cycle .
                """, RDFFormat.TURTLE);

        var serializer = CoreseIO.serializer(model, RDFFormat.TURTLE, ANONYMOUS);
        String output = serializer.writeToString();

        assertTrue(output.contains("["));
        assertEquals(output, serializer.writeToString());
        assertSameDataset(model, output, RDFFormat.TURTLE);
    }

    @Test
    void turtleCollectionsRetainSharedTailsAndUnreferencedLists() {
        var model = read(PREFIX + """
                @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
                ex:s ex:p ("one" "two"), _:head, _:broken .
                _:head rdf:first "head"; rdf:rest _:tail .
                _:tail rdf:first "tail"; rdf:rest rdf:nil .
                ex:t ex:p _:tail .
                _:broken rdf:first "ordinary"; rdf:rest ex:notNil .
                _:unreferenced rdf:first "unreferenced"; rdf:rest rdf:nil .
                """, RDFFormat.TURTLE);
        var options = TurtleSerializerOptions.builder().useCollections(true).build();

        String output = CoreseIO.serializer(model, RDFFormat.TURTLE, options).writeToString();

        assertTrue(output.contains("("));
        assertSameDataset(model, output, RDFFormat.TURTLE);
    }

    @Test
    void triGOnlyInlinesNodesLocalToOneGraphAndPreservesBlankGraphNames() {
        var model = read(PREFIX + """
                ex:g {
                    ex:s ex:p [ ex:q "inline" ], _:cross, _:graph .
                }
                ex:h { _:cross ex:q "other graph" . }
                _:graph { ex:s ex:q "blank graph name" . }
                """, RDFFormat.TRIG);

        String output = CoreseIO.writeToString(model, RDFFormat.TRIG, ANONYMOUS);

        assertTrue(output.contains("["));
        assertSameDataset(model, output, RDFFormat.TRIG);
    }

    @Test
    void multilineLiteralsPreserveBackslashesAndTrailingQuotes() {
        var model = read(PREFIX + "ex:s ex:p \"first\\\\n\\nlast\\\"\" .", RDFFormat.TURTLE);
        var options = RDFSerializerOptions.builder().useMultilineLiterals(true).build();

        String output = CoreseIO.writeToString(model, RDFFormat.TURTLE, options);

        assertTrue(output.contains("\"\"\""));
        assertSameDataset(model, output, RDFFormat.TURTLE);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void triGSortsFullTriplesWithinTheirGraph(boolean groupBySubject) {
        var model = read(PREFIX + """
                ex:z { ex:s ex:p ex:z, ex:a . }
                ex:a { ex:s ex:p ex:only . }
                """, RDFFormat.TRIG);
        var options = TriGSerializerOptions.builder()
                .useCompactTriples(groupBySubject)
                .groupBySubject(!groupBySubject)
                .sortObjects(true)
                .usePrefixes(false)
                .prettyPrint(true)
                .indent("  ")
                .lineEnding("\n")
                .build();

        String output = CoreseIO.writeToString(model, RDFFormat.TRIG, options);

        String subjectAndPredicate = "  <http://example.org/s> <http://example.org/p> ";
        assertTrue(output.contains(subjectAndPredicate + "<http://example.org/a> .\n"
                + subjectAndPredicate + "<http://example.org/z> .\n"), output);
        assertSameDataset(model, output, RDFFormat.TRIG);
    }

    @Test
    void turtleSortsFullTriplesWithoutGrouping() {
        var model = read(PREFIX + "ex:s ex:p ex:z, ex:a .", RDFFormat.TURTLE);
        var options = TurtleSerializerOptions.builder()
                .groupBySubject(false)
                .sortObjects(true)
                .usePrefixes(false)
                .prettyPrint(false)
                .lineEnding("\n")
                .build();

        String output = CoreseIO.writeToString(model, RDFFormat.TURTLE, options);

        assertEquals("""
                <http://example.org/s> <http://example.org/p> <http://example.org/a> .
                <http://example.org/s> <http://example.org/p> <http://example.org/z> .
                """, output);
        assertSameDataset(model, output, RDFFormat.TURTLE);
    }

    private static Model read(String document, RDFFormat format) {
        return CoreseIO.read(new StringReader(document), format);
    }

    private static void assertSameDataset(Model original, String output, RDFFormat format) {
        assertEquals(CoreseIO.writeToString(original, RDFFormat.RDFC_1_0),
                CoreseIO.writeToString(read(output, format), RDFFormat.RDFC_1_0), output);
    }
}
