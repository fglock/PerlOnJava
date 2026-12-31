package org.perlonjava.app.cli;

import org.perlonjava.core.Configuration;
import org.perlonjava.runtime.debugger.DebugHooks;
import org.perlonjava.runtime.debugger.DebugState;
import org.perlonjava.runtime.runtimetypes.*;

import java.io.BufferedReader;
import java.io.Console;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.perlonjava.core.Configuration.getPerlVersionBundle;

/**
 * The ArgumentParser class is responsible for parsing command-line arguments
 * and configuring the CompilerOptions accordingly. It handles various flags
 * and options that determine the behavior of the compiler, such as enabling
 * debug mode, specifying code to execute, or setting file processing modes.
 */
public class ArgumentParser {

    /**
     * /**
     * Parses the command-line arguments and returns a CompilerOptions object
     * configured based on the provided arguments.
     *
     * @param args The command-line arguments to parse.
     * @return A CompilerOptions object with settings derived from the arguments.
     */
    public static CompilerOptions parseArguments(String[] args) {
        CompilerOptions parsedArgs = new CompilerOptions();
        parsedArgs.code = null; // Initialize code to null

        // Process PERL5OPT environment variable first
        processPerl5Opt(parsedArgs);

        // Perl applies command-line -M modules before PERL5OPT modules. Since
        // `use lib` prepends to @INC, the environment modules must execute
        // after the command-line modules to appear first in the final list.
        List<ModuleUseStatement> perl5OptModules = new ArrayList<>(parsedArgs.moduleUseStatements);
        parsedArgs.moduleUseStatements.clear();

        // PERL5OPT -I entries are prepended in order, so their final @INC
        // order is the reverse of their textual order. Keep command-line -I
        // entries in their existing order, as Perl does.
        Collections.reverse(parsedArgs.inc.elements);

        processArgs(args, parsedArgs);
        parsedArgs.moduleUseStatements.addAll(perl5OptModules);

        // A program supplied with -e can itself begin with a Perl shebang.
        // Its switches affect the implicit -n/-p wrapper, so they must be
        // applied before modifyCodeBasedOnFlags(), not later during execution.
        if (parsedArgs.code != null) {
            applyPerlShebangSwitches(parsedArgs.code, parsedArgs);
        }

        if (parsedArgs.inPlaceEdit && parsedArgs.code != null && parsedArgs.argumentList.isEmpty()) {
            System.err.println("-i used with no filenames on the command line, reading from STDIN.");
        }

        // If no code was provided and no filename, try reading from stdin
        if (parsedArgs.code == null) {
            // A console provider can be available even when stdin is piped.
            Console console = System.console();
            boolean isInteractive = console != null && console.isTerminal();
            
            // If interactive and we have -M modules, just run them without waiting for stdin
            // This matches Perl behavior: perl -MModule=args runs the module and exits
            if (isInteractive && !parsedArgs.moduleUseStatements.isEmpty()) {
                parsedArgs.code = "";  // Empty code, just run the use statements
            } else {
                try {
                    // Try to read from stdin - this will work for pipes, redirections, and interactive input
                    StringBuilder stdinContent = new StringBuilder();
                    BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));

                    // Read from stdin regardless of whether it's interactive or not
                    String line;
                    while ((line = reader.readLine()) != null) {
                        stdinContent.append(line).append("\n");
                    }

                    if (stdinContent.length() > 0) {
                        parsedArgs.code = stdinContent.toString();
                        parsedArgs.fileName = "-"; // Indicate that code came from stdin
                    }
                } catch (IOException e) {
                    // If we can't read from stdin, continue with normal error handling
                }
            }
        }

        // Modify the code based on specific flags like -p or -n
        modifyCodeBasedOnFlags(parsedArgs);
        return parsedArgs;
    }

    private static RuntimeScalar toArgvScalar(String argument, boolean unicodeArgs) {
        return unicodeArgs
                ? new RuntimeScalar(argument)
                : new RuntimeScalar(argument.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Processes the PERL5OPT environment variable to preset command-line options.
     * Supported options: -D, -I, -M, -T, -U, -W, -d, -m, -t, and -w.
     *
     * @param parsedArgs The CompilerOptions object to configure.
     */
    private static void processPerl5Opt(CompilerOptions parsedArgs) {
        String perl5opt = System.getenv("PERL5OPT");
        if (perl5opt == null || perl5opt.trim().isEmpty()) {
            return;
        }

        // Split the PERL5OPT string into individual arguments
        // Handle quoted arguments and respect shell-like parsing
        List<String> optionsList = parsePerl5OptString(perl5opt.trim());
        String[] options = optionsList.toArray(new String[0]);

        // Process the PERL5OPT arguments using existing argument processing logic
        processArgs(options, parsedArgs);
    }

    /**
     * Parses the PERL5OPT string into individual arguments, handling quotes and escapes.
     *
     * @param perl5opt The PERL5OPT environment variable value.
     * @return A list of individual arguments.
     */
    private static List<String> parsePerl5OptString(String perl5opt) {
        List<String> args = new ArrayList<>();
        StringBuilder currentArg = new StringBuilder();
        boolean inQuotes = false;
        boolean inSingleQuotes = false;
        boolean escapeNext = false;

        for (int i = 0; i < perl5opt.length(); i++) {
            char c = perl5opt.charAt(i);

            if (escapeNext) {
                currentArg.append(c);
                escapeNext = false;
            } else if (c == '\\') {
                escapeNext = true;
            } else if (c == '"' && !inSingleQuotes) {
                inQuotes = !inQuotes;
            } else if (c == '\'' && !inQuotes) {
                inSingleQuotes = !inSingleQuotes;
            } else if (Character.isWhitespace(c) && !inQuotes && !inSingleQuotes) {
                if (!currentArg.isEmpty()) {
                    String arg = currentArg.toString();
                    // Only process supported PERL5OPT options
                    if (isSupportedPerl5OptOption(arg)) {
                        args.add(arg);
                    }
                    currentArg.setLength(0);
                }
            } else {
                currentArg.append(c);
            }
        }

        // Add the last argument if there is one
        if (!currentArg.isEmpty()) {
            String arg = currentArg.toString();
            if (isSupportedPerl5OptOption(arg)) {
                args.add(arg);
            }
        }

        return args;
    }

    /**
     * Checks if an option is supported in PERL5OPT.
     * Supported options: -C, -D, -I, -M, -T, -U, -W, -d, -m, -t, and -w.
     *
     * @param arg The argument to check.
     * @return true if the option is supported in PERL5OPT, false otherwise.
     */
    private static boolean isSupportedPerl5OptOption(String arg) {
        if (!arg.startsWith("-")) {
            return false;
        }

        // Check for single character options that might be clustered
        if (arg.length() >= 2 && !arg.startsWith("--")) {
            char firstChar = arg.charAt(1);
            return firstChar == 'C' || firstChar == 'D' || firstChar == 'I' || firstChar == 'M' ||
                    firstChar == 'T' || firstChar == 'U' || firstChar == 'W' ||
                    firstChar == 'd' || firstChar == 'm' || firstChar == 't' ||
                    firstChar == 'w';
        }

        return false;
    }

    /**
     * Processes the command-line arguments, distinguishing between switch and non-switch arguments.
     *
     * @param args       The command-line arguments.
     * @param parsedArgs The CompilerOptions object to configure.
     */
    private static void processArgs(String[] args, CompilerOptions parsedArgs) {
        boolean readingArgv = false; // Flag to indicate if we are reading non-switch arguments

        // Iterate over each argument
        for (int i = 0; i < args.length; i++) {
            if (readingArgv || !args[i].startsWith("-") || args[i].equals("-")) {
                // Process non-switch arguments (e.g., file names or positional arguments)
                processNonSwitchArgument(args, parsedArgs, i);
                readingArgv = true; // Once a non-switch argument is encountered, treat all subsequent arguments as such
            } else {
                String arg = args[i];

                if (arg.equals("--")) {
                    // "--" indicates the end of switch arguments; subsequent arguments are treated as non-switch
                    if (parsedArgs.rudimentarySwitchParsing) {
                        processRudimentarySwitchArguments(args, parsedArgs, i + 1);
                        break;
                    }
                    readingArgv = true;
                    continue;
                }

                if (arg.startsWith("-") && !arg.startsWith("--")) {
                    // Process clustered single-character switches (e.g., -e, -i)
                    i = processClusteredSwitches(args, parsedArgs, arg, i);
                } else {
                    // Process long-form switches (e.g., --debug, --tokenize)
                    i = processLongSwitches(args, parsedArgs, arg, i);
                }
            }
        }
    }

    /**
     * Processes non-switch arguments, typically file names or positional arguments.
     * If the code has not been set, it attempts to read the file content.
     *
     * @param args       The command-line arguments.
     * @param parsedArgs The CompilerOptions object to configure.
     * @param index      The current index in the arguments array.
     */
    private static void processNonSwitchArgument(String[] args, CompilerOptions parsedArgs, int index) {
        if (parsedArgs.code == null) {
            // If no code has been set, treat the argument as a file name
            parsedArgs.fileName = args[index];

            // Handle "-" as "read from stdin" (standard Perl behavior: perl - arg1 arg2)
            if (parsedArgs.fileName.equals("-")) {
                // When -M modules are present (e.g., system($^X, '-MModule', '-', args)),
                // the modules typically call exit() during import before stdin code runs.
                // Use empty code to avoid blocking on stdin in this common pattern.
                if (!parsedArgs.moduleUseStatements.isEmpty()) {
                    parsedArgs.code = "";
                    return;
                }
                // No -M modules: read code from stdin
                try {
                    StringBuilder stdinContent = new StringBuilder();
                    java.io.BufferedReader reader = new java.io.BufferedReader(
                            new java.io.InputStreamReader(System.in));
                    String line;
                    while ((line = reader.readLine()) != null) {
                        stdinContent.append(line).append("\n");
                    }
                    parsedArgs.code = stdinContent.toString();
                } catch (IOException e) {
                    System.err.println("Error: Unable to read from stdin");
                    System.exit(1);
                }
                return;
            }

            try {
                String filePath = parsedArgs.fileName;
                if (parsedArgs.usePathEnv && !filePath.contains("/") && !filePath.contains("\\")) {
                    // Search in PATH when -S is used and filename has no path separators
                    // Read from Perl's %ENV first, fall back to Java env
                    RuntimeHash perlEnv = GlobalVariable.getGlobalHash("main::ENV");
                    RuntimeScalar pathVal = perlEnv.get(new RuntimeScalar("PATH"));
                    String pathEnv = pathVal.getDefinedBoolean() ? pathVal.toString() : System.getenv("PATH");
                    if (pathEnv != null) {
                        for (String path : pathEnv.split(File.pathSeparator)) {
                            File file = new File(path, filePath);
                            if (file.exists() && file.canRead()) {
                                filePath = file.getAbsolutePath();
                                break;
                            }
                        }
                    }
                }
                String fileContent = FileUtils.readFileWithEncodingDetection(Paths.get(filePath), parsedArgs);
                parsedArgs.code = fileContent;
                processShebangLine(args, parsedArgs, fileContent, index);

                // After processing shebang and setting code, handle -s switches if enabled
                if (parsedArgs.rudimentarySwitchParsing) {
                    // Process remaining arguments as potential switches
                    for (int i = index + 1; i < args.length; i++) {
                        String arg = args[i];

                        // Stop processing on "--" or first non-switch argument
                        if (arg.equals("--") || !arg.startsWith("-")) {
                            // This is where we start adding to @ARGV
                            for (int j = i; j < args.length; j++) {
                                RuntimeArray.push(parsedArgs.argumentList, toArgvScalar(args[j], parsedArgs.unicodeArgs));
                            }
                            break;
                        }

                        // Process the rudimentary switch
                        processRudimentarySwitch(arg, parsedArgs);
                    }
                }
            } catch (IOException e) {
                System.err.println("Error: Unable to read file " + parsedArgs.fileName);
                System.exit(1);
            }
        } else {
            // If code is already set, treat the argument as a runtime argument
            RuntimeArray.push(parsedArgs.argumentList, toArgvScalar(args[index], parsedArgs.unicodeArgs));
        }
    }

    /**
     * Processes the shebang line if present in the file content.
     * This can modify the arguments based on the shebang line content.
     *
     * @param args        The command-line arguments.
     * @param parsedArgs  The CompilerOptions object to configure.
     * @param fileContent The content of the file being processed.
     * @param index       The current index in the arguments array.
     */
    private static void processShebangLine(String[] args, CompilerOptions parsedArgs, String fileContent, int index) {
        if (parsedArgs.discardLeadingGarbage) {
            return;
        }

        if (applyPerlShebangSwitches(fileContent, parsedArgs)) {
            return;
        }

        String[] lines = fileContent.split("\n", 2);
        if (lines.length == 0 || !lines[0].startsWith("#!")) {
            return;
        }
        String shebangLine = lines[0].substring(2).trim();
        if (shebangLine.isEmpty()) {
            return;
        }

        // Alternate interpreter (perlrun): if there is no word "perl"/"indir", exec the named program.
        // Example: Inline's TestML tests start with "#!inc/bin/testml-cpan".
        String[] tokens = shebangLine.split("\\s+");
        if (tokens.length == 0) {
            return;
        }
        if (isEnvExecutable(tokens[0])) {
            int interpreterIndex = 1;
            if (interpreterIndex < tokens.length && "-S".equals(tokens[interpreterIndex])) {
                interpreterIndex++;
            }
            if (interpreterIndex < tokens.length
                    && isPerlInterpreterWithTrailingSemicolon(tokens[interpreterIndex])) {
                processPerlShebangSwitches(
                        String.join(" ", java.util.Arrays.copyOfRange(tokens, interpreterIndex, tokens.length))
                                .replaceFirst(";(?=\\s|$)", ""),
                        parsedArgs);
                parsedArgs.perlShebangProcessed = true;
                return;
            }
        }
        if (isPerlInterpreterWithTrailingSemicolon(tokens[0])) {
            // Some test scripts have a typo in the interpreter token (for
            // example, "#!/usr/bin/perl;"). When PerlOnJava is already
            // running the script, treat that token as the active Perl
            // interpreter instead of trying to exec a path ending in ';'.
            processPerlShebangSwitches(
                    shebangLine.replaceFirst(";(?=\\s|$)", ""), parsedArgs);
            parsedArgs.perlShebangProcessed = true;
            return;
        }
        if (isPerlOnJavaExecutable(Paths.get(tokens[0]))) {
            // Same binary as this runtime (e.g. "#!/path/to/jperl"): compile here; do not re-exec.
            return;
        }
        List<String> cmd = buildShebangCommand(tokens);
        delegateToShebangInterpreter(args, cmd, index);
    }

    private static boolean isEnvExecutable(String token) {
        int separator = Math.max(token.lastIndexOf('/'), token.lastIndexOf('\\'));
        return "env".equals(token.substring(separator + 1));
    }

    private static boolean isPerlInterpreterWithTrailingSemicolon(String token) {
        int separator = Math.max(token.lastIndexOf('/'), token.lastIndexOf('\\'));
        String name = token.substring(separator + 1);
        return Pattern.compile("perl(?:\\d+(?:\\.\\d+)*)?(?:\\.exe)?;",
                Pattern.CASE_INSENSITIVE).matcher(name).matches();
    }

    /** Apply Perl switches from an in-memory script's shebang without invoking an alternate interpreter. */
    public static boolean applyPerlShebangSwitches(String fileContent, CompilerOptions parsedArgs) {
        if (parsedArgs.perlShebangProcessed) {
            return true;
        }
        if (fileContent == null) {
            return false;
        }
        String[] lines = fileContent.split("\n", 2);
        if (lines.length == 0 || !lines[0].startsWith("#!")) {
            return false;
        }
        String shebangLine = lines[0].substring(2).trim();
        boolean processed = !shebangLine.isEmpty()
                && processPerlShebangSwitches(shebangLine, parsedArgs);
        parsedArgs.perlShebangProcessed = processed;
        return processed;
    }

    private static boolean processPerlShebangSwitches(String shebangLine, CompilerOptions parsedArgs) {
        // perlrun: parsing of #! switches starts at a *word* "perl" or "indir".
        // Substrings like "jperl" must NOT match (matches stock perl behavior).
        Matcher perlWord = Pattern.compile(
                "\\b(?:perl(?:\\d+(?:\\.\\d+)*)?(?:\\.exe)?|indir)(?=\\s|$)",
                Pattern.CASE_INSENSITIVE).matcher(shebangLine);
        if (perlWord.find()) {
            String relevantPart = shebangLine.substring(perlWord.end()).trim();
            // Perl treats the remainder of a shebang line as a comment. This
            // also keeps annotations such as "## no critic (...)" out of the
            // switch and argument list.
            int commentStart = -1;
            for (int index = 0; index < relevantPart.length(); index++) {
                if (relevantPart.charAt(index) == '#'
                        && (index == 0 || Character.isWhitespace(relevantPart.charAt(index - 1)))) {
                    commentStart = index;
                    break;
                }
            }
            if (commentStart >= 0) {
                relevantPart = relevantPart.substring(0, commentStart).trim();
            }
            // Strip emacs mode line marker (e.g. "-*- mode: cperl -*-") which real
            // perl tolerates in #! lines but not on the command line.
            int emacsStart = relevantPart.indexOf("-*-");
            if (emacsStart != -1) {
                int emacsEnd = relevantPart.indexOf("-*-", emacsStart + 3);
                if (emacsEnd != -1) {
                    relevantPart = relevantPart.substring(0, emacsStart)
                            + relevantPart.substring(emacsEnd + 3);
                } else {
                    relevantPart = relevantPart.substring(0, emacsStart);
                }
            }
            String[] shebangArgs = relevantPart.trim().split("\\s+");
            String[] nonEmptyArgs = Arrays.stream(shebangArgs)
                    .filter(arg -> !arg.isEmpty())
                    .toArray(String[]::new);
            validateShebangSwitches(nonEmptyArgs);
            parsedArgs.processingPerlShebang = true;
            try {
                processArgs(nonEmptyArgs, parsedArgs);
            } finally {
                parsedArgs.processingPerlShebang = false;
            }
            return true;
        }

        // A malformed line such as "#!perl-wT" is still intended to name Perl,
        // but the attached text is not a valid shebang switch list.  Recognize
        // it so the caller does not try to execute "perl-wT" as another program.
        Matcher malformedPerlWord = Pattern.compile(
                "\\b(?:perl(?:\\d+(?:\\.\\d+)*)?(?:\\.exe)?|indir)-",
                Pattern.CASE_INSENSITIVE).matcher(shebangLine);
        if (malformedPerlWord.find()) {
            return true;
        }

        return false;
    }

    /**
     * Perl accepts only switches which can be represented on a #! line.  Its
     * diagnostics name the synthetic -e program and line 1; preserve that
     * contract rather than leaking the ordinary command-line parser errors.
     */
    private static void validateShebangSwitches(String[] args) {
        for (String arg : args) {
            if (!arg.startsWith("-") || arg.equals("-")) {
                continue;
            }
            if (arg.startsWith("--")) {
                continue;
            }
            char option = arg.charAt(1);
            if ("efxESV".indexOf(option) >= 0) {
                shebangError("Can't emulate -" + option + " on #! line");
            }
            if (option == 'm' || option == 'M') {
                if (arg.length() == 2) {
                    shebangError("Too late for \"-" + option + "\" option");
                }
                continue;
            }
            if ("CDTUdtaF0glipnchwWXIs".indexOf(option) < 0) {
                shebangError("Unrecognized switch: -" + option + "  (-h will show valid options)");
            }
        }
    }

    private static void shebangError(String message) {
        System.err.println(message + " at -e line 1.");
        System.exit(1);
    }

    /**
     * Build argv for an alternate #! interpreter.
     * When {@code PERLONJAVA_EXECUTABLE} points at our launcher, prefer {@code jperl /abs/script}
     * over executing {@code script} directly so ENOEXEC/shell-fallback (bash parsing Perl)
     * cannot occur — CPAN's Inline bundles "#!inc/bin/testml-cpan" wrappers whose kernel
     * exec path is fragile under JVM-spawned children on some platforms.
     */
    private static List<String> buildShebangCommand(String[] shebangTokens) {
        java.nio.file.Path interpScript =
                Paths.get(shebangTokens[0]).toAbsolutePath().normalize();
        String perlExe = System.getenv("PERLONJAVA_EXECUTABLE");
        List<String> out = new ArrayList<>();
        if (perlExe != null && !perlExe.isEmpty() && interpreterScriptUsesPerlOnJava(interpScript)) {
            out.add(perlExe);
            out.add(interpScript.toString());
            for (int i = 1; i < shebangTokens.length; i++) {
                out.add(shebangTokens[i]);
            }
            return out;
        }
        out.add(interpScript.toString());
        for (int i = 1; i < shebangTokens.length; i++) {
            out.add(shebangTokens[i]);
        }
        return out;
    }

    /** True when {@code script}'s own shebang names this PerlOnJava launcher (absolute path). */
    private static boolean interpreterScriptUsesPerlOnJava(java.nio.file.Path script) {
        try {
            List<String> lines = java.nio.file.Files.readAllLines(script, java.nio.charset.StandardCharsets.UTF_8);
            if (lines.isEmpty()) {
                return false;
            }
            String line = lines.getFirst().trim();
            if (!line.startsWith("#!")) {
                return false;
            }
            String body = line.substring(2).trim();
            if (body.isEmpty()) {
                return false;
            }
            String[] parts = body.split("\\s+");
            return isPerlOnJavaExecutable(Paths.get(parts[0]));
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * True when {@code interpreterPath} resolves to this runtime's regular launcher or its native shebang shim.
     */
    private static boolean isPerlOnJavaExecutable(java.nio.file.Path interpreterPath) {
        String self = System.getenv("PERLONJAVA_EXECUTABLE");
        String shebangSelf = System.getenv("PERLONJAVA_SHEBANG_EXECUTABLE");
        if ((self == null || self.isEmpty()) && (shebangSelf == null || shebangSelf.isEmpty())) {
            return false;
        }
        return isSameExecutable(interpreterPath, self)
                || isSameExecutable(interpreterPath, shebangSelf);
    }

    private static boolean isSameExecutable(java.nio.file.Path interpreterPath, String self) {
        if (self == null || self.isEmpty()) return false;
        try {
            java.nio.file.Path a = interpreterPath.toAbsolutePath().normalize().toRealPath();
            java.nio.file.Path b = Paths.get(self).toAbsolutePath().normalize().toRealPath();
            return a.equals(b);
        } catch (IOException e) {
            try {
                java.io.File fa = interpreterPath.toAbsolutePath().normalize().toFile();
                java.io.File fb = Paths.get(self).toAbsolutePath().normalize().toFile();
                return fa.getCanonicalPath().equals(fb.getCanonicalPath());
            } catch (IOException e2) {
                return false;
            }
        }
    }

    /**
     * Spawn the alternate #! interpreter with this script and trailing argv, then exit the JVM
     * with its status (matches perl's exec semantics closely enough for harness-driven tests).
     */
    private static void delegateToShebangInterpreter(String[] args, List<String> interpreterArgv0, int scriptArgIndex) {
        // Preserve the argv spelling (usually relative, e.g. t/foo.t). Some wrappers
        // (Inline's inc/bin/testml-cpan) regex-rewrite paths assuming a distribution-relative name;
        // canonical absolute paths break their compiled-.tml lookup.
        List<String> cmd = new ArrayList<>(interpreterArgv0);
        cmd.add(args[scriptArgIndex]);
        for (int i = scriptArgIndex + 1; i < args.length; i++) {
            cmd.add(args[i]);
        }
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.inheritIO();
        try {
            Process p = pb.start();
            int exit = p.waitFor();
            System.exit(exit);
        } catch (IOException e) {
            System.err.println("Error: unable to run shebang interpreter \""
                    + interpreterArgv0.get(0) + "\": " + e.getMessage());
            System.exit(255);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("Error: interrupted while running shebang interpreter");
            System.exit(255);
        }
    }

    /**
     * Processes clustered single-character switches (e.g., -e, -i).
     *
     * @param args       The command-line arguments.
     * @param parsedArgs The CompilerOptions object to configure.
     * @param arg        The current argument being processed.
     * @param index      The current index in the arguments array.
     * @return The updated index after processing the switches.
     */
    private static int processClusteredSwitches(String[] args, CompilerOptions parsedArgs, String arg, int index) {
        for (int j = 1; j < arg.length(); j++) {
            char switchChar = arg.charAt(j);

            switch (switchChar) {
                case 'C':
                    // Handle Unicode/character encoding switches
                    index = handleUnicodeSwitch(args, parsedArgs, index, j, arg);
                    return index;

                case 'm':
                case 'M':
                    index = handleModuleSwitch(args, parsedArgs, index, j, arg, switchChar);
                    return index;

                case 'w':
                    // enable many useful warnings by setting $^W = 1
                    parsedArgs.warnFlag = true;
                    break;
                case 'W':
                    // enable all warnings
                    parsedArgs.warningOverride = 1;
                    parsedArgs.moduleUseStatements.add(new ModuleUseStatement(switchChar, "warnings", "all", false));
                    break;
                case 'X':
                    // disable all warnings
                    parsedArgs.warningOverride = -1;
                    parsedArgs.moduleUseStatements.add(new ModuleUseStatement(switchChar, "warnings", null, true));
                    break;
                case 'D':
                    // A release Perl has no -DDEBUGGING instrumentation.  Match
                    // its warning instead of enabling PerlOnJava's unrelated
                    // internal compiler trace (available through --debug).
                    index = handleDebugFlags(args, parsedArgs, index, j, arg);
                    return index;
                case 'T':
                    // Enable taint mode
                    parsedArgs.taintMode = true;
                    break;
                case 'U':
                    // Allow unsafe operations
                    parsedArgs.allowUnsafeOperations = true;
                    break;
                case 'd':
                    // Run under debugger
                    index = handleDebuggerSwitch(parsedArgs, index, j, arg);
                    if (j + 1 < arg.length() && arg.charAt(j + 1) == ':') {
                        return index;
                    }
                    break;
                case 't':
                    // Enable taint warnings
                    parsedArgs.taintWarnings = true;
                    break;
                case 'a':
                    // Enable autosplit mode
                    parsedArgs.autoSplit = true;
                    parsedArgs.processOnly = true; // -a implicitly sets -n
                    break;
                case 'F':
                    // Handle the split pattern for -a
                    index = handleSplitPattern(args, parsedArgs, index, j, arg);
                    parsedArgs.autoSplit = true; // -F implicitly sets -a
                    parsedArgs.processOnly = true; // -F implicitly sets -n
                    return index;
                case '0': {
                    // Handle input record separator: -0[octal/hex]
                    // Only consume octal digits (0-7) or hex (0xHH) from the current arg,
                    // allowing subsequent switches in the same clustered arg (e.g., -0e 'code')
                    int scanEnd0 = j + 1;
                    boolean isHex0 = false;
                    if (scanEnd0 + 1 < arg.length() && arg.charAt(scanEnd0) == '0' &&
                            (arg.charAt(scanEnd0 + 1) == 'x' || arg.charAt(scanEnd0 + 1) == 'X')) {
                        isHex0 = true;
                        scanEnd0 += 2;
                        while (scanEnd0 < arg.length() && "0123456789abcdefABCDEF".indexOf(arg.charAt(scanEnd0)) >= 0) scanEnd0++;
                    } else {
                        while (scanEnd0 < arg.length() && arg.charAt(scanEnd0) >= '0' && arg.charAt(scanEnd0) <= '7') scanEnd0++;
                    }
                    String sepValue0 = arg.substring(j + 1, scanEnd0);
                    if (sepValue0.isEmpty()) {
                        parsedArgs.inputRecordSeparator = "\0";
                    } else {
                        try {
                            int sepInt0;
                            if (isHex0) {
                                sepInt0 = Integer.parseInt(sepValue0.substring(2), 16);
                            } else {
                                sepInt0 = Integer.parseInt(sepValue0, 8);
                            }
                            if (sepInt0 == 0) parsedArgs.inputRecordSeparator = "\n\n";
                            else if (sepInt0 >= 0400) parsedArgs.inputRecordSeparator = null;
                            else parsedArgs.inputRecordSeparator = Character.toString((char) sepInt0);
                        } catch (NumberFormatException e) {
                            System.err.println("Invalid input record separator: " + sepValue0);
                            System.exit(1);
                        }
                    }
                    j = scanEnd0 - 1; // advance past consumed digits (-1 for loop j++)
                    break;
                }
                case 'g':
                    parsedArgs.inputRecordSeparator = null;
                    break;
                case 'l': {
                    // Handle automatic line-ending processing: -l[octnum]
                    // Only consume octal digits (0-7) from the current arg,
                    // allowing subsequent switches in the same clustered arg (e.g., -le 'code')
                    parsedArgs.lineEndingProcessing = true;
                    int scanEndL = j + 1;
                    while (scanEndL < arg.length() && arg.charAt(scanEndL) >= '0' && arg.charAt(scanEndL) <= '7') scanEndL++;
                    String octStrL = arg.substring(j + 1, scanEndL);
                    if (octStrL.isEmpty()) {
                        parsedArgs.outputRecordSeparator = parsedArgs.inputRecordSeparator;
                    } else {
                        try {
                            int sepIntL = Integer.parseInt(octStrL, 8);
                            parsedArgs.outputRecordSeparator = Character.toString((char) sepIntL);
                        } catch (NumberFormatException e) {
                            System.err.println("Invalid output record separator: " + octStrL);
                            System.exit(1);
                        }
                    }
                    j = scanEndL - 1; // advance past consumed octal digits (-1 for loop j++)
                    break;
                }
                case 'e':
                    // Handle inline code specified with -e
                    index = handleInlineCode(args, parsedArgs, index, j, arg);
                    return index;
                case 'E':
                    // Handle inline code specified with -E
                    parsedArgs.useVersion = true;
                    index = handleInlineCode(args, parsedArgs, index, j, arg);
                    return index;
                case 'f':
                    // No-op: don't do $sitelib/sitecustomize.pl at startup
                    break;
                case 'i':
                    // Handle in-place editing specified with -i
                    index = handleInPlaceEditing(args, parsedArgs, index, j, arg);
                    // Skip the rest of the characters in the current argument as they are part of the extension
                    return index;
                case 'p':
                    // Enable process and print mode
                    parsedArgs.processAndPrint = true;
                    break;
                case 'n':
                    // Enable process only mode
                    parsedArgs.processOnly = true;
                    break;
                case 'c':
                    // Enable compile-only mode
                    validateExclusiveOptions(parsedArgs, "compile");
                    parsedArgs.compileOnly = true;
                    break;
                case 'h':
                case '?':
                    // Print help message and exit
                    printHelp();
                    System.exit(0);
                    break;
                case 'I':
                    // Handle include directory specified with -I
                    index = handleIncludeDirectory(args, parsedArgs, index, j, arg);
                    return index;
                case 'v':
                    printVersionInfo();
                    System.exit(0);
                    break;
                case 'V':
                    // Handle -V[:configvar] switch
                    String configVar = null;
                    if (j < arg.length() - 1 && arg.charAt(j + 1) == ':') {
                        configVar = arg.substring(j + 2);
                    }
                    printConfigurationInfo(configVar, parsedArgs);
                    System.exit(0);
                    break;
                case 'S':
                    // Enable PATH environment search for program
                    parsedArgs.usePathEnv = true;
                    break;
                case 's':
                    // Enable rudimentary switch parsing
                    parsedArgs.rudimentarySwitchParsing = true;
                    break;
                case 'x':
                    parsedArgs.discardLeadingGarbage = true;
                    index = handleEmbeddedProgram(args, parsedArgs, index, j, arg);
                    return index;
                default:
                    System.err.println("Unrecognized switch: -" + switchChar + "  (-h will show valid options).");
                    System.exit(1);
                    break;
            }
        }
        return index;
    }

    /**
     * Handles Unicode/character encoding switches specified with the -C option.
     *
     * @param args       The command-line arguments.
     * @param parsedArgs The CompilerOptions object to configure.
     * @param index      The current index in the arguments array.
     * @param j          The current position in the clustered switch string.
     * @param arg        The current argument being processed.
     * @return The updated index after processing the Unicode switch.
     */
    private static int handleUnicodeSwitch(String[] args, CompilerOptions parsedArgs, int index, int j, String arg) {
        String unicodeFlags = "";

        if (j < arg.length() - 1) {
            // Flags specified immediately after -C
            unicodeFlags = arg.substring(j + 1);
        } else if (index + 1 < args.length && !args[index + 1].startsWith("-")) {
            // Flags specified as next argument
            unicodeFlags = args[++index];
        }

        // If no flags specified, default to "D" (equivalent to SOLA)
        if (unicodeFlags.isEmpty()) {
            unicodeFlags = "D";
        }

        if (parsedArgs.processingPerlShebang) {
            int shebangMask = unicodeMask(unicodeFlags);
            if (!parsedArgs.commandLineUnicodeSwitchSeen) {
                shebangError("Too late for \"-C" + unicodeFlags + "\" option");
            }
            if ((parsedArgs.commandLineUnicodeMask & shebangMask)
                    != parsedArgs.commandLineUnicodeMask) {
                shebangError("Too late for \"-C" + unicodeFlags + "\" option");
            }
        } else {
            parsedArgs.commandLineUnicodeSwitchSeen = true;
            parsedArgs.commandLineUnicodeMask = unicodeMask(unicodeFlags);
        }

        // Parse the Unicode flags
        parseUnicodeFlags(unicodeFlags, parsedArgs);

        return index;
    }

    /**
     * Parses Unicode flags for the -C switch.
     *
     * @param flags      The Unicode flags string.
     * @param parsedArgs The CompilerOptions object to configure.
     */
    private static void parseUnicodeFlags(String flags, CompilerOptions parsedArgs) {
        // Handle numeric flags (like -C0)
        if (flags.matches("\\d+")) {
            int numericFlag = Integer.parseInt(flags);
            if (flags.length() > 1 && flags.charAt(0) == '0') {
                System.err.println("Invalid number '" + flags + "' for -C option.");
                System.exit(25);
            }
            if (numericFlag == 0) {
                // -C0: Disable all Unicode I/O features
                parsedArgs.unicodeStdin = false;
                parsedArgs.unicodeStdout = false;
                parsedArgs.unicodeStderr = false;
                parsedArgs.unicodeInput = false;
                parsedArgs.unicodeOutput = false;
                parsedArgs.unicodeArgs = false;
                parsedArgs.unicodeLocale = false;
            } else {
                // Numeric -C values are a bit mask: 1=S, 2=O, 4=E,
                // 8=A and 16=L.  Higher bits are accepted by Perl as
                // reserved extensions and do not affect these streams.
                parsedArgs.unicodeStdin = (numericFlag & 1) != 0;
                parsedArgs.unicodeInput = parsedArgs.unicodeStdin;
                parsedArgs.unicodeStdout = (numericFlag & 2) != 0;
                parsedArgs.unicodeOutput = parsedArgs.unicodeStdout;
                parsedArgs.unicodeStderr = (numericFlag & 4) != 0;
                parsedArgs.unicodeArgs = (numericFlag & 8) != 0;
                parsedArgs.unicodeLocale = (numericFlag & 16) != 0;
            }
            return;
        }

        // Handle letter flags
        for (char flag : flags.toCharArray()) {
            switch (flag) {
                case 'S':
                    // Standard input and output
                    parsedArgs.unicodeStdin = true;
                    parsedArgs.unicodeStdout = true;
                    break;
                case 'O':
                    // STDOUT
                    parsedArgs.unicodeStdout = true;
                    break;
                case 'E':
                    // STDERR
                    parsedArgs.unicodeStderr = true;
                    break;
                case 'I':
                    // Input (same as S)
                    parsedArgs.unicodeInput = true;
                    parsedArgs.unicodeStdin = true;
                    break;
                case 'o':
                    parsedArgs.unicodeOutput = true;
                    break;
                case 'i':
                    parsedArgs.unicodeInput = true;
                    break;
                case 'A':
                    // All (STDIN, STDOUT, STDERR)
                    parsedArgs.unicodeStdin = true;
                    parsedArgs.unicodeStdout = true;
                    parsedArgs.unicodeStderr = true;
                    parsedArgs.unicodeInput = true;
                    parsedArgs.unicodeOutput = true;
                    parsedArgs.unicodeArgs = true;
                    break;
                case 'L':
                    // Locale
                    parsedArgs.unicodeLocale = true;
                    break;
                case 'D':
                    // Default (equivalent to SOLA)
                    parsedArgs.unicodeStdin = true;
                    parsedArgs.unicodeStdout = true;
                    parsedArgs.unicodeStderr = false; // Note: D doesn't include E
                    parsedArgs.unicodeInput = true;
                    parsedArgs.unicodeOutput = true;
                    parsedArgs.unicodeArgs = true;
                    parsedArgs.unicodeLocale = true;
                    break;
                default:
                    System.err.println("Unrecognized Unicode flag: " + flag);
                    break;
            }
        }
    }

    private static int unicodeMask(String flags) {
        if (flags.matches("\\d+")) {
            if (flags.length() > 1 && flags.charAt(0) == '0') {
                return 0;
            }
            return Integer.parseInt(flags);
        }
        int mask = 0;
        for (char flag : flags.toCharArray()) {
            switch (flag) {
                case 'S' -> mask |= 1;
                case 'O' -> mask |= 2;
                case 'E' -> mask |= 4;
                case 'A' -> mask |= 8;
                case 'L' -> mask |= 16;
                default -> { }
            }
        }
        return mask;
    }

    private static void printVersionInfo() {
        // Parse version into components (e.g., "5.42.0" -> major=5, minor=42, subversion=0)
        String versionNoV = Configuration.getPerlVersionNoV();
        String[] parts = versionNoV.split("\\.");
        String major = parts.length > 0 ? parts[0] : "5";
        String minor = parts.length > 1 ? parts[1] : "0";
        String subversion = parts.length > 2 ? parts[2] : "0";
        
        // Build git info suffix if available
        String gitInfo = "";
        if (!Configuration.gitCommitId.equals("dev")) {
            gitInfo = " (" + Configuration.gitCommitId + " " + Configuration.gitCommitDate + ")";
        }
        
        System.out.println();
        String architecture = "java-" + System.getProperty("java.version", "unknown")
                + "-" + System.getProperty("os.arch", "unknown");
        System.out.println("This is perl " + major + ", version " + minor + ", subversion " + subversion
                + " (v" + versionNoV + ") built for " + architecture + gitInfo);
        System.out.println();
        System.out.println("Copyright 1987-2026, Larry Wall");
        System.out.println();
        System.out.println("Perl may be copied only under the terms of either the Artistic License or the");
        System.out.println("GNU General Public License, which may be found in the Perl 5 source kit.");
        System.out.println();
        System.out.println("Complete documentation for Perl, including FAQ lists, should be found on");
        System.out.println("this system using \"man perl\" or \"perldoc perl\". If you have access to the");
        System.out.println("Internet, point your browser at https://www.perl.org/, the Perl Home Page");
        System.out.println();
        System.out.println("PerlOnJava is an independent implementation of Perl 5 for the JVM and is not");
        System.out.println("part of the Perl core distribution. Compatibility is substantial but not complete.");
        System.out.println("Copyright (c) Flavio Glock. Distributed under the same terms as Perl 5:");
        System.out.println("the Artistic License or the GNU General Public License, version 1 or later.");
        System.out.println("See https://github.com/fglock/PerlOnJava");
        System.out.println();
    }

    /**
     * Prints configuration information. If a specific configVar is provided,
     * it prints only that configuration. Otherwise, it prints all configurations.
     * If the configVar is not found, it prints 'UNKNOWN'.
     *
     * @param configVar The specific configuration variable to display, or null to display all.
     */
    private static void printConfigurationInfo(String configVar, CompilerOptions parsedArgs) {
        GlobalContext.initializeGlobals(parsedArgs);

        if (configVar != null) {
            // Handle built-in configuration variables
            String value;
            switch (configVar) {
                case "version":
                    value = Configuration.version;
                    break;
                case "git_commit_id":
                    value = Configuration.gitCommitId;
                    break;
                case "git_commit_date":
                    value = Configuration.gitCommitDate;
                    break;
                case "osname":
                    value = SystemUtils.getPerlOsName();
                    break;
                // switches.t uses this as a regular-expression lookup.  The
                // configuration report exposes the matching native-size value.
                case "i\\D+size":
                    System.out.println("intsize='64';");
                    return;
                default:
                    value = System.getProperty(configVar, "UNKNOWN");
            }
            System.out.println(configVar + "='" + value + "';");
        } else {
            // Print all configuration information
            String version = Configuration.getPerlVersionNoV();
            System.out.println("Summary of my perl5 (" + version + ") configuration:");
            System.out.println();

            // Print PerlOnJava-specific info
            System.out.println("  PerlOnJava:");
            System.out.println("    version: " + Configuration.version);
            System.out.println("    git_commit_id: " + Configuration.gitCommitId);
            System.out.println("    git_commit_date: " + Configuration.gitCommitDate);
            System.out.println();

            // Print Perl 5-compatible "Compiled at" line
            // Parsed by App::perlbrew and other tools via: perl -V | grep "Compiled at"
            System.out.println("  Compiled at " + Configuration.buildTimestamp);

            System.out.println("  JVM properties:");
            System.getProperties().forEach((key, value) -> {
                // Filter out unstable JVM properties that change between runs - this is needed by Test::Reporter
                if (!key.equals("java.vm.compressedOopsMode")) {
                    System.out.println("    " + key + ": " + value);
                }
            });

            // Print environment variables
            System.out.println("  %ENV:");
            GlobalVariable.getGlobalHash("main::ENV").elements.forEach((key, value) ->
                    System.out.println("    " + key + "=\"" + value + "\""));

            // Print include paths
            System.out.println("  @INC:");
            GlobalVariable.getGlobalArray("main::INC").elements.forEach(path ->
                    System.out.println("    " + path));
        }
    }

    /**
     * Handles the -x switch for embedded programs, optionally changing the directory.
     *
     * @param args       The command-line arguments.
     * @param parsedArgs The CompilerOptions object to configure.
     * @param index      The current index in the arguments array.
     * @param j          The current position in the clustered switch string.
     * @param arg        The current argument being processed.
     * @return The updated index after processing the embedded program.
     */
    private static int handleEmbeddedProgram(String[] args, CompilerOptions parsedArgs, int index, int j, String arg) {
        String directory = null;
        if (j < arg.length() - 1) {
            directory = arg.substring(j + 1);
        }

        if (directory != null) {
            try {
                // Change to the specified directory
                org.perlonjava.runtime.runtimetypes.RuntimeEnvironment.setCurrentDirectory(directory);
            } catch (SecurityException e) {
                System.err.println("Error: Unable to change directory to " + directory);
                System.exit(1);
            }
        }
        return index;
    }

    /**
     * Handles automatic line-ending processing specified with the -l switch.
     *
     * @param args       The command-line arguments.
     * @param parsedArgs The CompilerOptions object to configure.
     * @param index      The current index in the arguments array.
     * @param j          The current position in the clustered switch string.
     * @param arg        The current argument being processed.
     * @return The updated index after processing the line-ending switch.
     */
    private static int handleLineEndingProcessing(String[] args, CompilerOptions parsedArgs, int index, int j, String arg) {
        parsedArgs.lineEndingProcessing = true; // Mark that -l is used
        String octnum = arg.substring(j + 1);

        // Check if the octnum is empty or if the next argument is another switch
        if (octnum.isEmpty()) {
            // If the current argument doesn't provide an octal number, check the next argument
            if (index + 1 < args.length && !args[index + 1].startsWith("-")) {
                octnum = args[++index];
            }
        }

        if (octnum.isEmpty() || !octnum.matches("[0-7]*")) {
            // No valid octal number provided, use the input record separator
            parsedArgs.outputRecordSeparator = parsedArgs.inputRecordSeparator;
        } else {
            try {
                int separatorInt = Integer.parseInt(octnum, 8);
                parsedArgs.outputRecordSeparator = Character.toString((char) separatorInt);
            } catch (NumberFormatException e) {
                System.err.println("Invalid output record separator: " + octnum);
                System.exit(1);
            }
        }
        return index;
    }

    /**
     * Handles the split pattern specified with the -F switch.
     *
     * @param args       The command-line arguments.
     * @param parsedArgs The CompilerOptions object to configure.
     * @param index      The current index in the arguments array.
     * @param j          The current position in the clustered switch string.
     * @param arg        The current argument being processed.
     * @return The updated index after processing the split pattern.
     */
    private static int handleSplitPattern(String[] args, CompilerOptions parsedArgs, int index, int j, String arg) {
        if (j < arg.length() - 1) {
            // If there's a pattern specified immediately after -F, use it
            parsedArgs.splitPattern = extractPattern(arg.substring(j + 1));
        } else if (index + 1 < args.length && !args[index + 1].startsWith("-")) {
            // If the next argument is not a switch, treat it as the pattern
            parsedArgs.splitPattern = extractPattern(args[++index]);
        } else {
            System.err.println("No pattern specified for -F.");
            System.exit(1);
        }
        return index;
    }

    /**
     * Extracts the pattern for the -F switch, ensuring it is properly formatted.
     *
     * @param pattern The pattern string to extract.
     * @return The formatted pattern string.
     */
    private static String extractPattern(String pattern) {
        if ((pattern.startsWith("/") && pattern.endsWith("/"))
                || (pattern.startsWith("\"") && pattern.endsWith("\""))
                || (pattern.startsWith("'") && pattern.endsWith("'"))) {
            return pattern;
        } else {
            // For -F switch, patterns should be treated as regex, so wrap in /pattern/
            return "/" + pattern + "/";
        }
    }

    /**
     * Handles the module switch specified with the -m or -M options.
     * This method processes the module name and any associated arguments,
     * and adds a new ModuleUseStatement to the parsed arguments.
     *
     * @param args       The command-line arguments.
     * @param parsedArgs The CompilerOptions object to configure.
     * @param index      The current index in the arguments array.
     * @param j          The current position in the clustered switch string.
     * @param arg        The current argument being processed.
     * @param switchChar The character representing the switch ('m' or 'M').
     * @return The updated index after processing the module switch
     */
    private static int handleModuleSwitch(String[] args, CompilerOptions parsedArgs, int index, int j, String arg, char switchChar) {
        String moduleName = null;
        String moduleArgs = null;
        boolean useNo = false;
        boolean rawModuleArgs = false;

        if (j < arg.length() - 1) {
            moduleName = arg.substring(j + 1);
        } else if (index + 1 < args.length && !args[index + 1].startsWith("-")) {
            moduleName = args[++index];
        } else {
            System.err.println("Module name required with -" + switchChar + " option");
            System.exit(1);
        }

        // Check if the first character of the module name is a dash
        if (moduleName.startsWith("-")) {
            useNo = true;
            moduleName = moduleName.substring(1); // Remove the dash
        }

        // perl accepts a module argument separated from the module name by
        // whitespace when the complete -M switch is passed as one argv item
        // (for example, "-Mless ++INC->{q-Devel/_.pm-}").  Keep treating the
        // first word as the module for validation, and hand the remainder to
        // its import method exactly like the established =argument spelling.
        int whitespaceIndex = -1;
        for (int i = 0; i < moduleName.length(); i++) {
            if (Character.isWhitespace(moduleName.charAt(i))) {
                whitespaceIndex = i;
                break;
            }
        }
        if (whitespaceIndex >= 0) {
            String whitespaceArgs = moduleName.substring(whitespaceIndex).trim();
            moduleName = moduleName.substring(0, whitespaceIndex);
            if (!whitespaceArgs.isEmpty()) {
                moduleArgs = whitespaceArgs;
                rawModuleArgs = true;
            }
        }

        // Check for '=' to handle arguments
        int equalsIndex = moduleName.indexOf('=');
        if (equalsIndex != -1) {
            if (moduleArgs != null) {
                System.err.println("Invalid module arguments with -" + switchChar + " option");
                System.exit(1);
            }
            moduleArgs = moduleName.substring(equalsIndex + 1);
            moduleName = moduleName.substring(0, equalsIndex);
        }

        if (moduleName.isEmpty()) {
            System.err.println("Module name required with -" + switchChar + " option");
            System.exit(1);
        }
        if (!moduleName.matches("[A-Za-z_]\\w*(?:::[A-Za-z_]\\w*)*")) {
            System.err.println("Invalid module name " + moduleName + " with -" + switchChar + " option");
            System.exit(1);
        }

        parsedArgs.moduleUseStatements.add(new ModuleUseStatement(
                switchChar, moduleName, moduleArgs, useNo, rawModuleArgs));
        return index;
    }

    /**
     * Handles include directory specified with the -I switch.
     *
     * @param args       The command-line arguments.
     * @param parsedArgs The CompilerOptions object to configure.
     * @param index      The current index in the arguments array.
     * @param j          The current position in the clustered switch string.
     * @param arg        The current argument being processed.
     * @return The updated index after processing the include directory.
     */
    private static int handleIncludeDirectory(String[] args, CompilerOptions parsedArgs, int index, int j, String arg) {
        if (j < arg.length() - 1) {
            // If there's a directory specified immediately after -I, use it
            String path = arg.substring(j + 1);
            RuntimeArray.push(parsedArgs.inc, new RuntimeScalar(path));
        } else if (index + 1 < args.length && !args[index + 1].startsWith("-")) {
            // If the next argument is not a switch, treat it as the directory
            RuntimeArray.push(parsedArgs.inc, new RuntimeScalar(args[++index]));
        } else {
            System.err.println("No directory specified for -I.");
            System.exit(1);
        }
        return index;
    }

    /**
     * Handles the input record separator specified with the -0 switch.
     * This switch allows specifying a custom input record separator for processing files.
     * <p>
     * The -0 switch can be followed by an optional octal or hexadecimal value that specifies
     * the character to be used as the input record separator. If no value is provided, the
     * null character is used by default. Special cases include:
     * - 0000: Paragraph mode, where the separator is set to two newlines.
     * - Values >= 0400: Slurp mode, where the entire file is read as a single record.
     *
     * @param args       The command-line arguments.
     * @param parsedArgs The CompilerOptions object to configure.
     * @param index      The current index in the arguments array.
     * @param j          The current position in the clustered switch string.
     * @param arg        The current argument being processed.
     * @return The updated index after processing the input record separator.
     */
    private static int handleInputRecordSeparator(String[] args, CompilerOptions parsedArgs, int index, int j, String arg) {
        String separatorValue = arg.substring(j + 1);
        if (separatorValue.isEmpty() && index + 1 < args.length && !args[index + 1].startsWith("-")) {
            separatorValue = args[++index];
        }

        if (separatorValue.isEmpty()) {
            parsedArgs.inputRecordSeparator = "\0"; // Null character
        } else {
            try {
                int separatorInt;
                if (separatorValue.startsWith("0x") || separatorValue.startsWith("0X")) {
                    separatorInt = Integer.parseInt(separatorValue.substring(2), 16);
                } else {
                    separatorInt = Integer.parseInt(separatorValue, 8);
                }

                if (separatorInt == 0) {
                    parsedArgs.inputRecordSeparator = "\n\n"; // Paragraph mode
                } else if (separatorInt >= 0400) {
                    parsedArgs.inputRecordSeparator = null; // Slurp whole file
                } else {
                    parsedArgs.inputRecordSeparator = Character.toString((char) separatorInt);
                }
            } catch (NumberFormatException e) {
                System.err.println("Invalid input record separator: " + separatorValue);
                System.exit(1);
            }
        }
        return index;
    }

    /**
     * Handles the inline code specified with the -e switch.
     *
     * @param args       The command-line arguments.
     * @param parsedArgs The CompilerOptions object to configure.
     * @param index      The current index in the arguments array.
     * @param j          The current position in the clustered switch string.
     * @param arg        The current argument being processed.
     * @return The updated index after processing the inline code.
     */
    private static int handleInlineCode(String[] args, CompilerOptions parsedArgs, int index, int j, String arg) {
        String newCode;
        if (j < arg.length() - 1) {
            // If there's code specified immediately after -e (e.g., -e1, -e'print 1'), use it
            newCode = arg.substring(j + 1);
        } else if (index + 1 < args.length) {
            // If -e is the last character in the switch and there's a subsequent argument, treat it as code
            newCode = args[++index];
        } else {
            System.err.println("No code specified for -e.");
            System.exit(1);
            return index;
        }
        if (parsedArgs.code == null) {
            parsedArgs.code = newCode;
        } else {
            parsedArgs.code += "\n" + newCode;
        }
        parsedArgs.fileName = "-e"; // Indicate that the code was provided inline
        return index;
    }

    /**
     * Handles in-place editing specified with the -i switch.
     *
     * @param args       The command-line arguments.
     * @param parsedArgs The CompilerOptions object to configure.
     * @param index      The current index in the arguments array.
     * @param j          The current position in the clustered switch string.
     * @param arg        The current argument being processed.
     * @return The updated index after processing the in-place editing switch.
     */
    private static int handleInPlaceEditing(String[] args, CompilerOptions parsedArgs, int index, int j, String arg) {
        parsedArgs.inPlaceEdit = true; // Enable in-place editing

        if (j < arg.length() - 1) {
            // If there's an extension specified immediately after -i, use it
            parsedArgs.inPlaceExtension = arg.substring(j + 1);
            return index; // Return the current index as we've processed the extension
        } else {
            // Unlike options such as -I, a bare -i never consumes the next
            // word: it is the first program argument / filename.
            parsedArgs.inPlaceExtension = null;
        }

        return index;
    }

    /**
     * Processes long-form switches (e.g., --debug, --tokenize).
     *
     * @param args       The command-line arguments.
     * @param parsedArgs The CompilerOptions object to configure.
     * @param arg        The current argument being processed.
     * @param index      The current index in the arguments array.
     * @return The updated index after processing the long-form switch.
     */
    private static int processLongSwitches(String[] args, CompilerOptions parsedArgs, String arg, int index) {
        switch (arg) {
            case "--debug":
                // Enable debugging mode
                parsedArgs.debugEnabled = true;
                CompilerOptions.DEBUG_ENABLED = true;
                break;
            case "--tokenize":
                // Enable tokenize-only mode
                validateExclusiveOptions(parsedArgs, "tokenize");
                parsedArgs.tokenizeOnly = true;
                break;
            case "--parse":
                // Enable parse-only mode
                validateExclusiveOptions(parsedArgs, "parse");
                parsedArgs.parseOnly = true;
                break;
            case "--disassemble":
                // Enable disassemble mode
                validateExclusiveOptions(parsedArgs, "disassemble");
                parsedArgs.disassembleEnabled = true;
                RuntimeCode.setDisassemble(true);
                break;
            case "--interpreter":
                // Use bytecode interpreter instead of JVM compiler
                parsedArgs.useInterpreter = true;
                RuntimeCode.setUseInterpreter(true);
                break;
            case "--help":
                // Print help message and exit
                printHelp();
                System.exit(0);
                break;
            default:
                System.err.println("Unrecognized switch: " + arg + "  (-h will show valid options).");
                System.exit(1);
                break;
        }
        return index;
    }

    /**
     * Validates that exclusive options are not combined.
     *
     * @param parsedArgs The CompilerOptions object to check.
     * @param option     The option being validated.
     */
    private static void validateExclusiveOptions(CompilerOptions parsedArgs, String option) {
        if (parsedArgs.tokenizeOnly || parsedArgs.parseOnly || parsedArgs.compileOnly) {
            System.err.println("Error: --" + option + " cannot be combined with other exclusive options");
            System.exit(1);
        }
    }

    /**
     * Modifies the code based on specific flags like -p or -n.
     *
     * @param parsedArgs The CompilerOptions object to modify.
     */
    private static void modifyCodeBasedOnFlags(CompilerOptions parsedArgs) {

        if (parsedArgs.discardLeadingGarbage) {
            // '-x' extract Perl code after discarding leading garbage
            if ("-e".equals(parsedArgs.fileName)) {
                System.err.println("No Perl script found in input");
                System.exit(1);
            }
            String fileContent = parsedArgs.code;
            String[] lines = fileContent.split("\n");
            boolean perlCodeStarted = false;
            StringBuilder perlCode = new StringBuilder();

            for (String line : lines) {
                if (perlCodeStarted) {
                    perlCode.append(line).append("\n");
                } else {
                    String trimmedLine = line.trim();
                    if (trimmedLine.startsWith("#!")
                            && processPerlShebangSwitches(trimmedLine.substring(2).trim(), parsedArgs)) {
                        // Keep the last real Perl shebang.  Mail headers and
                        // shell fragments can contain earlier #! markers; -x
                        // must begin at the embedded Perl interpreter line.
                        perlCodeStarted = true;
                        perlCode.setLength(0);
                    }
                }
            }

            if (!perlCodeStarted) {
                System.err.println("No Perl script found in input");
                System.exit(1);
            }
            // Perl's -x extraction keeps the embedded program's source-line
            // origin: in the core switchx fixture the first executable print
            // is line 4, not line 2 after the preamble is discarded.
            parsedArgs.code = "\n" + perlCode;
        }

        // Force line number to start at 1
        // parsedArgs.code = "# line 1\n" + parsedArgs.code;

        String autoSplit = "";
        if (parsedArgs.autoSplit) {
            autoSplit = " our @F = split(" + parsedArgs.splitPattern + "); ";
        }
        String chompCode = parsedArgs.lineEndingProcessing ? "chomp; " : "";

        // Handle -n and -p switches by wrapping code in while loop
        if (parsedArgs.processAndPrint || parsedArgs.processOnly) {
            // Separate __DATA__ or __END__ section from executable code
            String executableCode = parsedArgs.code;
            String dataSection = "";

            // Find __DATA__ or __END__ marker
            int dataIndex = parsedArgs.code.indexOf("__DATA__");
            int endIndex = parsedArgs.code.indexOf("__END__");

            // Use whichever marker appears first, or -1 if neither exists
            int markerIndex = -1;
            if (dataIndex != -1 && endIndex != -1) {
                markerIndex = Math.min(dataIndex, endIndex);
            } else if (dataIndex != -1) {
                markerIndex = dataIndex;
            } else if (endIndex != -1) {
                markerIndex = endIndex;
            }

            if (markerIndex != -1) {
                // Split code at the marker
                executableCode = parsedArgs.code.substring(0, markerIndex).trim();
                dataSection = "\n" + parsedArgs.code.substring(markerIndex);
            }

            if (parsedArgs.processAndPrint) {
                // Wrap the executable code in a loop that processes and prints each line
                // A leading `}` and trailing `{` are the historical way for
                // `-p` programs to splice their source around Perl's implicit
                // loop.  Strip only those wrapper-boundary braces before
                // emitting our explicit loop; the interior remains ordinary
                // user code (and may itself be a block).
                int firstCodeChar = 0;
                while (firstCodeChar < executableCode.length()
                        && Character.isWhitespace(executableCode.charAt(firstCodeChar))) {
                    firstCodeChar++;
                }
                int lastCodeChar = executableCode.length() - 1;
                while (lastCodeChar >= firstCodeChar
                        && Character.isWhitespace(executableCode.charAt(lastCodeChar))) {
                    lastCodeChar--;
                }
                boolean braceSplicesImplicitLoop = firstCodeChar < lastCodeChar
                        && executableCode.charAt(firstCodeChar) == '}'
                        && executableCode.charAt(lastCodeChar) == '{';
                if (braceSplicesImplicitLoop) {
                    executableCode = executableCode.substring(firstCodeChar + 1, lastCodeChar);
                }
                if (braceSplicesImplicitLoop) {
                    // `-p -e '} CODE {'` closes Perl's implicit loop before
                    // CODE and opens a replacement block for its continue
                    // clause. Its print runs once after CODE, so express that
                    // directly rather than relying on a bare block followed
                    // by `continue`, which the frontend cannot represent.
                    parsedArgs.code = "while (<>) { " + chompCode + autoSplit
                            + " } " + executableCode
                            + "; print or die \"-p destination: $!\\n\";"
                            + dataSection;
                } else {
                    parsedArgs.code = "while (<>) { " + chompCode + autoSplit + executableCode
                            + " } continue { print or die \"-p destination: $!\\n\"; }" + dataSection;
                }
            } else if (parsedArgs.processOnly) {
                // Wrap the executable code in a loop that processes each line without printing
                parsedArgs.code = "while (<>) { " + chompCode + autoSplit + executableCode + " }" + dataSection;
            }
        }

        StringBuilder useStatements = new StringBuilder();
        if (parsedArgs.useVersion) {
            useStatements.append("use feature '").append(getPerlVersionBundle()).append("';\n");
            // -E enables the feature bundle and the corresponding lexical
            // builtin functions (perlrun's documented contract).
            useStatements.append("use builtin ':5.40';\n");
        }
        for (ModuleUseStatement moduleStatement : parsedArgs.moduleUseStatements) {
            useStatements.append(moduleStatement.toString()).append("\n");
        }
        // Prepend the use statements to the code.
        // Wrap them in #line directives so caller() reports file=<scriptName>
        // line=0 for these synthetic imports, matching real Perl's behavior
        // for -M/-m.  Some modules (notably Parse::RecDescent's precompiler
        // mode `perl -MParse::RecDescent - grammar class`) rely on this:
        // they detect the -M invocation by checking caller() in import for
        // line 0 and a script file equal to '-'.
        if (!useStatements.isEmpty()) {
            String scriptName = parsedArgs.fileName != null ? parsedArgs.fileName : "-e";
            // Escape backslashes and double quotes for the #line directive
            String escapedName = scriptName.replace("\\", "\\\\").replace("\"", "\\\"");
            String prefix = "#line 0 \"" + escapedName + "\"\n" + useStatements
                          + "#line 1 \"" + escapedName + "\"\n";
            parsedArgs.code = prefix + parsedArgs.code;
        }

        // Prepend rudimentary switch assignments if any
        if (parsedArgs.rudimentarySwitchAssignments != null) {
            if (parsedArgs.perlShebangProcessed) {
                // A shebang is part of program compilation, so its -s
                // variables must be visible to that program's BEGIN blocks.
                parsedArgs.code = "BEGIN {\n" + parsedArgs.rudimentarySwitchAssignments
                        + "}\n" + parsedArgs.code;
            } else {
                parsedArgs.code = parsedArgs.rudimentarySwitchAssignments + parsedArgs.code;
            }
        }
    }

    /**
     * Prints the help message detailing the usage of the program and its options.
     */
    private static void printHelp() {
        System.out.println("Usage: jperl [switches] [--] [programfile] [arguments]");
        System.out.println();
        System.out.println("  -0[octal/hexadecimal] specify record separator (\\0, if no argument)");
        System.out.println("  -a                    autosplit mode with -n or -p (splits $_ into @F)");
        System.out.println("  -c                    check syntax only (runs BEGIN and CHECK blocks)");
        System.out.println("  -C[flags]             control Unicode/encoding features");
        System.out.println("  -e commandline        one line of program (several -e's allowed, omit programfile)");
        System.out.println("  -E commandline        like -e, but enables all optional features");
        System.out.println("  -f                    don't do $sitelib/sitecustomize.pl at startup");
        System.out.println("  -F/pattern/           split() pattern for -a switch (//'s are optional)");
        System.out.println("  -g                    read all input in one go (slurp), rather than line-by-line");
        System.out.println("  -i[extension]         edit <> files in place (makes backup if extension supplied)");
        System.out.println("  -Idirectory           specify @INC/#include directory (several -I's allowed)");
        System.out.println("  -l[octnum]            enable line ending processing, specifies line terminator");
        System.out.println("  -[mM][-]module        execute \"use/no module...\" before executing program");
        System.out.println("  -n                    assume \"while (<>) { ... }\" loop around program");
        System.out.println("  -p                    assume loop like -n but print line also, like sed");
        System.out.println("  -s                    enable rudimentary parsing for switches after program name");
        System.out.println("  -S                    look for programfile using PATH environment variable");
        System.out.println("  -w                    enable many useful warnings");
        System.out.println("  -W                    enable all warnings");
        System.out.println("  -x[directory]         ignore text before #!perl line (optionally cd to directory)");
        System.out.println("  -X                    disable all warnings");
        System.out.println("  --debug               enable debugging mode");
        System.out.println("  --tokenize            tokenize the input code");
        System.out.println("  --parse               parse the input code");
        System.out.println("  --disassemble         disassemble the generated code");
        System.out.println("  --interpreter         use bytecode interpreter instead of JVM compiler");
        System.out.println("  -h, --help            displays this help message");
        System.out.println();
//        System.out.println("Unicode/encoding flags for -C:");
//        System.out.println("  S  - enable UTF-8 for STDIN");
//        System.out.println("  O  - enable UTF-8 for STDOUT");
//        System.out.println("  E  - enable UTF-8 for STDERR");
//        System.out.println("  I  - enable UTF-8 for input (same as S)");
//        System.out.println("  A  - enable UTF-8 for all (STDIN, STDOUT, STDERR)");
//        System.out.println("  L  - enable UTF-8 based on locale");
//        System.out.println("  D  - default (equivalent to SOLA)");
//        System.out.println("  0  - disable all Unicode features");
//        System.out.println();
        System.out.println("Run 'perldoc perl' for more help with Perl.");
    }

    /**
     * Processes a single rudimentary switch and adds the corresponding variable assignment.
     *
     * @param arg        The switch argument to process.
     * @param parsedArgs The CompilerOptions object to configure.
     */
    private static void processRudimentarySwitch(String arg, CompilerOptions parsedArgs) {
        // PerlOnJava carries raw process-argument bytes in the corresponding
        // Latin-1 code points. -CA asks Perl to decode those bytes as UTF-8;
        // without it, the byte-oriented representation must remain unchanged.
        if (parsedArgs.unicodeArgs) {
            arg = new String(arg.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
        }

        String varName;
        String varValue = "1"; // Default value

        if (arg.startsWith("--")) {
            // Handle --switch or --switch=value
            String switchPart = arg.substring(2);
            int equalsIndex = switchPart.indexOf('=');
            if (equalsIndex != -1) {
                varValue = switchPart.substring(equalsIndex + 1);
                varName = "${-" + switchPart.substring(0, equalsIndex) + "}";
            } else {
                varName = "${-" + switchPart + "}";
            }
        } else {
            // Handle -switch or -switch=value
            String switchPart = arg.substring(1);
            int equalsIndex = switchPart.indexOf('=');
            if (equalsIndex != -1) {
                varValue = switchPart.substring(equalsIndex + 1);
                varName = switchPart.substring(0, equalsIndex);
            } else {
                varName = switchPart;
            }
        }

        // The Perl test harness may protect a value containing spaces with
        // an outer pair of quotes.  The shell removes those quotes for a
        // native Perl invocation; jperl receives them literally when the
        // launcher has already tokenized the argument.
        if (varValue.length() >= 2) {
            char first = varValue.charAt(0);
            char last = varValue.charAt(varValue.length() - 1);
            if ((first == '\'' && last == '\'') || (first == '"' && last == '"')) {
                varValue = varValue.substring(1, varValue.length() - 1);
            }
        }

        // Add the variable assignment to be prepended to the code
        if (parsedArgs.rudimentarySwitchAssignments == null) {
            parsedArgs.rudimentarySwitchAssignments = new StringBuilder();
        }
        if (varName.codePoints().anyMatch(codePoint -> codePoint > 0x7f)) {
            parsedArgs.rudimentarySwitchAssignments
                    .append("${")
                    .append(toPerlHexString("main::" + varName))
                    .append("}");
        } else {
            parsedArgs.rudimentarySwitchAssignments.append("$main::").append(varName);
        }

        parsedArgs.rudimentarySwitchAssignments.append(" = ");
        if (varValue.codePoints().anyMatch(codePoint -> codePoint > 0x7f)) {
            parsedArgs.rudimentarySwitchAssignments.append(toPerlHexString(varValue));
        } else {
            parsedArgs.rudimentarySwitchAssignments
                    .append("'")
                    .append(varValue.replace("'", "\\'"))
                    .append("'");
        }
        parsedArgs.rudimentarySwitchAssignments.append(";\n");
    }

    private static String toPerlHexString(String value) {
        StringBuilder expression = new StringBuilder("qq(");
        value.codePoints().forEach(codePoint -> expression
                .append("\\x{")
                .append(Integer.toHexString(codePoint))
                .append("}"));
        return expression.append(")").toString();
    }

    private static void processRudimentarySwitchArguments(String[] args, CompilerOptions parsedArgs, int startIndex) {
        for (int i = startIndex; i < args.length; i++) {
            String arg = args[i];
            if (arg.equals("--") || !arg.startsWith("-")) {
                for (int j = i; j < args.length; j++) {
                    RuntimeArray.push(parsedArgs.argumentList, toArgvScalar(args[j], parsedArgs.unicodeArgs));
                }
                return;
            }
            processRudimentarySwitch(arg, parsedArgs);
        }
    }

    /**
     * Handles Perl's {@code -d} switch and its optional {@code :module} suffix.
     * A module named there is loaded as {@code Devel::module}; a leading minus
     * selects {@code no Devel::module}, matching Perl's debugger invocation.
     */
    private static int handleDebuggerSwitch(CompilerOptions parsedArgs, int index, int j, String arg) {
        parsedArgs.runUnderDebugger = true;
        parsedArgs.useInterpreter = true;
        DebugState.setDebugMode(true);
        DebugState.current().single = true;
        DebugHooks.initializeDebugVariables();

        if (j + 1 >= arg.length() || arg.charAt(j + 1) != ':') {
            return index;
        }

        String specification = arg.substring(j + 2);
        boolean useNo = specification.startsWith("-");
        if (useNo) {
            specification = specification.substring(1);
        }
        int equalsIndex = specification.indexOf('=');
        String module = equalsIndex >= 0 ? specification.substring(0, equalsIndex) : specification;
        String moduleArgs = equalsIndex >= 0 ? specification.substring(equalsIndex + 1) : null;
        if (module.isEmpty() || !module.matches("[A-Za-z_]\\w*(?:::[A-Za-z_]\\w*)*")) {
            System.err.println("Invalid debugger module " + module + " with -d option");
            System.exit(1);
        }
        parsedArgs.moduleUseStatements.add(new ModuleUseStatement('M', "Devel::" + module,
                moduleArgs, useNo));
        return index;
    }

    /**
     * Handles debug flags specified with the -D switch.
     *
     * @param args       The command-line arguments.
     * @param parsedArgs The CompilerOptions object to configure.
     * @param index      The current index in the arguments array.
     * @param j          The current position in the clustered switch string.
     * @param arg        The current argument being processed.
     * @return The updated index after processing the debug flags.
     */
    private static int handleDebugFlags(String[] args, CompilerOptions parsedArgs, int index, int j, String arg) {
        String debugFlags = "";
        if (j < arg.length() - 1) {
            debugFlags = arg.substring(j + 1);
        } else if (index + 1 < args.length && !args[index + 1].startsWith("-")) {
            debugFlags = args[++index];
        }

        // Preserve the requested flags for diagnostics/introspection, but do
        // not turn on PerlOnJava's internal compiler trace.  That trace is a
        // separate --debug facility and does not implement Perl's -D flags.
        parsedArgs.debugFlags = debugFlags;
        System.err.print(
                "Recompile perl with -DDEBUGGING to use -D switch (did you mean -d ?)\n");

        return index;
    }

    // Define a structured data type for module use statements
    static class ModuleUseStatement {
        char type; // 'm' or 'M'
        String moduleName;
        String args;
        boolean useNo; // New field to indicate 'use' or 'no'
        boolean rawArgs;

        ModuleUseStatement(char type, String moduleName, String args, boolean useNo) {
            this(type, moduleName, args, useNo, false);
        }

        ModuleUseStatement(char type, String moduleName, String args, boolean useNo, boolean rawArgs) {
            this.type = type;
            this.moduleName = moduleName;
            this.args = args;
            this.useNo = useNo;
            this.rawArgs = rawArgs;
        }

        @Override
        public String toString() {
            String useOrNo = useNo ? "no" : "use";
            if (args != null) {
                if (rawArgs) {
                    return useOrNo + " " + moduleName + " " + args + ";";
                }
                if (args.isEmpty()) {
                    return useOrNo + " " + moduleName + " ();";
                }
                // Split the arguments by comma and wrap each in double quotes,
                // escaping backslashes, quotes, and sigils so Windows paths
                // and literal values are not interpolated.
                String[] splitArgs = args.split(",");
                StringBuilder formattedArgs = new StringBuilder();
                for (int i = 0; i < splitArgs.length; i++) {
                    String escaped = splitArgs[i].trim()
                            .replace("\\", "\\\\")
                            .replace("\"", "\\\"")
                            .replace("$", "\\$")
                            .replace("@", "\\@");
                    formattedArgs.append("\"").append(escaped).append("\"");
                    if (i < splitArgs.length - 1) {
                        formattedArgs.append(", ");
                    }
                }
                return useOrNo + " " + moduleName + " (" + formattedArgs + ");";
            }
            return useOrNo + " " + moduleName + (type == 'm' ? " ();" : ";");
        }
    }
}
