package org.perlonjava;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.runtime.io.StandardIO;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeIO;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.PerlExitException;
import org.perlonjava.app.scriptengine.PerlLanguageProvider;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test class for executing Perl scripts and verifying their output.
 * This class uses JUnit 5 for testing and includes parameterized tests
 * to run multiple Perl scripts located in the resources directory.
 */
public class PerlScriptExecutionTest extends PerlRuntimeTestBase {

    private static final String REGEX_BACKEND_PROPERTY = "jperl.regex.backend";

    static {
        // Set default locale to US (uses dot as decimal separator)
        // This ensures consistent number formatting across different environments
        Locale.setDefault(Locale.US);
    }

    private PrintStream originalOut; // Stores the original System.out
    private ByteArrayOutputStream outputStream; // Captures the output of the Perl script execution
    private String originalRegexBackend;

    /**
     * Provides a stream of Perl script filenames located in the resources directory.
     *
     * @return a Stream of Perl script filenames.
     * @throws IOException if an I/O error occurs while accessing the resources.
     */
    static Stream<String> providePerlScripts() throws IOException {
        return getPerlScripts(false);
    }

    /**
     * Provides a stream of unit test Perl script filenames (only from unit/ directory).
     * These are fast-running tests.
     *
     * @return a Stream of unit test Perl script filenames.
     * @throws IOException if an I/O error occurs while accessing the resources.
     */
    static Stream<String> provideUnitTestScripts() throws IOException {
        return getPerlScripts(true);
    }

    /** See {@link ModuleTestExecutionTest#jperlTestFilter()} (same semantics). */
    private static String jperlTestFilter() {
        String e = System.getenv("JPERL_TEST_FILTER");
        if (e != null && !e.isEmpty()) {
            return e;
        }
        String p = System.getProperty("jperl.moduleTest.filter");
        return p != null ? p : "";
    }

    /**
     * Helper method to get Perl scripts, optionally filtered to unit tests only.
     *
     * @param unitOnly if true, only return scripts from unit/ directory
     * @return a Stream of Perl script filenames.
     * @throws IOException if an I/O error occurs while accessing the resources.
     */
    private static Stream<String> getPerlScripts(boolean unitOnly) throws IOException {
        // Locate the test resources directory by finding a known resource first
        URL resourceUrl = PerlScriptExecutionTest.class.getClassLoader().getResource("unit/array.t");
        if (resourceUrl == null) {
            throw new IOException("Resource directory not found");
        }
        Path resourcePath;
        try {
            // Get the parent directory twice to get to src/test/resources root
            resourcePath = Paths.get(resourceUrl.toURI()).getParent().getParent();
        } catch (URISyntaxException e) {
            throw new RuntimeException(e);
        }

        // Return a stream of filenames for Perl scripts
        Stream<Path> pathStream = Files.walk(resourcePath)
                .filter(path -> path.toString().endsWith(".t"));
        
        if (unitOnly) {
            // Only include tests from the unit/ directory
            pathStream = pathStream.filter(path -> {
                Path relative = resourcePath.relativize(path);
                String pathStr = relative.toString();
                return pathStr.startsWith("unit/") || pathStr.startsWith("unit\\");
            });
        }
        
        List<String> sortedScripts = pathStream
                .map(resourcePath::relativize) // Get the relative path
                .map(Path::toString) // Convert to string path
                .sorted() // Ensure deterministic order
                .collect(Collectors.toList());

        String testFilter = jperlTestFilter();
        if (!testFilter.isEmpty()) {
            sortedScripts = sortedScripts.stream()
                    .filter(s -> s.contains(testFilter))
                    .collect(Collectors.toList());

            if (sortedScripts.isEmpty()) {
                throw new IOException("No tests matched JPERL_TEST_FILTER='" + testFilter + "'");
            }

            return sortedScripts.stream();
        }

        // Sharding logic.
        //
        // We use a simple "heavy-test isolation" scheme for balance:
        //   - The LAST shard is dedicated to known-heavy tests (HEAVY_TESTS).
        //   - All other shards round-robin the remaining (light) tests.
        //
        // Rationale: a single test (currently unit/code_too_large.t at ~16s)
        // can dominate one shard's wall time well beyond what round-robin
        // can balance. Putting it on its own shard lets the others split
        // the rest evenly. To extend, just add filenames to HEAVY_TESTS.
        String shardIndexProp = System.getProperty("test.shard.index");
        String shardTotalProp = System.getProperty("test.shard.total");

        if (shardIndexProp != null && !shardIndexProp.isEmpty() &&
            shardTotalProp != null && !shardTotalProp.isEmpty()) {
            try {
                int shardIndex = Integer.parseInt(shardIndexProp);
                int shardTotal = Integer.parseInt(shardTotalProp);

                // Both Gradle and Maven now pass 0-indexed shard.index values
                // (see build.gradle and pom.xml). Earlier code attempted to
                // detect Maven 1-indexed values heuristically, which silently
                // collapsed shard 1 onto shard 0 and dropped the last shard
                // entirely; do not reintroduce that.

                if (shardTotal > 1 && shardIndex >= 0 && shardIndex < shardTotal) {
                    System.out.println("Running shard " + (shardIndex + 1) + " of " + shardTotal);

                    // Tests known to be much slower than the rest. Use forward
                    // slashes; we match against both '/' and '\' separators.
                    final List<String> HEAVY_TESTS = List.of(
                        "unit/code_too_large.t",
                        // Starts a child interpreter through PerlOnJava::Process.
                        "unit/zz_perlonjava_process.t",
                        // Compiler-integration fixtures are kept in the dedicated
                        // shard so adding them does not reshuffle every later test
                        // across the state-sensitive round-robin shards.
                        "unit/attribute_method_named_sub_deparse.t",
                        "unit/bytes_scope_interpreter.t",
                        "unit/exporter_lexical_compile_scope.t",
                        "unit/html_content_extractor_jsoup.t",
                        "unit/json_xs_compat.t",
                        "unit/jvm_eval_nested_compound_assignment.t",
                        "unit/unpack_short_string.t"
                    );
                    java.util.function.Predicate<String> isHeavy = s -> {
                        String norm = s.replace('\\', '/');
                        return HEAVY_TESTS.contains(norm);
                    };

                    final int lastShard = shardTotal - 1;
                    if (shardIndex == lastShard) {
                        // Dedicated shard: only the heavy tests.
                        return sortedScripts.stream().filter(isHeavy);
                    }

                    // Light shards: round-robin over the remaining (shardTotal - 1) shards.
                    List<String> lightScripts = sortedScripts.stream()
                            .filter(isHeavy.negate())
                            .collect(Collectors.toList());
                    final int lightShards = shardTotal - 1;
                    final int finalShardIndex = shardIndex;
                    return IntStream.range(0, lightScripts.size())
                            .filter(i -> i % lightShards == finalShardIndex)
                            .mapToObj(lightScripts::get);
                }
            } catch (NumberFormatException e) {
                // Silently fall through to run all tests
            }
        }

        return sortedScripts.stream();
    }

    /**
     * Sets up the test environment by redirecting System.out to a custom output stream.
     * This allows capturing the output of the Perl script execution.
     */
    @BeforeEach
    void setUp() {
        originalOut = System.out;
        outputStream = new ByteArrayOutputStream();
        originalRegexBackend = System.getProperty(REGEX_BACKEND_PROPERTY);

        // Keep the Perl unit corpus as an explicit forced-Joni compatibility
        // gate. Production matching is already Joni-only; the property remains
        // solely to exercise the disconnected historical policy parser.
        System.setProperty(REGEX_BACKEND_PROPERTY, "joni");

        // Create a new StandardIO with the capture stream
        StandardIO newStdout = new StandardIO(outputStream, true);

        // Replace RuntimeIO.getStdout() with a new instance
        RuntimeIO.setStdout(new RuntimeIO(newStdout));
        // Tests can apply persistent PerlIO layers to STDERR (for example via
        // `open ':std'`). Give every script a fresh standard handle so those
        // layers cannot leak into later parameterized cases.
        RuntimeIO.setStderr(new RuntimeIO(new StandardIO(System.err, false)));
        RuntimeIO.getStderr().setAutoFlush(true);
        // Keep Perl's global *STDOUT/*STDERR in sync with the RuntimeIO static fields.
        // Some tests call `binmode STDOUT/STDERR` and expect it to affect the real globals.
        GlobalVariable.getGlobalIO("main::STDOUT").setIO(RuntimeIO.getStdout());
        GlobalVariable.getGlobalIO("main::STDERR").setIO(RuntimeIO.getStderr());

        // Also update System.out for any direct Java calls
        System.setOut(new PrintStream(outputStream));
    }

    /**
     * Restores the original System.out after each test execution.
     */
    @AfterEach
    void tearDown() {
        if (originalRegexBackend == null) {
            System.clearProperty(REGEX_BACKEND_PROPERTY);
        } else {
            System.setProperty(REGEX_BACKEND_PROPERTY, originalRegexBackend);
        }

        // Restore original stdout
        RuntimeIO.setStdout(new RuntimeIO(new StandardIO(originalOut, true)));
        RuntimeIO.setStderr(new RuntimeIO(new StandardIO(System.err, false)));
        RuntimeIO.getStderr().setAutoFlush(true);
        GlobalVariable.getGlobalIO("main::STDOUT").setIO(RuntimeIO.getStdout());
        GlobalVariable.getGlobalIO("main::STDERR").setIO(RuntimeIO.getStderr());
        System.setOut(originalOut);
    }

    /**
     * Gets the root cause of an exception by traversing the cause chain.
     *
     * @param throwable the exception to analyze
     * @return the root cause of the exception
     */
    private Throwable getRootCause(Throwable throwable) {
        Throwable rootCause = throwable;
        while (rootCause.getCause() != null && rootCause.getCause() != rootCause) {
            rootCause = rootCause.getCause();
        }
        return rootCause;
    }

    /**
     * Parameterized test that executes unit test Perl scripts and verifies their output.
     * Only runs tests from the unit/ directory (fast tests).
     * The test fails if the output contains "not ok" at the beginning of a line,
     * which indicates a failed test in TAP (Test Anything Protocol) format.
     *
     * @param filename the name of the Perl script file to be executed.
     */
    @ParameterizedTest(name = "Unit test: {0}")
    @MethodSource("provideUnitTestScripts")
    @Tag("unit")
    void testUnitTests(String filename) {
        executeTest(filename);
    }

    /**
     * Parameterized test that executes all Perl scripts and verifies their output.
     * Runs all tests including comprehensive module tests (slower).
     * The test fails if the output contains "not ok" at the beginning of a line,
     * which indicates a failed test in TAP (Test Anything Protocol) format.
     *
     * @param filename the name of the Perl script file to be executed.
     */
    @ParameterizedTest(name = "Full test: {0}")
    @MethodSource("providePerlScripts")
    @Tag("full")
    void testAllTests(String filename) {
        executeTest(filename);
    }

    /**
     * Executes a single Perl test file and verifies the output.
     *
     * @param filename the name of the Perl script file to be executed.
     */
    private void executeTest(String filename) {
        if (filename.replace('\\', '/').endsWith("unit/runlevel_unused_sub_loop_control.t")) {
            org.junit.jupiter.api.Assumptions.assumeTrue(hasSystemPerl(),
                    "system Perl oracle is optional; run make test-perl-optional to include it");
        }
        // Load the Perl script as an InputStream
        URL resourceUrl = getClass().getClassLoader().getResource(filename);
        InputStream inputStream = getClass().getClassLoader().getResourceAsStream(filename);
        assertNotNull(inputStream, "Resource file not found: " + filename);

        try {
            PerlLanguageProvider.resetAll();

            // Read the content of the Perl script with UTF-8 encoding
            String content = new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
            // Normalize CRLF to LF, matching what readFileWithEncodingDetection() does
            // for source files loaded by ./jperl. Preserve bare CR, which may be part
            // of a Perl quote-like string or regex pattern.
            if (content.indexOf('\r') >= 0) {
                content = content.replace("\r\n", "\n");
            }
            CompilerOptions options = new CompilerOptions();
            options.code = content; // Set the code to be executed
            options.fileName = resourceUrl != null && resourceUrl.getProtocol().equals("file")
                    ? Paths.get(resourceUrl.toURI()).toString()
                    : filename;

            // Add the path to the Perl modules
            RuntimeArray.push(options.inc, new RuntimeScalar("src/main/perl/lib"));
            RuntimeArray.push(options.inc, new RuntimeScalar("src/test/resources/unit/lib"));

            // Execute the Perl code
            PerlLanguageProvider.executePerlCode(options, true);

            // Capture and verify the output
            String output = outputStream.toString();
            int lineNumber = 0;
            boolean errorFound = false;

            for (String line : output.lines().toList()) {
                lineNumber++;

                // Check for test failures - works with both Test::More TAP format and simple tests
                // Skip TODO tests (they are expected to fail) - TAP format: "not ok ... # TODO ..."
                if (line.trim().startsWith("not ok") && !line.contains("# TODO")) {
                    errorFound = true;
                    fail("Test failure in " + filename + " at line " + lineNumber + ": " + line
                            + System.lineSeparator() + "Complete TAP output:" + System.lineSeparator()
                            + output);
                    break;
                }

                // Check for bail out (TAP format)
                if (line.trim().startsWith("Bail out!")) {
                    fail("Test bailed out in " + filename + " at line " + lineNumber + ": " + line);
                    break;
                }
            }

            if (!errorFound) {
                assertFalse(errorFound, "Output should not contain test failures in " + filename);
            }
        } catch (Exception e) {
            // Get the root cause and print its stack trace
            Throwable rootCause = getRootCause(e);

            // Test::Builder implements plan skip_all by exiting successfully.
            // Treat that exit exactly like normal completion, while still
            // checking the TAP emitted before exit for failures or bailouts.
            if (rootCause instanceof PerlExitException exitException
                    && exitException.getExitCode() == 0) {
                String output = outputStream.toString();
                for (String line : output.lines().toList()) {
                    if (line.trim().startsWith("not ok") && !line.contains("# TODO")) {
                        fail("Test failure in " + filename + ": " + line);
                        return;
                    }
                    if (line.trim().startsWith("Bail out!")) {
                        fail("Test bailed out in " + filename + ": " + line);
                        return;
                    }
                }
                return;
            }

            System.err.println("Root cause error in " + filename + ":");
            rootCause.printStackTrace(System.err);
            String msg = rootCause.getMessage();
            if (msg == null || msg.isEmpty()) {
                msg = rootCause.toString();
            }
            fail("Execution of " + filename + " failed: " + msg);
        }
    }

    private static boolean hasSystemPerl() {
        try {
            Process process = new ProcessBuilder("perl", "-e", "exit 0")
                    .redirectErrorStream(true)
                    .start();
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Test to verify the availability of a specific resource file.
     * Ensures that the 'unit/array.t' file is present in the resources.
     */
    @Test
    void testResourceAvailability() {
        // Check if the 'unit/array.t' resource file is available
        InputStream inputStream = getClass().getClassLoader().getResourceAsStream("unit/array.t");
        assertNotNull(inputStream, "Resource file 'unit/array.t' should be available");
    }
}
