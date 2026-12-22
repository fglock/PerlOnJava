package org.perlonjava.frontend.parser;

import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.astnode.NumberNode;

/** Test-only provider loaded through the parser module SPI. */
public final class ExternalServiceParserProvider implements ParserModuleProvider {
    public String moduleName() { return "ParserKeywordServiceFixture"; }

    public void apply(Parser parser, boolean enabled,
            org.perlonjava.runtime.runtimetypes.RuntimeList arguments) {
        if (enabled) {
            parser.registerKeywordPlugin("service_answer", new ParserKeywordPlugin() {
                public Node parse(Parser active, String keyword) {
                    int index = active.tokenIndex++;
                    return new NumberNode("73", index);
                }

                public Node parseExpression(Parser active, String keyword) {
                    int index = active.tokenIndex++;
                    return new NumberNode("73", index);
                }
            });
        } else {
            parser.removeKeywordPlugin("service_answer");
        }
    }
}
