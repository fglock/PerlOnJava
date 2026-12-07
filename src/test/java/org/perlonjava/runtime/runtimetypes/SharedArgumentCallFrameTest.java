package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.app.cli.ArgumentParser;
import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.PerlRuntimeTestBase;
import org.perlonjava.app.scriptengine.PerlLanguageProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A `&$code` call shares the caller's @_ and never hands its staged argument
 * frame to the callee. That frame must be retired when the call returns;
 * otherwise every such call leaves a registered frame behind and later calls
 * scan an ever-growing list.
 */
@Tag("unit")
public class SharedArgumentCallFrameTest extends PerlRuntimeTestBase {

    @BeforeEach
    void setUp() {
        PerlLanguageProvider.resetAll();
    }

    @AfterEach
    void tearDown() {
        PerlLanguageProvider.resetAll();
    }

    @Test
    void sharedArgumentCallsDoNotRetainStagedFramesOnInterpreter() throws Exception {
        assertNoFrameGrowth("--interpreter");
    }

    @Test
    void sharedArgumentCallsDoNotRetainStagedFramesOnJvmBackend() throws Exception {
        assertNoFrameGrowth(null);
    }

    private static void assertNoFrameGrowth(String backendOption) throws Exception {
        String program = String.join("\n",
                "my $calls = 0;",
                "my $code = sub { $calls++ };",
                "sub run_shared { &$code for 1 .. 500 }",
                "my $before = main::call_frame_depth();",
                "run_shared();",
                "&$code for 1 .. 500;",
                "$main::frame_growth = main::call_frame_depth() - $before;",
                "$main::shared_calls = $calls;");
        String[] args = backendOption == null
                ? new String[] {"-e", program}
                : new String[] {backendOption, "-e", program};
        CompilerOptions options = ArgumentParser.parseArguments(args);
        GlobalVariable.globalCodeRefs.put("main::call_frame_depth",
                new RuntimeScalar(new RuntimeCode((callArgs, context) -> new RuntimeList(
                        new RuntimeScalar(RuntimeCode.callArgumentFrameDepth(
                                PerlRuntime.current().executionState()))), null)));
        PerlLanguageProvider.executePerlCode(options, true);
        assertEquals(1000, GlobalVariable.getGlobalVariable("main::shared_calls").getInt());
        assertEquals(0, GlobalVariable.getGlobalVariable("main::frame_growth").getInt());
    }
}
