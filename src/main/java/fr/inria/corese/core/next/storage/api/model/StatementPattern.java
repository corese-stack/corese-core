package fr.inria.corese.core.next.storage.api.model;

import fr.inria.corese.core.next.data.api.model.Statement;
import fr.inria.corese.core.next.data.api.term.IRI;
import fr.inria.corese.core.next.data.api.term.Resource;
import fr.inria.corese.core.next.data.api.term.Value;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Objects;

/**
 * Pattern for matching statements in queries.
 * Subject, predicate, and object may be {@code null} wildcards. No contexts
 * means every graph; an explicit {@code null} context selects the default graph.
 */
public final class StatementPattern {

    private static final Resource[] EMPTY_CONTEXTS = new Resource[0];
    // Shared singleton array for the most common case: single default-graph sentinel (null).
    private static final Resource[] DEFAULT_CONTEXT = {null};
    private static final StatementPattern MATCH_ALL = new StatementPattern(null, null, null, EMPTY_CONTEXTS);

    private final Resource subject;
    private final IRI predicate;
    private final Value object;
    // Stored as a plain array to avoid LinkedHashSet + UnmodifiableSet allocation on every of() call.
    // getContexts() returns a defensive copy so callers cannot mutate the shared array.
    private final Resource[] contexts;

    private StatementPattern(Resource subject, IRI predicate, Value object, Resource[] contexts) {
        this.subject = subject;
        this.predicate = predicate;
        this.object = object;
        this.contexts = contexts;
    }

    /**
     * Creates a new builder.
     *
     * @return Builder instance
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Creates a pattern that matches all statements.
     *
     * @return Pattern matching everything
     */
    public static StatementPattern matchAll() {
        return MATCH_ALL;
    }

    /**
     * Creates a pattern from components.
     *
     * @param subject   Subject (null for any)
     * @param predicate Predicate (null for any)
     * @param object    Object (null for any)
     * @param contexts  contexts to match; null or empty means every graph and an
     *                  explicit null element means the default graph
     * @return Statement pattern
     */
    public static StatementPattern of(Resource subject, IRI predicate, Value object, Resource... contexts) {
        Resource[] ctxArray;
        if (contexts == null || contexts.length == 0) {
            ctxArray = EMPTY_CONTEXTS;
        } else if (contexts.length == 1) {
            ctxArray = contexts[0] == null ? DEFAULT_CONTEXT : contexts.clone();
        } else {
            // Deduplicate preserving insertion order; context arrays are tiny in practice.
            ctxArray = deduplicate(contexts);
            if (ctxArray.length == 0) {
                ctxArray = EMPTY_CONTEXTS;
            } else if (ctxArray.length == 1 && ctxArray[0] == null) {
                ctxArray = DEFAULT_CONTEXT;
            }
        }
        return new StatementPattern(subject, predicate, object, ctxArray);
    }

    /** Deduplicates a context array preserving insertion order. O(n²) but n is tiny. */
    private static Resource[] deduplicate(Resource[] contexts) {
        Resource[] temp = new Resource[contexts.length];
        int count = 0;
        outer:
        for (Resource r : contexts) {
            for (int i = 0; i < count; i++) {
                if (Objects.equals(temp[i], r)) continue outer;
            }
            temp[count++] = r;
        }
        return count == contexts.length ? contexts.clone() : Arrays.copyOf(temp, count);
    }

    /**
     * Creates an exact pattern matching the given statement in its designated context.
     *
     * <p>If the statement specifies a non-null context, the pattern restricts matching
     * strictly to that named graph. If the statement has a {@code null} context (default graph),
     * the pattern selects the default graph specifically via {@code new Resource[] { null }}.</p>
     *
     * @param statement statement to match (must not be {@code null})
     * @return exact statement pattern
     * @throws NullPointerException if {@code statement} is {@code null}
     */
    public static StatementPattern of(Statement statement) {
        Objects.requireNonNull(statement, "statement");
        Resource context = statement.getContext();
        return of(statement.getSubject(), statement.getPredicate(), statement.getObject(), context);
    }

    /**
     * Gets the subject pattern.
     *
     * @return Subject or null for wildcard
     */
    public Resource getSubject() {
        return subject;
    }

    /**
     * Gets the predicate pattern.
     *
     * @return Predicate or null for wildcard
     */
    public IRI getPredicate() {
        return predicate;
    }

    /**
     * Gets the object pattern.
     *
     * @return Object or null for wildcard
     */
    public Value getObject() {
        return object;
    }

    /**
     * Gets the contexts pattern.
     *
     * @return contexts in insertion order (empty for every graph); never the internal array
     */
    public Resource[] getContexts() {
        // Empty array is immutable by nature; for all other cases return a copy
        // so callers cannot mutate internal state.
        return contexts.length == 0 ? contexts : contexts.clone();
    }

    /**
     * Checks if subject is a wildcard.
     *
     * @return true if subject is null
     */
    public boolean isSubjectWildcard() {
        return subject == null;
    }

    /**
     * Checks if predicate is a wildcard.
     *
     * @return true if predicate is null
     */
    public boolean isPredicateWildcard() {
        return predicate == null;
    }

    /**
     * Checks if object is a wildcard.
     *
     * @return true if object is null
     */
    public boolean isObjectWildcard() {
        return object == null;
    }

    /**
     * Checks if contexts is a wildcard.
     *
     * @return true if contexts is empty
     */
    public boolean isContextWildcard() {
        return contexts.length == 0;
    }

    /**
     * Returns the number of explicit contexts in this pattern.
     * Zero means every context (wildcard); one or more means specific graphs.
     *
     * @return context count
     */
    public int getContextCount() {
        return contexts.length;
    }

    /**
     * Returns {@code true} when this pattern targets exactly the default graph
     * (i.e. the contexts array is the singleton {@code {null}} sentinel).
     * Does not allocate; uses an identity check on the shared constant.
     *
     * @return true iff this pattern selects only the default (null-context) graph
     */
    public boolean isDefaultGraphOnly() {
        return contexts == DEFAULT_CONTEXT;
    }

    /**
     * Checks if this pattern matches all statements.
     *
     * @return true if all components are wildcards
     */
    public boolean matchesAll() {
        return isSubjectWildcard()
                && isPredicateWildcard()
                && isObjectWildcard()
                && isContextWildcard();
    }

    @Override
    public String toString() {
        return "StatementPattern{" +
                "subject=" + subject +
                ", predicate=" + predicate +
                ", object=" + object +
                ", contexts=" + contexts +
                '}';
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        StatementPattern that = (StatementPattern) o;
        return Objects.equals(subject, that.subject) &&
                Objects.equals(predicate, that.predicate) &&
                Objects.equals(object, that.object) &&
                contextsEqual(contexts, that.contexts);
    }

    /**
     * Order-independent equality for context arrays.
     * Contexts are a set constraint: {A,B} and {B,A} select the same graphs.
     * For 0-1 elements (the common case) no allocation is needed.
     */
    private static boolean contextsEqual(Resource[] a, Resource[] b) {
        if (a == b) return true;
        if (a.length != b.length) return false;
        if (a.length == 0) return true;
        if (a.length == 1) return Objects.equals(a[0], b[0]);
        // Multi-element: set-based comparison (order does not matter)
        return new HashSet<>(Arrays.asList(a)).equals(new HashSet<>(Arrays.asList(b)));
    }

    @Override
    public int hashCode() {
        // Context hash must be order-independent to be consistent with equals().
        // For 0-1 elements avoid HashSet allocation.
        int ctxHash;
        if (contexts.length == 0) {
            ctxHash = 0;
        } else if (contexts.length == 1) {
            ctxHash = Objects.hashCode(contexts[0]);
        } else {
            ctxHash = new HashSet<>(Arrays.asList(contexts)).hashCode();
        }
        return Objects.hash(subject, predicate, object, ctxHash);
    }

    /**
     * Builder for StatementPattern.
     */
    public static final class Builder {
        private Resource subject;
        private IRI predicate;
        private Value object;
        private Resource[] contexts;

        private Builder() {
        }

        /**
         * Sets the subject pattern.
         *
         * @param subject Subject (null for wildcard)
         * @return this builder
         */
        public Builder subject(Resource subject) {
            this.subject = subject;
            return this;
        }

        /**
         * Sets the predicate pattern.
         *
         * @param predicate Predicate (null for wildcard)
         * @return this builder
         */
        public Builder predicate(IRI predicate) {
            this.predicate = predicate;
            return this;
        }

        /**
         * Sets the object pattern.
         *
         * @param object Object (null for wildcard)
         * @return this builder
         */
        public Builder object(Value object) {
            this.object = object;
            return this;
        }

        /**
         * Sets the contexts pattern.
         *
         * @param contexts contexts to match; null or empty means every graph and
         *                 an explicit null element means the default graph
         * @return this builder
         */
        public Builder contexts(Resource... contexts) {
            this.contexts = contexts;
            return this;
        }

        /**
         * Builds the pattern.
         *
         * @return StatementPattern instance
         */
        public StatementPattern build() {
            return StatementPattern.of(subject, predicate, object, contexts);
        }
    }
}
