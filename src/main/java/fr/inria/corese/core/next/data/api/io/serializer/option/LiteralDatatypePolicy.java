package fr.inria.corese.core.next.data.api.io.serializer.option;

import fr.inria.corese.core.next.data.api.literal.XSDDatatype;
import fr.inria.corese.core.next.data.api.term.Literal;

/** Controls explicit datatype syntax without changing the literal's RDF term. */
public enum LiteralDatatypePolicy {
    /** Omit xsd:string, which is implicit in the supported RDF syntaxes. */
    MINIMAL,
    /** Include xsd:string as well as other datatypes. */
    ALWAYS_TYPED;

    /** Language-tagged literals use their language syntax instead of a datatype. */
    public boolean writesDatatype(Literal literal) {
        return literal.getLanguage().isEmpty() && literal.getDatatype() != null
                && (this == ALWAYS_TYPED || !literal.getDatatype().equals(XSDDatatype.STRING.getIRI()));
    }
}
