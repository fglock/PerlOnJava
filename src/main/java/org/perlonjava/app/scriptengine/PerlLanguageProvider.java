package org.perlonjava.app.scriptengine;

import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.app.cli.ArgumentParser;
import org.perlonjava.backend.bytecode.BytecodeCompiler;
import org.perlonjava.backend.bytecode.Disassemble;
import org.perlonjava.backend.bytecode.InterpretedCode;
import org.perlonjava.backend.bytecode.InterpreterState;
import org.perlonjava.backend.bytecode.VariableCollectorVisitor;
import org.perlonjava.backend.jvm.CompiledCode;
import org.perlonjava.backend.jvm.EmitterContext;
import org.perlonjava.backend.jvm.EmitterMethodCreator;
import org.perlonjava.backend.jvm.InterpreterFallbackException;
import org.perlonjava.backend.jvm.JavaClassInfo;
import org.perlonjava.frontend.analysis.ConstantFoldingVisitor;
import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.lexer.Lexer;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.parser.DataSection;
import org.perlonjava.frontend.parser.Parser;
import org.perlonjava.frontend.parser.SpecialBlockParser;
import org.perlonjava.frontend.semantic.ScopedSymbolTable;
import org.perlonjava.runtime.io.StandardIO;
import org.perlonjava.runtime.debugger.DebugHooks;
import org.perlonjava.runtime.debugger.DebugState;
import org.perlonjava.runtime.perlmodule.BHooksEndOfScope;
import org.perlonjava.runtime.perlmodule.Strict;
import org.perlonjava.runtime.regex.RuntimeRegex;
import org.perlonjava.runtime.runtimetypes.*;
import org.perlonjava.runtime.WarningBitsRegistry;
import org.perlonjava.runtime.operators.WarnDie;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Constructor;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

import static org.perlonjava.runtime.runtimetypes.GlobalVariable.resetAllGlobals;
import static org.perlonjava.runtime.runtimetypes.SpecialBlock.*;

/**
 * The PerlLanguageProvider class is responsible for executing Perl code within the Java environment.
 * It provides methods to execute, tokenize, compile, and parse Perl code.
 * <p>
 * This class uses Java's MethodHandles and reflection to dynamically invoke methods and constructors.
 * It also integrates with the runtime classes such as RuntimeArray, RuntimeContextType, and RuntimeList
 * to manage the execution context and results.
 * <p>
 * Key functionalities include:
 * - Executing Perl code and returning the result.
 * - Enabling debugging, tokenization, compilation, and parsing modes.
 * - Handling errors and providing meaningful error messages.
 * <p>
 * Why is this class needed?
 * <p>
 * The PerlLanguageProvider class abstracts the complexity of executing Perl code within a Java environment.
 * Directly invoking Perl code execution involves intricate setup and handling of various runtime contexts,
 * error management, and integration with Java's MethodHandles and reflection APIs. By encapsulating these
 * details within a single class, we provide a simpler and more manageable interface for executing Perl code.
 */
public class PerlLanguageProvider {

    /**
     * Scope produced by the most recently completed nested file compilation.
     * A require/do restores its caller's scope before returning, but a `use`
     * declaration still needs the loaded file's lexical pragma state while it
     * continues parsing the caller.
     */
    private static final ThreadLocal<ScopedSymbolTable> lastNestedCompilationScope =
            new ThreadLocal<>();

    public static void clearLastNestedCompilationScope() {
        lastNestedCompilationScope.remove();
    }

    public static ScopedSymbolTable takeLastNestedCompilationScope() {
        ScopedSymbolTable scope = lastNestedCompilationScope.get();
        lastNestedCompilationScope.remove();
        return scope;
    }

    /**
     * Serializes source parsing and code generation while compiler state is still
     * process-global. The lock is deliberately reentrant because BEGIN, use,
     * require, and eval STRING can compile recursively on the parser thread.
     */
    public static final ReentrantLock COMPILE_LOCK = new ReentrantLock();

    /** Acquire exactly one compilation-lock hold. */
    public static CompilationLockGuard acquireCompilationLock() {
        COMPILE_LOCK.lock();
        return new CompilationLockGuard();
    }

    /**
     * An idempotent lexical owner for one lock hold. Idempotence lets mixed
     * compile/execute methods release before ordinary execution while retaining
     * reliable cleanup on every exceptional path.
     */
    public static final class CompilationLockGuard implements AutoCloseable {
        private boolean closed;

        private CompilationLockGuard() {
        }

        public boolean isClosed() {
            return closed;
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                COMPILE_LOCK.unlock();
            }
        }
    }

    public static void resetAll() {
        try (PerlRuntime.Binding runtimeBinding = PerlRuntime.bindCurrentOrNew();
             CompilationLockGuard ignored = acquireCompilationLock()) {
            PerlRuntime.current().globalState().resetCoreGlobalsInitialization();
            // resetAll() starts a new top-level interpreter lifecycle even
            // when the embedding layer reuses the same PerlRuntime object.
            // Reset compiled/debug lifecycle state without discarding
            // inherited user-property results prepared for an ithread
            // snapshot before lazy runtime initialization.
            PerlRuntime.current().regexState.resetForTopLevel();
            GlobalContext.setThreadTaintMode(false);
            resetAllGlobals();
            SpecialBlockParser.resetTopLevelState();
            WeakRefRegistry.resetState();
            MortalList.clearTemporaryRoots();
            // A prior script may have closed its Perl-level STDIN glob. Script
            // engine resets run multiple top-level programs in one JVM, so give
            // the next program a fresh wrapper around the process standard input.
            RuntimeIO.setStdin(new RuntimeIO(new StandardIO(System.in)));
            RuntimeIO.resetLastReadlineHandle();
            DataSection.reset();
            lastNestedCompilationScope.remove();
        }
    }

    /**
     * Executes the given Perl code and returns the result.
     *
     * @param compilerOptions  Compiler flags, file name and source code
     * @param isTopLevelScript Whether this is the top-level script (affects BEGIN/END/etc handling)
     * @return The result of the Perl code execution.
     */
    public static RuntimeList executePerlCode(CompilerOptions compilerOptions,
                                              boolean isTopLevelScript) throws Exception {
        // Default behavior: use SCALAR context for non-top-level scripts
        return executePerlCode(compilerOptions, isTopLevelScript, -1);
    }

    /**
     * Executes the given Perl code with specified context and returns the result.
     *
     * @param compilerOptions  Compiler flags, file name and source code
     * @param isTopLevelScript Whether this is the top-level script (affects BEGIN/END/etc handling)
     * @param callerContext    The calling context (VOID, SCALAR, LIST) or -1 for default
     * @return The result of the Perl code execution.
     */
    public static RuntimeList executePerlCode(CompilerOptions compilerOptions,
                                              boolean isTopLevelScript,
                                              int callerContext) throws Exception {

        try (PerlRuntime.Binding runtimeBinding = PerlRuntime.bindCurrentOrNew();
             RuntimeCode.ActiveSourceFileScope activeSourceFileScope =
                     RuntimeCode.pushActiveSourceFile(compilerOptions.fileName)) {
        CompilationLockGuard compilationLock = acquireCompilationLock();
        ScopedSymbolTable savedCurrentScope = null;
        boolean savedCurrentScopeUtf8 = false;
        ScopedSymbolTable savedPragmaMutationScope = null;
        boolean savedPragmaMutationScopeUtf8 = false;
        EmitterContext completedContext = null;
        RuntimeCode.EvalRuntimeContext savedEvalRuntimeContext = null;
        boolean evalRuntimeContextSaved = false;
        RuntimeIO.CommandLineUnicodeState savedCommandLineUnicode = RuntimeIO.commandLineUnicodeState();
        try {

        // The compiler options are also the source of truth for nested loads.
        // ModuleOperators creates fresh CompilerOptions instances for require/use
        // and reads the bound runtime's interpreter option when choosing their backend. If
        // an embedding caller sets useInterpreter directly (rather than using the
        // CLI, which updates that runtime flag), the top-level program would run
        // in the interpreter while its modules were still compiled as JVM code.
        // Publish the option before parsing, since BEGIN/use statements can load
        // modules during this execution.
        RuntimeCode.setUseInterpreter(compilerOptions.useInterpreter);

        if (isTopLevelScript) {
            ArgumentParser.applyPerlShebangSwitches(compilerOptions.code, compilerOptions);
            GlobalContext.setThreadTaintMode(compilerOptions.taintMode || compilerOptions.taintWarnings);
            GlobalContext.setThreadTaintWarningMode(compilerOptions.taintWarnings);
            RuntimeIO.configureCommandLineUnicode(
                    compilerOptions.unicodeInput || compilerOptions.unicodeStdin,
                    compilerOptions.unicodeOutput || compilerOptions.unicodeStdout,
                    compilerOptions.unicodeStderr);
            if (compilerOptions.unicodeInput || compilerOptions.unicodeStdin) {
                RuntimeIO.getStdin().binmode(":utf8");
            }
            if (compilerOptions.unicodeOutput || compilerOptions.unicodeStdout) {
                RuntimeIO.getStdout().binmode(":utf8");
            }
            if (compilerOptions.unicodeStderr) {
                RuntimeIO.getStderr().binmode(":utf8");
            }
        } else {
            // -Ci/-Co are scoped to the current file. A require/do compilation
            // must not inherit the top-level command-line open defaults.
            RuntimeIO.configureCommandLineUnicode(false, false, false);
            if (compilerOptions.taintMode || compilerOptions.taintWarnings) {
            // A nested require/do inherits its caller's runtime taint mode.
            // It may enable taint explicitly, but default nested options must
            // not disable a top-level -T program.
            GlobalContext.setThreadTaintMode(true);
            }
        }

        // Save the current scope so we can restore it after execution.
        // This is critical because require/do should not leak their scope to the caller.
        savedCurrentScope = SpecialBlockParser.getCurrentScope();
        savedCurrentScopeUtf8 = savedCurrentScope != null
                && savedCurrentScope.isStrictOptionEnabled(
                        org.perlonjava.runtime.perlmodule.Strict.HINT_UTF8);
        savedPragmaMutationScope = SpecialBlockParser.getCompileTimePragmaMutationScope();
        savedPragmaMutationScopeUtf8 = savedPragmaMutationScope != null
                && savedPragmaMutationScope.isStrictOptionEnabled(
                        org.perlonjava.runtime.perlmodule.Strict.HINT_UTF8);

        // Save and clear the eval runtime context so that modules loaded via require/do
        // during eval STRING execution don't see the eval's captured variables.
        // Without this, SpecialBlockParser.runSpecialBlock would incorrectly alias
        // local variables in required modules to the eval's captured variables when
        // they share the same name (e.g., $caller in constant.pm vs $caller in eval scope).
        savedEvalRuntimeContext = RuntimeCode.saveAndClearEvalRuntimeContextAndAliases();
        evalRuntimeContextSaved = true;

        // Store the isMainProgram flag in CompilerOptions for use during code generation
        compilerOptions.isMainProgram = isTopLevelScript;

        ScopedSymbolTable globalSymbolTable = new ScopedSymbolTable();
        // Enter a new scope in the symbol table and add special Perl variables
        globalSymbolTable.enterScope();
        globalSymbolTable.addVariable("this", "", null); // anon sub instance is local variable 0
        globalSymbolTable.addVariable("@_", "our", null); // Argument list is local variable 1
        globalSymbolTable.addVariable("wantarray", "", null); // Call context is local variable 2

        // If the caller (e.g. `require FILE` / `do FILE`) requested a specific
        // starting package, honour it so unqualified sub/var definitions in
        // the loaded file land in the caller's package. Without this, the
        // file would compile against the default `main` package regardless
        // of where it was required from.
        if (compilerOptions.initialPackage != null
                && !compilerOptions.initialPackage.isEmpty()
                && !"main".equals(compilerOptions.initialPackage)) {
            globalSymbolTable.setCurrentPackage(compilerOptions.initialPackage, false);
            InterpreterState.currentPackage.get().set(compilerOptions.initialPackage);
        }

        if (compilerOptions.codeHasEncoding) {
            globalSymbolTable.enableStrictOption(Strict.HINT_UTF8);
        }

        // Use caller's context if specified, otherwise default based on script type
        int contextType = callerContext >= 0 ? callerContext :
                (isTopLevelScript ? RuntimeContextType.VOID : RuntimeContextType.SCALAR);

        // Create the compiler context
        EmitterContext ctx = new EmitterContext(
                new JavaClassInfo(), // internal java class name
                globalSymbolTable.snapShot(), // Top-level symbol table
                null, // Method visitor
                null, // Class writer
                contextType, // Call context - scalar for require/do, void for top-level
                true, // Is boxed
                null,  // errorUtil
                compilerOptions,
                new RuntimeArray()
        );
        completedContext = ctx;

        if (!PerlRuntime.current().globalState().coreGlobalsInitialized()) {
            PerlRuntime.current().globalState().markCoreGlobalsInitialized();
            GlobalContext.initializeGlobals(compilerOptions);
        }

        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("parse code: " + compilerOptions.code);
        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("  call context " + ctx.contextType);

        compilerOptions.deparseSourceCode = compilerOptions.code;

        // Create the LexerToken list
        Lexer lexer = new Lexer(compilerOptions.code);
        List<LexerToken> tokens = lexer.tokenize(); // Tokenize the Perl code
        if (ctx.compilerOptions.tokenizeOnly) {
            // Printing the tokens
            for (LexerToken token : tokens) {
                System.out.println(token);
            }
            RuntimeIO.closeAllHandles();
            return null; // success
        }
        compilerOptions.code = null;    // Throw away the source code to spare memory

        // Create the AST
        // Create an instance of ErrorMessageUtil with the file name and token list
        ctx.errorUtil = new ErrorMessageUtil(ctx.compilerOptions.fileName, tokens);
        Parser parser = new Parser(ctx, tokens, compilerOptions.sourceHasMalformedUtf8Bytes); // Parse the tokens
        parser.isTopLevelScript = isTopLevelScript;

        // Create placeholder DATA filehandle early so it's available during BEGIN block execution
        // This ensures *ARGV = *DATA aliasing works correctly in BEGIN blocks
        DataSection.createPlaceholderDataHandle(parser);

        Node ast;
        boolean trackEndOfScope = ctx.compilerOptions.fileName != null
                && !ctx.compilerOptions.fileName.isEmpty();
        if (isTopLevelScript) {
            CallerStack.push(
                    "main",
                    ctx.compilerOptions.fileName,
                    ctx.errorUtil.getLineNumber(parser.tokenIndex));
        }
        if (trackEndOfScope) {
            // Push this compilation unit onto BHooksEndOfScope's loading stack so
            // compile-time on_scope_end callbacks (e.g. namespace::autoclean)
            // fire at the end of parsing, before top-level runtime statements.
            BHooksEndOfScope.beginFileLoad(ctx.compilerOptions.fileName);
        }
        // A file required while a BEGIN/use callback is active gets its own
        // compile-time pragma target. Without this boundary, use strict inside
        // the nested file can copy strict-vars into the caller's source scope.
        SpecialBlockParser.pushCompileTimeMutationScope(ctx.symbolTable);
        try {
            try {
                ast = parseFile(parser, isTopLevelScript);
            } catch (PerlExitException exit) {
                if (isTopLevelScript) {
                    finishCompileTimeExit(ctx);
                    throw new PerlExitException(
                            GlobalVariable.getGlobalVariable("main::?").getInt());
                }
                throw exit;
            } catch (PerlCompilerException parseFailure) {
                if (isTopLevelScript && parseFailure.getMessage() != null
                        && parseFailure.getMessage().contains("failed--compilation aborted")) {
                    writePhaserFailure(ctx, parseFailure.getMessage());
                    finishCompileTimeExit(ctx);
                    throw new PerlExitException(255);
                }
                // A BEGIN block may install __DIE__ before parsing reaches a
                // later syntax error.  Perl dispatches that compile-time
                // failure through the handler; without one, retain the
                // original parser exception and diagnostic unchanged.
                RuntimeScalar dieHandler = GlobalVariable.getGlobalHash("main::SIG").get("__DIE__");
                if (dieHandler != null && dieHandler.getDefinedBoolean()) {
                    WarnDie.die(new RuntimeScalar(parseFailure.getMessage()), new RuntimeScalar(""));
                }
                throw parseFailure;
            }
        } finally {
            if (trackEndOfScope) {
                // Fire on_scope_end callbacks now that parsing is complete.
                // This is the "end of compilation scope" equivalent.
                BHooksEndOfScope.endFileLoad(ctx.compilerOptions.fileName);
            }
            if (isTopLevelScript) {
                CallerStack.pop();
            }
            SpecialBlockParser.popCompileTimeMutationScope();
        }

        // Lazy named subroutines can now reuse the parser's completed source.
        ctx.errorUtil.markDeparseTokensStable();

        // BEGIN blocks can enable the Perl debugger by setting $^P.  This is
        // observable by the remainder of the same compilation unit, so enable
        // DEBUG emission after parsing has run those blocks rather than only
        // honoring the command-line -d switch.
        boolean debuggerEnabled = compilerOptions.runUnderDebugger;
        int debugFlags = GlobalVariable.getGlobalVariable(GlobalContext.DEBUGGER_FLAGS).getInt();
        if (!debuggerEnabled && (debugFlags & 0x02) != 0) {
            DebugState.setDebugMode(true);
            DebugHooks.initializeDebugVariables();
            boolean singleStep = (debugFlags & 0x20) != 0;
            DebugState.current().single = singleStep;
            // DEBUG hooks synchronize their Java state from $DB::single at
            // each statement.  Preserve $^P's compile-time single-step bit
            // in that Perl-visible cell so the first hook does not erase it.
            GlobalVariable.getGlobalVariable("DB::single").set(singleStep ? 1 : 0);
            // DEBUG opcodes are implemented by the interpreter backend.  This
            // is also what the command-line -d path selects; $^P must make
            // the same choice for the remainder of this compilation unit.
            compilerOptions.useInterpreter = true;
            RuntimeCode.setUseInterpreter(true);
            debuggerEnabled = true;
        }

        // perl -d exposes every top-level program through @{"_<file"},
        // including programs without subroutine declarations.  Eval source has
        // additional $^P retention rules; the main compilation unit does not.
        if (debuggerEnabled) {
            RuntimeCode.storeProgramSourceLines(
                    compilerOptions.deparseSourceCode, compilerOptions.fileName, tokens);
        }

        // ast = ConstantFoldingVisitor.foldConstants(ast);

        // Constant folding: inline user-defined constant subs and fold constant expressions.
        // This runs after parsing (so BEGIN blocks have executed and constants are defined)
        // and before code emission. The package from the symbol table is used to resolve
        // bare constant identifiers (e.g., PI from `use constant PI => 3.14`).
        ast = ConstantFoldingVisitor.foldConstants(ast, ctx.symbolTable.getCurrentPackage());

        if (ctx.compilerOptions.parseOnly) {
            // Printing the ast
            System.out.println(ast);
            RuntimeIO.closeAllHandles();
            return null; // success
        }
        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("-- AST:\n" + ast + "--\n");

        // Create the Java class from the AST
        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("createClassWithMethod");
        // Reset per-compilation location state while retaining quote spans the
        // parser identified as literal data rather than #line directives.
        ErrorMessageUtil parsedErrorUtil = ctx.errorUtil;
        ctx.errorUtil = new ErrorMessageUtil(ctx.compilerOptions.fileName, tokens);
        parsedErrorUtil.copyLiteralQuoteRangesTo(ctx.errorUtil);
        // Snapshot the symbol table after parsing.
        // The parser records lexical declarations (e.g., `for my $p (...)`) and pragma state
        // (strict/warnings/features) into ctx.symbolTable. Resetting to a fresh global snapshot
        // loses those declarations and causes strict-vars failures during codegen.
        ctx.symbolTable = ctx.symbolTable.snapShot();
        SpecialBlockParser.setCurrentScope(ctx.symbolTable);

        // Compile to executable (compiler or interpreter based on flag)
        RuntimeCode runtimeCode = compileToExecutable(ast, ctx);

        // A debugger module may create the DB::DB glob without defining its
        // CODE slot.  Perl diagnoses that state after the whole program has
        // compiled (so a later `sub DB::DB` is visible), but before it runs
        // the first program statement.
        if (debuggerEnabled
                && RuntimeGlob.isGlobAssigned("DB::DB")
                && !GlobalVariable.isGlobalCodeRefDefined("DB::DB")) {
            System.err.println("No DB::DB routine defined");
            return null;
        }

        // Ordinary program execution is not compiler work. Release this
        // invocation's hold; an enclosing BEGIN compilation, if any, keeps
        // its own reentrant hold until that compilation completes.
        compilationLock.close();

        // Execute (unified path for both backends)
        return executeCode(runtimeCode, ast, ctx, isTopLevelScript, callerContext);
        } finally {
            // Scope restoration mutates compiler-global state. Reacquire when
            // ordinary execution already released this invocation's hold.
            COMPILE_LOCK.lock();
            try {
            // Restore the caller's scope so require/do doesn't leak its scope to the caller.
            // But do NOT restore for top-level scripts - we want the main script's pragmas to persist.
            if (savedCurrentScope != null && !isTopLevelScript) {
                if (completedContext != null) {
                    lastNestedCompilationScope.set(completedContext.symbolTable);
                }
                if (savedCurrentScopeUtf8) {
                    savedCurrentScope.enableStrictOption(
                            org.perlonjava.runtime.perlmodule.Strict.HINT_UTF8);
                } else {
                    savedCurrentScope.disableStrictOption(
                            org.perlonjava.runtime.perlmodule.Strict.HINT_UTF8);
                }
                // Import::Into can invoke utf8->import::into while a required
                // module is compiling. In that case the lexical pragma target
                // is the enclosing `use` scope, which can differ from the
                // current parser scope restored above.
                if (savedPragmaMutationScope != null
                        && savedPragmaMutationScope != savedCurrentScope) {
                    if (savedPragmaMutationScopeUtf8) {
                        savedPragmaMutationScope.enableStrictOption(
                                org.perlonjava.runtime.perlmodule.Strict.HINT_UTF8);
                    } else {
                        savedPragmaMutationScope.disableStrictOption(
                                org.perlonjava.runtime.perlmodule.Strict.HINT_UTF8);
                    }
                }
                SpecialBlockParser.setCurrentScope(savedCurrentScope);
            }
            // Restore the eval runtime context so the caller's eval STRING compilation
            // can continue with its captured variables.
            if (evalRuntimeContextSaved) {
                RuntimeCode.restoreEvalRuntimeContext(savedEvalRuntimeContext);
            }
            RuntimeIO.restoreCommandLineUnicode(savedCommandLineUnicode);
            } finally {
                COMPILE_LOCK.unlock();
                compilationLock.close();
            }
        }
        }
    }

    private static Node parseFile(Parser parser, boolean isTopLevelScript) {
        if (!isTopLevelScript) {
            return parser.parse();
        }

        // Files loaded by use execute during the main compilation, so an INIT
        // declared by their eval is still eligible for the program-start queue.
        RuntimeScalar phase = GlobalVariable.getGlobalVariable(GlobalContext.GLOBAL_PHASE);
        String previousPhase = phase.toString();
        phase.set("START");
        try {
            return parser.parse();
        } finally {
            phase.set(previousPhase);
        }
    }

    /** Complete shutdown after exit from a compile-time phaser. */
    private static void finishCompileTimeExit(EmitterContext ctx) {
        runUnitcheckBlocks(ctx.unitcheckBlocks);
        CallerStack.push("main", ctx.compilerOptions.fileName, 0);
        try {
            runCheckBlocks();
        } finally {
            CallerStack.pop();
        }
        MortalList.flush();
        MortalList.flushDeferredCapturesBeforeEnd();
        CallerStack.push("main", ctx.compilerOptions.fileName, 0);
        Throwable endFailure;
        try {
            endFailure = runEndBlocks(false);
        } finally {
            CallerStack.pop();
            MortalList.flushDeferredCaptures();
            RuntimeRegex.emitCurrentRuntimeDebugFreeTraces();
        }
        GlobalDestruction.runGlobalDestruction();
        RuntimeIO.closeAllHandles();
        if (endFailure != null) {
            throw new PerlExitException(SpecialBlock.END_FAILURE_EXIT_STATUS);
        }
    }

    /** Report a dying deferred phaser before draining the remaining queues. */
    private static void finishDeferredPhaseFailure(
            EmitterContext ctx, SpecialBlock.DeferredPhaseException failure) {
        String message = ErrorMessageUtil.stringifyException(failure.getCause());
        if (!message.endsWith("\n")) {
            message += "\n";
        }
        message += failure.phase() + " failed--compilation aborted at "
                + ctx.compilerOptions.fileName + " line 1.\n";
        writePhaserFailure(ctx, message);
        finishCompileTimeExit(ctx);
        throw new PerlExitException(255);
    }

    private static void writePhaserFailure(EmitterContext ctx, String message) {
        if (message.endsWith("\n") && !message.endsWith(".\n")) {
            message = message.substring(0, message.length() - 1) + ".\n";
        }
        if (message.contains("END failed--compilation aborted")
                && !message.contains("aborted due to compilation errors.")) {
            if (!message.endsWith("\n")) {
                message += "\n";
            }
            message += "Execution of " + ctx.compilerOptions.fileName
                    + " aborted due to compilation errors.\n";
        }
        RuntimeIO stderr = GlobalVariable.getGlobalIO("main::STDERR").getRuntimeIO();
        if (stderr != null) {
            stderr.write(message);
            stderr.flush();
        } else {
            System.err.print(message);
        }
    }

    /**
     * Executes the given Perl code using a syntax tree and returns the result.
     * Uses VOID context by default.
     *
     * @param ast             The abstract syntax tree representing the Perl code.
     * @param tokens          The list of tokens representing the Perl code.
     * @param compilerOptions Compiler flags, file name and source code.
     * @return The result of the Perl code execution.
     */
    public static RuntimeList executePerlAST(Node ast,
                                             List<LexerToken> tokens,
                                             CompilerOptions compilerOptions) throws Exception {
        return executePerlAST(ast, tokens, compilerOptions, RuntimeContextType.VOID);
    }

    /**
     * Executes the given Perl code using a syntax tree with specified context.
     *
     * @param ast             The abstract syntax tree representing the Perl code.
     * @param tokens          The list of tokens representing the Perl code.
     * @param compilerOptions Compiler flags, file name and source code.
     * @param contextType     The context to use for execution (VOID, SCALAR, LIST).
     * @return The result of the Perl code execution.
     */
    public static RuntimeList executePerlAST(Node ast,
                                             List<LexerToken> tokens,
                                             CompilerOptions compilerOptions,
                                             int contextType) throws Exception {

        try (PerlRuntime.Binding runtimeBinding = PerlRuntime.bindCurrentOrNew();
             CompilationLockGuard ignored = acquireCompilationLock()) {

        // Keep AST execution consistent with source execution.  ASTs are used
        // by BEGIN-block wrappers, and those wrappers can themselves execute
        // require/use during compilation.
        RuntimeCode.setUseInterpreter(compilerOptions.useInterpreter);

        if (compilerOptions.taintMode) {
            GlobalContext.setThreadTaintMode(true);
        }
        if (compilerOptions.taintWarnings) {
            GlobalContext.setThreadTaintMode(true);
            GlobalContext.setThreadTaintWarningMode(true);
        }

        // Save the current scope so we can restore it after execution.
        ScopedSymbolTable savedCurrentScope = SpecialBlockParser.getCurrentScope();
        int savedCurrentScopeIndex = savedCurrentScope != null ? savedCurrentScope.currentScopeIndex() : -1;
        int savedCallerFeatureFlags = savedCurrentScope != null
                ? savedCurrentScope.featureFlagsStack.peek() : 0;

        // Save and clear the eval runtime context (same reason as executePerlCode)
        RuntimeCode.EvalRuntimeContext savedEvalRuntimeContext =
                RuntimeCode.saveAndClearEvalRuntimeContext();

        ScopedSymbolTable globalSymbolTable = new ScopedSymbolTable();
        globalSymbolTable.enterScope();
        globalSymbolTable.addVariable("this", "", null);
        globalSymbolTable.addVariable("@_", "our", null);
        globalSymbolTable.addVariable("wantarray", "", null);
        int executionFlagScopeIndex = globalSymbolTable.currentScopeIndex();

        // Inherit lexical pragma flags from the caller's scope so BEGIN blocks
        // can see and modify the enclosing scope's compile-time hints.
        if (savedCurrentScope != null) {
            globalSymbolTable.copyFlagsFrom(savedCurrentScope, savedCurrentScopeIndex);
        }

        EmitterContext ctx = new EmitterContext(
                new JavaClassInfo(),
                globalSymbolTable.snapShot(),
                null,
                null,
                contextType,
                true,
                null,
                compilerOptions,
                new RuntimeArray()
        );

        if (!PerlRuntime.current().globalState().coreGlobalsInitialized()) {
            PerlRuntime.current().globalState().markCoreGlobalsInitialized();
            GlobalContext.initializeGlobals(compilerOptions);
        }

        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("Using provided AST");
        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("  call context " + ctx.contextType);

        // Create the Java class from the AST
        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("createClassWithMethod");
        ctx.errorUtil = new ErrorMessageUtil(ctx.compilerOptions.fileName, tokens);
        // Snapshot the symbol table as seen by the parser (includes lexical decls + pragma state).
        ctx.symbolTable = ctx.symbolTable.snapShot();
        SpecialBlockParser.setCurrentScope(ctx.symbolTable);

        try {
            // Compile to executable (compiler or interpreter based on flag)
            RuntimeCode runtimeCode = compileToExecutable(ast, ctx);

            return executeCode(runtimeCode, ast, ctx, false, contextType);
        } finally {
            // Propagate pragma changes back to the caller's scope so subsequent
            // code in the same lexical block sees BEGIN-time feature/warning hints.
            if (savedCurrentScope != null) {
                int callerFeatureFlagsAfterExecution = savedCurrentScope.featureFlagsStack.peek();
                savedCurrentScope.copyFlagsFrom(ctx.symbolTable, executionFlagScopeIndex);
                // A nested eval STRING executed by this BEGIN wrapper can call
                // feature->import at runtime.  That import deliberately mutates
                // the enclosing parser scope, while the synthetic wrapper's
                // snapshot remains unchanged.  Preserve just those caller-side
                // feature-bit changes instead of overwriting them with the stale
                // wrapper snapshot.  Direct BEGIN imports still arrive through
                // ctx.symbolTable and are copied above.
                int changedFeatureBits = savedCallerFeatureFlags ^ callerFeatureFlagsAfterExecution;
                if (changedFeatureBits != 0) {
                    int wrapperFeatureFlags = savedCurrentScope.featureFlagsStack.pop();
                    savedCurrentScope.featureFlagsStack.push(
                            (wrapperFeatureFlags & ~changedFeatureBits)
                                    | (callerFeatureFlagsAfterExecution & changedFeatureBits));
                }
                // Also update per-call-site hints so caller()[8] and caller()[10] are correct
                WarningBitsRegistry.setCallSiteHints(savedCurrentScope.getStrictOptions());
                WarningBitsRegistry.snapshotCurrentHintHash();
                SpecialBlockParser.setCurrentScope(savedCurrentScope);
            }
            // Restore the eval runtime context
            RuntimeCode.restoreEvalRuntimeContext(savedEvalRuntimeContext);
        }
        }
    }

    /**
     * Common method to execute compiled code and return the result.
     * Works with both interpreter (InterpretedCode) and compiler (CompiledCode).
     *
     * @param runtimeCode   The compiled RuntimeCode instance (InterpretedCode or CompiledCode)
     * @param ast           The AST used to produce runtimeCode. Retained so we can
     *                      recompile to the interpreter backend if the JVM-verified
     *                      class is rejected by the verifier at first invocation
     *                      (i.e. VerifyError thrown from {@code runtimeCode.apply(...)}).
     * @param ctx           The emitter context.
     * @param isMainProgram Indicates if this is the main program.
     * @param callerContext The calling context (VOID, SCALAR, LIST) or -1 for default
     * @return The result of the Perl code execution.
     */
    private static RuntimeList executeCode(RuntimeCode runtimeCode, Node ast, EmitterContext ctx, boolean isMainProgram, int callerContext) throws Exception {
        return executeCodeImpl(runtimeCode, ast, ctx, isMainProgram, callerContext);
    }

    private static RuntimeList executeCodeImpl(RuntimeCode runtimeCode, Node ast, EmitterContext ctx, boolean isMainProgram, int callerContext) throws Exception {
        if (isMainProgram) {
            PerlRuntime.current().executionState().fatalDiagnosticWritten = false;
            RuntimeCode.setMainCode(runtimeCode, ast, ctx.errorUtil);
        }
        try {
            runUnitcheckBlocks(ctx.unitcheckBlocks);
            if (isMainProgram) {
                // Push a CallerStack entry so caller() inside CHECK/INIT/END blocks
                // sees the main program as their caller, matching Perl 5 behavior
                // where these blocks run from the main program scope.
                CallerStack.push("main", ctx.compilerOptions.fileName, 0);
                try {
                    runCheckBlocks();
                } finally {
                    CallerStack.pop();
                }
            }
        } catch (PerlExitException exit) {
            if (isMainProgram) {
                finishCompileTimeExit(ctx);
                throw new PerlExitException(
                        GlobalVariable.getGlobalVariable("main::?").getInt());
            }
            throw exit;
        } catch (SpecialBlock.DeferredPhaseException failure) {
            if (isMainProgram) {
                finishDeferredPhaseFailure(ctx, failure);
            }
            throw failure;
        }
        if (ctx.compilerOptions.compileOnly) {
            RuntimeIO.closeAllHandles();
            return null;
        }

        RuntimeList result;
        try {
            if (isMainProgram) {
                CallerStack.push("main", ctx.compilerOptions.fileName, 0);
                try {
                    runInitBlocks();
                } finally {
                    CallerStack.pop();
                }
            }

            // Use the caller's context if specified, otherwise use default behavior
            int executionContext = callerContext >= 0 ? callerContext :
                    (isMainProgram ? RuntimeContextType.VOID : RuntimeContextType.SCALAR);

            // Call apply() directly - works for both InterpretedCode and CompiledCode.
            //
            // If the JVM backend produced a class whose apply() fails bytecode
            // verification (VerifyError / ClassFormatError on first invocation),
            // transparently recompile the AST with the interpreter backend and
            // retry. The compile-time fallback in compileToExecutable only fires
            // while createClassWithMethod is running, but HotSpot defers verifier
            // checks to the first call, so we have to catch again here. BEGIN /
            // CHECK / INIT have already run, and the main body has not, so
            // re-executing apply() on the interpreted form is safe.
            String executionWarningBits = ctx.symbolTable.getWarningBitsString();
            String compiledWarningBits = RuntimeCode.getWarningBitsForCode(runtimeCode);
            if (compiledWarningBits != null) {
                executionWarningBits = compiledWarningBits;
            }
            String savedCallSiteBits = WarningBitsRegistry.getCallSiteBits();
            WarningBitsRegistry.setCallSiteBits(executionWarningBits);
            WarningBitsRegistry.pushCurrent(executionWarningBits);
            Map<String, RuntimeScalar> beginScalars = null;
            Map<String, RuntimeArray> beginArrays = null;
            Map<String, RuntimeHash> beginHashes = null;
            if (runtimeCode instanceof CompiledCode) {
                beginScalars = snapshotBeginHandoffs(GlobalVariable.scalarSlots());
                beginArrays = snapshotBeginHandoffs(GlobalVariable.globalArrays);
                beginHashes = snapshotBeginHandoffs(GlobalVariable.globalHashes);
            }
            try {
                result = runtimeCode.apply(new RuntimeArray(), executionContext);
            } catch (Throwable t) {
                if (runtimeCode instanceof CompiledCode && needsInterpreterFallback(t)) {
                    if (interpreterFallbackDisabled()) {
                        rethrow(t);
                    }
                    if (System.getenv("JPERL_SHOW_FALLBACK") != null) {
                        System.err.println(fallbackDiagnostic(ctx, ast, t, "main program"));
                    }
                    if (CompilerOptions.DEBUG_ENABLED) {
                        ctx.logDebug("Falling back to bytecode interpreter after runtime verify error: " + t);
                    }
                    // A deferred verifier failure can originate in a lazy named
                    // sub after the enclosing module body has already consumed
                    // its compile-time lexical handoff. The interpreter retry
                    // re-executes that body, so restore the exact cells that
                    // existed before the failed attempt. Normal successful
                    // execution remains destructive, which preserves fresh
                    // lexical pads on recursive calls.
                    restoreBeginHandoffs(GlobalVariable.scalarSlots(), beginScalars);
                    restoreBeginHandoffs(GlobalVariable.globalArrays, beginArrays);
                    restoreBeginHandoffs(GlobalVariable.globalHashes, beginHashes);
                    InterpretedCode interpretedCode;
                    try (CompilationLockGuard ignored = acquireCompilationLock()) {
                        BytecodeCompiler compiler = new BytecodeCompiler(
                                ctx.compilerOptions.fileName,
                                1,
                                ctx.errorUtil);
                        interpretedCode = compiler.compile(ast, ctx);
                    }
                    result = interpretedCode.apply(new RuntimeArray(), executionContext);
                } else {
                    throw t;
                }
            } finally {
                WarningBitsRegistry.popCurrent();
                WarningBitsRegistry.setCallSiteBits(savedCallSiteBits);
            }

            // Top-level code normally has no generated call-site trampoline.
            // Resolve a propagated goto &sub marker here so an undefined named
            // target reports its Perl diagnostic instead of escaping as an
            // internal control-flow marker.
            result = RuntimeCode.resolveTailCalls(result, executionContext);

            // A non-local control marker that reaches the outermost execution
            // boundary has no remaining lexical scope in which it can be
            // resolved. Do not silently return it as the program result.
            if (isMainProgram && result instanceof RuntimeControlFlowList flow) {
                throw new PerlCompilerException(flow.marker.buildErrorMessage());
            }

            try {
                if (isMainProgram) {
                    // Flush deferred mortal decrements from file-scoped lexical cleanup.
                    // The main script's apply() runs scopeExitCleanup for all my-variables
                    // (deferring refCount decrements), but the MortalList is not flushed
                    // inside the subroutine (flush=false for blockIsSubroutine). Process
                    // those decrements now so objects reach refCount=0 and DESTROY fires
                    // BEFORE END blocks run — matching Perl 5's destruct sequence where
                    // file-scoped lexicals are destroyed before END block dispatch.
                    MortalList.flush();

                    // Destroy unrelated file lexicals before END while retaining
                    // captures reachable from queued END blocks or package CODE.
                    MortalList.flushDeferredCapturesBeforeEnd();
                    CallerStack.push("main", ctx.compilerOptions.fileName, 0);
                    Throwable endFailure;
                    try {
                        endFailure = runEndBlocks();
                    } finally {
                        CallerStack.pop();
                        // END may itself fail; captured cleanup still belongs after
                        // the attempted END dispatch and before runtime teardown.
                        MortalList.flushDeferredCaptures();
                        RuntimeRegex.emitCurrentRuntimeDebugFreeTraces();
                    }
                    // Global destruction: walk stashes for tracked blessed objects
                    GlobalDestruction.runGlobalDestruction();
                    if (endFailure != null) {
                        RuntimeIO.closeAllHandles();
                        throw new PerlExitException(SpecialBlock.END_FAILURE_EXIT_STATUS);
                    }
                }
            } catch (PerlExitException exit) {
                // An END block may call exit(), which drains the remaining
                // queue and propagates the final process status through this
                // dispatch frame.
                throw exit;
            } catch (Throwable endException) {
                RuntimeIO.closeAllHandles();
                String errorMessage = ErrorMessageUtil.stringifyException(endException);
                System.out.println(errorMessage);
                System.out.println("END failed--call queue aborted.");
            }
        } catch (SpecialBlock.DeferredPhaseException failure) {
            if (isMainProgram) {
                finishDeferredPhaseFailure(ctx, failure);
            }
            throw failure;
        } catch (PerlExitException e) {
            // PerlExitException already ran END blocks and closed handles in WarnDie.exit()
            // Just re-throw for the caller to handle
            throw e;
        } catch (PerlNonLocalReturnException e) {
            // A non-local return escaped to the top level (e.g., return inside map/grep
            // at the top level). In Perl 5, this produces "Can't return outside a subroutine".
            // Consume the exception and treat the return value as the program result.
            result = e.returnValue != null ? e.returnValue.getList() : new RuntimeList();
        } catch (Throwable t) {
            if (isMainProgram) {
                // Perl sets $? to 255 before running END blocks after an
                // uncaught die. Libraries such as CGI::Cache inspect this
                // status there to avoid caching output from a failed script.
                if (t instanceof PerlDieException || t instanceof PerlCompilerException) {
                    ExecutionRuntimeState executionState = PerlRuntime.current().executionState();
                    int bang = GlobalVariable.getGlobalVariable("main::!").getInt();
                    int queryExit = GlobalVariable.getGlobalVariable("main::?").getInt() >> 8;
                    executionState.uncaughtDieExitStatus = bang != 0 ? bang
                            : queryExit != 0 ? queryExit : 255;
                    GlobalVariable.getGlobalVariable("main::?").set(255);
                    RuntimeIO stderr = GlobalVariable.getGlobalIO("main::STDERR").getRuntimeIO();
                    WarnDie.writeFatalDiagnostic(stderr, ErrorMessageUtil.stringifyException(t));
                    executionState.fatalDiagnosticWritten = true;
                }
                MortalList.flush();  // Flush file-scoped lexical cleanup before END
                MortalList.flushDeferredCapturesBeforeEnd();
                CallerStack.push("main", ctx.compilerOptions.fileName, 0);
                try {
                    runEndBlocks(false);  // Don't reset $? on exception path
                } finally {
                    CallerStack.pop();
                    MortalList.flushDeferredCaptures();  // Live captures outlast END
                    RuntimeRegex.emitCurrentRuntimeDebugFreeTraces();
                }
                RuntimeIO.closeAllHandles();
            }
            if (t instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new RuntimeException(t);
        }

        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("Result of generatedMethod: " + result);

        RuntimeIO.flushAllHandles();
        return result;
    }

    /**
     * Compiles Perl AST to an executable RuntimeCode instance (compiler or interpreter).
     * This method provides a unified compilation path that chooses the backend
     * based on CompilerOptions.useInterpreter, with automatic fallback to interpreter
     * when compilation exceeds JVM method size limits.
     *
     * @param ast The abstract syntax tree to compile
     * @param ctx The emitter context
     * @return RuntimeCode instance - either InterpretedCode or CompiledCode
     * @throws Exception if compilation fails
     */
    private static RuntimeCode compileToExecutable(Node ast, EmitterContext ctx) throws Exception {
        if (ctx.compilerOptions.useInterpreter || RuntimeCode.FORCE_INTERPRETER) {
            // Interpreter path - returns InterpretedCode (extends RuntimeCode)
            if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("Compiling to bytecode interpreter");
            BytecodeCompiler compiler = new BytecodeCompiler(
                    ctx.compilerOptions.fileName,
                    1,  // sourceLine (legacy parameter)
                    ctx.errorUtil  // Pass errorUtil for proper error formatting with line numbers
            );
            InterpretedCode interpretedCode = compiler.compile(ast, ctx);

            // If --disassemble is enabled, print the bytecode
            if (ctx.compilerOptions.disassembleEnabled) {
                System.out.println("=== Interpreter Bytecode ===");
                System.out.println(Disassemble.disassemble(interpretedCode));
                System.out.println("=== End Bytecode ===");
            }

            return interpretedCode;
        } else {
            // Compiler path - returns CompiledCode (wrapper around generated class)
            if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("Compiling to JVM bytecode");
            try {
                Class<?> generatedClass = EmitterMethodCreator.createClassWithMethod(
                        ctx,
                        ast,
                        false  // no try-catch
                );
                Constructor<?> constructor = generatedClass.getConstructor();
                Object instance = constructor.newInstance();

                // Create MethodHandle for the apply() method
                MethodHandle methodHandle = RuntimeCode.lookup.findVirtual(
                        generatedClass,
                        "apply",
                        RuntimeCode.methodType
                );

                // Wrap in CompiledCode for type safety and consistency
                // Main scripts don't have prototypes, so pass null
                CompiledCode compiled = new CompiledCode(
                        methodHandle,
                        instance,
                        null,  // prototype (main scripts don't have one)
                        generatedClass,
                        ctx
                );
                RuntimeBase[] padConstants = ctx.javaClassInfo.padConstants == null
                        ? new RuntimeBase[0]
                        : ctx.javaClassInfo.padConstants.toArray(new RuntimeBase[0]);
                if (padConstants.length != 0 || !ctx.javaClassInfo.embeddedPadConstants.isEmpty()) {
                    compiled.installPadConstantTree(
                            ctx.javaClassInfo.javaClassName,
                            padConstants,
                            ctx.javaClassInfo.embeddedPadConstants,
                            ctx.javaClassInfo.embeddedPadConstantDescendants);
                }
                // File-scope `our` declarations, for PadWalker::peek_our(0) at file scope
                Map<String, String> ourDeclarations = VariableCollectorVisitor.declaredOurVariables(ast);
                compiled.declaredOurVariables = ourDeclarations.isEmpty() ? null : ourDeclarations;
                return compiled;

            } catch (InterpreterFallbackException fallback) {
                // getBytecode() already compiled interpreter code as fallback
                // when ASM frame computation failed (e.g., high fan-in to shared labels).
                // Use the pre-compiled interpreter code directly.
                boolean showFallback = System.getenv("JPERL_SHOW_FALLBACK") != null;
                if (showFallback) {
                    System.err.println(fallbackDiagnostic(ctx, ast,
                            fallback.getCause() != null ? fallback.getCause() : fallback, "main program"));
                }
                EmitterMethodCreator.discardUninstalledDirectCallDescriptors(ctx);
                return fallback.interpretedCode;
            } catch (Throwable e) {
                // Check if this is a recoverable compilation error that can use interpreter fallback
                // Catch Throwable (not just RuntimeException) because ClassFormatError
                // ("Too many arguments in method signature") extends Error, not Exception
                if (needsInterpreterFallback(e)) {
                    if (interpreterFallbackDisabled()) {
                        rethrow(e);
                    }
                    boolean showFallback = System.getenv("JPERL_SHOW_FALLBACK") != null;
                    if (showFallback) {
                        System.err.println(fallbackDiagnostic(ctx, ast, e, "main program"));
                    }

                    if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("Falling back to bytecode interpreter due to method size");
                    EmitterContext fallbackCtx = ctx;
                    // The interpreter replays CompilerFlagNodes, so it must not start from
                    // the parser's final strict state. Do that on a private snapshot: the
                    // live parser context is still used by lazy sub definitions registered
                    // while fallback bytecode is compiled.
                    if (ctx.symbolTable != null) {
                        ScopedSymbolTable fallbackSymbolTable = ctx.symbolTable.snapShot();
                        fallbackSymbolTable.strictOptionsStack.pop();
                        fallbackSymbolTable.strictOptionsStack.push(0);
                        fallbackCtx = new EmitterContext(
                                ctx.javaClassInfo,
                                fallbackSymbolTable,
                                ctx.mv,
                                ctx.cw,
                                ctx.contextType,
                                ctx.isBoxed,
                                ctx.errorUtil,
                                ctx.compilerOptions,
                                ctx.unitcheckBlocks
                        );
                    }
                    BytecodeCompiler compiler = new BytecodeCompiler(
                            ctx.compilerOptions.fileName,
                            1,
                            ctx.errorUtil
                    );
                    InterpretedCode interpretedCode = compiler.compile(ast, fallbackCtx);
                    EmitterMethodCreator.discardUninstalledDirectCallDescriptors(ctx);
                    if (ctx.symbolTable != null && fallbackCtx.symbolTable != null) {
                        ctx.symbolTable.copyFlagsFrom(fallbackCtx.symbolTable);
                    }

                    if (ctx.compilerOptions.disassembleEnabled) {
                        System.out.println("=== Interpreter Bytecode ===");
                        System.out.println(Disassemble.disassemble(interpretedCode));
                        System.out.println("=== End Bytecode ===");
                    }

                    return interpretedCode;
                } else if (e instanceof RuntimeException) {
                    throw (RuntimeException) e;
                } else {
                    throw new RuntimeException(e);
                }
            }
        }
    }

    private static <T> Map<String, T> snapshotBeginHandoffs(Map<String, T> variables) {
        Map<String, T> snapshot = new HashMap<>();
        for (Map.Entry<String, T> entry : variables.entrySet()) {
            if (entry.getKey().startsWith("PerlOnJava::_BEGIN_")) {
                snapshot.put(entry.getKey(), entry.getValue());
            }
        }
        return snapshot;
    }

    private static <T> void restoreBeginHandoffs(
            Map<String, T> variables, Map<String, T> snapshot) {
        if (snapshot == null) {
            return;
        }
        snapshot.forEach(variables::putIfAbsent);
    }

    private static boolean needsInterpreterFallback(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            // VerifyError means the JVM rejected the generated bytecode
            // (e.g., invalid stack map frames from complex control flow).
            // Fall back to interpreter instead of crashing.
            if (t instanceof VerifyError) {
                return true;
            }
            String msg = t.getMessage();
            if (msg != null && (
                    msg.contains("Method too large") ||
                            msg.contains("Too many arguments in method signature") ||
                            msg.contains("ASM frame computation failed") ||
                            msg.contains("Unexpected runtime error during bytecode generation") ||
                            msg.contains("dstFrame") ||
                            msg.contains("requires interpreter fallback"))) {
                return true;
            }
        }
        return false;
    }

    private static boolean interpreterFallbackDisabled() {
        return System.getenv("JPERL_DISABLE_INTERPRETER_FALLBACK") != null;
    }

    private static void rethrow(Throwable failure) throws Exception {
        if (failure instanceof Error error) throw error;
        if (failure instanceof Exception exception) throw exception;
        throw new RuntimeException(failure);
    }

    private static String fallbackDiagnostic(
            EmitterContext ctx, Node ast, Throwable failure, String unitName) {
        String file = ctx != null && ctx.compilerOptions != null
                && ctx.compilerOptions.fileName != null
                ? ctx.compilerOptions.fileName : "<unknown>";
        int line = -1;
        if (ctx != null && ctx.errorUtil != null && ast != null) {
            try {
                line = ctx.errorUtil.getSourceLocationAccurate(ast.getIndex()).lineNumber();
            } catch (RuntimeException ignored) {
                // Keep fallback reporting available when source metadata is incomplete.
            }
        }
        String cause = failure.getClass().getSimpleName();
        if (failure.getMessage() != null && !failure.getMessage().isBlank()) {
            cause += ": " + failure.getMessage().split("\\R", 2)[0];
        }
        return "Note: Interpreter fallback for " + unitName + " at " + file + ":" + line
                + " due to " + cause;
    }

    /**
     * Compiles Perl code to RuntimeCode without executing it.
     * This allows compilation once and execution multiple times for better performance.
     *
     * @param compilerOptions Compiler flags, file name and source code
     * @return The compiled code instance (can be used with RuntimeCode.apply via MethodHandle)
     * @throws Exception if compilation fails
     */
    public static Object compilePerlCode(CompilerOptions compilerOptions) throws Exception {
        try (PerlRuntime.Binding runtimeBinding = PerlRuntime.bindCurrentOrNew();
             CompilationLockGuard ignored = acquireCompilationLock()) {
        ScopedSymbolTable savedCurrentScope = SpecialBlockParser.getCurrentScope();
        try {
        ArgumentParser.applyPerlShebangSwitches(compilerOptions.code, compilerOptions);
        GlobalContext.setThreadTaintMode(compilerOptions.taintMode || compilerOptions.taintWarnings);
        GlobalContext.setThreadTaintWarningMode(compilerOptions.taintWarnings);
        ScopedSymbolTable globalSymbolTable = new ScopedSymbolTable();
        globalSymbolTable.enterScope();
        globalSymbolTable.addVariable("this", "", null); // anon sub instance is local variable 0
        globalSymbolTable.addVariable("@_", "our", null); // Argument list is local variable 1
        globalSymbolTable.addVariable("wantarray", "", null); // Call context is local variable 2

        if (compilerOptions.codeHasEncoding) {
            globalSymbolTable.enableStrictOption(Strict.HINT_UTF8);
        }

        EmitterContext ctx = new EmitterContext(
                new JavaClassInfo(),
                globalSymbolTable.snapShot(),
                null,
                null,
                RuntimeContextType.SCALAR,  // Default to SCALAR context
                true,
                null,
                compilerOptions,
                new RuntimeArray()
        );

        if (!PerlRuntime.current().globalState().coreGlobalsInitialized()) {
            PerlRuntime.current().globalState().markCoreGlobalsInitialized();
            GlobalContext.initializeGlobals(compilerOptions);
        }

        // Tokenize
        compilerOptions.deparseSourceCode = compilerOptions.code;
        Lexer lexer = new Lexer(compilerOptions.code);
        List<LexerToken> tokens = lexer.tokenize();
        compilerOptions.code = null;  // Free memory

        // Parse
        ctx.errorUtil = new ErrorMessageUtil(ctx.compilerOptions.fileName, tokens);
        Parser parser = new Parser(ctx, tokens, compilerOptions.sourceHasMalformedUtf8Bytes);
        parser.isTopLevelScript = false;  // Not top-level for compiled script
        Node ast = parser.parse();

        // Compile to class or bytecode based on flag
        ctx.errorUtil = new ErrorMessageUtil(ctx.compilerOptions.fileName, tokens);
        ctx.symbolTable = ctx.symbolTable.snapShot();
        SpecialBlockParser.setCurrentScope(ctx.symbolTable);

        // Use unified compilation path (works for JSR 223 too!)
        return compileToExecutable(ast, ctx);
        } finally {
            SpecialBlockParser.setCurrentScope(savedCurrentScope);
        }
        }
    }
}
