package fr.inria.corese.core.next.storage.impl.memory;

import fr.inria.corese.core.next.data.api.term.BNode;
import fr.inria.corese.core.next.data.api.term.IRI;
import fr.inria.corese.core.next.data.api.term.Literal;
import fr.inria.corese.core.next.data.api.term.Triple;
import fr.inria.corese.core.next.data.api.term.Value;

/**
 * Captured RDF identity with a cached structural hash for graph-local index lookup.
 * Keys do not defensively copy values: the store captures supported RDF identities
 * before indexing, and those identities must remain stable while the key is retained.
 * Structural copies share key instances. The existing temporal-value accessors follow
 * the native data API contract and are outside the container copy-on-write protocol.
 */
final class TermKey {
    /**
     * Captured RDF value or transient lookup value, according to the enclosing class.
     */
    private final Value value;
    /**
     * Cached structural hash of the captured or transient lookup value.
     */
    private final int hash;

    /**
     * Captures an RDF value and its structural hash for immutable index lookup.
     *
     * @param value non-null captured RDF value with stable lexical identity
     */
    TermKey(final Value value) {
        this(value, structuralHash(value));
    }

    /**
     * Captures an RDF value and its structural hash for immutable index lookup.
     *
     * @param value non-null captured RDF value with stable lexical identity
     * @param hash  cached structural hash of the captured RDF value
     */
    TermKey(final Value value, final int hash) {
        this.value = value;
        this.hash = hash;
    }

    /**
     * A null search component remains a wildcard, never an indexed term.
     *
     * @param value non-null captured RDF value with stable lexical identity
     * @return a key for a non-null value, or null for a wildcard
     */
    static TermKey nullable(final Value value) {
        return value == null ? null : new TermKey(value);
    }

    /**
     * Reads an immutable RDF value or a value held in the container representation.
     *
     * @return the captured RDF value
     */
    Value value() {
        return value;
    }

    /**
     * Computes an RDF structural hash without allocating a temporary search key.
     *
     * @param value non-null captured RDF value with stable lexical identity
     * @return the RDF structural hash
     * @throws IllegalArgumentException if a capacity, term type or requested isolation level is unsupported
     */
    static int structuralHash(final Value value) {
        if (value instanceof IRI iri) {
            return iri.stringValue().hashCode();
        }
        if (value instanceof BNode blank) {
            return blank.getID().hashCode();
        }
        if (value instanceof Literal literal) {
            final int result = 31 * literal.getLabel().hashCode() + literal.getDatatype().stringValue().hashCode();
            return 31 * result + literal.getLanguage().hashCode();
        }
        if (value instanceof Triple triple) {
            final int result = 31 * structuralHash(triple.subject()) + structuralHash(triple.predicate());
            return 31 * result + structuralHash(triple.object());
        }
        throw new IllegalArgumentException("Unsupported RDF term: " + value.getClass().getName());
    }

    /**
     * {@inheritDoc}
     *
     * @return the cached structural hash
     */
    @Override
    public int hashCode() {
        return hash;
    }

    /**
     * Compare a singleton's inline RDF value without allocating a second key.
     *
     * @param other value or search object to compare with the stored key
     * @return true when the inline RDF value matches this key
     */

    boolean matches(final Value other) {
        return value == other || hash == structuralHash(other) && sameValue(value, other);
    }

    /**
     * Lookup direction matches candidate.equals(storedKey), without a candidate object.
     *
     * @param candidate     search key
     * @param candidateHash structural hash of the search value
     * @return true when the supplied hash and search value match this stored key
     */

    boolean matchesLookup(final Value candidate, final int candidateHash) {
        return hash == candidateHash && sameValue(candidate, value);
    }

    /**
     * {@inheritDoc}
     *
     * @param other value or search object to compare with the stored key
     * @return true when the other object satisfies this structural lookup contract
     */
    @Override
    public boolean equals(final Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof TermKey key)) {
            return false;
        }
        return sameValue(value, key.value);
    }

    /**
     * Compares RDF lexical identities, including native IRIs with different namespace splits.
     *
     * @param value non-null captured RDF value with stable lexical identity
     * @param other value or search object to compare with the stored key
     * @return true when both RDF lexical identities are equal
     */
    private static boolean sameValue(final Value value, final Value other) {
        if (value == other) {
            return true;
        }
        if (value instanceof IRI left && other instanceof IRI right) {
            return left.stringValue().equals(right.stringValue());
        }
        return value.equals(other);
    }
}
