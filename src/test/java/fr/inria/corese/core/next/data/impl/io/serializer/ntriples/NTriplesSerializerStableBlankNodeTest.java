package fr.inria.corese.core.next.data.impl.io.serializer.ntriples;

import fr.inria.corese.core.next.data.impl.io.serializer.support.MockStatementFactory;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NTriplesSerializerStableBlankNodeTest {

    @Test
    void assignsLabelsOnFirstAppearanceAndReusesThem() {
        var factory = new MockStatementFactory();
        var predicate = factory.createIRI("urn:p");
        var first = factory.createBlankNode("first");
        var second = factory.createBlankNode("second");
        var statements = List.of(
                factory.createStatement(second, predicate, first),
                factory.createStatement(first, predicate, second));
        var options = new NTriplesSerializerOptions.Builder().stableBlankNodeIds(true).build();

        var serializer = new NTriplesSerializer(statements, options);
        String expected = """
                _:b0 <urn:p> _:b1 .
                _:b1 <urn:p> _:b0 .
                """;
        assertEquals(expected, serializer.writeToString());
        assertEquals(expected, serializer.writeToString());
    }
}
