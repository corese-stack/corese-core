package fr.inria.corese.core.next.io;

import fr.inria.corese.core.next.data.api.io.format.RDFFormat;
import fr.inria.corese.core.next.data.api.io.serializer.RDFSerializerOptions;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CoreseIOWriteOverloadsTest {

    @Test
    void configuredModelOptionsApplyToAllDestinations(@TempDir Path directory) throws IOException {
        String first = "<urn:a> <urn:p> <urn:o> .\n";
        String second = "<urn:b> <urn:p> <urn:o> .\n";
        var model = CoreseIO.read(new StringReader(second + first), RDFFormat.NTRIPLES);
        var options = RDFSerializerOptions.builder().sortSubjects(true).build();
        var writer = new StringWriter();
        var stream = new ByteArrayOutputStream();
        Path path = directory.resolve("sorted.nt");

        CoreseIO.write(model, RDFFormat.NTRIPLES, options, writer);
        CoreseIO.write(model, RDFFormat.NTRIPLES, options, stream);
        CoreseIO.write(model, RDFFormat.NTRIPLES, options, path);

        assertEquals(first + second, writer.toString());
        assertEquals(writer.toString(), stream.toString(StandardCharsets.UTF_8));
        assertEquals(writer.toString(), Files.readString(path));
    }
}
