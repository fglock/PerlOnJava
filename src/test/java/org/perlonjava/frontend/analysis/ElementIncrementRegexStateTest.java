package org.perlonjava.frontend.analysis;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.frontend.astnode.*;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@Tag("unit")
class ElementIncrementRegexStateTest {
    private static Node argumentElement() {
        return new BinaryOperatorNode("[", new OperatorNode("$", new IdentifierNode("_", 0), 0),
                new ArrayLiteralNode(List.of(new NumberNode("0", 0)), 0), 0);
    }

    private static Node hashField(String key) {
        return new BinaryOperatorNode("->", argumentElement(),
                new HashLiteralNode(List.of(new StringNode(key, 0)), 0), 0);
    }

    private static boolean canSkip(Node... statements) {
        return RegexStateSnapshotAnalysis.canSkipSnapshot(new BlockNode(List.of(statements), 0));
    }

    @Test
    void hashElementIncrementsDoNotNeedASnapshot() {
        Node sum = new BinaryOperatorNode("+", hashField("x"), hashField("y"), 0);
        assertTrue(canSkip(new OperatorNode("++postfix", hashField("x"), 0),
                new OperatorNode("--", hashField("y"), 0), sum));
    }

    @Test
    void incrementOfACallOrMatchResultStaysConservative() {
        Node methodCall = new BinaryOperatorNode("->", argumentElement(),
                new BinaryOperatorNode("(", new IdentifierNode("next", 0),
                        new ListNode(List.of(), 0), 0), 0);
        Node codeCall = new BinaryOperatorNode("->", argumentElement(), new ListNode(List.of(), 0), 0);
        Node matchKey = new BinaryOperatorNode("->", argumentElement(),
                new HashLiteralNode(List.of(new OperatorNode("matchRegex", new StringNode("x", 0), 0)), 0), 0);
        assertFalse(canSkip(new OperatorNode("++postfix", methodCall, 0)));
        assertFalse(canSkip(new OperatorNode("++", codeCall, 0)));
        assertFalse(canSkip(new OperatorNode("++", matchKey, 0)));
    }
}
