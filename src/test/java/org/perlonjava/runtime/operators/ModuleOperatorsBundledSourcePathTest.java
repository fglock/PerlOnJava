package org.perlonjava.runtime.operators;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.app.scriptengine.PerlLanguageProvider;
import org.perlonjava.runtime.runtimetypes.RuntimeList;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("unit")
class ModuleOperatorsBundledSourcePathTest {

    @Test
    void compileTimeRequireOfBundledPragmasWorksOnBothBackends() throws Exception {
        for (boolean interpreter : new boolean[]{false, true}) {
            PerlLanguageProvider.resetAll();
            CompilerOptions options = new CompilerOptions();
            options.fileName = "<bundled-require-source-path-test>";
            options.code = "BEGIN { require strict; require warnings; } 42";
            options.useInterpreter = interpreter;

            RuntimeList result = PerlLanguageProvider.executePerlCode(options, false);

            assertEquals(42, result.scalar().getInt(),
                    "bundled pragma requires must not treat a virtual source label as a path "
                            + "(interpreter=" + interpreter + ")");
        }
    }
}
