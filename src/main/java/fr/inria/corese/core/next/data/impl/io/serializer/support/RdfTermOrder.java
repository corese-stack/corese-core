package fr.inria.corese.core.next.data.impl.io.serializer.support;

import fr.inria.corese.core.next.data.api.model.Statement;
import fr.inria.corese.core.next.data.api.term.Literal;
import fr.inria.corese.core.next.data.api.term.Value;
import java.util.Comparator;

/** Serialization order by term kind, lexical form, language and datatype. */
public final class RdfTermOrder {

    /** Null (the default graph), literals, IRIs, then blank nodes. */
    public static final Comparator<Value> TERMS = Comparator.nullsFirst(
            Comparator.comparingInt(RdfTermOrder::kind)
                    .thenComparing(Value::stringValue)
                    .thenComparing(RdfTermOrder::language)
                    .thenComparing(RdfTermOrder::datatype));

    public static final Comparator<Statement> OBJECTS = Comparator.comparing(Statement::getObject, TERMS);

    private RdfTermOrder() {
    }

    private static int kind(Value value) {
        if (value.isLiteral()) {
            return 0;
        }
        return value.isIRI() ? 1 : 2;
    }

    private static String language(Value value) {
        return value instanceof Literal literal ? literal.getLanguage().orElse("") : "";
    }

    private static String datatype(Value value) {
        return value instanceof Literal literal && literal.getDatatype() != null
                ? literal.getDatatype().stringValue() : "";
    }
}
