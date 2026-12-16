package org.perlonjava.frontend.parser;

import org.perlonjava.PerlRuntimeTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.app.scriptengine.PerlLanguageProvider;
import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.astnode.NumberNode;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeIO;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.io.StandardIO;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("unit")
class ExternalParserKeywordPluginContractTest extends PerlRuntimeTestBase {
    private static final String MODULE = "ParserKeywordExternalFixture";

    private PrintStream originalOut;
    private RuntimeIO originalStdout;
    private ByteArrayOutputStream capturedOut;

    @BeforeEach
    void setUp() {
        PerlLanguageProvider.resetAll();
        originalOut = System.out;
        originalStdout = RuntimeIO.getStdout();
        capturedOut = new ByteArrayOutputStream();
        PrintStream output = new PrintStream(capturedOut, true, StandardCharsets.UTF_8);
        System.setOut(output);
        RuntimeIO.setStdout(new RuntimeIO(new StandardIO(output, true)));
        GlobalVariable.getGlobalIO("main::STDOUT").setIO(RuntimeIO.getStdout());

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
        RuntimeIO.setStdout(originalStdout);
        GlobalVariable.getGlobalIO("main::STDOUT").setIO(originalStdout);
        System.setOut(originalOut);
        PerlLanguageProvider.resetAll();
    }

    @Test
    void providerRegistrationIsLexicalAndDeclinedExpressionRestoresCursor() throws Exception {
        String program = """
                BEGIN {
                    package ParserKeywordExternalFixture;
                    our $VERSION = '1.00';
                    $INC{'ParserKeywordExternalFixture.pm'} = __FILE__;
                }
                use ParserKeywordExternalFixture;
                print(answer);
                my $text = literal . 'x';
                print $text;
                no ParserKeywordExternalFixture;
                print(answer);
                """;

        for (boolean interpreter : new boolean[] {false, true}) {
            CompilerOptions options = new CompilerOptions();
            options.code = program;
            options.fileName = "external_parser_keyword_plugin.t";
            RuntimeArray.push(options.inc, new RuntimeScalar("src/main/perl/lib"));
            options.useInterpreter = interpreter;
            PerlLanguageProvider.executePerlCode(options, true);
            assertEquals("42literalxanswer", capturedOut.toString(StandardCharsets.UTF_8),
                    "plugin behavior and lexical removal on interpreter=" + interpreter);
            capturedOut.reset();
            PerlLanguageProvider.resetAll();
        }
    }

    @Test
    void serviceProviderIsDiscoveredAndRemainsLexicalAcrossEval() throws Exception {
        String program = "BEGIN { package ParserKeywordServiceFixture; our $VERSION = '1.00'; "
                + "sub import {} sub unimport {} "
                + "$INC{'ParserKeywordServiceFixture.pm'} = __FILE__; } "
                + "use ParserKeywordServiceFixture; print(service_answer); "
                + "my $value = eval q{ use ParserKeywordServiceFixture; service_answer }; "
                + "print $value; no ParserKeywordServiceFixture; print(service_answer);";
        for (boolean interpreter : new boolean[] {false, true}) {
            CompilerOptions options = new CompilerOptions();
            options.code = program;
            options.fileName = "external_parser_keyword_service.t";
            RuntimeArray.push(options.inc, new RuntimeScalar("src/main/perl/lib"));
            options.useInterpreter = interpreter;
            PerlLanguageProvider.executePerlCode(options, true);
            assertEquals("7373service_answer", capturedOut.toString(StandardCharsets.UTF_8));
            capturedOut.reset();
            PerlLanguageProvider.resetAll();
        }
    }

    @Test
    void stableServiceProviderUsesConstrainedTokenAndExpressionContext() throws Exception {
        String program = "BEGIN { package ParserKeywordStableFixture; our $VERSION = '1.00'; "
                + "sub import {} sub unimport {} "
                + "$INC{'ParserKeywordStableFixture.pm'} = __FILE__; } "
                + "use ParserKeywordStableFixture qw(stable_sum stable_answer); "
                + "print(stable_sum(2 + 3)); print(stable_answer); "
                + "my $value = eval q{ use ParserKeywordStableFixture qw(stable_sum); "
                + "stable_sum(4 + 5) }; print $value; "
                + "no ParserKeywordStableFixture; print(stable_sum);";
        for (boolean interpreter : new boolean[] {false, true}) {
            CompilerOptions options = new CompilerOptions();
            options.code = program;
            options.fileName = "stable_external_parser_keyword.t";
            RuntimeArray.push(options.inc, new RuntimeScalar("src/main/perl/lib"));
            options.useInterpreter = interpreter;
            PerlLanguageProvider.executePerlCode(options, true);
            assertEquals("5849stable_sum", capturedOut.toString(StandardCharsets.UTF_8),
                    "stable provider context and lexical lifecycle on interpreter=" + interpreter);
            capturedOut.reset();
            PerlLanguageProvider.resetAll();
        }
    }
}
