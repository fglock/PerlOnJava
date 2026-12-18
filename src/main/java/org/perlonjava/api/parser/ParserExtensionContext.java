package org.perlonjava.api.parser;

/** Lexical registration operations available to a stable parser module provider. */
public interface ParserExtensionContext {
    /** Register a keyword in the active lexical parser scope. */
    void registerKeyword(String keyword, ParserKeywordHandler handler);

    /** Remove a keyword from the active lexical parser scope. */
    void unregisterKeyword(String keyword);
}
