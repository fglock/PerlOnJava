package org.perlonjava.frontend.parser;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.app.scriptengine.PerlLanguageProvider;
import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.astnode.NumberNode;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("unit")
class ExternalParserKeywordPluginContractTest {
    private static final String MODULE = "ParserKeywordExternalFixture";

    private PrintStream originalOut;
    private ByteArrayOutputStream capturedOut;

    @BeforeEach
    void setUp() {
        PerlLanguageProvider.resetAll();
        originalOut = System.out;
        capturedOut = new ByteArrayOutputStream();
        System.setOut(new PrintStream(capturedOut, true, StandardCharsets.UTF_8));

        ParserExtensionRegistry.registerModuleProvider(MODULE, (parser, enabled, arguments) -> {
            if (enabled) {
                parser.registerKeywordPlugin("answer", new ParserKeywordPlugin() {
                    @Override
                    public Node parse(Parser activeParser, String keyword) {
                        activeParser.tokenIndex++;
                        return new NumberNode("42", activeParser.tokenIndex - 1);
                    }

                    @Override
                    public Node parseExpression(Parser activeParser, String keyword) {
                        activeParser.tokenIndex++;
                        return new NumberNode("42", activeParser.tokenIndex - 1);
                    }
                });
                parser.registerKeywordPlugin("literal", new ParserKeywordPlugin() {
                    @Override
                    public Node parse(Parser activeParser, String keyword) {
                        activeParser.tokenIndex++;
                        return new NumberNode("0", activeParser.tokenIndex - 1);
                    }

                    @Override
                    public Node parseExpression(Parser activeParser, String keyword) {
                        // Decline after changing the cursor. The parser must
                        // restore it before ordinary identifier parsing.
                        activeParser.tokenIndex += 3;
                        return null;
                    }
                });
            } else {
                parser.removeKeywordPlugin("answer");
                parser.removeKeywordPlugin("literal");
            }
        });
    }

    @AfterEach
    void tearDown() {
        System.setOut(originalOut);
        PerlLanguageProvider.resetAll();
    }

    @Test
    void providerRegistrationIsLexicalAndDeclinedExpressionRestoresCursor() throws Exception {
        CompilerOptions options = new CompilerOptions();
        options.code = """
                BEGIN {
                    package ParserKeywordExternalFixture;
                    our $VERSION = '1.00';
                    $INC{'ParserKeywordExternalFixture.pm'} = __FILE__;
                }
                use ParserKeywordExternalFixture;
                print answer;
                my $text = literal . 'x';
                print $text;
                no ParserKeywordExternalFixture;
                print answer;
                """;
        options.fileName = "external_parser_keyword_plugin.t";
        RuntimeArray.push(options.inc, new RuntimeScalar("src/main/perl/lib"));

        for (boolean interpreter : new boolean[] {false, true}) {
            options.useInterpreter = interpreter;
            PerlLanguageProvider.executePerlCode(options, true);
            assertEquals("42answerxanswer", capturedOut.toString(StandardCharsets.UTF_8),
                    "plugin behavior and lexical removal on interpreter=" + interpreter);
            capturedOut.reset();
            PerlLanguageProvider.resetAll();
        }
    }
}
