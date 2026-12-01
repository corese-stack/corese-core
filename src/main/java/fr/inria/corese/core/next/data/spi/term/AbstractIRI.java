package fr.inria.corese.core.next.data.spi.term;

import fr.inria.corese.core.next.data.api.term.IRI;
import fr.inria.corese.core.next.data.api.exception.IncorrectFormatException;

import java.io.Serial;

/**
 * Base class for IRI implementations. Includes base functionality for IRI
 * handling.
 */
public abstract class AbstractIRI implements IRI, Comparable<IRI> {

    @Serial
    private static final long serialVersionUID = -1005683238501772511L;

    private final String value;
    private final String namespace;
    private final String localName;
    private transient int cachedHash;

    /**
     * Constructor for AbstractIRI.
     *
     * @param fullIRI the full IRI string
     * @throws IncorrectFormatException if the IRI format is incorrect
     */
    protected AbstractIRI(String fullIRI) {
        this(validate(fullIRI), (Void) null);
    }

    /**
     * Trusted constructor — skips IRI format validation.
     * For use only by components (e.g. parsers) that have already validated the IRI.
     *
     * @param fullIRI a pre-validated IRI string
     * @param trusted ignored marker; pass {@code null}
     */
    protected AbstractIRI(String fullIRI, Void trusted) {
        this.value = fullIRI;
        int split = IRIUtils.splitPosition(fullIRI);
        this.namespace = IRIUtils.namespaceAt(fullIRI, split);
        this.localName = IRIUtils.localNameAt(fullIRI, split);
        this.cachedHash = namespace.length() + localName.length() == fullIRI.length()
                ? computeCanonicalHash(namespace, localName)
                : computeCanonicalHash(fullIRI, split);
    }

    /**
     * Constructor for AbstractIRI with namespace and local name.
     *
     * @param namespace the namespace of the IRI
     * @param localName the local name of the IRI
     * @throws IncorrectFormatException if the IRI format is incorrect
     */
    protected AbstractIRI(String namespace, String localName) {
        this.value = validate(namespace + localName);
        this.namespace = namespace;
        this.localName = localName;
    }

    private static String validate(String iri) {
        if (!IRIUtils.isStandardIRI(iri)) {
            throw new IncorrectFormatException("IRI '" + iri + "' must be a valid IRI");
        }
        return iri;
    }

    private static int computeCanonicalHash(String namespace, String localName) {
        int hash = 31 * (31 * 7 + namespace.hashCode()) + localName.hashCode();
        return hash == 0 ? 1 : hash;
    }

    private static int computeCanonicalHash(String iri, int split) {
        // The inferred names can omit the query, which still contributes to the hash.
        return split < 0
                ? computeCanonicalHash(iri, "")
                : computeCanonicalHash(iri.substring(0, split + 1), iri.substring(split + 1));
    }

    @Override
    public String getNamespace() {
        return this.namespace;
    }

    @Override
    public String getLocalName() {
        return this.localName;
    }

    @Override
    public String stringValue() {
        // Legacy serialized IRIs only stored namespace and localName.
        return this.value != null ? this.value : (this.namespace + this.localName);
    }

    @Override
    public int compareTo(IRI o) {
        return this.stringValue().compareTo(o.stringValue());
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof IRI that)) {
            return false;
        }
        return this.stringValue().equals(that.stringValue());
    }

    @Override
    public int hashCode() {
        int h = this.cachedHash;
        if (h == 0) {
            // Always use the canonical split for consistent hashing regardless of constructor.
            String val = stringValue();
            int split = IRIUtils.splitPosition(val);
            h = computeCanonicalHash(val, split);
            this.cachedHash = h;
        }
        return h;
    }

    @Override
    public String toString() {
        return this.stringValue();
    }
}
