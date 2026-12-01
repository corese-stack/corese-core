package fr.inria.corese.core.next.data.spi.term;

import fr.inria.corese.core.next.data.api.term.IRI;
import fr.inria.corese.core.next.data.api.exception.IncorrectFormatException;

import java.io.IOException;
import java.io.ObjectOutputStream;
import java.io.Serial;
import java.util.Objects;

/**
 * Base class for IRIs with equality based on the full string value.
 */
public abstract class AbstractIRI implements IRI, Comparable<IRI> {

    @Serial
    private static final long serialVersionUID = -1005683238501772511L;

    private final String value;
    // Publish each immutable result independently. Concurrent first reads may compute it twice.
    private volatile String namespace;
    private volatile String localName;
    private transient volatile int cachedHash;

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
        this.value = Objects.requireNonNull(fullIRI);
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

    private static int computeCanonicalHash(String iri) {
        // Hash the canonical ranges, including any query omitted by the accessors.
        int boundary = IRIUtils.splitPosition(iri) + 1;
        if (boundary == 0) {
            boundary = iri.length();
        }
        int namespaceHash = hashRange(iri, 0, boundary);
        int localNameHash = hashRange(iri, boundary, iri.length());
        int hash = 31 * (31 * 7 + namespaceHash) + localNameHash;
        return hash == 0 ? 1 : hash;
    }

    private static int hashRange(String iri, int start, int end) {
        int hash = 0;
        for (int i = start; i < end; i++) {
            hash = 31 * hash + iri.charAt(i);
        }
        return hash;
    }

    @Override
    public String getNamespace() {
        return namespace();
    }

    private String namespace() {
        String result = namespace;
        if (result == null) {
            result = IRIUtils.namespaceAt(value, IRIUtils.splitPosition(value));
            namespace = result;
        }
        return result;
    }

    @Override
    public String getLocalName() {
        return localName();
    }

    private String localName() {
        String result = localName;
        if (result == null) {
            result = IRIUtils.localNameAt(value, IRIUtils.splitPosition(value));
            localName = result;
        }
        return result;
    }

    @Serial
    private void writeObject(ObjectOutputStream output) throws IOException {
        // Older readers expect both components in the stream.
        namespace();
        localName();
        output.defaultWriteObject();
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
            h = computeCanonicalHash(stringValue());
            this.cachedHash = h;
        }
        return h;
    }

    @Override
    public String toString() {
        return this.stringValue();
    }
}
