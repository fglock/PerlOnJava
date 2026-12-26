package org.perlonjava.runtime.debugger;

import org.perlonjava.backend.bytecode.EvalStringHandler;
import org.perlonjava.backend.bytecode.InterpretedCode;
import org.perlonjava.backend.bytecode.InterpreterState;
import org.perlonjava.runtime.nativ.ffm.FFMPosix;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.GlobalContext;
import org.perlonjava.runtime.runtimetypes.ControlFlowType;
import org.perlonjava.runtime.runtimetypes.PerlExitException;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeBase;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;
import org.perlonjava.runtime.runtimetypes.RuntimeControlFlowList;
import org.perlonjava.runtime.runtimetypes.RuntimeContextType;
import org.perlonjava.runtime.runtimetypes.RuntimeHash;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;

/**
 * Debug hooks called by the DEBUG opcode in the interpreter.
 * <p>
 * All debugger logic is centralized here:
 * - Breakpoint checking
 * - Command input and parsing
 * - Step/next/continue control
 * <p>
 * This design keeps the interpreter loop clean and allows
 * the same hooks to be used by the JVM backend in the future.
 */
public class DebugHooks {

    private static final BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
    
    private static DebugRuntimeState state() {
        return DebugState.current();
    }

    /**
     * Route a bytecode call-site through DB::sub when a Perl debugger supplied
     * one.  This deliberately lives at the call opcode, rather than RuntimeCode
     * dispatch, so closure construction and internal runtime callbacks do not
     * appear as user subroutine entries.
     */
    public static RuntimeList dispatchSubroutine(RuntimeScalar target, RuntimeArray args,
                                                  int context) {
        return dispatchSubroutine(target, args, context, null);
    }

    /** Route a Perl overload method while exposing its overload slot name to DB::sub. */
    public static RuntimeList dispatchOverloadedSubroutine(RuntimeScalar target, RuntimeArray args,
                                                            int context, String debuggerName) {
        return dispatchSubroutine(target, args, context, debuggerName);
    }

    private static RuntimeList dispatchSubroutine(RuntimeScalar target, RuntimeArray args,
                                                   int context, String debuggerName) {
        DebugRuntimeState state = state();
        // Fast path: no debugger active and not inside DB::sub dispatch.
        if (!state.debugMode && !state.dispatchingDbSub) {
            return null;
        }
        RuntimeScalar selectedTarget = debuggerTargetCode(target);
        if (selectedTarget == null
                && isCurrentDebuggerTarget(target, state.debuggerTargetCode)) {
            selectedTarget = state.debuggerTargetCode;
        }
        if (state.dispatchingDbSub && selectedTarget != null
                && isCurrentDebuggerTarget(selectedTarget, state.debuggerTargetCode)) {
            // DB::sub may invoke its selected target with an ordinary call
            // (&$DB::sub), not only with goto. The target body is user code and
            // its nested calls must be visible to DB::sub; suppress only the
            // one dispatch that would re-enter the hook for the selected target.
            boolean savedDispatchingDbSub = state.dispatchingDbSub;
            boolean savedSkipNextDispatch = state.skipNextDbSubDispatch;
            state.dispatchingDbSub = false;
            state.skipNextDbSubDispatch = true;
            try {
                return RuntimeCode.apply(selectedTarget, args, context);
            } finally {
                state.skipNextDbSubDispatch = savedSkipNextDispatch;
                state.dispatchingDbSub = savedDispatchingDbSub;
            }
        }
        if (!state.debugMode || state.dispatchingDbSub) {
            return null;
        }
        if (state.skipNextDbSubDispatch) {
            state.skipNextDbSubDispatch = false;
            return null;
        }
        RuntimeScalar debuggerSub = GlobalVariable.getGlobalCodeRef("DB::sub");
        if (debuggerSub.type != org.perlonjava.runtime.runtimetypes.RuntimeScalarType.CODE
                || !(debuggerSub.value instanceof RuntimeCode debuggerCode)
                || !debuggerCode.defined()) {
            return null;
        }
        if (target.type == org.perlonjava.runtime.runtimetypes.RuntimeScalarType.CODE
                && target.value instanceof RuntimeCode targetCode
                && "DB".equals(targetCode.packageName)) {
            return null;
        }
        // A nameless compiler CV may be executed while materializing a named
        // lexical CV (for example, a state sub); that implementation call is
        // not a debugger subroutine entry.  A lexical sub has an explicit
        // source-level display name, including when its body is closure-backed.
        if (target.type == org.perlonjava.runtime.runtimetypes.RuntimeScalarType.CODE
                && target.value instanceof RuntimeCode targetCode
                && !targetCode.lexicalSubDisplayName
                && (targetCode.subName == null || targetCode.subName.isEmpty())) {
            return null;
        }
        state.dispatchingDbSub = true;
        RuntimeList result;
        RuntimeScalar debuggerTarget = debuggerName == null
                ? debuggerTarget(target) : new RuntimeScalar(debuggerName);
        GlobalVariable.getGlobalVariable("DB::sub").set(debuggerTarget);
        state.debuggerTargetCode = target;
        try {
            // Invoke the debugger CV directly so its `goto &$DB::sub` marker
            // reaches the code below. The generic RuntimeCode.apply facade
            // consumes tail calls internally, which would keep this guard set
            // throughout the delegated user's body and hide nested calls.
            result = debuggerCode.apply(args, context);
        } finally {
            state.debuggerTargetCode = null;
            state.dispatchingDbSub = false;
        }
        if (result instanceof RuntimeControlFlowList flow
                && flow.getControlFlowType() == ControlFlowType.TAILCALL) {
            // The next apply is the debugger's `goto &$DB::sub` target. Do
            // not route that same target back through DB::sub, but restore
            // dispatch before its body runs so nested user calls are traced.
            state.skipNextDbSubDispatch = true;
        }
        return RuntimeCode.resolveTailCalls(result, context);
    }

    private static boolean isCurrentDebuggerTarget(RuntimeScalar target, RuntimeScalar selected) {
        if (target == null || selected == null) return false;
        if (target == selected) return true;
        if (target.type == org.perlonjava.runtime.runtimetypes.RuntimeScalarType.CODE
                && selected.type == org.perlonjava.runtime.runtimetypes.RuntimeScalarType.CODE) {
            if (target.value == selected.value) return true;
            if (target.value instanceof RuntimeCode targetCode
                    && selected.value instanceof RuntimeCode selectedCode) {
                String targetPackage = targetCode.packageName == null ? "main" : targetCode.packageName;
                String selectedPackage = selectedCode.packageName == null ? "main" : selectedCode.packageName;
                return targetPackage.equals(selectedPackage)
                        && targetCode.subName != null
                        && targetCode.subName.equals(selectedCode.subName);
            }
            return false;
        }
        if ((target.type == org.perlonjava.runtime.runtimetypes.RuntimeScalarType.STRING
                || target.type == org.perlonjava.runtime.runtimetypes.RuntimeScalarType.BYTE_STRING)
                && selected.type == org.perlonjava.runtime.runtimetypes.RuntimeScalarType.CODE
                && selected.value instanceof RuntimeCode code
                && code.subName != null && !code.subName.isEmpty()) {
            return debuggerTarget(selected).toStringNoOverload().equals(target.toStringNoOverload());
        }
        return false;
    }

    /** Return the live target while DB::sub resolves its debugger-visible name. */
    public static RuntimeScalar debuggerTargetCode(RuntimeScalar scalar) {
        DebugRuntimeState state = state();
        return state.dispatchingDbSub
                && scalar == GlobalVariable.getGlobalVariable("DB::sub")
                ? state.debuggerTargetCode : null;
    }

    /** Whether code is currently being evaluated from the PERL5DB bootstrap. */
    public static boolean isExecutingPerl5db() {
        return state().executingPerl5db;
    }

    /**
     * Apply Perl's optional DB::goto hook for {@code goto &sub}.  The hook
     * receives the target in $DB::sub and selects the effective target through
     * the global $_, matching perl5's debugger protocol.
     */
    public static RuntimeScalar dispatchGoto(RuntimeScalar target, int context) {
        if (!state().debugMode
                || (GlobalVariable.getGlobalVariable(GlobalContext.encodeSpecialVar("P")).getInt() & 0x80) == 0) {
            return null;
        }
        RuntimeScalar debuggerGoto = GlobalVariable.getGlobalCodeRef("DB::goto");
        if (debuggerGoto.type != org.perlonjava.runtime.runtimetypes.RuntimeScalarType.CODE
                || !(debuggerGoto.value instanceof RuntimeCode code) || !code.defined()) {
            return null;
        }
        // Named package CVs use their Perl name, while lexical CVs must remain
        // references so DB::goto can pass them through $_ without stringifying.
        RuntimeScalar debuggerTarget = target.type == org.perlonjava.runtime.runtimetypes.RuntimeScalarType.CODE
                && target.value instanceof RuntimeCode targetCode
                && targetCode.lexicalSubDisplayName
                ? new RuntimeScalar(target)
                : debuggerTarget(target);
        GlobalVariable.getGlobalVariable("DB::sub").set(debuggerTarget);
        RuntimeCode.apply(debuggerGoto, new RuntimeArray(), context);
        // $_ is a mutable global cell.  Tail-call markers retain a value, not
        // a variable slot, so detach its selected coderef before the enclosing
        // DB::goto scope unwinds.  Retain the original lexical cell when the
        // debugger selected the original target: it owns the capture lifetime
        // that the abandoned goto frame is about to release.
        RuntimeScalar selected = new RuntimeScalar(GlobalVariable.getGlobalVariable("main::_"));
        // DB::goto commonly assigns $_ = $DB::sub.  $DB::sub deliberately
        // stringifies named CVs for debugger compatibility, so retain the live
        // lexical CV rather than attempting a global symbolic lookup.
        if (target.type == org.perlonjava.runtime.runtimetypes.RuntimeScalarType.CODE
                && selected.toString().equals(debuggerTarget.toString())) {
            return target;
        }
        selected = selected.codeDerefNonStrict("main");
        if (selected.type == org.perlonjava.runtime.runtimetypes.RuntimeScalarType.CODE) {
            if (target.type == org.perlonjava.runtime.runtimetypes.RuntimeScalarType.CODE
                    && selected.value == target.value) {
                return target;
            }
            return selected;
        }
        // A DB::goto hook is allowed to observe without replacing the target.
        // In that case $_ remains a non-CV and perl executes the original goto.
        return target;
    }

    /**
     * Main debug hook called by DEBUG opcode.
     * Checks if we should stop and handles debugger interaction.
     *
     * @param filename  Current source filename
     * @param line      Current line number (1-based)
     * @param code      Current InterpretedCode (for expression evaluation)
     * @param registers Current register array (for variable access)
     * @param siteIndex Index into evalSiteRegistries for lexical variable access
     */
    public static void debug(String filename, int line, InterpretedCode code, RuntimeBase[] registers, int siteIndex) {
        // A -d:Module debugger is loaded before its hook is usable. Its own
        // statements are implementation detail, not steps in the program
        // being debugged.
        if (isDebuggerBootstrapFile(filename)) {
            return;
        }
        // Execute PERL5DB on first call (defines user's DB::DB if set)
        DebugRuntimeState state = state();
        if (!state.perl5dbExecuted) {
            state.perl5dbExecuted = true;
            executePERL5DB();
        }
        
        // Store context for expression evaluation
        state.currentCode = code;
        state.currentRegisters = registers;
        state.currentSiteIndex = siteIndex;
        
        // Sync from Perl $DB::single variable to DebugState
        if (!state.syncingVariables) {
            state.syncingVariables = true;
            try {
                syncFromPerlVariables();
            } finally {
                state.syncingVariables = false;
            }
        }
        
        // Sync %DB::sub with any newly compiled subroutines
        syncDbSub();
        
        // Update current location
        state.currentFile = filename;
        state.currentLine = line;
        
        // Update Perl debug variables
        GlobalVariable.getGlobalVariable("DB::filename").set(filename);
        GlobalVariable.getGlobalVariable("DB::line").set(line);

        // Check if we should stop
        if (!DebugState.shouldStop(filename, line) && !hasSourceBreakpoint(filename, line)) {
            return;
        }

        // Check for quit flag
        if (state.quit) {
            // EOF from a non-interactive stdin ends the debugger command loop.
            // Do not terminate the hosting JVM: Gradle test workers and other
            // embedded callers must be allowed to finish normally. The
            // explicit `q` command still exits through handleQuit().
            return;
        }

        // Populate @DB::args with current frame's arguments
        RuntimeArray dbArgs = GlobalVariable.getGlobalArray("DB::args");
        RuntimeArray frameArgs = DebugState.getArgsForFrame(0);
        if (frameArgs != null) {
            dbArgs.setFromList(frameArgs.getList());
        } else {
            dbArgs.setFromList(new RuntimeList());
        }

        // A debugger supplied through -d:Module installs DB::DB during its
        // compile-time import, before the first DEBUG opcode.  Detect that
        // hook here as well as the PERL5DB path below.
        if (state().hasCustomDebugger || hasDefinedDbDb()) {
            state().hasCustomDebugger = true;
            if (!state().dispatchingDbDb) {
                state().dispatchingDbDb = true;
                try {
                    callUserDbDb();
                } finally {
                    state().dispatchingDbDb = false;
                }
            }
            return;
        }

        // Check if stdin is interactive - if not, die instead of hanging
        // Use POSIX isatty() to check if file descriptor 0 (stdin) is a terminal
        boolean isInteractive = true;
        try {
            isInteractive = FFMPosix.get().isatty(0) != 0;
        } catch (Exception e) {
            // If isatty check fails, fall back to System.console() check
            isInteractive = System.console() != null;
        }
        if (!isInteractive) {
            // -d:Module loads the debugger through ordinary compile-time
            // require/use.  Those library files are compiled before Module
            // gets a chance to install DB::DB, so stopping here would prevent
            // a noninteractive debugger from ever bootstrapping.
            if (isDebuggerBootstrapFile(filename)) {
                return;
            }
            // A program may install DB::DB later (including after a debugger
            // module has created only the glob). Main reports a persistent
            // undefined DB::DB after execution has had that chance.
            return;
        }

        // Get source line for display
        String sourceLine = DebugState.getSourceLine(filename, line);
        
        // Get current package name and subroutine name
        String packageName = InterpreterState.currentPackage.get().toString();
        String subName = DebugState.getCurrentSubName();

        // Display current location (format matches Perl: "package::sub(file:line):\nline:  code")
        // subName already includes package prefix (e.g., "main::foo"), so use it directly
        // If no subroutine name, shows "main::(file:line):", otherwise "main::foo(file:line):"
        if (subName.isEmpty()) {
            System.out.printf("%s::(%s:%d):%n", packageName, filename, line);
        } else {
            System.out.printf("%s(%s:%d):%n", subName, filename, line);
        }
        System.out.printf("%d:\t%s%n", line, sourceLine.trim());

        // Enter command loop
        commandLoop();
    }
    
    /**
     * Execute PERL5DB environment variable if set.
     * This allows users to define custom DB::DB subroutines.
     */
    private static void executePERL5DB() {
        String perl5db = System.getenv("PERL5DB");
        if (perl5db == null || perl5db.isEmpty()) {
            return;
        }
        
        state().hasCustomDebugger = true;
        
        // Execute PERL5DB code in DB package context
        try {
            // Temporarily disable debug mode to avoid infinite recursion
            boolean savedDebugMode = state().debugMode;
            state().debugMode = false;
            state().executingPerl5db = true;
            try {
                // Wrap in package DB to ensure subs are defined there
                String wrappedCode = "package DB; " + perl5db;
                EvalStringHandler.evalString(wrappedCode, new RuntimeBase[0], "<DB>", 1);
            } finally {
                state().executingPerl5db = false;
                state().debugMode = savedDebugMode;
            }
        } catch (Exception e) {
            // If PERL5DB execution fails, fall back to interactive debugger
            state().hasCustomDebugger = false;
            System.err.println("Warning: Error executing PERL5DB: " + e.getMessage());
        }
    }
    
    /**
     * Call user-defined DB::DB subroutine.
     */
    private static void callUserDbDb() {
        try {
            RuntimeScalar dbDb = GlobalVariable.getGlobalCodeRef("DB::DB");
            if (dbDb.getDefinedBoolean()) {
                RuntimeCode.apply(dbDb, new RuntimeArray(), RuntimeContextType.VOID);
            }
        } catch (PerlExitException e) {
            // exit() from a debugger callback terminates the debugged program;
            // it is control flow, not a debugger callback failure.
            throw e;
        } catch (Exception e) {
            // Ignore errors in user's DB::DB - Perl does this too
        }
    }

    private static boolean hasDefinedDbDb() {
        RuntimeScalar dbDb = GlobalVariable.getGlobalCodeRef("DB::DB");
        return dbDb.type == org.perlonjava.runtime.runtimetypes.RuntimeScalarType.CODE
                && dbDb.value instanceof RuntimeCode code
                && code.defined();
    }

    /**
     * Perl exposes debugger breakpoints through the hash associated with its
     * source array: {@code ${"_<" . $file}{line}}.  A debugger is not
     * required to alias that hash to %DB::dbline, so consult it directly.
     */
    private static boolean hasSourceBreakpoint(String filename, int line) {
        // A Perl symbolic reference without an explicit package name resolves
        // in main, as does ${q(_<).__FILE__}{LINE}.  Source arrays and their
        // companion breakpoint hashes therefore live in main::_<FILE>.
        String sourceHashName = "main::_<" + filename;
        if (!GlobalVariable.existsGlobalHash(sourceHashName)) {
            return false;
        }
        return GlobalVariable.getGlobalHash(sourceHashName)
                .get(Integer.toString(line)).getBoolean();
    }

    /** Perl debugger modules observe $DB::sub as a named callable, not Java's CODE(...) rendering. */
    private static RuntimeScalar debuggerTarget(RuntimeScalar target) {
        if (target.type == org.perlonjava.runtime.runtimetypes.RuntimeScalarType.CODE
                && target.value instanceof RuntimeCode code
                && code.subName != null && !code.subName.isEmpty()) {
            String packageName = code.packageName == null || code.packageName.isEmpty()
                    ? "main" : code.packageName;
            return new RuntimeScalar(packageName + "::" + code.subName);
        }
        return new RuntimeScalar(target);
    }

    private static boolean isDebuggerBootstrapFile(String filename) {
        return filename != null
                && (filename.startsWith("jar:") || filename.startsWith("jar-resource:")
                || filename.contains("/Devel/")
                || filename.contains("\\Devel\\"));
    }

    /**
     * Command loop - reads and executes debugger commands.
     * Returns when execution should continue.
     */
    private static void commandLoop() {
        while (true) {
            System.out.printf("  DB<%d> ", state().commandCounter);
            System.out.flush();

            String input;
            try {
                input = reader.readLine();
            } catch (IOException e) {
                // EOF or error - quit
                state().quit = true;
                return;
            }

            if (input == null) {
                // EOF - quit
                state().quit = true;
                return;
            }

            input = input.trim();

            // Empty input or just Enter - repeat last command (default: step)
            if (input.isEmpty()) {
                input = "n";  // Default to next/step
            }

            // Parse and execute command
            if (executeCommand(input)) {
                state().commandCounter++;  // Increment after command that resumes execution
                return;  // Command indicates we should resume execution
            }
        }
    }

    /**
     * Execute a debugger command.
     *
     * @param cmd The command string
     * @return true if execution should resume, false to stay in command loop
     */
    private static boolean executeCommand(String cmd) {
        // Get just the first character/word for command dispatch
        char cmdChar = cmd.charAt(0);
        String args = cmd.length() > 1 ? cmd.substring(1).trim() : "";

        switch (cmdChar) {
            case 'n':  // next - step over
                return handleNext(args);

            case 's':  // step - step into
                return handleStep(args);

            case 'r':  // return - step out
                return handleReturn(args);

            case 'c':  // continue
                return handleContinue(args);

            case 'q':  // quit
                return handleQuit(args);

            case 'l':  // list source
                handleList(args);
                return false;

            case '.':  // show current line
                handleShowCurrent();
                return false;

            case 'T':  // stack trace
                handleStackTrace();
                return false;

            case 'h':  // help
            case '?':
                handleHelp();
                return false;

            case 'b':  // breakpoint
                handleBreakpoint(args);
                return false;

            case 'B':  // delete breakpoint
                handleDeleteBreakpoint(args);
                return false;

            case 'L':  // list breakpoints
                handleListBreakpoints();
                return false;

            case 'p':  // print expression
                handlePrint(args);
                return false;

            case 'x':  // dump expression
                handleDump(args);
                return false;

            default:
                // Unknown command - could be Perl expression to evaluate
                // For now, just show help
                System.out.println("Unknown command: " + cmd);
                System.out.println("Type 'h' for help");
                return false;
        }
    }

    /**
     * Handle 'n' (next) command - step over subroutine calls.
     */
    private static boolean handleNext(String args) {
        // Set step-over depth to current depth
        // DEBUG hook will skip while callDepth > stepOverDepth
        state().stepOverDepth = state().callDepth;
        state().stepOutDepth = -1;
        state().single = true;
        syncToPerlVariables();
        return true;
    }

    /**
     * Handle 's' (step) command - step into subroutine calls.
     */
    private static boolean handleStep(String args) {
        // Disable step-over/step-out, enable single-step
        state().stepOverDepth = -1;
        state().stepOutDepth = -1;
        state().single = true;
        syncToPerlVariables();
        return true;
    }

    /**
     * Handle 'r' (return) command - step out of current subroutine.
     */
    private static boolean handleReturn(String args) {
        // Set step-out depth to current depth
        // DEBUG hook will skip until callDepth < stepOutDepth
        state().stepOutDepth = state().callDepth;
        state().stepOverDepth = -1;
        state().single = true;
        syncToPerlVariables();
        return true;
    }

    /**
     * Handle 'c' (continue) command - run until breakpoint or end.
     */
    private static boolean handleContinue(String args) {
        // Disable single-step, step-over, step-out
        state().single = false;
        state().stepOverDepth = -1;
        state().stepOutDepth = -1;

        // If argument provided, it's a line number for one-time breakpoint
        if (!args.isEmpty()) {
            try {
                int targetLine = Integer.parseInt(args);
                String key = state().currentFile + ":" + targetLine;
                // Use one-time breakpoint so it's removed after being hit
                state().oneTimeBreakpoints.add(key);
            } catch (NumberFormatException e) {
                System.out.println("Invalid line number: " + args);
                return false;
            }
        }

        syncToPerlVariables();
        return true;
    }

    /**
     * Handle 'q' (quit) command - exit the program.
     */
    private static boolean handleQuit(String args) {
        System.out.println("Debugger exiting.");
        System.exit(0);
        return true;  // Never reached
    }

    /**
     * Handle 'l' (list) command - show source code.
     */
    private static void handleList(String args) {
        String file = state().currentFile;
        int centerLine = state().currentLine;
        int range = 5;  // Show 5 lines before and after

        // Parse args for line range
        if (!args.isEmpty()) {
            try {
                if (args.contains("-")) {
                    String[] parts = args.split("-");
                    int start = Integer.parseInt(parts[0].trim());
                    int end = Integer.parseInt(parts[1].trim());
                    showLines(file, start, end);
                    return;
                } else {
                    centerLine = Integer.parseInt(args);
                }
            } catch (NumberFormatException e) {
                System.out.println("Invalid line specification: " + args);
                return;
            }
        }

        int start = Math.max(1, centerLine - range);
        int end = centerLine + range;
        showLines(file, start, end);
    }

    /**
     * Show source lines from file.
     */
    private static void showLines(String file, int start, int end) {
        String[] lines = state().sourceLines.get(file);
        if (lines == null) {
            System.out.println("No source available for: " + file);
            return;
        }

        end = Math.min(end, lines.length - 1);
        for (int i = start; i <= end; i++) {
            String marker = (i == state().currentLine) ? "==>" : "   ";
            String bpMarker = state().breakpoints.contains(file + ":" + i) ? "b" : " ";
            String line = (i < lines.length && lines[i] != null) ? lines[i] : "";
            System.out.printf("%s%s%4d:\t%s%n", marker, bpMarker, i, line);
        }
    }

    /**
     * Handle '.' command - show current line.
     */
    private static void handleShowCurrent() {
        String sourceLine = DebugState.getSourceLine(state().currentFile, state().currentLine);
        System.out.printf("%s:%d:\t%s%n",
                state().currentFile,
                state().currentLine,
                sourceLine);
    }

    /**
     * Handle 'b' (breakpoint) command - set a breakpoint.
     */
    private static void handleBreakpoint(String args) {
        int line;
        String file = state().currentFile;

        if (args.isEmpty()) {
            // Breakpoint at current line
            line = state().currentLine;
        } else if (args.contains(":")) {
            // file:line format
            String[] parts = args.split(":", 2);
            file = parts[0];
            try {
                line = Integer.parseInt(parts[1].trim());
            } catch (NumberFormatException e) {
                System.out.println("Invalid line number: " + parts[1]);
                return;
            }
        } else {
            // Just line number
            try {
                line = Integer.parseInt(args.trim());
            } catch (NumberFormatException e) {
                System.out.println("Invalid line number: " + args);
                return;
            }
        }

        String key = file + ":" + line;
        state().breakpoints.add(key);
        System.out.println("Breakpoint set at " + key);
    }

    /**
     * Handle 'B' (delete breakpoint) command.
     */
    private static void handleDeleteBreakpoint(String args) {
        if (args.equals("*")) {
            // Delete all breakpoints
            state().breakpoints.clear();
            System.out.println("All breakpoints deleted");
            return;
        }

        int line;
        String file = state().currentFile;

        if (args.isEmpty()) {
            line = state().currentLine;
        } else if (args.contains(":")) {
            String[] parts = args.split(":", 2);
            file = parts[0];
            try {
                line = Integer.parseInt(parts[1].trim());
            } catch (NumberFormatException e) {
                System.out.println("Invalid line number: " + parts[1]);
                return;
            }
        } else {
            try {
                line = Integer.parseInt(args.trim());
            } catch (NumberFormatException e) {
                System.out.println("Invalid line number: " + args);
                return;
            }
        }

        String key = file + ":" + line;
        if (state().breakpoints.remove(key)) {
            System.out.println("Breakpoint deleted at " + key);
        } else {
            System.out.println("No breakpoint at " + key);
        }
    }

    /**
     * Handle 'L' (list breakpoints) command.
     */
    private static void handleListBreakpoints() {
        if (state().breakpoints.isEmpty()) {
            System.out.println("No breakpoints set");
            return;
        }

        System.out.println("Breakpoints:");
        for (String bp : state().breakpoints) {
            System.out.println("  " + bp);
        }
    }

    /**
     * Handle 'T' (stack trace) command - show call stack.
     */
    private static void handleStackTrace() {
        Throwable t = new Throwable();
        java.util.ArrayList<java.util.ArrayList<String>> stackTrace =
                org.perlonjava.runtime.runtimetypes.ExceptionFormatter.formatException(t);

        if (stackTrace.isEmpty()) {
            System.out.println("(no stack trace available)");
            return;
        }

        // Skip the first frame (handleStackTrace itself)
        for (int i = 1; i < stackTrace.size(); i++) {
            java.util.ArrayList<String> frame = stackTrace.get(i);
            String pkg = frame.get(0);
            String file = frame.get(1);
            String line = frame.get(2);
            String sub = (frame.size() > 3 && frame.get(3) != null) ? frame.get(3) : "(main)";

            // Format: . = pkg::sub() called from file line N
            if (i == 1) {
                System.out.printf(". = %s::%s() called from %s line %s%n", pkg, sub, file, line);
            } else {
                System.out.printf("@ = %s::%s() called from %s line %s%n", pkg, sub, file, line);
            }
        }
    }

    /**
     * Handle 'h' (help) command.
     */
    private static void handleHelp() {
        System.out.println("Debugger commands:");
        System.out.println("  n          Next (step over) - execute until next statement");
        System.out.println("  s          Step into - step into subroutine calls");
        System.out.println("  r          Return - step out of current subroutine");
        System.out.println("  c [line]   Continue - run until breakpoint or line");
        System.out.println("  q          Quit - exit the debugger");
        System.out.println("  T          Stack trace - show call stack");
        System.out.println("  l [range]  List source (e.g., 'l 10-20' or 'l 15')");
        System.out.println("  .          Show current line");
        System.out.println("  b [line]   Set breakpoint (e.g., 'b 10' or 'b file.pl:10')");
        System.out.println("  B [line]   Delete breakpoint ('B *' deletes all)");
        System.out.println("  L          List all breakpoints");
        System.out.println("  p expr     Print expression result");
        System.out.println("  x expr     Dump expression (structured output)");
        System.out.println("  h or ?     Show this help");
        System.out.println("");
        System.out.println("Press Enter to repeat last command (default: n)");
    }

    /**
     * Handle 'p' (print) command - evaluate and print expression.
     */
    private static void handlePrint(String expr) {
        if (expr.isEmpty()) {
            System.out.println("Usage: p <expression>");
            return;
        }

        // Temporarily disable debug mode during expression evaluation
        boolean savedDebugMode = state().debugMode;
        state().debugMode = false;
        
        try {
            // Look up the site-specific variable registry for lexical variable access
            java.util.Map<String, Integer> siteRegistry = null;
            DebugRuntimeState state = state();
            if (state.currentSiteIndex >= 0 && state.currentCode.evalSiteRegistries != null
                    && state.currentSiteIndex < state.currentCode.evalSiteRegistries.size()) {
                siteRegistry = state.currentCode.evalSiteRegistries.get(state.currentSiteIndex);
            }
            
            // Evaluate the expression using eval in scalar context
            RuntimeScalar result = EvalStringHandler.evalString(
                    expr,
                    state.currentCode,
                    state.currentRegisters,
                    state().currentFile,
                    state().currentLine,
                    RuntimeContextType.SCALAR,
                    siteRegistry
            );
            
            // Check if eval had an error
            RuntimeScalar evalError = GlobalVariable.getGlobalVariable("main::@");
            if (evalError.getDefinedBoolean() && !evalError.toString().isEmpty()) {
                System.out.println("Error: " + evalError.toString().trim());
            } else {
                // Print the result (like Perl's print)
                System.out.println(result.toString());
            }
        } catch (Exception e) {
            System.out.println("Error evaluating expression: " + e.getMessage());
        } finally {
            // Restore debug mode
            state().debugMode = savedDebugMode;
        }
    }

    /**
     * Handle 'x' (dump) command - evaluate and dump expression structure.
     */
    private static void handleDump(String expr) {
        if (expr.isEmpty()) {
            System.out.println("Usage: x <expression>");
            return;
        }

        // Temporarily disable debug mode during expression evaluation
        boolean savedDebugMode = state().debugMode;
        state().debugMode = false;
        
        try {
            // Look up the site-specific variable registry for lexical variable access
            java.util.Map<String, Integer> siteRegistry = null;
            DebugRuntimeState state = state();
            if (state.currentSiteIndex >= 0 && state.currentCode.evalSiteRegistries != null
                    && state.currentSiteIndex < state.currentCode.evalSiteRegistries.size()) {
                siteRegistry = state.currentCode.evalSiteRegistries.get(state.currentSiteIndex);
            }
            
            // Wrap expression to use Data::Dumper-style output
            // For now, use a simple approach: evaluate and show type info
            String dumpExpr = "do { use Data::Dumper; local $Data::Dumper::Terse = 1; local $Data::Dumper::Indent = 1; Dumper(" + expr + ") }";
            
            RuntimeScalar result = EvalStringHandler.evalString(
                    dumpExpr,
                    state.currentCode,
                    state.currentRegisters,
                    state().currentFile,
                    state().currentLine,
                    RuntimeContextType.SCALAR,
                    siteRegistry
            );
            
            // Check if eval had an error
            RuntimeScalar evalError = GlobalVariable.getGlobalVariable("main::@");
            if (evalError.getDefinedBoolean() && !evalError.toString().isEmpty()) {
                // Data::Dumper not available, fall back to simple output
                result = EvalStringHandler.evalString(
                        expr,
                        state.currentCode,
                        state.currentRegisters,
                        state().currentFile,
                        state().currentLine,
                        RuntimeContextType.SCALAR,
                        siteRegistry
                );
                System.out.println("0  " + result.toString());
            } else {
                System.out.print(result.toString());
            }
        } catch (Exception e) {
            System.out.println("Error evaluating expression: " + e.getMessage());
        } finally {
            // Restore debug mode
            state().debugMode = savedDebugMode;
        }
    }

    /**
     * Called when entering a subroutine (for step-over tracking).
     * Caller must check debugMode before calling.
     * @param subName The fully-qualified subroutine name (package::subname)
     */
    public static void enterSubroutine(String subName) {
        state().callDepth++;
        DebugState.pushSubName(subName);
    }

    /**
     * Called when exiting a subroutine (for step-over tracking).
     * Caller must check debugMode before calling.
     */
    public static void exitSubroutine() {
        state().callDepth--;
        if (state().callDepth < 0) {
            state().callDepth = 0;
        }
        DebugState.popSubName();
    }
    
    /**
     * Sync debug state from Perl variables ($DB::single, $DB::trace, $DB::signal).
     * Called at each DEBUG opcode to pick up changes made by Perl code.
     */
    private static void syncFromPerlVariables() {
        RuntimeScalar single = GlobalVariable.getGlobalVariable("DB::single");
        RuntimeScalar trace = GlobalVariable.getGlobalVariable("DB::trace");
        RuntimeScalar signal = GlobalVariable.getGlobalVariable("DB::signal");
        
        state().single = single.getBoolean();
        state().trace = trace.getBoolean();
        state().signal = signal.getBoolean();
    }
    
    /**
     * Sync debug state to Perl variables.
     * Called after debugger commands that change stepping state.
     */
    private static void syncToPerlVariables() {
        GlobalVariable.getGlobalVariable("DB::single").set(state().single ? 1 : 0);
        GlobalVariable.getGlobalVariable("DB::trace").set(state().trace ? 1 : 0);
        GlobalVariable.getGlobalVariable("DB::signal").set(state().signal ? 1 : 0);
    }
    
    /**
     * Initialize debug variables at startup.
     * Called when -d flag is used.
     */
    public static void initializeDebugVariables() {
        // Initialize $DB::single to 1 to start in single-step mode
        GlobalVariable.getGlobalVariable("DB::single").set(1);
        GlobalVariable.getGlobalVariable("DB::trace").set(0);
        GlobalVariable.getGlobalVariable("DB::signal").set(0);
        GlobalVariable.getGlobalVariable("DB::filename").set("");
        GlobalVariable.getGlobalVariable("DB::line").set(0);
    }

    /**
     * Sync %DB::sub from DebugState.subLocations.
     * Called periodically to ensure Perl code can access subroutine locations.
     */
    public static void syncDbSub() {
        if (!state().debugMode) {
            return;
        }
        RuntimeHash dbSub = GlobalVariable.getGlobalHash("DB::sub");
        for (var entry : state().subLocations.entrySet()) {
            dbSub.put(entry.getKey(), new RuntimeScalar(entry.getValue()));
        }
    }
}
