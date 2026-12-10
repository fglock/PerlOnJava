package org.perlonjava.frontend.analysis;

import org.perlonjava.frontend.astnode.*;

/**
 * Decides, for a block that localizes values, whether its lexicals are released before
 * the localized values are restored. Both backends use this so their cleanup order
 * stays identical.
 */
public final class LocalScopeOrder {
    private LocalScopeOrder() {
    }

    /**
     * Perl unwinds its save stack in reverse order: when the first top-level `local`
     * precedes every top-level `my`, lexicals are released while the localized values
     * are still in effect, unless the last statement leaves a temporary that outlives
     * the lexicals.
     */
    public static boolean releaseLexicalsBeforeLocals(AbstractNode node) {
        return localPrecedesLexicals(node) && !lastStatementMayHoldTemporaries(node);
    }

    private static boolean isDeclaration(Node statement, String operator) {
        if (statement instanceof BinaryOperatorNode assign && assign.operator.equals("=")) {
            statement = assign.left;
        }
        return statement instanceof OperatorNode op && op.operator.equals(operator);
    }

    /** True when the block's first top-level `local` precedes every top-level `my`. */
    private static boolean localPrecedesLexicals(AbstractNode node) {
        if (!(node instanceof BlockNode block)) return false;
        for (Node element : block.elements) {
            if (isDeclaration(element, "local")) return true;
            if (isDeclaration(element, "my")) return false;
        }
        return false;
    }

    /**
     * True when the block's last statement can leave a call result pending. Perl frees
     * such a temporary only after the block's `local` values are restored, and this
     * runtime does not count it as an owner, so the lexicals it keeps alive must be
     * released after the restoration as well. A statement that is itself a call in void
     * context discards its result and holds nothing.
     */
    private static boolean lastStatementMayHoldTemporaries(AbstractNode node) {
        if (!(node instanceof BlockNode block)) return false;
        Node last = null;
        for (int i = block.elements.size() - 1; i >= 0; i--) {
            Node element = block.elements.get(i);
            if (element != null && !(element instanceof CompilerFlagNode)) {
                last = element;
                break;
            }
        }
        if (last == null || last instanceof NumberNode || last instanceof StringNode
                || last instanceof LabelNode) {
            return false;
        }
        CleanupNeededVisitor calls = new CleanupNeededVisitor();
        if (last instanceof BinaryOperatorNode call
                && (call.operator.equals("(") || call.operator.equals("->"))) {
            if (call.left != null) call.left.accept(calls);
            if (call.right != null) call.right.accept(calls);
        } else {
            last.accept(calls);
        }
        return calls.needsCleanup();
    }

}
