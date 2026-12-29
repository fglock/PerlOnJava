package org.perlonjava.runtime.runtimetypes;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.PerlRuntimeTestBase;
import org.perlonjava.app.cli.ArgumentParser;
import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.app.scriptengine.PerlLanguageProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies that {@code undef *_} in one script execution does not leak into
 * subsequent {@code *_{ARRAY}} lookups after {@link PerlLanguageProvider#resetAll()}.
 */
@Tag("unit")
public class GlobUnderscoreArrayResetTest extends PerlRuntimeTestBase {

    @BeforeEach
    void setUp() {
        PerlLanguageProvider.resetAll();
    }

    @AfterEach
    void tearDown() {
        PerlLanguageProvider.resetAll();
    }

    @Test
    void undefUnderscoreGlobDoesNotLeakAcrossResetOnJvm() throws Exception {
        assertUnderscoreArraySurvivesReset(null);
    }

    @Test
    void undefUnderscoreGlobDoesNotLeakAcrossResetOnInterpreter() throws Exception {
        assertUnderscoreArraySurvivesReset("--interpreter");
    }

    private static void assertUnderscoreArraySurvivesReset(String backendOption) throws Exception {
        execute("undef *_;", backendOption);
        PerlLanguageProvider.resetAll();
        execute(
                "my $args = sub { *_{ARRAY} }->(1, 2, 3); our $RESULT = join(' ', ref($args), @$args);",
                backendOption);
        assertEquals("ARRAY 1 2 3", GlobalVariable.getGlobalVariable("main::RESULT").toString());
    }

    private static RuntimeList execute(String code, String backendOption) throws Exception {
        String[] args = backendOption == null
                ? new String[]{"-e", code}
                : new String[]{backendOption, "-e", code};
        CompilerOptions options = ArgumentParser.parseArguments(args);
        return PerlLanguageProvider.executePerlCode(options, true);
    }
}
