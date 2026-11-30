package fr.inria.corese.core.next.data.impl.io.serializer.ntriples;

import fr.inria.corese.core.next.data.api.io.format.RDFFormat;
import fr.inria.corese.core.next.data.api.io.serializer.RDFSerializerOptions;
import fr.inria.corese.core.next.data.api.io.serializer.option.LiteralDatatypePolicy;
import fr.inria.corese.core.next.io.CoreseIO;
import java.io.StringReader;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NTriplesSerializerTermOrderTest {

    private static final String SUBJECT_PREDICATE = "<urn:s> <urn:p> ";

    @ParameterizedTest
    @CsvSource(value = {
            "\"hello\"@en | \"hello\"@fr",
            "\"42\"^^<http://www.w3.org/2001/XMLSchema#integer> | \"42\"^^<http://www.w3.org/2001/XMLSchema#string>"
    }, delimiter = '|')
    void ordersLiteralsWithTheSameLexicalFormByLanguageOrDatatype(String first, String second) {
        String firstLine = SUBJECT_PREDICATE + first + " .\n";
        String secondLine = SUBJECT_PREDICATE + second + " .\n";
        var model = CoreseIO.read(new StringReader(secondLine + firstLine), RDFFormat.NTRIPLES);
        var options = RDFSerializerOptions.builder()
                .sortObjects(true)
                .literalDatatypePolicy(LiteralDatatypePolicy.ALWAYS_TYPED)
                .build();

        assertEquals(firstLine + secondLine, CoreseIO.writeToString(model, RDFFormat.NTRIPLES, options));
    }
}
