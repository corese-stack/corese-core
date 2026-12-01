package fr.inria.corese.core.next.data.impl.io.parser;

import fr.inria.corese.core.next.data.api.exception.IncorrectFormatException;
import fr.inria.corese.core.next.data.api.exception.ParsingException;
import fr.inria.corese.core.next.data.api.factory.NativeValueFactory;
import fr.inria.corese.core.next.data.api.factory.ValueFactory;
import fr.inria.corese.core.next.data.api.io.format.RDFFormat;
import fr.inria.corese.core.next.data.api.model.Model;
import fr.inria.corese.core.next.data.api.term.BNode;
import fr.inria.corese.core.next.data.api.term.IRI;
import fr.inria.corese.core.next.data.api.term.Resource;
import fr.inria.corese.core.next.data.api.term.Value;
import fr.inria.corese.core.next.data.spi.term.IRIUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Internal streaming reader shared by the N-Triples and N-Quads parsers. */
public final class LineRdfReader {
    public static Reader utf8(InputStream input) {
        Objects.requireNonNull(input, "input");
        var decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        return new InputStreamReader(input, decoder);
    }

    public static void parse(Reader reader, Model model, ValueFactory factory, RDFFormat format, boolean lenient) {
        new LineRdfReader(reader, model, factory, format, lenient).parse();
    }

    private static final String FORBIDDEN_IRI_CHARACTER = "Forbidden character in IRI";
    private static final String UNTERMINATED_IRI = "Unterminated IRI";
    private static final String UNTERMINATED_LITERAL = "Unterminated literal";
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final int IRI_CACHE_LIMIT = 65536;

    /**
     * Forbidden printable ASCII characters in IRI references (RFC 3987 §2.2).
     * Control characters (c &lt; 0x21), '&gt;' (loop terminator), and '\\' (escape
     * dispatcher) are handled inline in the fast IRI loop, so they are not set here.
     */
    private static final boolean[] FORBIDDEN_IRI_ASCII = buildForbiddenIriAscii();

    private static boolean[] buildForbiddenIriAscii() {
        boolean[] t = new boolean[128];
        for (char c : new char[]{'<', '"', '{', '}', '|', '^', '`'}) {
            t[c] = true;
        }
        return t;
    }
    private final Reader reader;
    private final Model model;
    private final ValueFactory factory;
    private final char[] buffer = new char[BUFFER_SIZE];
    private final StringBuilder term = new StringBuilder(128);
    private final Map<String, IRI> iris = new HashMap<>();
    private final Map<String, BNode> blankNodes = new HashMap<>();
    private int offset;
    private int limit;
    private boolean eof;
    private long line = 1;
    private long column = 1;
    private boolean afterCr;

    private final IriCache resourceCache = new IriCache();
    private final IriCache predicateCache = new IriCache();
    private final IriCache graphCache = new IriCache();
    private final RDFFormat format;
    /** Pre-allocated sentinel reused for every skipped line in lenient mode (no allocation, no stack trace). */
    private final ParsingException lenientSkip;

    private LineRdfReader(Reader reader, Model model, ValueFactory factory, RDFFormat format, boolean lenient) {
        this.reader = Objects.requireNonNull(reader, "reader");
        this.format = format;
        this.model = model;
        this.factory = factory;
        this.lenientSkip = lenient ? new ParsingException("", false) : null;
    }

    private void parse() {
        try {
            while (peek() != -1) {
                readStatement();
            }
        } catch (IOException e) {
            throw new ParsingException(location("Failed to read " + formatName() + " input"), e);
        } catch (IllegalArgumentException | IncorrectFormatException e) {
            throw new ParsingException(location("Value factory rejected RDF term: " + e.getMessage()), e);
        }
    }

    private void readStatement() throws IOException {
        try {
            statement();
        } catch (ParsingException e) {
            if (e != lenientSkip) {
                throw e;
            }
            skipRestOfLine();
        }
    }

    /** Skips the remainder of the current line (including the line terminator). */
    private void skipRestOfLine() throws IOException {
        int c;
        while ((c = peek()) != -1 && !isLineEnd(c)) {
            take();
        }
        consumeLineEnd();
    }

    private void statement() throws IOException {
        horizontalSpace();
        int first = peek();
        if (first == '#' || isLineEnd(first) || first == -1) {
            endOfLine();
            return;
        }
        readTripleOrQuad();
    }

    private void readTripleOrQuad() throws IOException {
        Resource subject = subject();
        horizontalSpace();
        IRI predicate = iri(predicateCache);
        horizontalSpace();
        int objectStart = peek();
        BlankNodeToken blankObject = objectStart == '_' ? blankNode() : null;
        Value object = blankObject != null ? blankObject.node() : nonBlankObject(objectStart);
        boolean dotConsumed = blankObject != null && blankObject.dotConsumed();
        horizontalSpace();
        Resource graph = null;
        if (format == RDFFormat.NQUADS && !dotConsumed && peek() != '.') {
            if (peek() == '<') {
                graph = iri(graphCache);
            } else {
                BlankNodeToken blankGraph = blankNode();
                graph = blankGraph.node();
                dotConsumed = blankGraph.dotConsumed();
            }
            horizontalSpace();
        }
        if (!dotConsumed) {
            expect('.');
        }
        endOfLine();
        if (graph == null) {
            model.add(subject, predicate, object);
        } else {
            model.add(subject, predicate, object, graph);
        }
    }

    private Value nonBlankObject(int start) throws IOException {
        return start == '"' ? literal() : resourceIri();
    }

    private record BlankNodeToken(BNode node, boolean dotConsumed) {
    }

    private Resource subject() throws IOException {
        if (peek() != '_') {
            return resourceIri();
        }
        BlankNodeToken blankSubject = blankNode();
        if (blankSubject.dotConsumed()) {
            throw error("Expected predicate IRI");
        }
        return blankSubject.node();
    }

    private IRI resourceIri() throws IOException {
        if (peek() != '<') {
            throw error("Expected IRI or blank node");
        }
        return iri(resourceCache);
    }

    private IRI iri(IriCache cache) throws IOException {
        if (cache.text != null && tryMatchIriInBuffer(cache.chars, cache.text.length())) {
            return cache.iri;
        }
        expect('<');
        int start = offset;
        scanIriRun();
        if (offset < limit && buffer[offset] == '>') {
            int length = offset - start;
            offset++;
            column += length + 1;
            return resolveIri(new String(buffer, start, length), cache);
        }

        parseIriTextIntoTerm(start);
        if (termEquals(term, cache.text)) {
            return cache.iri;
        }
        return resolveIri(term.toString(), cache);
    }

    private IRI resolveIri(String text, IriCache cache) {
        IRI result = iris.get(text);
        if (result == null) {
            validateIri(text);
            result = factory.getClass() == NativeValueFactory.class
                    ? factory.createTrustedIRI(text) : factory.createIRI(text);
            if (iris.size() == IRI_CACHE_LIMIT) {
                iris.clear();
            }
            iris.put(text, result);
        }
        cache.update(text, result);
        return result;
    }

    /** Single-entry cache per IRI role, with a buffer comparison for repeated IRIs. */
    private static final class IriCache {
        private String text;
        private IRI iri;
        private char[] chars = new char[0];

        private void update(String text, IRI iri) {
            this.text = text;
            this.iri = iri;
            if (chars.length < text.length()) {
                chars = new char[text.length()];
            }
            text.getChars(0, text.length(), chars, 0);
        }
    }

    /**
     * Tries to match {@code <chars[0..len)>} against the current buffer position.
     * Expects the next char in the buffer to be {@code '<'}.
     * On success: advances {@code offset}/{@code column} past the closing {@code >} and returns {@code true}.
     * On failure: leaves {@code offset}/{@code column} unchanged and returns {@code false}.
     *
     * <p>Only handles the common fast path: the entire IRI fits in the current buffer.
     * An exact match against the validated, decoded IRI needs no further
     * per-character validation.</p>
     */
    private boolean tryMatchIriInBuffer(char[] chars, int len) {
        // Need: '<' + len chars + '>' — all in current buffer slice
        if (offset >= limit || buffer[offset] != '<') return false;
        int start = offset + 1;
        if (start + len >= limit) return false; // not enough room (need len chars + '>')
        for (int i = 0; i < len; i++) {
            if (buffer[start + i] != chars[i]) return false;
        }
        if (buffer[start + len] != '>') return false;
        int consumed = len + 2; // '<' + len + '>'
        column += consumed;
        offset += consumed;
        return true;
    }

    /** Continues parsing an IRI from its first scanned run. */
    private void parseIriTextIntoTerm(int runStart) throws IOException {
        term.setLength(0);
        while (true) {
            appendRun(runStart);
            if (offset < limit) {
                if (buffer[offset] == '>') {
                    offset++;
                    column++;
                    return;
                }
                appendIriCharacter();
            }
            if (peek() == -1) {
                throw iriError(UNTERMINATED_IRI);
            }
            runStart = offset;
            scanIriRun();
        }
    }

    private void scanIriRun() {
        while (offset < limit) {
            char c = buffer[offset];
            if (c == '>' || c == '\\' || c < 0x21 || c < 128 && FORBIDDEN_IRI_ASCII[c]) {
                return;
            }
            if (Character.isSurrogate(c)) {
                if (!hasSurrogatePair(c)) {
                    return;
                }
                offset++;
            }
            offset++;
        }
    }

    private boolean hasSurrogatePair(char first) {
        return offset + 1 < limit && Character.isSurrogatePair(first, buffer[offset + 1]);
    }

    private void appendIriCharacter() throws IOException {
        char c = buffer[offset];
        if (isLineEnd(c)) {
            throw iriError(UNTERMINATED_IRI);
        }
        if (c < 0x21 || c < 128 && FORBIDDEN_IRI_ASCII[c]) {
            offset++;
            column++;
            throw iriError(FORBIDDEN_IRI_CHARACTER);
        }
        int codePoint = c == '\\' ? escape(false) : scalar();
        if (forbiddenIriCharacter(codePoint)) {
            throw iriError(FORBIDDEN_IRI_CHARACTER);
        }
        term.appendCodePoint(codePoint);
    }

    private void appendRun(int start) {
        int length = offset - start;
        term.append(buffer, start, length);
        column += length;
    }

    /** Returns true iff the current content of {@code sb} equals {@code s} without allocating a String. */
    private static boolean termEquals(StringBuilder sb, String s) {
        if (s == null) return false;
        int len = sb.length();
        if (len != s.length()) return false;
        for (int i = 0; i < len; i++) {
            if (sb.charAt(i) != s.charAt(i)) return false;
        }
        return true;
    }

    private static boolean forbiddenIriCharacter(int c) {
        return c <= 0x20 || "<>\"{}|^`\\".indexOf(c) >= 0;
    }

    private void validateIri(String text) {
        if (text.length() > IRIUtils.MAX_IRI_LENGTH) {
            throw iriError("IRI exceeds the maximum length of " + IRIUtils.MAX_IRI_LENGTH);
        }
        if (!isAbsoluteIri(text)) {
            throw iriError(formatName() + " requires an absolute IRI");
        }
    }

    private static boolean isAbsoluteIri(String text) {
        if (text == null || text.isEmpty() || !isAsciiAlpha(text.charAt(0))) {
            return false;
        }
        int i = 1;
        int length = text.length();
        while (i < length) {
            char c = text.charAt(i);
            if (isSchemeChar(c)) {
                i++;
            } else {
                break;
            }
        }
        return i < length && text.charAt(i) == ':';
    }

    private static boolean isAsciiAlpha(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean isSchemeChar(char c) {
        return isAsciiAlpha(c) || (c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.';
    }

    private BlankNodeToken blankNode() throws IOException {
        expect('_');
        expect(':');
        term.setLength(0);
        int first = scalar();
        if (!nameStart(first) && !digit(first)) {
            throw error("Invalid first character of blank node label");
        }
        term.appendCodePoint(first);
        int trailingDots = blankNodeTail();
        if (trailingDots > 1) {
            throw error("Blank node label cannot end with dots");
        }
        term.setLength(term.length() - trailingDots);
        // Allocate fresh IDs, rather than leaking source labels across documents.
        BNode node = blankNodes.computeIfAbsent(term.toString(), factory::createBNode);
        return new BlankNodeToken(node, trailingDots == 1);
    }

    private int blankNodeTail() throws IOException {
        int dots = 0;
        while (peek() != -1) {
            char c = buffer[offset];
            if (letter(c) || digit(c) || c == '-' || c == '_') {
                appendBlankNodeAscii(c);
                dots = 0;
            } else if (c == '.') {
                appendBlankNodeAscii(c);
                dots++;
            } else if (c < 128) {
                return dots;
            } else {
                appendBlankNodeScalar();
                dots = 0;
            }
        }
        return dots;
    }

    private void appendBlankNodeAscii(char c) {
        offset++;
        column++;
        term.append(c);
    }

    private void appendBlankNodeScalar() throws IOException {
        int codePoint = scalar();
        if (!nameCharacter(codePoint)) {
            throw error("Invalid character in blank node label");
        }
        term.appendCodePoint(codePoint);
    }

    private Value literal() throws IOException {
        String label = quotedString();
        if (peek() == '@') {
            take();
            return factory.createLiteral(label, language());
        }
        if (peek() == '^') {
            expect('^');
            expect('^');
            return factory.createLiteral(label, iri(resourceCache));
        }
        return factory.createLiteral(label);
    }

    private String quotedString() throws IOException {
        expect('"');
        term.setLength(0);
        while (peek() != -1) {
            int runStart = offset;
            scanLiteralRun();
            if (offset < limit && buffer[offset] == '"') {
                return finishLiteral(runStart);
            }
            appendRun(runStart);
            if (offset < limit) {
                appendLiteralCharacter();
            }
        }
        throw error(UNTERMINATED_LITERAL);
    }

    private void scanLiteralRun() {
        while (offset < limit) {
            char c = buffer[offset];
            if (c == '"' || c == '\\' || isLineEnd(c) || Character.isSurrogate(c)) {
                return;
            }
            offset++;
        }
    }

    private String finishLiteral(int start) {
        if (term.isEmpty()) {
            int length = offset - start;
            column += length + 1;
            offset++;
            return new String(buffer, start, length);
        }
        appendRun(start);
        offset++;
        column++;
        return term.toString();
    }

    private void appendLiteralCharacter() throws IOException {
        char c = buffer[offset];
        if (isLineEnd(c)) {
            take();
            throw error(UNTERMINATED_LITERAL);
        }
        term.appendCodePoint(c == '\\' ? escape(true) : scalar());
    }

    private String language() throws IOException {
        term.setLength(0);
        if (!letter(peek())) {
            throw error("Language tag must start with an ASCII letter");
        }
        while (letter(peek())) {
            term.append((char) take());
        }
        while (peek() == '-') {
            term.append((char) take());
            languageSubtag();
        }
        return term.toString();
    }

    private void languageSubtag() throws IOException {
        if (!letter(peek()) && !digit(peek())) {
            throw error("Expected nonempty alphanumeric language subtag");
        }
        while (letter(peek()) || digit(peek())) {
            term.append((char) take());
        }
    }

    private int escape(boolean literal) throws IOException {
        expect('\\');
        int type = peek();
        if (!literal && isLineEnd(type)) {
            throw iriError(UNTERMINATED_IRI);
        }
        take();
        if (type == 'u' || type == 'U') {
            return unicodeEscape(type == 'u' ? 4 : 8, literal);
        }
        if (!literal) {
            throw iriError("Only Unicode escapes are allowed in IRIs");
        }
        return switch (type) {
            case 't' -> '\t';
            case 'b' -> '\b';
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 'f' -> '\f';
            case '"', '\'', '\\' -> type;
            default -> throw error("Invalid literal escape");
        };
    }

    private int unicodeEscape(int digits, boolean literal) throws IOException {
        long result = 0;
        for (int i = 0; i < digits; i++) {
            int hex = hexValue(peek());
            if (hex < 0) {
                throw escapeError("Expected hexadecimal digit in Unicode escape", literal);
            }
            take();
            result = (result << 4) | hex;
        }
        if (result > Character.MAX_CODE_POINT || result >= 0xD800 && result <= 0xDFFF) {
            throw escapeError("Unicode escape is not a Unicode scalar value", literal);
        }
        return (int) result;
    }

    private ParsingException escapeError(String message, boolean literal) {
        return literal ? error(message) : iriError(message);
    }

    private static int hexValue(int c) {
        if (digit(c)) {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        return c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
    }

    /** Reads one scalar, rejecting isolated UTF-16 surrogates, even in comments. */
    private int scalar() throws IOException {
        int first = peek();
        if (first == -1) {
            throw error("Unexpected end of input");
        }
        if (Character.isLowSurrogate((char) first)) {
            throw error("Unpaired low surrogate");
        }
        take();
        if (!Character.isHighSurrogate((char) first)) {
            return first;
        }
        int second = peek();
        if (second == -1 || !Character.isLowSurrogate((char) second)) {
            throw error("Unpaired high surrogate");
        }
        take();
        return Character.toCodePoint((char) first, (char) second);
    }

    private void horizontalSpace() throws IOException {
        // Fast path: scan directly in buffer without peek()/take() overhead
        while (offset < limit) {
            char c = buffer[offset];
            if (c != ' ' && c != '\t') return;
            offset++;
            column++;
        }
        // Buffer boundary (rare): slow path via peek/take
        while (peek() == ' ' || peek() == '\t') {
            take();
        }
    }

    private void endOfLine() throws IOException {
        horizontalSpace();
        if (peek() == '#') {
            skipComment();
        }
        if (peek() == -1) {
            return;
        }
        if (!isLineEnd(peek())) {
            throw error("Expected end of line or comment");
        }
        consumeLineEnd();
    }

    private void skipComment() throws IOException {
        take();
        while (peek() != -1) {
            skipCommentRun();
            if (offset < limit) {
                return;
            }
        }
    }

    private void skipCommentRun() throws IOException {
        while (offset < limit && !isLineEnd(buffer[offset])) {
            if (Character.isSurrogate(buffer[offset])) {
                scalar();
            } else {
                offset++;
                column++;
            }
        }
    }

    private void consumeLineEnd() throws IOException {
        int ending = take();
        if (ending == '\r' && peek() == '\n') {
            take();
        }
    }

    private void expect(int expected) throws IOException {
        if (peek() != expected) {
            throw error("Expected '" + (char) expected + "'");
        }
        take();
    }

    private int peek() throws IOException {
        return offset < limit || refill() ? buffer[offset] : -1;
    }

    /** Refills an exhausted buffer and checks for cancellation. */
    private boolean refill() throws IOException {
        if (eof) {
            return false;
        }
        checkInterrupted();
        int count = reader.read(buffer, 0, buffer.length);
        if (count == 0) {
            throw new IOException("Reader returned zero characters for a nonempty buffer");
        }
        eof = count < 0;
        offset = 0;
        limit = Math.max(count, 0);
        return !eof;
    }

    private int take() throws IOException {
        int c = peek();
        if (c == -1) {
            return -1;
        }
        offset++;
        updatePosition(c);
        return c;
    }

    private void updatePosition(int c) {
        if (c == '\r') {
            line++;
            column = 1;
        } else if (c == '\n') {
            if (!afterCr) {
                line++;
            }
            column = 1;
        } else {
            column++;
        }
        afterCr = c == '\r';
    }

    private void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw error("RDF parsing was interrupted");
        }
    }

    private ParsingException error(String message) {
        return new ParsingException(location(message));
    }

    private ParsingException iriError(String message) {
        return lenientSkip == null ? error(message) : lenientSkip;
    }

    private String formatName() {
        return format == RDFFormat.NQUADS ? "N-Quads" : "N-Triples";
    }

    private String location(String message) {
        return message + " at line " + line + ", column " + column;
    }

    private static boolean isLineEnd(int c) {
        return c == '\r' || c == '\n';
    }

    private static boolean letter(int c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    private static boolean digit(int c) {
        return c >= '0' && c <= '9';
    }

    private static boolean nameStart(int c) {
        return c == '_' || letter(c) || unicodeNameStart(c);
    }

    /** Exact PN_CHARS_BASE ranges; Character.isLetter is insufficient. */
    private static boolean unicodeNameStart(int c) {
        return between(c, 0xC0, 0xD6) || between(c, 0xD8, 0xF6)
                || between(c, 0xF8, 0x2FF) || between(c, 0x370, 0x37D)
                || between(c, 0x37F, 0x1FFF) || between(c, 0x200C, 0x200D)
                || between(c, 0x2070, 0x218F) || between(c, 0x2C00, 0x2FEF)
                || between(c, 0x3001, 0xD7FF) || between(c, 0xF900, 0xFDCF)
                || between(c, 0xFDF0, 0xFFFD) || between(c, 0x10000, 0xEFFFF);
    }

    private static boolean nameCharacter(int c) {
        return nameStart(c) || digit(c) || c == '-' || c == 0xB7
                || between(c, 0x300, 0x36F) || between(c, 0x203F, 0x2040);
    }

    private static boolean between(int c, int lower, int upper) {
        return c >= lower && c <= upper;
    }
}
