package org.perlonjava.frontend.analysis;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.frontend.astnode.*;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@Tag("unit")
class PureExpressionRegexStateTest {
    private static Node argumentElement() {
        return new BinaryOperatorNode("[", new OperatorNode("$", new IdentifierNode("_", 0), 0),
                new ArrayLiteralNode(List.of(new NumberNode("0", 0)), 0), 0);
    }

    @Test
    void pureArithmeticDoesNotNeedASnapshot() {
        Node expression = new BinaryOperatorNode("+", argumentElement(), new NumberNode("1", 0), 0);
        assertTrue(RegexStateSnapshotAnalysis.canSkipSnapshot(new BlockNode(List.of(expression), 0)));
    }

    @Test
    void mutationCallsAndRegexStayConservative() {
        Node assignment = new BinaryOperatorNode("=", argumentElement(), new NumberNode("1", 0), 0);
        Node call = new BinaryOperatorNode("(", new IdentifierNode("callback", 0), new ListNode(List.of(), 0), 0);
        Node match = new OperatorNode("matchRegex", new StringNode("x", 0), 0);
        assertFalse(RegexStateSnapshotAnalysis.canSkipSnapshot(new BlockNode(List.of(assignment), 0)));
        assertFalse(RegexStateSnapshotAnalysis.canSkipSnapshot(new BlockNode(List.of(call), 0)));
        assertFalse(RegexStateSnapshotAnalysis.canSkipSnapshot(new BlockNode(List.of(match), 0)));
    }
}
