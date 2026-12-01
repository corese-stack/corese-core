package fr.inria.corese.core.next.data.impl.io.parser.nquads;

import fr.inria.corese.core.next.data.api.exception.ParsingException;
import fr.inria.corese.core.next.data.api.factory.ValueFactory;
import fr.inria.corese.core.next.data.api.io.format.RDFFormat;
import fr.inria.corese.core.next.data.api.io.option.RDFParsingOptions;
import fr.inria.corese.core.next.data.api.model.Model;
import fr.inria.corese.core.next.data.impl.io.parser.LineRdfReader;
import fr.inria.corese.core.next.data.spi.io.parser.AbstractRDFParser;

import java.io.InputStream;
import java.io.Reader;

/**
 * Streaming RDF 1.1 N-Quads parser without tokens, parse trees, or line strings.
 *
 * <p>Each invocation owns its input buffer, reusable term builder and term maps.
 * IRIs are cached with a bounded cache; blank nodes are scoped to one document.
 * Memory is O(longest term + distinct blank node labels + cache size). Strings
 * and RDF terms required by the value factory are still allocated.</p>
 *
 * <p>Diagnostics use one-based lines and UTF-16 columns; CRLF counts as one line
 * ending. Input is borrowed and never closed. A malformed statement is not added,
 * but previously completed statements remain in the model. Neither the destination
 * model nor its factory is made thread-safe by this parser.</p>
 *
 * <p>The base URI is ignored: N-Quads requires absolute IRIs. RDF 1.2 triple
 * terms, VERSION directives and directional literals are not supported.</p>
 *
 * <p>An optional IRI or blank node graph label selects a named graph; statements
 * without a graph label are added to the default graph.</p>
 */
public final class NQuadsParser extends AbstractRDFParser {
    /** Creates a parser with the standard N-Quads options. */
    public NQuadsParser(Model model, ValueFactory factory) {
        this(model, factory, new NQuadsParserOptions.Builder().build());
    }

    /** Creates a parser using the supplied options. */
    public NQuadsParser(Model model, ValueFactory factory, RDFParsingOptions config) {
        super(model, factory, config);
    }

    @Override
    public RDFFormat getRDFFormat() {
        return RDFFormat.NQUADS;
    }

    @Override
    public void parse(InputStream input) throws ParsingException {
        parse(input, null);
    }

    @Override
    public void parse(InputStream input, String baseURI) throws ParsingException {
        parse(LineRdfReader.utf8(input), baseURI);
    }

    @Override
    public void parse(Reader reader, String baseURI) throws ParsingException {
        boolean lenient = getConfig() instanceof NQuadsParserOptions opts && opts.isLenientIriValidation();
        LineRdfReader.parse(reader, getModel(), getValueFactory(), getRDFFormat(), lenient);
    }
}
