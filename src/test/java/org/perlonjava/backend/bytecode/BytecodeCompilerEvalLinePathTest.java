package org.perlonjava.backend.bytecode;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.app.scriptengine.PerlLanguageProvider;
import org.perlonjava.runtime.runtimetypes.RuntimeList;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("unit")
class BytecodeCompilerEvalLinePathTest {

    @Test
    void interpreterDeparseIgnoresWindowsEvalSourceLabel() throws Exception {
        PerlLanguageProvider.resetAll();
        CompilerOptions options = new CompilerOptions();
        options.fileName = "<windows-eval-source-label>";
        options.code = "use B::Deparse;\n"
                + "my $source = <<'EVAL';\n"
                + "#line 1 \"(eval in cmp_ok) D:\\a\\PerlOnJava\\unit.t\"\n"
                + "sub { $_[0] + 1 }\n"
                + "EVAL\n"
                + "my $code = eval $source;\n"
                + "die $@ if $@;\n"
                + "my $deparsed = B::Deparse->new->coderef2text($code);\n"
                + "$deparsed =~ /\\$_\\[0\\]\\s*\\+\\s*1/ ? 42 : 0";
        options.useInterpreter = true;

        RuntimeList result = PerlLanguageProvider.executePerlCode(options, false);

        assertEquals(42, result.scalar().getInt(),
                "the interpreter should skip host-path lookup for virtual #line labels");
    }
}
