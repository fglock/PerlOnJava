package org.perlonjava.frontend.parser;

import org.perlonjava.api.parser.KeywordParseContext;
import org.perlonjava.api.parser.ParserExtensionContext;
import org.perlonjava.api.parser.ParserKeywordHandler;

import java.util.List;

/** Test provider for the stable parser extension API. */
public final class StableExternalParserProvider
        implements org.perlonjava.api.parser.ParserModuleProvider {
    private static final String MODULE = "ParserKeywordStableFixture";

    @Override
    public String moduleName() {
        return MODULE;
    }

    @Override
    public void apply(ParserExtensionContext context, boolean enabled, List<String> arguments) {
        boolean all = arguments.isEmpty();
        if (enabled) {
            if (all || arguments.contains("stable_answer")) {
                context.registerKeyword("stable_answer", new ParserKeywordHandler() {
                    @Override
                    public org.perlonjava.frontend.astnode.Node parseStatement(
                            KeywordParseContext parseContext, String keyword) {
                        parseContext.consume();
                        return parseContext.numberLiteral("84");
                    }

                    @Override
                    public org.perlonjava.frontend.astnode.Node parseExpression(
                            KeywordParseContext parseContext, String keyword) {
                        parseContext.consume();
                        return parseContext.numberLiteral("84");
                    }
                });
            }
            if (all || arguments.contains("stable_sum")) {
                context.registerKeyword("stable_sum", new ParserKeywordHandler() {
                    @Override
                    public org.perlonjava.frontend.astnode.Node parseStatement(
                            KeywordParseContext parseContext, String keyword) {
                        return parseSum(parseContext);
                    }

                    @Override
                    public org.perlonjava.frontend.astnode.Node parseExpression(
                            KeywordParseContext parseContext, String keyword) {
                        return parseSum(parseContext);
                    }
                });
            }
        } else {
            context.unregisterKeyword("stable_answer");
            context.unregisterKeyword("stable_sum");
        }
    }

    private static org.perlonjava.frontend.astnode.Node parseSum(KeywordParseContext context) {
        context.consume();
        context.expect("(");
        var expression = context.parseExpression();
        context.expect(")");
        return expression;
    }
}
