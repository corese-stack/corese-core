package fr.inria.corese.core.next.data.api.term;

import fr.inria.corese.core.next.data.spi.term.AbstractIRI;
import fr.inria.corese.core.next.data.api.exception.IncorrectFormatException;

import java.io.Serial;

/**
 * Immutable default implementation of an RDF IRI.
 */
public final class SimpleIRI extends AbstractIRI {

    @Serial
    private static final long serialVersionUID = -2444556019914696994L;

    /**
     * Creates an IRI from its complete string representation.
     *
     * Namespace, local name and hash are computed on demand.
     *
     * @param fullIRI the full IRI string
     * @throws IncorrectFormatException if fullIRI does not form a correct IRI
     */
    public SimpleIRI(String fullIRI) {
        super(fullIRI);
    }

    /**
     * Creates an IRI from a pre-validated string, skipping format validation.
     * For use only by components (e.g. parsers) that have already validated the IRI.
     */
    public static SimpleIRI createTrusted(String fullIRI) {
        return new SimpleIRI(fullIRI, (Void) null);
    }

    private SimpleIRI(String fullIRI, Void trusted) {
        super(fullIRI, trusted);
    }

    /**
     * Creates an IRI from a namespace and a local name.
     *
     * @param namespace the namespace of the IRI
     * @param localName the local name of the IRI
     * @throws IncorrectFormatException if namespace and local name do not form a correct IRI
     */
    public SimpleIRI(String namespace, String localName) {
        super(namespace, localName);
    }
}
