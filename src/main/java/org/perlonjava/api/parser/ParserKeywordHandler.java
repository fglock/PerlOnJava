package org.perlonjava.api.parser;

import org.perlonjava.frontend.astnode.Node;

/** Parses one registered keyword using the constrained parser context. */
public interface ParserKeywordHandler {
    /** Parse the keyword at a statement boundary. */
    Node parseStatement(KeywordParseContext context, String keyword);

    /** Parse the keyword in expression position, or return {@code null} to decline it. */
    default Node parseExpression(KeywordParseContext context, String keyword) {
        return null;
    }
}
