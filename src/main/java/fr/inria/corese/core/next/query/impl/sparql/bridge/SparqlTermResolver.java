package fr.inria.corese.core.next.query.impl.sparql.bridge;

import fr.inria.corese.core.next.query.impl.engine.pattern.PlanCopy;
import fr.inria.corese.core.next.query.impl.engine.pattern.PlanCopyable;

import fr.inria.corese.core.next.common.text.RdfText;
import fr.inria.corese.core.next.data.api.vocabulary.RDF;
import fr.inria.corese.core.next.data.impl.namespace.PrefixHandler;
import fr.inria.corese.core.next.data.spi.io.IOConstants;
import fr.inria.corese.core.next.data.spi.term.IRIUtils;
import fr.inria.corese.core.next.query.impl.engine.model.Node;
import fr.inria.corese.core.next.query.impl.engine.model.NodeImpl;
import fr.inria.corese.core.next.query.impl.sparql.ast.IriAst;
import fr.inria.corese.core.next.query.impl.sparql.ast.LiteralAst;
import fr.inria.corese.core.next.query.impl.sparql.ast.PrefixDeclarationAst;
import fr.inria.corese.core.next.query.impl.sparql.ast.QueryPrologueAst;
import fr.inria.corese.core.next.query.impl.sparql.ast.TermAst;
import fr.inria.corese.core.next.query.impl.sparql.ast.VarAst;

import fr.inria.corese.core.next.query.impl.sparql.parser.SparqlIriEscapes;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;

/** Resolves SPARQL terms against one immutable query-prologue snapshot. */
public final class SparqlTermResolver implements PlanCopyable<SparqlTermResolver> {

    private final PrefixHandler prefixes;
    private final String baseIri;
    private final Map<String, Node> variables = new HashMap<>();
    /**
     * Per-query cache for constant (non-variable) AST nodes: IRI and literal terms
     * that appear in FILTER expressions are compiled to the same AST object instances
     * on each query execution. Caching their resolved Nodes here avoids redundant
     * NodeImpl.forLiteral / NodeImpl.forIRI allocations per filter evaluation
     * (e.g. the integer constants 100 and 3 in a BSBM Q03 FILTER would otherwise
     * produce a new Node on each of the ~8000 offer rows checked).
     */
    private final IdentityHashMap<TermAst, Node> constants = new IdentityHashMap<>();

    public SparqlTermResolver(QueryPrologueAst prologue) {
        QueryPrologueAst effectivePrologue = prologue == null ? QueryPrologueAst.empty() : prologue;
        this.prefixes = new PrefixHandler(true);
        for (PrefixDeclarationAst declaration : effectivePrologue.prefixDeclarations()) {
            prefixes.setPrefix(normalizePrefix(declaration.prefix()),
                    RdfText.stripAngleBrackets(declaration.namespace().raw()));
        }
        this.baseIri = effectivePrologue.baseIri().raw();
    }

    private SparqlTermResolver(SparqlTermResolver original, PlanCopy copies) {
        // Prefixes are private, fully initialized in the public constructor and never mutated afterward.
        prefixes = original.prefixes;
        baseIri = original.baseIri;
        original.variables.forEach((name, node) -> variables.put(name, copies.copy(node)));
        // Constants are immutable query-level terms; their Nodes are shared across plan copies.
        constants.putAll(original.constants);
    }

    /** Copies variable-node interning without re-resolving constants or prologues. */
    @Override
    public SparqlTermResolver copyPlan(PlanCopy copies) {
        SparqlTermResolver target = new SparqlTermResolver(this, copies);
        copies.remember(this, target);
        return target;
    }

    public String resolveIri(String raw) {
        if (raw == null) {
            return null;
        }
        if (raw.startsWith("<") && raw.endsWith(">")) {
            return resolveRelativeIri(SparqlIriEscapes.decode(RdfText.stripAngleBrackets(raw)));
        }
        if (raw.startsWith(IOConstants.BLANK_NODE_PREFIX)) {
            return raw;
        }
        if (raw.equals("a")) {
            return RDF.type.getIRI().stringValue();
        }
        if (raw.contains("://") && IRIUtils.isAbsoluteIRI(raw)) {
            return raw;
        }
        return resolvePrefixedIri(raw);
    }

    public Node toNode(TermAst term) {
        return switch (term) {
            case VarAst(String name) -> variables.computeIfAbsent(name, NodeImpl::forVariable);
            case IriAst(String raw) when raw.startsWith(IOConstants.BLANK_NODE_PREFIX) ->
                    NodeImpl.forBlank(raw.substring(IOConstants.BLANK_NODE_PREFIX.length()));
            case IriAst(String raw) -> constants.computeIfAbsent(term, k -> NodeImpl.forIRI(resolveIri(raw)));
            case LiteralAst(String lexical, String lang, String datatype) -> constants.computeIfAbsent(
                    term, k -> NodeImpl.forLiteral(unquoteLexical(lexical), normalizeDatatypeIri(datatype), lang));
            default -> throw new IllegalArgumentException(
                    "A query term must be a variable, IRI or literal, got: "
                            + term.getClass().getSimpleName());
        };
    }

    /**
     * Resolves a graph-pattern term. SPARQL blank-node labels in a basic graph
     * pattern are existential variables, unlike blank nodes used as RDF values
     * (for example in a CONSTRUCT template or a VALUES row).
     */
    public Node toPatternNode(TermAst term) {
        if (term instanceof IriAst(String raw) && raw.startsWith(IOConstants.BLANK_NODE_PREFIX)) {
            return variables.computeIfAbsent(raw, NodeImpl::forBlankVariable);
        }
        return toNode(term);
    }

    public String normalizeDatatypeIri(String datatype) {
        if (datatype == null || datatype.isEmpty()) {
            return null;
        }
        if (datatype.startsWith("<") && datatype.endsWith(">")) {
            return resolveRelativeIri(SparqlIriEscapes.decode(RdfText.stripAngleBrackets(datatype)));
        }
        if (datatype.contains("://")
                || (IRIUtils.isAbsoluteIRI(datatype) && !prefixes.hasPrefix(prefix(datatype)))) {
            return datatype;
        }
        return resolvePrefixedIri(datatype);
    }

    public String unquoteLexical(String lexical) {
        if (lexical == null || lexical.length() < 2) {
            return lexical;
        }
        String unquotedTriple = stripTripleQuotes(lexical);
        return processSparqlEscapes(Objects.requireNonNullElseGet(unquotedTriple, () -> stripSingleQuotes(lexical)));
    }

    static String processSparqlEscapes(String s) {
        if (s.indexOf('\\') < 0) {
            return s;
        }
        StringBuilder sb = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            if (s.charAt(i) == '\\' && i + 1 < s.length()) {
                i++;
                switch (s.charAt(i)) {
                    case 't' -> sb.append('\t');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case '"' -> sb.append('"');
                    case '\'' -> sb.append('\'');
                    case '\\' -> sb.append('\\');
                    default -> { sb.append('\\'); sb.append(s.charAt(i)); }
                }
            } else {
                sb.append(s.charAt(i));
            }
            i++;
        }
        return sb.toString();
    }

    private static String stripTripleQuotes(String lexical) {
        if (lexical.length() >= 6) {
            if (lexical.startsWith("\"\"\"") && lexical.endsWith("\"\"\"")) {
                return lexical.substring(3, lexical.length() - 3);
            }
            if (lexical.startsWith("'''") && lexical.endsWith("'''")) {
                return lexical.substring(3, lexical.length() - 3);
            }
        }
        return null;
    }

    private static String stripSingleQuotes(String lexical) {
        char quote = lexical.charAt(0);
        if (quote != '"' && quote != '\'') {
            return lexical;
        }
        int endIdx = lexical.endsWith(String.valueOf(quote))
                ? lexical.length() - 1
                : lexical.lastIndexOf(quote);
        if (endIdx > 0) {
            return lexical.substring(1, endIdx);
        }
        return lexical;
    }

    private String resolvePrefixedIri(String raw) {
        int colon = raw.indexOf(':');
        if (colon < 0) {
            return raw;
        }
        String namespace = prefixes.getNamespace(raw.substring(0, colon));
        return namespace == null ? raw : namespace + SparqlIriEscapes.decode(raw.substring(colon + 1));
    }

    String resolveRelativeIri(String iri) {
        if (IRIUtils.isAbsoluteIRI(baseIri) && !IRIUtils.isAbsoluteIRI(iri)) {
            return IRIUtils.resolveIRIAgainstBase(baseIri, iri);
        }
        return iri;
    }

    private static String normalizePrefix(String prefix) {
        return prefix != null && prefix.endsWith(":")
                ? prefix.substring(0, prefix.length() - 1)
                : prefix;
    }

    private static String prefix(String iri) {
        int colon = iri.indexOf(':');
        return colon < 0 ? iri : iri.substring(0, colon);
    }

}
