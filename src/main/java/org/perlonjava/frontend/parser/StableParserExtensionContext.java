package org.perlonjava.frontend.parser;

import org.perlonjava.api.parser.KeywordParseContext;
import org.perlonjava.api.parser.ParserExtensionContext;
import org.perlonjava.api.parser.ParserKeywordHandler;
import org.perlonjava.api.parser.ParserToken;
import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.astnode.NumberNode;
import org.perlonjava.frontend.astnode.StringNode;
import org.perlonjava.frontend.lexer.LexerToken;

/** Bridges the stable parser API to the internal mutable parser. */
final class StableParserExtensionContext implements ParserExtensionContext {
    private final Parser parser;
    private boolean active = true;

    StableParserExtensionContext(Parser parser) {
        this.parser = parser;
    }

    @Override
    public void registerKeyword(String keyword, ParserKeywordHandler handler) {
        requireActive();
        if (keyword == null || keyword.isBlank()) {
            throw new IllegalArgumentException("Parser keyword must not be blank");
        }
        if (handler == null) throw new NullPointerException("handler");
        parser.registerKeywordPlugin(keyword, new ParserKeywordPlugin() {
            @Override
            public Node parse(Parser activeParser, String parsedKeyword) {
                return invoke(activeParser, handler, parsedKeyword, false);
            }

            @Override
            public Node parseExpression(Parser activeParser, String parsedKeyword) {
                return invoke(activeParser, handler, parsedKeyword, true);
            }
        });
    }

    @Override
    public void unregisterKeyword(String keyword) {
        requireActive();
        parser.removeKeywordPlugin(keyword);
    }

    void expire() {
        active = false;
    }

    private void requireActive() {
        if (!active) {
            throw new IllegalStateException("ParserExtensionContext is only valid during provider apply");
        }
    }

    private static Node invoke(
            Parser parser, ParserKeywordHandler handler, String keyword, boolean expression) {
        StableKeywordParseContext context = new StableKeywordParseContext(parser);
        try {
            return expression
                    ? handler.parseExpression(context, keyword)
                    : handler.parseStatement(context, keyword);
        } finally {
            context.expire();
        }
    }

    private static final class StableKeywordParseContext implements KeywordParseContext {
        private final Parser parser;
        private final int originIndex;
        private boolean active = true;

        private StableKeywordParseContext(Parser parser) {
            this.parser = parser;
            this.originIndex = parser.tokenIndex;
        }

        @Override
        public ParserToken currentToken() {
            requireActive();
            return tokenAt(Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens));
        }

        @Override
        public ParserToken lookAhead(int distance) {
            requireActive();
            if (distance < 0) throw new IllegalArgumentException("Lookahead distance must be non-negative");
            int index = parser.tokenIndex;
            for (int i = 0; i <= distance; i++) {
                index = Whitespace.skipWhitespace(parser, index, parser.tokens);
                if (i < distance && index < parser.tokens.size()) index++;
            }
            return tokenAt(index);
        }

        @Override
        public ParserToken consume() {
            requireActive();
            ParserToken token = currentToken();
            if (token.kind() != ParserToken.Kind.EOF) parser.tokenIndex++;
            return token;
        }

        @Override
        public ParserToken expect(String text) {
            ParserToken token = currentToken();
            if (!text.equals(token.text())) {
                error("Expected '" + text + "', found '" + token.text() + "'");
            }
            return consume();
        }

        @Override
        public Node parseExpression() {
            requireActive();
            return parser.parseExpression(0);
        }

        @Override
        public Node numberLiteral(String value) {
            requireActive();
            return new NumberNode(value, originIndex);
        }

        @Override
        public Node stringLiteral(String value) {
            requireActive();
            return new StringNode(value, originIndex);
        }

        @Override
        public void error(String message) {
            requireActive();
            parser.throwErrorAtToken(parser.tokenIndex, message);
        }

        private ParserToken tokenAt(int index) {
            if (parser.tokens.isEmpty()) {
                return new ParserToken(ParserToken.Kind.EOF, "<EOF>", parser.sourceLineAt(index));
            }
            int safeIndex = Math.max(0, Math.min(index, parser.tokens.size() - 1));
            LexerToken token = parser.tokens.get(safeIndex);
            ParserToken.Kind kind = switch (token.type) {
                case IDENTIFIER -> ParserToken.Kind.IDENTIFIER;
                case NUMBER -> ParserToken.Kind.NUMBER;
                case STRING -> ParserToken.Kind.STRING;
                case OPERATOR -> ParserToken.Kind.OPERATOR;
                case NEWLINE -> ParserToken.Kind.NEWLINE;
                case EOF -> ParserToken.Kind.EOF;
                default -> ParserToken.Kind.OTHER;
            };
            return new ParserToken(kind, token.text, parser.sourceLineAt(safeIndex));
        }

        private void expire() {
            active = false;
        }

        private void requireActive() {
            if (!active) {
                throw new IllegalStateException("KeywordParseContext is only valid during a keyword callback");
            }
        }
    }
}
