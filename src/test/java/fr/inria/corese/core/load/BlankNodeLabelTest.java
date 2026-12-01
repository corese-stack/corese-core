package fr.inria.corese.core.load;

import fr.inria.corese.core.Graph;
import fr.inria.corese.core.api.Loader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Regression tests for blank node label parsing (issue #656).
 * <p>
 * The JavaCC-based Turtle/N-Triples parser previously rejected blank node
 * labels whose continuation starts with a digit, e.g. {@code _:12}.
 * The first character was accepted (digit or PN_CHARS_U), but subsequent
 * digits were not: the BLANKNAME production required PN_CHARS_U (letter or
 * underscore) as the start of each internal segment, so {@code _:12} was
 * lexed as token {@code _:1} followed by stray {@code 2.}, causing a parse
 * error. The fix changes the continuation to use NCCHAR (PN_CHARS), which
 * includes digits.
 */
class BlankNodeLabelTest {

    @Test
    @DisplayName("#656 - blank node label with 2+ digits is accepted in N-Triples")
    void blankNodeLabelMultipleDigitsNT() throws LoadException {
        // _:12. must be parsed as label "12" with "." as statement terminator
        String input = "<x:s> <x:p> _:12.";
        Graph graph = Graph.create();
        Load loader = Load.create(graph);
        loader.loadString(input, Loader.format.NT_FORMAT);
        assertEquals(1, graph.size());
    }

    @Test
    @DisplayName("#656 - blank node label can continue with digits after a letter in N-Triples")
    void blankNodeLabelMixedCharactersNT() throws LoadException {
        String input = "<x:s> <x:p> _:b12.";
        Graph graph = Graph.create();
        Load loader = Load.create(graph);
        loader.loadString(input, Loader.format.NT_FORMAT);
        assertEquals(1, graph.size());
    }

    @Test
    @DisplayName("#656 - blank node label with 2+ digits is accepted in Turtle (space before dot)")
    void blankNodeLabelMultipleDigitsTurtle() throws LoadException {
        String input = "<x:s> <x:p> _:12 .";
        Graph graph = Graph.create();
        Load loader = Load.create(graph);
        loader.loadString(input, Loader.format.TURTLE_FORMAT);
        assertEquals(1, graph.size());
    }

    @Test
    @DisplayName("#656 - blank node label with 2+ digits accepted in Turtle (dot as terminator, no space)")
    void blankNodeLabelMultipleDigitsTurtleDotTerminator() throws LoadException {
        // Exact case from the issue: _:12. where dot is the statement terminator
        String input = "<x:s> <x:p> _:12.";
        Graph graph = Graph.create();
        Load loader = Load.create(graph);
        loader.loadString(input, Loader.format.TURTLE_FORMAT);
        assertEquals(1, graph.size());
    }

    @Test
    @DisplayName("#656 - blank node label with only digits, no trailing dot")
    void blankNodeLabelOnlyDigits() throws LoadException {
        String input = "<x:s> <x:p> _:12 .";
        Graph graph = Graph.create();
        Load loader = Load.create(graph);
        loader.loadString(input, Loader.format.NT_FORMAT);
        assertEquals(1, graph.size());
    }

    @Test
    @DisplayName("#656 - single-digit blank node label still works")
    void blankNodeLabelSingleDigit() throws LoadException {
        // Regression guard: _:1. must still work
        String input = "<x:s> <x:p> _:1.";
        Graph graph = Graph.create();
        Load loader = Load.create(graph);
        loader.loadString(input, Loader.format.NT_FORMAT);
        assertEquals(1, graph.size());
    }
}
