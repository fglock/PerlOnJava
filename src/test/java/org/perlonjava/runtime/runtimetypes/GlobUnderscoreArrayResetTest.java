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
import static org.junit.jupiter.api.Assertions.assertFalse;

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

    @Test
    void constantScalarRefDoesNotDestroyCachedConstantAcrossResetOnJvm() throws Exception {
        assertConstantScalarRefDoesNotDestroyCachedConstant(null);
    }

    @Test
    void constantScalarRefDoesNotDestroyCachedConstantAcrossResetOnInterpreter() throws Exception {
        assertConstantScalarRefDoesNotDestroyCachedConstant("--interpreter");
    }

    private static void assertConstantScalarRefDoesNotDestroyCachedConstant(String backendOption) throws Exception {
        execute(
                "use Scalar::Util qw(weaken); my $r = \\1; weaken($r); our $WEAK_DEFINED = defined($r) ? 1 : 0;",
                backendOption);
        assertEquals("1", GlobalVariable.getGlobalVariable("main::WEAK_DEFINED").toString());
        assertFalse(RuntimeScalarCache.getScalarInt(1).isPerlDestroyed());
        PerlLanguageProvider.resetAll();
        execute(
                "my $args = sub { *_{ARRAY} }->(1, 2, 3); our $RESULT = join(' ', ref($args), @$args);",
                backendOption);
        assertEquals("ARRAY 1 2 3", GlobalVariable.getGlobalVariable("main::RESULT").toString());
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
