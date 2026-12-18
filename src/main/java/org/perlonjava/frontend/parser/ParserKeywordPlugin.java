package org.perlonjava.frontend.parser;

import org.perlonjava.frontend.astnode.Node;

/**
 * Parses a registered lexical keyword at a statement boundary.
 *
 * <p>Callbacks receive the live parser with its cursor at the keyword. A
 * statement callback must consume the complete construct it recognizes and
 * return a node. An expression callback may return {@code null} to decline
 * the keyword; in that case the parser restores the cursor to immediately
 * after the keyword before applying ordinary identifier parsing. A callback
 * that throws a parse error aborts the current compilation.</p>
 */
@FunctionalInterface
public interface ParserKeywordPlugin {
    /** Parse a keyword in statement position. */
    Node parse(Parser parser, String keyword);

    /**
     * Parse a keyword in expression position, or return {@code null} when the
     * keyword is not an expression in this context. Cursor changes made by a
     * callback that returns {@code null} are discarded.
     */
    default Node parseExpression(Parser parser, String keyword) {
        return null;
    }
}
