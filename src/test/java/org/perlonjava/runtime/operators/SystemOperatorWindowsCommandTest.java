package org.perlonjava.runtime.operators;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class SystemOperatorWindowsCommandTest {

    @Test
    void quotedPerlProgramIsSplitWithoutInvokingCmd() {
        String command = "\"C:\\work tree\\jperl.bat\" -e "
                + "\"binmode STDOUT; print STDOUT pack q(H*), q(82a0ff)\"";

        assertEquals(List.of(
                "C:\\work tree\\jperl.bat",
                "-e",
                "binmode STDOUT; print STDOUT pack q(H*), q(82a0ff)"),
                SystemOperator.splitWindowsDirectCommandWords(command));
    }

    @Test
    void unquotedShellSyntaxStillRequiresCmd() {
        assertNull(SystemOperator.splitWindowsDirectCommandWords("echo value | findstr value"));
        assertNull(SystemOperator.splitWindowsDirectCommandWords("echo %PATH%"));
        assertNull(SystemOperator.splitWindowsDirectCommandWords("\"unterminated"));
    }

    @Test
    void batchArgvPreservesMultipleMultilineEvalPrograms() {
        File currentDirectory = new File("build/a188 work tree").getAbsoluteFile();
        String first = "use re Debug=>\"PARSE\";\n"
                + "eval q{qr{(?<b>\\g{c}}}; print STDERR \"CAUGHT:$@\"";
        String second = "warn \"===\\n\"; split /[.;]+['\"]+/, $_[0]";

        List<String> command = SystemOperator.buildWindowsBatchCommand(
                List.of("jperl.bat", "-e", first, "-e", second),
                currentDirectory);

        assertEquals(List.of(
                "cmd.exe", "/x", "/d", "/c",
                "call \"" + new File(currentDirectory, "jperl.bat").getAbsolutePath()
                        + "\" \"-e\" \"" + first.replace("\"", "\"\"")
                        + "\" \"-e\" \"" + second.replace("\"", "\"\"") + "\""),
                command);
    }

    @Test
    void currentJperlBatchUsesDirectJavaArgv() {
        File currentDirectory = new File("build/a188 work tree").getAbsoluteFile();
        File launcher = new File(currentDirectory, "jperl.bat");
        String first = "use re Debug=>\"PARSE\";\n"
                + "qr/[[:^alpha:]\\x{2C2}]/";
        String second = "warn \"===\\n\"; split /[.;]+['\"]+/, $_[0]";
        List<String> expected = List.of("-e", first, "-e", second);

        List<String> command = SystemOperator.buildWindowsResolvedCommand(
                List.of(launcher.getPath(), "-e", first, "-e", second),
                currentDirectory, launcher.getPath());
        int main = command.indexOf("org.perlonjava.app.cli.Main");

        assertTrue(main > 0, "direct command contains the PerlOnJava CLI main class");
        assertEquals(expected, command.subList(main + 1, command.size()));
        assertFalse(command.contains("cmd.exe"));
    }

    @Test
    void currentJperlBatchTransportsNonAsciiArgvAsBase64(@TempDir Path temporary)
            throws Exception {
        Path launcher = Files.createFile(temporary.resolve("jperl.bat"));
        List<String> expected = List.of(launcher.toString(), "-CA", "-e",
                "print ord shift", "Υ");

        List<String> command = SystemOperator.buildWindowsResolvedCommand(
                expected, temporary.toFile(), launcher.toString());
        int launcherClass = command.indexOf(WindowsBatchArgvLauncher.class.getName());

        assertTrue(launcherClass > 0, "non-ASCII argv uses the safe launcher");
        assertTrue(command.subList(launcherClass + 1, command.size()).stream()
                .allMatch(value -> value.chars().allMatch(ch -> ch < 0x80)));
        assertEquals(expected, WindowsBatchArgvLauncher.decodeArguments(
                command.subList(launcherClass + 1, command.size()).toArray(String[]::new)));
    }

    @Test
    void otherBatchRemainsOnCmdPath() {
        File currentDirectory = new File("build/a188 work tree").getAbsoluteFile();
        File launcher = new File(currentDirectory, "jperl.bat");
        File batch = new File(currentDirectory, "argument echo.bat");

        List<String> command = SystemOperator.buildWindowsResolvedCommand(
                List.of(batch.getPath(), "first", "second"),
                currentDirectory, launcher.getPath());

        assertEquals("cmd.exe", command.getFirst());
        assertEquals(List.of("cmd.exe", "/x", "/d", "/c"),
                command.subList(0, 4));
        assertTrue(command.get(4).startsWith("call \"" + batch.getAbsolutePath()));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void resolvedExternalBatchReceivesOrdinaryArguments(@TempDir Path temporary)
            throws Exception {
        Path batch = temporary.resolve("argument echo.bat");
        Files.writeString(batch, "@echo off\r\n"
                + "\"%A188_JAVA%\" -cp \"%A188_CP%\" "
                + "\"org.perlonjava.runtime.operators."
                + "SystemOperatorWindowsCommandTest$ArgumentEcho\" %*\r\n",
                StandardCharsets.UTF_8);

        List<String> expected = List.of("plain value", "punctuation-_.");
        List<String> command = SystemOperator.resolveCommandForProcessBuilder(
                List.of(batch.toString(), "plain value", "punctuation-_."),
                temporary.toFile());

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.environment().put("A188_JAVA", Path.of(
                System.getProperty("java.home"), "bin", "java.exe").toString());
        builder.environment().put("A188_CP", System.getProperty("java.class.path"));
        Process process = builder.start();
        assertTrue(process.waitFor(20, TimeUnit.SECONDS),
                "batch argument echo completes within 20 seconds");
        String stdout = new String(process.getInputStream().readAllBytes(),
                StandardCharsets.UTF_8);
        String stderr = new String(process.getErrorStream().readAllBytes(),
                StandardCharsets.UTF_8);
        assertEquals(0, process.exitValue(), stderr);
        assertEquals(expected.stream().map(SystemOperatorWindowsCommandTest::encode)
                .toList(), stdout.lines().toList());
    }

    @Test
    void windowsExecutableCandidatesPreferPathextOverExtensionlessFile(@TempDir Path temporary)
            throws Exception {
        Path unixWrapper = Files.writeString(temporary.resolve("jperl"), "#!/bin/sh\n");
        Path batchWrapper = Files.createFile(temporary.resolve("jperl.bat"));

        List<String> candidates = SystemOperator.executableCandidateNames("jperl", true);
        int batIndex = -1;
        for (int i = 0; i < candidates.size(); i++) {
            if ("jperl.bat".equalsIgnoreCase(candidates.get(i))) {
                batIndex = i;
                break;
            }
        }
        int bareIndex = candidates.indexOf("jperl");
        assertTrue(batIndex >= 0, "PATHEXT candidates include jperl.bat");
        assertTrue(bareIndex > batIndex, "PATHEXT candidates precede extensionless jperl");
        assertFalse(SystemOperator.isExecutableCandidate(unixWrapper.toFile(), "jperl", true));
        assertTrue(SystemOperator.isExecutableCandidate(batchWrapper.toFile(), "jperl.bat", true));
    }

    @Test
    void jperlAndRelativeJperlUseDirectJavaArgvForOrdinaryArgs(@TempDir Path temporary)
            throws Exception {
        Files.writeString(temporary.resolve("jperl"), "#!/bin/sh\n");
        Files.createFile(temporary.resolve("jperl.bat"));

        for (String launcher : List.of("jperl", "./jperl")) {
            List<String> command = SystemOperator.buildWindowsResolvedCommand(
                    List.of(launcher, "-I" + temporary, "-MLocalStdinCapture"),
                    temporary.toFile(), null);
            int main = command.indexOf("org.perlonjava.app.cli.Main");

            assertTrue(main > 0, launcher + " resolves to direct PerlOnJava CLI main class");
            assertEquals(List.of("-I" + temporary, "-MLocalStdinCapture"),
                    command.subList(main + 1, command.size()));
            assertFalse(command.contains("cmd.exe"));
        }
    }

    @Test
    void jperlAndRelativeJperlUseLosslessTransportForMultilineCodeWhenBatchExists(
            @TempDir Path temporary) throws Exception {
        Files.writeString(temporary.resolve("jperl"), "#!/bin/sh\n");
        Path batchWrapper = Files.createFile(temporary.resolve("jperl.bat"));
        String code = "use IO::Select;\nprint \"EOF\\n\";\n";

        for (String launcher : List.of("jperl", "./jperl")) {
            List<String> command = SystemOperator.buildWindowsResolvedCommand(
                    List.of(launcher, "-e", code), temporary.toFile(), null);
            int launcherClass = command.indexOf(WindowsBatchArgvLauncher.class.getName());

            assertTrue(launcherClass > 0, launcher + " uses WindowsBatchArgvLauncher");
            assertFalse(command.contains("cmd.exe"));
            List<String> decoded = WindowsBatchArgvLauncher.decodeArguments(
                    command.subList(launcherClass + 1, command.size()).toArray(String[]::new));
            assertEquals(batchWrapper.toAbsolutePath().toString(), decoded.getFirst());
            assertEquals(List.of("-e", code), decoded.subList(1, decoded.size()));
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsProcessBuilderResolutionPrefersJperlBatchOverExtensionlessJperl(
            @TempDir Path temporary) throws Exception {
        Files.writeString(temporary.resolve("jperl"), "#!/bin/sh\n");
        Path batchWrapper = Files.createFile(temporary.resolve("jperl.bat"));

        List<String> direct = SystemOperator.resolveCommandForProcessBuilder(
                List.of("jperl", "-I" + temporary, "-MLocalStdinCapture"),
                temporary.toFile());
        int main = direct.indexOf("org.perlonjava.app.cli.Main");
        assertTrue(main > 0, "jperl resolves to direct Java CLI");
        assertEquals(List.of("-I" + temporary, "-MLocalStdinCapture"),
                direct.subList(main + 1, direct.size()));
        assertFalse(direct.contains("cmd.exe"));

        String multiline = "print \"ok\\n\";\n";
        List<String> batchTransport = SystemOperator.resolveCommandForProcessBuilder(
                List.of("./jperl", "-e", multiline), temporary.toFile());
        int launcherClass = batchTransport.indexOf(WindowsBatchArgvLauncher.class.getName());
        assertTrue(launcherClass > 0, "./jperl resolves to WindowsBatchArgvLauncher");
        List<String> decoded = WindowsBatchArgvLauncher.decodeArguments(
                batchTransport.subList(launcherClass + 1, batchTransport.size())
                        .toArray(String[]::new));
        assertEquals(batchWrapper.toAbsolutePath().toString().toLowerCase(Locale.ROOT),
                Path.of(decoded.getFirst()).normalize().toString().toLowerCase(Locale.ROOT));
        assertEquals(List.of("-e", multiline), decoded.subList(1, decoded.size()));
    }

    @Test
    void windowsProcessBuilderResolutionUnquotesWrappedJperlBatchPath(
            @TempDir Path temporary) throws Exception {
        Path batchWrapper = Files.createFile(temporary.resolve("jperl.bat"));
        String quotedBatch = "\"" + batchWrapper.toAbsolutePath() + "\"";

        List<String> resolved = SystemOperator.resolveCommandForProcessBuilder(
                List.of(quotedBatch, "-T", "t/00-prerequisite.t"),
                temporary.toFile(),
                true);
        int main = resolved.indexOf("org.perlonjava.app.cli.Main");
        assertTrue(main > 0, "quoted jperl.bat resolves to direct Java CLI");
        assertEquals(List.of("-T", "t/00-prerequisite.t"),
                resolved.subList(main + 1, resolved.size()));
        assertFalse(resolved.contains("cmd.exe"));
    }

    private static String encode(String value) {
        return Base64.getEncoder().encodeToString(
                value.getBytes(StandardCharsets.UTF_8));
    }

    public static final class ArgumentEcho {
        private ArgumentEcho() {
        }

        public static void main(String[] args) {
            for (String arg : args) {
                System.out.println(encode(arg));
            }
        }
    }
}
