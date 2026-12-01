package fr.inria.corese.core.next.query.impl.repository;

import fr.inria.corese.core.next.data.api.exception.ParsingException;
import fr.inria.corese.core.next.data.api.factory.ValueFactory;
import fr.inria.corese.core.next.data.api.io.format.RDFFormat;
import fr.inria.corese.core.next.data.api.model.Model;
import fr.inria.corese.core.next.data.api.model.Statement;
import fr.inria.corese.core.next.data.api.term.BNode;
import fr.inria.corese.core.next.data.api.term.IRI;
import fr.inria.corese.core.next.data.api.term.Resource;
import fr.inria.corese.core.next.data.impl.io.parser.ntriples.NTriplesParserOptions;
import fr.inria.corese.core.next.io.CoreseIO;
import fr.inria.corese.core.next.query.Repositories;
import fr.inria.corese.core.next.query.api.exception.RepositoryException;
import fr.inria.corese.core.next.query.api.repository.Repository;
import fr.inria.corese.core.next.query.api.repository.RepositoryConnection;
import fr.inria.corese.core.next.query.api.result.StatementResult;
import fr.inria.corese.core.next.storage.impl.memory.MemoryStorageManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoreseRepositoryConnectionDataTest {

    private Repository repository;
    private ValueFactory valueFactory;
    private IRI subject;
    private IRI predicate;
    private IRI object;
    private IRI firstGraph;
    private IRI secondGraph;

    @BeforeEach
    void setUp() {
        repository = Repositories.create();
        valueFactory = repository.getValueFactory();
        subject = valueFactory.createIRI("urn:subject");
        predicate = valueFactory.createIRI("urn:predicate");
        object = valueFactory.createIRI("urn:object");
        firstGraph = valueFactory.createIRI("urn:graph:first");
        secondGraph = valueFactory.createIRI("urn:graph:second");
    }

    @AfterEach
    void tearDown() {
        repository.close();
    }

    @Test
    void loadRollsBackAnIntermediateBatchAfterAParseError() {
        var storage = MemoryStorageManager.builder().build();
        try (var batchRepository = new CoreseRepository(storage);
                var connection = new CoreseRepositoryConnection(batchRepository, storage.openSession(), 1);
                var invalidLine = new StringReader("!\n");
                var input = new StringReader("<urn:subject> <urn:predicate> <urn:object> .\n") {
                    @Override
                    public int read(char[] buffer, int offset, int length) throws IOException {
                        int count = super.read(buffer, offset, length);
                        if (count != -1) {
                            return count;
                        }
                        assertTrue(connection.isActive());
                        assertTrue(connection.hasStatement(subject, predicate, object));
                        return invalidLine.read(buffer, offset, length);
                    }
                }) {
            connection.add(object, predicate, subject);

            assertThrows(ParsingException.class, () -> connection.load(input, RDFFormat.NTRIPLES));

            assertFalse(connection.isActive());
            assertFalse(connection.hasStatement(subject, predicate, object));
            assertTrue(connection.hasStatement(object, predicate, subject));
        }
    }

    @Test
    void loadPreservesBlankNodeIdentityAcrossBatches() {
        var storage = MemoryStorageManager.builder().build();
        try (var batchRepository = new CoreseRepository(storage);
                var connection = new CoreseRepositoryConnection(batchRepository, storage.openSession(), 1)) {
            connection.load(new StringReader("""
                    <urn:subject> <urn:predicate> _:shared .
                    _:shared <urn:predicate> <urn:object> .
                    """), RDFFormat.NTRIPLES);

            assertEquals(2, connection.size());
            try (var statements = connection.getStatements(subject, predicate, null)) {
                BNode shared = assertInstanceOf(BNode.class, statements.iterator().next().getObject());
                assertTrue(connection.hasStatement(shared, predicate, object));
            }
        }
    }

    @Test
    void addsAndReadsStatementsAcrossContexts() {
        try (RepositoryConnection connection = repository.getConnection()) {
            Statement defaultStatement = valueFactory.createStatement(subject, predicate, object);

            connection.add(defaultStatement);
            connection.add(defaultStatement);
            connection.add(subject, predicate, object, firstGraph, secondGraph);

            assertEquals(3, connection.size());
            assertEquals(1, connection.size((Resource) null));
            assertEquals(1, connection.size(firstGraph));
            assertEquals(2, connection.size(firstGraph, secondGraph));
            assertTrue(connection.hasStatement(subject, predicate, object));
            assertTrue(connection.hasStatement(subject, predicate, object, (Resource) null));
            assertFalse(connection.hasStatement(subject, predicate, object,
                    valueFactory.createIRI("urn:graph:missing")));

            try (StatementResult result = connection.getStatements(
                    subject, predicate, object, firstGraph, secondGraph)) {
                assertEquals(2, result.stream().count());
            }
        }
    }

    @Test
    void removesStatementsIdempotentlyByValueAndPattern() {
        Statement defaultStatement = valueFactory.createStatement(subject, predicate, object);
        Statement missingStatement = valueFactory.createStatement(
                valueFactory.createIRI("urn:missing"), predicate, object);

        try (RepositoryConnection connection = repository.getConnection()) {
            connection.add(defaultStatement);
            connection.add(subject, predicate, object, firstGraph, secondGraph);

            connection.remove(missingStatement);
            connection.remove(subject, predicate, object, firstGraph);
            assertEquals(2, connection.size());

            Statement secondGraphStatement =
                    valueFactory.createStatement(subject, predicate, object, secondGraph);
            connection.remove(List.of(defaultStatement, secondGraphStatement));
            assertEquals(0, connection.size());
        }
    }

    @Test
    void clearsDefaultNamedAndAllGraphsPrecisely() {
        try (RepositoryConnection connection = repository.getConnection()) {
            connection.add(subject, predicate, object, (Resource) null, firstGraph, secondGraph);

            connection.clear((Resource) null);
            assertEquals(2, connection.size());
            assertEquals(0, connection.size((Resource) null));

            connection.clear(firstGraph);
            assertEquals(1, connection.size());
            assertEquals(1, connection.size(secondGraph));

            connection.clear();
            assertEquals(0, connection.size());
        }
    }

    @Test
    void statementResultRequiresBothItselfAndItsConnectionToRemainOpen() {
        RepositoryConnection connection = repository.getConnection();
        connection.add(subject, predicate, object);

        StatementResult closedResult = connection.getStatements(null, null, null);
        closedResult.close();
        assertThrows(IllegalStateException.class, closedResult::hasNext);

        StatementResult detachedResult = connection.getStatements(null, null, null);
        connection.close();
        assertThrows(RepositoryException.class, detachedResult::hasNext);
        detachedResult.close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void loadFailureRespectsTransactionOwnership(boolean configured, @TempDir Path tempDir) throws IOException {
        Path input = Files.writeString(tempDir.resolve("invalid.nt"),
                """
                <urn:subject> <urn:predicate> <urn:object> .
                <urn:broken> <urn:predicate> <urn:object>
                """);

        try (RepositoryConnection connection = repository.getConnection()) {
            assertThrows(ParsingException.class, () -> load(connection, input, configured));
            assertFalse(connection.isActive());
            assertEquals(0, connection.size());

            connection.begin();
            assertThrows(ParsingException.class, () -> load(connection, input, configured));
            assertTrue(connection.isActive());
            assertTrue(connection.hasStatement(subject, predicate, object));
            connection.rollback();
            assertEquals(0, connection.size());
        }
    }

    private static void load(RepositoryConnection connection, Path input, boolean configured) {
        if (configured) {
            connection.load(input, RDFFormat.NTRIPLES, new NTriplesParserOptions.Builder().build());
        } else {
            connection.load(input, RDFFormat.NTRIPLES);
        }
    }

    @Test
    void loadsParsedRdfAndExportsRepositoryStatementsThroughTheSameIoFacade() {
        Model parsed = CoreseIO.read(
                new StringReader("<urn:s> <urn:p> <urn:o> ."),
                RDFFormat.TURTLE);

        try (RepositoryConnection connection = repository.getConnection()) {
            connection.add(parsed);

            assertTrue(connection.hasStatement(
                    valueFactory.createIRI("urn:s"),
                    valueFactory.createIRI("urn:p"),
                    valueFactory.createIRI("urn:o")));

            try (StatementResult result = connection.getStatements(null, null, null)) {
                assertEquals(
                        "<urn:s> <urn:p> <urn:o> .\n",
                        CoreseIO.writeToString(result, RDFFormat.NTRIPLES));
            }
        }
    }
}
