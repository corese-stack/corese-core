package fr.inria.corese.core.next.data.impl.io.serializer.support;

/** Character escaping shared by the Turtle and N-Triples families. */
public final class RdfEscapes {

    private RdfEscapes() {
    }

    public static String literal(String value, boolean escapeUnicode) {
        StringBuilder escaped = new StringBuilder();
        value.codePoints().forEach(codePoint -> {
            switch (codePoint) {
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                case '\b' -> escaped.append("\\b");
                case '\f' -> escaped.append("\\f");
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                default -> append(escaped, codePoint,
                        (codePoint < 0x20 || codePoint == 0x7F || codePoint == 0xFFFE || codePoint == 0xFFFF) || escapeUnicode && codePoint >= 0x80);
            }
        });
        return escaped.toString();
    }

    public static String iri(String value, boolean escapeUnicode) {
        StringBuilder escaped = new StringBuilder();
        value.codePoints().forEach(codePoint -> append(escaped, codePoint,
                codePoint <= 0x20 || codePoint == 0x7F
                        || "<>\"{}|^`\\".indexOf(codePoint) >= 0
                        || escapeUnicode && codePoint >= 0x80));
        return escaped.toString();
    }

    private static void append(StringBuilder escaped, int codePoint, boolean escape) {
        if (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE) {
            throw new IllegalArgumentException("Unpaired Unicode surrogate in RDF term");
        }
        if (escape) {
            escaped.append(String.format(codePoint <= 0xFFFF ? "\\u%04X" : "\\U%08X", codePoint));
        } else {
            escaped.appendCodePoint(codePoint);
        }
    }
}
