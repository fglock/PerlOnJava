package org.perlonjava.runtime.io;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.PerlRuntimeTestBase;
import org.perlonjava.app.cli.ArgumentParser;
import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.app.scriptengine.PerlLanguageProvider;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.RuntimeIO;

@Tag("unit")
class RuntimeIOBufferingOrderTest extends PerlRuntimeTestBase {
    private RuntimeIO originalStdout;
    private RuntimeIO originalStderr;

    @BeforeEach
    void rememberStandardHandles() {
        originalStdout = RuntimeIO.getStdout();
        originalStderr = RuntimeIO.getStderr();
    }

    @AfterEach
    void restoreStandardHandles() {
        RuntimeIO.setStdout(originalStdout);
        RuntimeIO.setStderr(originalStderr);
        GlobalVariable.getGlobalIO("main::STDOUT").setIO(originalStdout);
        GlobalVariable.getGlobalIO("main::STDERR").setIO(originalStderr);
        PerlLanguageProvider.resetAll();
    }

    @Test
    void perlPrintKeepsStdoutBufferedWhenStderrSharesTheStream() throws Exception {
        String source = "sub writer { print STDOUT \"stdout\\n\" } "
                + "writer(); print STDERR \"stderr\\n\";";

        for (boolean useInterpreter : new boolean[] { false, true }) {
            PerlLanguageProvider.resetAll();
            ByteArrayOutputStream merged = new ByteArrayOutputStream();
            RuntimeIO stdout = new RuntimeIO(new StandardIO(merged, true));
            RuntimeIO stderr = new RuntimeIO(new StandardIO(merged, false));
            stderr.setAutoFlush(true);
            RuntimeIO.setStdout(stdout);
            RuntimeIO.setStderr(stderr);
            GlobalVariable.getGlobalIO("main::STDOUT").setIO(stdout);
            GlobalVariable.getGlobalIO("main::STDERR").setIO(stderr);

            CompilerOptions options = ArgumentParser.parseArguments(
                    new String[] { "-e", source });
            options.useInterpreter = useInterpreter;
            PerlLanguageProvider.executePerlCode(options, true);
            stdout.flush();

            assertEquals("stderr\nstdout\n", merged.toString(StandardCharsets.UTF_8),
                    useInterpreter ? "interpreter backend" : "JVM backend");
        }
    }
}
