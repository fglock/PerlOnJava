package org.perlonjava.api.parser;

import org.perlonjava.frontend.astnode.Node;

/**
 * Token and expression operations exposed to a registered keyword handler.
 *
 * <p>The context is valid only for the duration of one callback. Token
 * lookahead and consumption skip Perl whitespace consistently with the core
 * parser. Returning {@code null} from an expression callback declines the
 * keyword; the parser restores its cursor before ordinary identifier parsing.</p>
 */
public interface KeywordParseContext {
    /** Current non-whitespace token. */
    ParserToken currentToken();

    /** Return the token {@code distance} non-whitespace tokens ahead; zero means current. */
    ParserToken lookAhead(int distance);

    /** Consume and return the current non-whitespace token. */
    ParserToken consume();

    /** Consume the current token if its text matches, otherwise report a source-located error. */
    ParserToken expect(String text);

    /** Parse a normal Perl expression at the current cursor. */
    Node parseExpression();

    /** Build a numeric literal at the keyword's source location. */
    Node numberLiteral(String value);

    /** Build a string literal at the keyword's source location. */
    Node stringLiteral(String value);

    /** Throw a parser diagnostic at the current token. */
    void error(String message);
}
