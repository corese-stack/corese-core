package fr.inria.corese.core.next.data.impl.io.serializer.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import fr.inria.corese.core.next.data.api.io.format.RDFFormat;
import fr.inria.corese.core.next.data.api.term.Value;
import fr.inria.corese.core.next.data.api.model.Statement;
import fr.inria.corese.core.next.io.CoreseIO;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

class RdfTermOrderTest {
    @Test
    void distinguishesKindsLanguagesDatatypesAndDelimiterCharacters() {
        var model = CoreseIO.read(new StringReader("""
                <http://example.org/s> <http://example.org/p> <http://example.org/same> .
                <http://example.org/s> <http://example.org/p> _:same .
                <http://example.org/s> <http://example.org/p> "same"@en .
                <http://example.org/s> <http://example.org/p> "same"@fr .
                <http://example.org/s> <http://example.org/p> "same"^^<http://example.org/type> .
                <http://example.org/s> <http://example.org/p> "same\\"@en" .
                """), RDFFormat.NTRIPLES);
        List<Value> values;
        try (var statements = model.stream()) {
            values = statements.map(Statement::getObject).toList();
        }
        var ordered = new TreeSet<>(RdfTermOrder.TERMS);
        ordered.addAll(values);
        assertEquals(values.size(), ordered.size(), "Distinct RDF terms must not compare equal");
        var reversed = new ArrayList<>(values);
        Collections.reverse(reversed);
        reversed.sort(RdfTermOrder.TERMS);
        assertEquals(List.copyOf(ordered), reversed);
        assertNotEquals(0, RdfTermOrder.TERMS.compare(values.getFirst(), values.getLast()));
    }
}
