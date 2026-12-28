package org.perlonjava;

import org.junit.jupiter.api.Test;
import org.perlonjava.backend.bytecode.InterpretedCode;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.runtime.runtimetypes.ErrorMessageUtil;
import org.perlonjava.runtime.runtimetypes.PerlRuntime;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InterpretedDeparseSourceWorkTest {
    private static final String SOURCE_NAME = "(deparse source work test)";
    private static final LexerToken NEWLINE = new LexerToken(LexerTokenType.NEWLINE, "\n");
    private static final LexerToken EOF = new LexerToken(LexerTokenType.EOF, "");

    @Test
    void mutableSourceRemainsReadableAndCompletedSourceIsScannedOnce() {
        try (PerlRuntime runtime = new PerlRuntime(); PerlRuntime.Binding ignored = runtime.bind()) {
            CountingTokens tokens = new CountingTokens(text("first"), NEWLINE, NEWLINE,
                    text("before"), NEWLINE, EOF);
            ErrorMessageUtil source = new ErrorMessageUtil(SOURCE_NAME, tokens);
            assertEquals("first\n\nbefore", snapshot(source));
            tokens.set(3, text("after"));
            assertEquals("first\n\nafter", snapshot(source));

            source.markDeparseTokensStable();
            tokens.reads = 0;
            for (int i = 0; i < 64; i++) {
                assertEquals("first\n\nafter", snapshot(source));
            }
            assertTrue(tokens.reads <= tokens.size(),
                    () -> "completed source inspected " + tokens.reads + " tokens");

            CountingTokens replacement = new CountingTokens(text("replacement"), NEWLINE, EOF);
            source.updateTokens(replacement);
            assertEquals("replacement", snapshot(source));
            replacement.set(0, text("changed replacement"));
            assertEquals("changed replacement", snapshot(source));

            source.markDeparseTokensStable();
            replacement.reads = 0;
            assertEquals("changed replacement", snapshot(source));
            assertEquals("changed replacement", snapshot(source));
            assertTrue(replacement.reads <= replacement.size(),
                    () -> "replacement source inspected " + replacement.reads + " tokens");
        }
    }

    @Test
    void completedSourceReusesAnOverLimitResult() {
        try (PerlRuntime runtime = new PerlRuntime(); PerlRuntime.Binding ignored = runtime.bind()) {
            CountingTokens tokens = new CountingTokens(text("x".repeat(65537)), EOF);
            ErrorMessageUtil source = new ErrorMessageUtil(SOURCE_NAME, tokens);
            source.markDeparseTokensStable();
            for (int i = 0; i < 64; i++) {
                assertNull(snapshot(source));
            }
            assertTrue(tokens.reads <= 1,
                    () -> "over-limit source inspected " + tokens.reads + " tokens");
        }
    }

    private static String snapshot(ErrorMessageUtil source) {
        return new InterpretedCode(new int[0], new Object[0], new String[0], 0,
                null, SOURCE_NAME, 1, new TreeMap<>(), null, source, 0, 0,
                new BitSet()).deparseSourceText;
    }

    private static LexerToken text(String value) {
        return new LexerToken(LexerTokenType.IDENTIFIER, value);
    }

    private static final class CountingTokens extends AbstractList<LexerToken> {
        private final List<LexerToken> tokens;
        private int reads;

        CountingTokens(LexerToken... tokens) {
            this.tokens = new ArrayList<>(List.of(tokens));
        }

        @Override
        public LexerToken get(int index) {
            reads++;
            return tokens.get(index);
        }

        @Override
        public int size() {
            return tokens.size();
        }

        @Override
        public LexerToken set(int index, LexerToken token) {
            return tokens.set(index, token);
        }
    }
}
