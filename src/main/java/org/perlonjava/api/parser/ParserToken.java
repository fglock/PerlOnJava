package org.perlonjava.api.parser;

/** Immutable token view exposed by {@link KeywordParseContext}. */
public record ParserToken(Kind kind, String text, int line) {
    /** Stable token categories; implementation-specific lexer categories map to {@link #OTHER}. */
    public enum Kind {
        IDENTIFIER,
        NUMBER,
        STRING,
        OPERATOR,
        NEWLINE,
        EOF,
        OTHER
    }
}
