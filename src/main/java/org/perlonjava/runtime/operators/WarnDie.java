package org.perlonjava.runtime.operators;

import org.perlonjava.backend.bytecode.InterpreterState;
import org.perlonjava.backend.jvm.ByteCodeSourceMapper;
import org.perlonjava.frontend.parser.SpecialBlockParser;
import org.perlonjava.frontend.semantic.ScopedSymbolTable;
import org.perlonjava.runtime.perlmodule.Universal;
import org.perlonjava.runtime.perlmodule.Warnings;
import org.perlonjava.runtime.perlmodule.Guard;
import org.perlonjava.runtime.regex.RuntimeRegex;
import org.perlonjava.runtime.runtimetypes.*;

import java.util.HashMap;

import static org.perlonjava.runtime.runtimetypes.GlobalVariable.*;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarUndef;
import static org.perlonjava.runtime.runtimetypes.SpecialBlock.runEndBlocks;

/**
 * The WarnDie class provides implementations for the warn, die, and exit operations,
 * which are used to issue warnings and terminate execution with an error message,
 * respectively. These operations can trigger custom signal handlers if defined.
 */
public class WarnDie {

    private static final ThreadLocal<Boolean> WRITING_WARNING =
            ThreadLocal.withInitial(() -> Boolean.FALSE);

    public static boolean isInsideUnhandledDieHandler() {
        return PerlRuntime.current().executionState().insideUnhandledDieHandler;
    }

    private record SyntheticDieCallerFrame(String packageName, String filename, int line) {
    }

    /**
     * Returns true when a %SIG slot holds one of Perl 5's reserved string
     * values ("DEFAULT" or "IGNORE") rather than a real handler. In that
     * case Perl 5 does NOT invoke any handler when the corresponding event
     * fires; trying to dispatch on the string would otherwise look up a
     * sub by that literal name (e.g. `&main::DEFAULT`) and croak with
     * "Undefined subroutine".
     *
     * Real-world repro: URI::Find::find() does
     *     local $SIG{__DIE__} = 'DEFAULT';
     * and then calls URI->new(...) which internally does
     *     eval "require URI::git";
     * If `URI::git` is missing, the eval-string failure dispatched
     * through this handler tried to call `&main::DEFAULT` and clobbered
     * $@ inside _is_uri, making `git://` and `svn+ssh://` URIs
     * undetectable (URI-Find t/Find.t tests 355, 364).
     */
    private static boolean isReservedSigString(RuntimeScalar sig) {
        if (sig == null || !sig.getDefinedBoolean()) return false;
        // Only treat plain strings as reserved; CODE refs / globs are real handlers.
        if (RuntimeScalarType.isReference(sig)) return false;
        if (sig.type == RuntimeScalarType.CODE) return false;
        if (sig.type == RuntimeScalarType.GLOB || sig.type == RuntimeScalarType.GLOBREFERENCE) return false;
        String s = sig.toString();
        return "DEFAULT".equals(s) || "IGNORE".equals(s);
    }

    /** Whether a die at this point could run a Perl-level __DIE__ handler. */
    public static boolean dieHandlerMayRun() {
        RuntimeScalar sig = getGlobalHash("main::SIG").get("__DIE__");
        return sig != null && sig.getDefinedBoolean();
    }

    /** A localized CODE slot may remain declared while its callable body is absent. */
    private static boolean hasUsableSigHandler(RuntimeScalar sig) {
        if (sig == null || !sig.getDefinedBoolean()) {
            return false;
        }
        return sig.type != RuntimeScalarType.CODE
                || !(sig.value instanceof RuntimeCode code)
                || code.defined();
    }

    /** True only when __WARN__ is an active, non-reserved Perl signal handler. */
    public static boolean hasCustomWarningHandler() {
        RuntimeScalar sig = getGlobalHash("main::SIG").get("__WARN__");
        return hasUsableSigHandler(sig) && !isReservedSigString(sig);
    }

    private static Throwable unwrapException(Throwable throwable) {
        Throwable current = throwable;

        // Unwrap RuntimeExceptions that just wrap other exceptions
        while (current instanceof RuntimeException && current.getCause() != null) {
            Throwable cause = current.getCause();

            // Stop unwrapping if we find a meaningful exception
            if (cause instanceof PerlDieException pde) {
                return pde;
            }
            if (cause instanceof PerlCompilerException pc) {
                return pc;
            }
            current = cause;
        }
        return throwable;
    }

    private static SyntheticDieCallerFrame firstPerlFrame(Throwable throwable) {
        try {
            ExceptionFormatter.StackTraceResult result = ExceptionFormatter.formatExceptionDetailed(throwable);
            if (result.frames().isEmpty()) {
                return null;
            }
            var frame = result.frames().getFirst();
            if (frame.size() < 3 || frame.get(1) == null || frame.get(1).isEmpty()) {
                return null;
            }
            int line = Integer.parseInt(frame.get(2));
            return new SyntheticDieCallerFrame(frame.get(0), frame.get(1), line);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String signalHandlerSubName(RuntimeScalar sigHandler) {
        if (sigHandler == null || sigHandler.type != RuntimeScalarType.CODE
                || !(sigHandler.value instanceof RuntimeCode code)) {
            return null;
        }
        if (code.subName == null || code.subName.isEmpty()) {
            return null;
        }
        if (code.subName.contains("::")) {
            return code.subName;
        }
        String pkg = code.packageName != null && !code.packageName.isEmpty()
                ? code.packageName
                : "main";
        return pkg + "::" + code.subName;
    }

    private static void writeWarningToStderr(String message) {
        if (WRITING_WARNING.get()) {
            // A tied STDERR::PRINT can itself warn. Re-entering the tied
            // handle would recurse until the JVM stack is exhausted.
            System.err.print(message);
            System.err.flush();
            return;
        }
        WRITING_WARNING.set(Boolean.TRUE);
        try {
        RuntimeIO stderrIO = getGlobalIO("main::STDERR").getRuntimeIO();
        if (stderrIO == null) {
            stderrIO = RuntimeIO.getStderr();
        }
        if (stderrIO != null) {
            stderrIO.write(message);
            stderrIO.flush();
        } else {
            System.err.print(message);
            System.err.flush();
        }
        } finally {
            WRITING_WARNING.remove();
        }
    }

    /**
     * Deliver an unhandled fatal diagnostic without permitting a tied STDERR
     * method's own warning to recursively invoke that method again.
     */
    public static void writeFatalDiagnostic(RuntimeIO stderr, String message) {
        if (stderr == null || WRITING_WARNING.get()) {
            System.err.print(message);
            System.err.flush();
            return;
        }
        if (!(stderr instanceof TieHandle)) {
            stderr.writeDiagnostic(message);
            stderr.flush();
            return;
        }
        WRITING_WARNING.set(Boolean.TRUE);
        try {
            stderr.write(message);
            stderr.flush();
        } catch (Throwable tiedFailure) {
            Throwable failure = unwrapException(tiedFailure);
            // Escaped control flow from PRINT replaces the original error.
            // Other reporting failures must retain the original diagnostic.
            System.err.print(isEscapedControlFlowFailure(failure)
                    ? ErrorMessageUtil.stringifyException(failure) : message);
            System.err.flush();
        } finally {
            WRITING_WARNING.remove();
        }
    }

    private static boolean isEscapedControlFlowFailure(Throwable failure) {
        if (!(failure instanceof PerlCompilerException)
                && !(failure instanceof PerlDieException)) return false;
        String message = failure.getMessage();
        if (message == null) return false;
        for (String operator : new String[]{"last", "next", "redo", "goto", "return", "continue", "break"}) {
            if (message.startsWith("Can't \"" + operator + "\"")) return true;
        }
        return false;
    }

    public static RuntimeException maybeInvokeUnhandledDieHandler(RuntimeException e) {
        Throwable unwrapped = unwrapException(e);
        if (unwrapped instanceof PerlDieException
                || unwrapped instanceof PerlExitException
                || unwrapped instanceof PerlThreadExitException) {
            return e;
        }
        // Inside eval the handler is also invoked here, at the innermost
        // subroutine boundary and before that frame releases its lexicals and
        // local values. Perl calls $SIG{__DIE__} before unwinding, so a handler
        // that drops the last outer reference to an object must not destroy it
        // while a dying frame's lexical still owns it. catchEval only invokes
        // the handler for errors that never crossed such a boundary.
        //
        // The first boundary decides for the whole unwind, including when no
        // handler is installed there: an outer handler restored by unwinding
        // a `local $SIG{__DIE__}` must not run for this error.
        var seen = PerlRuntime.current().executionState().unhandledDieHandlerSeen;
        if (seen.containsKey(unwrapped)) {
            return e;
        }
        seen.put(unwrapped, Boolean.TRUE);

        RuntimeScalar sig = getGlobalHash("main::SIG").get("__DIE__");
        if (!hasUsableSigHandler(sig) || isReservedSigString(sig)) {
            return e;
        }

        RuntimeArray args = new RuntimeArray();
        RuntimeArray.push(args, new RuntimeScalar(ErrorMessageUtil.stringifyException(unwrapped)));
        RuntimeScalar sigHandler = new RuntimeScalar(sig);
        SyntheticDieCallerFrame syntheticFrame = firstPerlFrame(unwrapped);
        String handlerSubName = signalHandlerSubName(sigHandler);

        int level = DynamicVariableManager.getLocalLevel();
        DynamicVariableManager.pushLocalVariable(sig);
        ExecutionRuntimeState runtimeState = PerlRuntime.current().executionState();
        boolean wasInsideUnhandledDieHandler = runtimeState.insideUnhandledDieHandler;
        runtimeState.insideUnhandledDieHandler = true;
        boolean pushedSyntheticFrame = false;
        try {
            if (syntheticFrame != null) {
                RuntimeCode.pushSyntheticCallerFrame(
                        syntheticFrame.packageName(),
                        syntheticFrame.filename(),
                        syntheticFrame.line(),
                        handlerSubName);
                pushedSyntheticFrame = true;
            }
            RuntimeCode.apply(sigHandler, args, RuntimeContextType.SCALAR);
        } catch (Throwable handlerException) {
            // The replacement exception propagates instead of the original,
            // so the original no longer needs a handled marker.
            seen.remove(unwrapped);
            Throwable handled = unwrapException(handlerException);
            if (handled instanceof RuntimeException re) {
                return re;
            }
            return new RuntimeException(handled);
        } finally {
            if (pushedSyntheticFrame) {
                RuntimeCode.popSyntheticCallerFrame();
            }
            runtimeState.insideUnhandledDieHandler = wasInsideUnhandledDieHandler;
            DynamicVariableManager.popToLocalLevel(level);
        }
        return e;
    }

    /**
     * Catches the exception in an eval-block.
     * Note: PerlExitException should NEVER be caught by eval{} - it always propagates.
     */
    public static RuntimeScalar catchEval(Throwable e) {
        e = unwrapException(e);
        
        // exit() should never be caught by eval{} - re-throw it
        if (e instanceof PerlExitException exit) {
            throw exit;
        }
        if (e instanceof PerlThreadExitException exit) {
            throw exit;
        }

        RuntimeScalar pendingWarning = PerlRuntime.current().executionState()
                .pendingThreadWarningHandler;
        PerlRuntime.current().executionState().pendingThreadWarningHandler = null;
        if (pendingWarning != null) {
            RuntimeScalar.scopeExitCleanup(pendingWarning);
        }
        
        RuntimeScalar err = getGlobalVariable("main::@");

        if (e instanceof PerlDieException pde) {
            RuntimeBase payload = pde.getPayload();
            if (payload != null) {
                err.set(payload.getFirst());
            }
            // die() already invokes $SIG{__DIE__} (when defined). Perl's eval
            // should not invoke it again while catching the exception.
            return scalarUndef;
        } else {
            err.set(new RuntimeScalar(ErrorMessageUtil.stringifyException(e)));
        }

        // Dispatch was already decided at the subroutine boundary the error
        // crossed, while the handler in effect at the error was still visible.
        if (PerlRuntime.current().executionState().unhandledDieHandlerSeen.remove(e) != null) {
            return scalarUndef;
        }

        RuntimeScalar sig = getGlobalHash("main::SIG").get("__DIE__");
        if (hasUsableSigHandler(sig) && !isReservedSigString(sig)) {
            RuntimeArray args = new RuntimeArray();
            RuntimeArray.push(args, new RuntimeScalar(err));

            RuntimeScalar sigHandler = new RuntimeScalar(sig);

            // Undefine $SIG{__DIE__} before calling the handler to avoid infinite recursion
            int level = DynamicVariableManager.getLocalLevel();
            DynamicVariableManager.pushLocalVariable(sig);

            // Temporarily restore eval depth so $^S reads 1 inside the handler.
            // By the time we reach catchEval(), evalDepth has already been decremented
            // by the eval catch block, but the handler should see $^S=1 since we are
            // conceptually still inside eval (Perl 5 calls the handler before unwinding).
            RuntimeCode.incrementEvalDepth();
            boolean pushedEvalFrame = InterpreterState.pushEvalFrameForCurrentInterpreter();
            try {
                RuntimeCode.apply(sigHandler, args, RuntimeContextType.SCALAR);
            } catch (Throwable handlerException) {
                // Unwrap RuntimeException to get to the real exception
                handlerException = unwrapException(handlerException);

                // If the handler dies, use its payload as the new error
                if (handlerException instanceof PerlDieException pde) {
                    RuntimeBase handlerPayload = pde.getPayload();
                    if (handlerPayload != null) {
                        err.set(handlerPayload.getFirst());
                    }
                } else {
                    // If the handler throws any other exception, stringify it
                    err.set(new RuntimeScalar(ErrorMessageUtil.stringifyException(handlerException)));
                }
            } finally {
                if (pushedEvalFrame) {
                    InterpreterState.pop();
                }
                RuntimeCode.decrementEvalDepth();
                // Restore $SIG{__DIE__}
                DynamicVariableManager.popToLocalLevel(level);
            }
        }
        return scalarUndef;
    }

    /**
     * Issues a warning message. If a custom warning handler is defined in the
     * global %SIG hash under the "__WARN__" key, it will be invoked with the
     * warning message. Otherwise, the message is printed to standard error.
     *
     * @param message The warning message to be issued.
     * @param where   Additional context or location information to append to the message.
     * @return A RuntimeBase representing the result of the warning operation.
     */
    public static RuntimeBase warn(RuntimeBase message, RuntimeScalar where) {
        return warn(message, where, null, 0);
    }

    public static RuntimeBase warn(RuntimeBase message, RuntimeScalar where, String fileName, int lineNumber) {
        // PERL5DB is debugger bootstrap code; Perl emits its implicit warning
        // without the eval-string source suffix in this special context.
        if (org.perlonjava.runtime.debugger.DebugHooks.isExecutingPerl5db()) {
            where = new RuntimeScalar("");
        }
        RuntimeScalar sig = getGlobalHash("main::SIG").get("__WARN__");

        // FETCH a tied warn argument once before deciding whether it is a
        // reference. Perl passes a referenced value through __WARN__ handlers
        // unchanged, while the default handler stringifies it with location.
        // warn LIST concatenates every argument before deciding whether the
        // resulting text already ends in a newline.  Looking at only the
        // first list item incorrectly appends a source location to
        // `warn "foo", "bar\n"`.
        RuntimeBase messageValue = message instanceof RuntimeList list
                ? list.size() == 1 && !(list.elements.getFirst() instanceof RuntimeArray)
                        ? list.getFirst()
                        : new RuntimeScalar(warnListToString(list))
                : message instanceof RuntimeArray array
                        ? new RuntimeScalar(warnArrayToString(array))
                        : message.getFirst();
        if (messageValue instanceof RuntimeScalar scalar
                && scalar.type == RuntimeScalarType.TIED_SCALAR) {
            messageValue = scalar.tiedFetch();
        }
        // If message is empty or just whitespace, handle special cases
        String messageStr = messageValue.toString();
        RuntimeScalar finalMessage;

        if (messageValue instanceof RuntimeScalar messageScalar
                && RuntimeScalarType.isReference(messageScalar)) {
            // A reference remains the warning argument even when its string
            // overload produces an empty string. Perl passes that reference
            // through to __WARN__ unchanged.
            finalMessage = messageScalar;
        } else if (messageStr.isEmpty()) {
            RuntimeScalar err = getGlobalVariable("main::@");
            // Resolve tied $@ once to avoid double FETCH (Perl 5 fetches $@ exactly once)
            if (err.type == RuntimeScalarType.TIED_SCALAR) {
                err = err.tiedFetch();
            }
            if (RuntimeScalarType.isReference(err)) {
                // If $@ is a reference, pass it directly to the signal handler
                finalMessage = new RuntimeScalar(err);
            } else if (err.getDefinedBoolean() && !err.toString().isEmpty()) {
                // String in $@, append "...caught" with location. If $@ has no
                // trailing newline, Perl appends directly after the message.
                String errStr = err.toString();
                String caught = errStr.endsWith("\n") ? "\t...caught" : "\t...caught";
                String out = errStr + caught + where;
                if (!out.endsWith("\n")) {
                    out += ".\n";
                }
                finalMessage = new RuntimeScalar(out);
            } else {
                finalMessage = new RuntimeScalar("Warning: something's wrong" + where.toString());
                if (!finalMessage.toString().endsWith("\n")) {
                    finalMessage.set(finalMessage + ".\n");
                }
            }
        } else {
            // String message
            String out = messageStr;
            if (!out.endsWith("\n")) {
                String whereStr = where.toString();
                String callbackLocation = PerlRuntime.current().executionState()
                        .activeRegexCallbackLocations.peek();
                if (callbackLocation != null && !callbackLocation.isEmpty()) {
                    whereStr = callbackLocation;
                }
                // Prefer an explicit source site supplied by a runtime builtin;
                // otherwise derive one from the Perl call stack.
                if (whereStr.isEmpty()) {
                    if (fileName != null && !fileName.isEmpty()) {
                        whereStr = " at " + fileName + " line " + lineNumber;
                    } else {
                        whereStr = getPerlLocationFromStack();
                    }
                }
                out += whereStr;
                if (sig.getDefinedBoolean() && !isReservedSigString(sig)) {
                    RuntimeIO lastRead = RuntimeIO.getLastReadlineHandle();
                    String diagnosticName = lastRead == null ? null : lastRead.getDiagnosticReadlineHandleName();
                    // Only a source-level lexical filehandle expression retains
                        // readline context for a subsequent custom warning handler.
                        // Named handles such as DATA are used internally while loading
                        // source and must not decorate unrelated warnings.
                        if (diagnosticName != null && (diagnosticName.startsWith("$")
                                || messageStr.startsWith("utf8 \""))) {
                            String filehandleContext = getFilehandleContext();
                            if (filehandleContext != null && !filehandleContext.isEmpty()) {
                                out += filehandleContext;
                        }
                    }
                }
                // Add period and newline if location info was added
                if (!whereStr.isEmpty()) {
                    out += ".\n";
                } else if (!out.endsWith("\n")) {
                    out += "\n";
                }
            }
            finalMessage = new RuntimeScalar(out);
        }

        boolean hasWarningHandler = hasUsableSigHandler(sig) && !isReservedSigString(sig);
        if (RuntimeScalarType.isReference(finalMessage) && !hasWarningHandler) {
            String out = finalMessage.toString();
            String whereStr = where.toString();
            out += whereStr;
            if (!out.endsWith("\n")) {
                out += whereStr.isEmpty() ? "\n" : ".\n";
            }
            finalMessage = new RuntimeScalar(out);
        }

        if (hasWarningHandler) {
            RuntimeArray args = new RuntimeArray();
            RuntimeArray.push(args, finalMessage);

            RuntimeScalar sigHandler = new RuntimeScalar(sig);

            // Undefine $SIG{__WARN__} before calling the handler to avoid infinite recursion
            int level = DynamicVariableManager.getLocalLevel();
            DynamicVariableManager.pushLocalVariable(sig);

            try {
                RuntimeList res = RuntimeCode.apply(sigHandler, args, RuntimeContextType.SCALAR);

                // Handle TAILCALL with trampoline loop (for goto &sub in __WARN__ handlers)
                while (res.isNonLocalGoto()) {
                    RuntimeControlFlowList flow = (RuntimeControlFlowList) res;
                    if (flow.getControlFlowType() == ControlFlowType.TAILCALL) {
                        RuntimeScalar codeRef = flow.getTailCallCodeRef();
                        RuntimeArray callArgs = flow.getTailCallArgs();
                        res = RuntimeCode.apply(codeRef, "tailcall", callArgs, RuntimeContextType.SCALAR);
                    } else {
                        break;
                    }
                }
            } finally {
                // A handler may die; its temporary SIG slot must still unwind
                // so later warnings use the caller's original handler.
                DynamicVariableManager.popToLocalLevel(level);
            }

            return new RuntimeScalar(1);  // Perl's warn() always returns 1
        }

        // $SIG{__WARN__} = 'IGNORE' suppresses the warning entirely; 'DEFAULT'
        // (and the unset case) falls through to writing on STDERR.
        if (sig.getDefinedBoolean() && "IGNORE".equals(sig.toString())
                && !RuntimeScalarType.isReference(sig)
                && sig.type != RuntimeScalarType.CODE
                && sig.type != RuntimeScalarType.GLOB
                && sig.type != RuntimeScalarType.GLOBREFERENCE) {
            return new RuntimeScalar(1);
        }

        String warningText = finalMessage.toString();
        RuntimeIO stderrIO = getGlobalIO("main::STDERR").getRuntimeIO();
        if (stderrIO == null) {
            stderrIO = RuntimeIO.getStderr();
        }
        if (stderrIO != null && stderrIO.isByteMode() && containsWideCharacter(warningText)) {
            String location = where.toString();
            writeWarningToStderr("Wide character in warn" + location
                    + (location.isEmpty() ? "\n" : ".\n"));
            warningText = encodeUtf8BytesAsCharacters(warningText);
        }
        writeWarningToStderr(warningText);

        return new RuntimeScalar(1);  // Perl's warn() always returns 1
    }

    /** Concatenate list arguments that survived list context as a single item. */
    private static String warnListToString(RuntimeList list) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            RuntimeBase value = list.elements.get(i);
            if (value instanceof RuntimeArray array) {
                text.append(warnArrayToString(array));
            } else if (value instanceof RuntimeList nested) {
                text.append(warnListToString(nested));
            } else {
                text.append(value.toString());
            }
        }
        return text.toString();
    }

    private static String warnArrayToString(RuntimeArray array) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < array.size(); i++) {
            text.append(array.get(i).toString());
        }
        return text.toString();
    }

    private static boolean containsWideCharacter(String text) {
        return text.codePoints().anyMatch(codePoint -> codePoint > 0xFF);
    }

    /** Perl writes UTF-8 bytes to a byte-oriented handle after warning. */
    private static String encodeUtf8BytesAsCharacters(String text) {
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        StringBuilder encoded = new StringBuilder(bytes.length);
        for (byte value : bytes) {
            encoded.append((char) (value & 0xFF));
        }
        return encoded.toString();
    }

    /**
     * Issues a warning message with category checking.
     * - If the warning category is not enabled in the caller's scope, suppresses the warning.
     * - If the warning category is suppressed at runtime (via "no warnings"), suppresses it.
     * - If the warning category is FATAL in the caller's scope, throws an exception instead.
     *
     * @param message  The warning message to be issued.
     * @param where    Additional context or location information.
     * @param category The warning category (e.g., "uninitialized", "numeric").
     * @return A RuntimeBase representing the result of the warning operation.
     */
    public static RuntimeBase warnWithCategory(RuntimeBase message, RuntimeScalar where, String category) {
        return warnWithCategory(message, where, category, null, 0, false, null);
    }

    public static RuntimeBase warnWithCategory(RuntimeBase message, RuntimeScalar where, String category,
                                                String fileName, int lineNumber) {
        return warnWithCategory(message, where, category, fileName, lineNumber, false, null);
    }

    public static RuntimeBase warnWithCategoryByDefault(
            RuntimeBase message, RuntimeScalar where, String category) {
        return warnWithCategory(message, where, category, null, 0, true, null);
    }

    /** Emit a category warning using the lexical bits of the Perl code that raised it. */
    public static RuntimeBase warnWithCategoryFromCode(RuntimeBase message, RuntimeScalar where,
            String category, String warningBits) {
        return warnWithCategory(message, where, category, null, 0, false, warningBits);
    }

    private static RuntimeBase warnWithCategory(RuntimeBase message, RuntimeScalar where, String category,
            String fileName, int lineNumber, boolean enabledByDefault, String warningBitsOverride) {
        return switch (categoryDecision(category, enabledByDefault, warningBitsOverride)) {
            case CATEGORY_FATAL -> die(message, where, fileName, lineNumber);
            case CATEGORY_WARN -> warn(message, where, fileName, lineNumber);
            default -> new RuntimeScalar();
        };
    }

    public static void warnPipeExecFailure(String executable, String error) {
        // Perl handles these warnings in the forked child. A failed
        // ProcessBuilder start has no child in which to die or run a handler.
        if (categoryDecision("exec", false, null) == CATEGORY_WARN && !hasCustomWarningHandler()) {
            warn(new RuntimeScalar("Can't exec \"" + executable + "\": " + error),
                    RuntimeScalarCache.scalarEmptyString);
        }
    }

    private static final int CATEGORY_SUPPRESSED = 0;
    private static final int CATEGORY_WARN = 1;
    private static final int CATEGORY_FATAL = 2;

    /**
     * True when an operand is undefined for an uninitialized-value warning.
     * The type check keeps the defined path cheap; magic scalars such as
     * {@code $%} report type UNDEF but compute a defined value, so they are
     * confirmed through {@link RuntimeScalar#getDefinedBoolean()}.
     */
    public static boolean isUndefinedOperand(RuntimeScalar value) {
        return value.type == RuntimeScalarType.UNDEF && !value.getDefinedBoolean();
    }

    /**
     * Emit "Use of uninitialized value[ NAME] in OPERATION".
     * The variable name is resolved only after the category is known to be
     * active, so callers on a suppressed path pay for the decision alone.
     */
    public static void warnUninitialized(RuntimeScalar value, String operation) {
        warnUninitialized(value, operation, RuntimeScalarCache.scalarEmptyString);
    }

    /** Variant of {@link #warnUninitialized(RuntimeScalar, String)} with an explicit location. */
    public static void warnUninitialized(RuntimeScalar value, String operation, RuntimeScalar where) {
        int decision = categoryDecision("uninitialized", false, null);
        if (decision == CATEGORY_SUPPRESSED) return;
        String name = UninitializedValueNames.describe(value);
        RuntimeScalar message = new RuntimeScalar("Use of uninitialized value"
                + (name == null ? "" : " " + name) + " in " + operation);
        if (decision == CATEGORY_FATAL) {
            die(message, where, null, 0);
        } else {
            warn(message, where, null, 0);
        }
    }

    private static int categoryDecision(String category, boolean enabledByDefault,
            String warningBitsOverride) {
        if (WarningFlags.areWarningsForcedOff()) {
            return CATEGORY_SUPPRESSED;
        }
        if (SpecialBlockParser.isCompileTimeCodeRunning()) {
            ScopedSymbolTable compileScope = SpecialBlockParser.getCurrentScope();
            if (compileScope != null && compileScope.isWarningCategoryDisabled(category)) {
                return CATEGORY_SUPPRESSED;
            }
        }
        // Perl-core helpers use `local $^W = 0` to suppress ordinary warnings
        // while probing numeric/string behavior. Warnings enabled by default
        // (such as prototype mismatch) remain active unless lexically disabled.
        if (Warnings.isWarnFlagLocalized() && !Warnings.isWarnFlagSet() && !enabledByDefault) {
            return CATEGORY_SUPPRESSED;
        }

        // Every RuntimeCode execution boundary installs and restores its
        // definition-time warning bits, while statement flag nodes refine the
        // runtime channel for nested lexical scopes. This makes the runtime
        // value authoritative for ordinary warnings on both backends.
        String warningBits = warningBitsOverride;
        if (warningBits == null) {
            warningBits = org.perlonjava.runtime.WarningBitsRegistry.getRuntimeWarningBits();
        }
        if (warningBits == null) {
            warningBits = getWarningBitsFromCurrentContext();
        }
        if (warningBits == null) {
            warningBits = org.perlonjava.runtime.WarningBitsRegistry.getCurrent();
        }
        // If warning bits are available, check if this category is enabled
        if (WarningFlags.areWarningsForcedOn()) {
            if (warningBits != null && WarningFlags.isFatalInBits(warningBits, category)) {
                return CATEGORY_FATAL;
            }
        } else if (warningBits != null) {
            if (WarningFlags.isEnabledInBits(warningBits, category)) {
                // Category is lexically enabled - check for FATAL
                if (WarningFlags.isFatalInBits(warningBits, category)) {
                    return CATEGORY_FATAL;
                }
                // Fall through to emit warning
            } else if (!Warnings.isWarnFlagSet() && !enabledByDefault) {
                // Category not lexically enabled AND $^W not set - suppress
                return CATEGORY_SUPPRESSED;
            }
            // If $^W is set, fall through to emit warning even if not lexically enabled
        } else {
            // No bits from caller - fall back to $^W global flag
            if (!Warnings.isWarnFlagSet() && !enabledByDefault) {
                return CATEGORY_SUPPRESSED;
            }
        }
        
        // The runtime scope records categories explicitly disabled by a
        // lexical `no warnings`. That explicit mask remains authoritative
        // even when a caller has localized $^W to a true value: Perl's
        // dynamic all-warnings switch must not re-enable a category that the
        // currently executing callee disabled lexically.
        if (warningBitsOverride == null
                && (WarningFlags.hasRuntimeWarningScope()
                    ? WarningFlags.isWarningSuppressedAtRuntime(category)
                    : org.perlonjava.runtime.WarningBitsRegistry
                            .isRuntimeWarningCategoryDisabled(category))) {
            return CATEGORY_SUPPRESSED;
        }
        return CATEGORY_WARN;
    }

    /**
     * Gets warning bits by scanning the Java call stack for Perl frames.
     * This looks for org.perlonjava.anon* and perlmodule classes, which are
     * JVM-compiled Perl code, and returns the first found warning bits.
     * This is more reliable than using caller() which may skip frames.
     *
     * @return The warning bits string, or null if not available
     */
    private static String getWarningBitsFromCurrentContext() {
        Throwable t = new Throwable();
        for (StackTraceElement element : t.getStackTrace()) {
            String className = element.getClassName();
            // An interpreter frame owns the per-statement runtime warning
            // bits. Generated Perl frames below that boundary are callers,
            // not the currently executing callee, and must not override it.
            if (className.equals("org.perlonjava.backend.bytecode.BytecodeInterpreter")) {
                return null;
            }
            // Only look at compiled Perl frames for warning bits.
            // Skip perlmodule frames (Java-implemented builtins) — they don't
            // have lexical warning scopes; we want the Perl caller's scope.
            if (className.contains("org.perlonjava.anon")) {
                // Found a Perl frame - look up its warning bits
                String bits = org.perlonjava.runtime.WarningBitsRegistry.get(className);
                if (bits != null) {
                    return bits;
                }
            }
        }
        return null;
    }

    /**
     * Gets the Perl source location string (" at FILE line N") from the current
     * execution context. First checks interpreter frames (which don't create
     * org.perlonjava.anon* JVM stack entries), then falls back to scanning the
     * JVM call stack for compiled Perl frames.
     *
     * @return A location string like " at script.pl line 42", or empty string if not found
     */
    public static String getPerlLocationFromStack() {
        // Regex callbacks are compiled from an inner token stream. Its local
        // token line starts at one, but Perl diagnostics name the source line
        // containing the original match/qr expression. The callback CV carries
        // that mapped location explicitly for both execution backends.
        String callbackLocation = PerlRuntime.current().executionState()
                .activeRegexCallbackLocations.peek();
        if (callbackLocation != null && !callbackLocation.isEmpty()) {
            return callbackLocation;
        }
        for (int depth = 0; ; depth++) {
            RuntimeCode activeCode = RuntimeCode.getActiveCodeAt(depth);
            if (activeCode == null) break;
            // A generated CORE::warn wrapper may sit above the callback.
            // Prefer the first callback owner before consulting either backend's
            // local token map.
            if (activeCode.isRegexCallbackPseudoBlock
                    && activeCode.cvStartFile != null && !activeCode.cvStartFile.isEmpty()
                    && activeCode.cvStartLine > 0) {
                return " at " + activeCode.cvStartFile + " line " + activeCode.cvStartLine;
            }
        }

        // Check interpreter state first - interpreter frames don't create
        // org.perlonjava.anon* JVM stack entries, so JVM stack scanning
        // would skip them and find the wrong (calling Java code) location.
        var frame = InterpreterState.current();
        if (frame != null && frame.code() != null) {
            var pcs = InterpreterState.getPcStack();
            if (!pcs.isEmpty()) {
                int currentPc = pcs.getFirst();
                if (frame.code().pcToTokenIndex != null && !frame.code().pcToTokenIndex.isEmpty()) {
                    var pcEntry = frame.code().pcToTokenIndex.floorEntry(currentPc);
                    if (pcEntry != null) {
                        int tokenIndex = pcEntry.getValue();
                        if (frame.code().errorUtil != null) {
                            var loc = frame.code().errorUtil.getSourceLocationAccurate(tokenIndex);
                            if (loc.fileName() != null && !loc.fileName().isEmpty()) {
                                return " at " + loc.fileName() + " line " + loc.lineNumber();
                            }
                        }
                    }
                }
            }
        }

        // Fall back to JVM stack scanning for compiled Perl frames
        // Note: we skip org.perlonjava.runtime.perlmodule frames because those are
        // Java-implemented Perl builtins — we want the Perl caller's location.
        Throwable t = new Throwable();
        HashMap<ByteCodeSourceMapper.SourceLocation, String> locationToClassName = new HashMap<>();
        for (StackTraceElement element : t.getStackTrace()) {
            String className = element.getClassName();
            if (className.contains("org.perlonjava.anon")) {
                var loc = ByteCodeSourceMapper.parseStackTraceElement(element, locationToClassName);
                if (loc != null && loc.sourceFileName() != null && !loc.sourceFileName().isEmpty()) {
                    return " at " + loc.sourceFileName() + " line " + loc.lineNumber();
                }
            }
        }
        return "";
    }

    /**
     * Terminates execution with an error message. If a custom die handler is defined
     * in the global %SIG hash under the "__DIE__" key, it will be invoked with the
     * error message. Otherwise, a PerlCompilerException is thrown.
     *
     * @param message The error message to be issued.
     * @param where   Additional context or location information to append to the message.
     * @return A RuntimeBase representing the result of the die operation.
     * @throws PerlCompilerException if no custom die handler is defined.
     */
    public static RuntimeBase die(RuntimeBase message, RuntimeScalar where) {
        return die(message, where, null, 0);
    }

    public static RuntimeBase die(RuntimeBase message, RuntimeScalar where, String fileName, int lineNumber) {
        return die(message, where, fileName, lineNumber, false);
    }

    /** Raise a validation error using the Perl call site captured by the caller. */
    public static RuntimeBase dieAtCallSite(RuntimeBase message, String fileName, int lineNumber) {
        return die(message, new RuntimeScalar(""), fileName, lineNumber, true);
    }

    private static RuntimeBase die(
            RuntimeBase message, RuntimeScalar where, String fileName, int lineNumber,
            boolean preferCallSite) {
        var errVariable = getGlobalVariable("main::@");
        var oldErr = new RuntimeScalar(errVariable);
        RuntimeScalar first = message.getFirst();
        boolean objectMessage = RuntimeScalarType.isReference(first)
                && first.type != RuntimeScalarType.REGEX;

        if (!objectMessage && message.toString().isEmpty()) {
            // Empty message
            message = dieEmptyMessage(oldErr, fileName, lineNumber);
            first = message.getFirst();
            objectMessage = RuntimeScalarType.isReference(first)
                    && first.type != RuntimeScalarType.REGEX;
        }
        if (!objectMessage) {
            // Error message
            String out = message.toString();
            // A regex passed to die stringifies as its pattern, but Perl does
            // not append a source location to that special scalar value.
            if (!out.endsWith("\n") && first.type != RuntimeScalarType.REGEX) {
                // Add " at FILE line N" location
                String location = preferCallSite && fileName != null && !fileName.isEmpty()
                        && lineNumber > 0
                                ? " at " + fileName + " line " + lineNumber
                                : signatureMismatchLocation(out, where);
                if (location.isEmpty() && fileName != null && lineNumber > 0) {
                    location = " at " + fileName + " line " + lineNumber;
                }
                if (location.isEmpty() && (where == null || where.toString().isEmpty())) {
                    location = getPerlLocationFromStack();
                }
                out += location;
                // Add filehandle context if available (e.g., ", <DATA> chunk 1")
                String filehandleContext = getFilehandleContext();
                if (filehandleContext != null && !filehandleContext.isEmpty()) {
                    out += filehandleContext;
                }
                // Perl adds a period and newline to die messages
                if (!out.endsWith("\n")) {
                    out += ".\n";
                }
            }
            // Retain a regex payload in $@.  It stringifies to the same
            // pattern for eval callers, while preserving the special die
            // formatting rule for an unhandled exception.
            if (first.type == RuntimeScalarType.REGEX) {
                errVariable.set(first);
            } else {
                errVariable.set(out);
            }
        } else {
            // Error object
            errVariable.set(first);
        }

        // System.out.println("die :" + errVariable);

        RuntimeScalar sig = getGlobalHash("main::SIG").get("__DIE__");
        if (hasUsableSigHandler(sig) && !isReservedSigString(sig)) {
            RuntimeScalar sigHandler = new RuntimeScalar(sig);

            // Undefine $SIG{__DIE__} before calling the handler to avoid infinite recursion
            int level = DynamicVariableManager.getLocalLevel();
            DynamicVariableManager.pushLocalVariable(sig);

            boolean pushedEvalFrame = RuntimeCode.getEvalDepth() > 0
                    && InterpreterState.pushEvalFrameForCurrentInterpreterAtCurrentPc();
            var runtimeState = PerlRuntime.current().executionState();
            boolean wasInsideDieHandler = runtimeState.insideDieHandler;
            runtimeState.insideDieHandler = true;
            try {
                // Perl passes the actual value stored in $@ to __DIE__.  For a
                // string exception that includes the source-location suffix;
                // passing the raw argument instead makes `die @_` rethrows add
                // the handler's location and loses the original stack site.
                // Pass a snapshot: the handler may run eval, which clears $@.
                // Perl still gives __DIE__ the formatted exception value, but
                // that value must not alias the mutable global while the
                // handler is executing.
                // Invoke the handler with its own @_ frame.
                RuntimeList res = RuntimeCode.apply(sigHandler, null,
                        new RuntimeBase[]{new RuntimeScalar(errVariable)},
                        RuntimeContextType.SCALAR);

                // Handle TAILCALL with trampoline loop (for goto &sub in __DIE__ handlers)
                while (res.isNonLocalGoto()) {
                    RuntimeControlFlowList flow = (RuntimeControlFlowList) res;
                    if (flow.getControlFlowType() == ControlFlowType.TAILCALL) {
                        RuntimeScalar codeRef = flow.getTailCallCodeRef();
                        RuntimeArray callArgs = flow.getTailCallArgs();
                        res = RuntimeCode.apply(codeRef, "tailcall", callArgs, RuntimeContextType.SCALAR);
                    } else {
                        break;
                    }
                }
            } finally {
                runtimeState.insideDieHandler = wasInsideDieHandler;
                if (pushedEvalFrame) {
                    InterpreterState.pop();
                }
                // Restore $SIG{__DIE__}
                DynamicVariableManager.popToLocalLevel(level);
            }

            throw new PerlDieException(new RuntimeScalar(errVariable), snapshotWarningHandler(),
                    org.perlonjava.runtime.WarningBitsRegistry.getRuntimeWarningBits(),
                    WarningFlags.isWarningSuppressedAtRuntime("misc"));
        }

        throw new PerlDieException(new RuntimeScalar(errVariable), snapshotWarningHandler(),
                org.perlonjava.runtime.WarningBitsRegistry.getRuntimeWarningBits(),
                WarningFlags.isWarningSuppressedAtRuntime("misc"));
    }

    /**
     * Signature argument validation is emitted as a die inside the callee,
     * but Perl reports the location where the callee was invoked.  The
     * generated message is deliberately distinctive, so only that validation
     * path uses the caller location; ordinary die messages retain their
     * compile-time location.
     */
    private static String signatureMismatchLocation(String message, RuntimeScalar definitionWhere) {
        if (!message.startsWith("Too few arguments for ")
                && !message.startsWith("Too many arguments for ")
                && !message.startsWith("Odd name/value argument for subroutine '")
                && !message.startsWith("Odd number of paired arguments for ")
                && !message.startsWith("Missing required named parameter")
                && !message.startsWith("Unrecognized named parameter")
                && !isFunctionParametersDiagnostic(message)
                // Native subs use Perl's conventional Usage: diagnostic for
                // arguments that cannot be represented by their prototype.
                // These errors, like signature errors, are reported at the
                // call site rather than at the Java method definition.
                && !message.startsWith("Usage: Internals::")) {
            return definitionWhere.toString();
        }

        // Odd name/value validation can run before the eval call frame is
        // materialized by the backend.  The Perl-visible location is still
        // the eval source, not the surrounding file's call expression.
        if (message.startsWith("Odd name/value argument for subroutine '")
                && RuntimeCode.getEvalDepth() > 0) {
            return " at (eval 0) line 1";
        }

        for (int depth = 0; depth <= 1; depth++) {
            RuntimeList arguments = new RuntimeList();
            if (depth != 0) arguments.add(new RuntimeScalar(depth));
            RuntimeList caller = RuntimeCode.caller(arguments, RuntimeContextType.LIST);
            if (caller.size() >= 3 && caller.elements.get(1).getDefinedBoolean()
                    && caller.elements.get(2).getDefinedBoolean()) {
                return " at " + caller.elements.get(1) + " line " + caller.elements.get(2);
            }
        }
        return definitionWhere.toString();
    }

    private static boolean isFunctionParametersDiagnostic(String message) {
        if (!message.startsWith("In ")) return false;
        return message.contains(": parameter ")
                || message.contains(": missing named parameter:")
                || message.contains(": missing named parameters:")
                || message.contains(": no such named parameter:")
                || message.contains(": no such named parameters:")
                || message.contains(": invocant");
    }

    private static RuntimeScalar snapshotWarningHandler() {
        RuntimeScalar handler = getGlobalHash("main::SIG").get("__WARN__");
        if (!hasUsableSigHandler(handler) || isReservedSigString(handler)) {
            return null;
        }
        RuntimeScalar retained = new RuntimeScalar();
        retained.set(handler);
        RuntimeScalar previous = PerlRuntime.current().executionState()
                .pendingThreadWarningHandler;
        if (previous != null) {
            RuntimeScalar.scopeExitCleanup(previous);
        }
        PerlRuntime.current().executionState().pendingThreadWarningHandler = retained;
        return retained;
    }

    private static RuntimeBase dieEmptyMessage(RuntimeScalar oldErr, String fileName, int lineNumber) {
        if (oldErr.getDefinedBoolean() && !oldErr.toString().isEmpty()) {
            // Check if $@ contains an object reference with a PROPAGATE method
            if (RuntimeScalarType.isReference(oldErr)) {

                // Use Universal.can to check if the object has a PROPAGATE method
                RuntimeArray canArgs = new RuntimeArray();
                RuntimeArray.push(canArgs, oldErr);
                RuntimeArray.push(canArgs, new RuntimeScalar("PROPAGATE"));
                RuntimeList canResult = Universal.can(canArgs, RuntimeContextType.SCALAR);

                if (canResult.size() == 1 && canResult.getFirst().getBoolean()) {
                    // The object has a PROPAGATE method, call it with file and line info
                    RuntimeScalar propagateMethod = canResult.getFirst();
                    RuntimeArray propagateArgs = new RuntimeArray();
                    RuntimeArray.push(propagateArgs, oldErr); // self
                    RuntimeArray.push(propagateArgs, new RuntimeScalar(fileName)); // __FILE__
                    RuntimeArray.push(propagateArgs, new RuntimeScalar(lineNumber)); // __LINE__

                    try {
                        return RuntimeCode.apply(propagateMethod, propagateArgs, RuntimeContextType.SCALAR).scalar();
                    } catch (Exception e) {
                        return oldErr;
                    }
                } else {
                    return oldErr;
                }
            } else {
                // $@ is not an object reference, append ...propagated
                return new RuntimeScalar(oldErr + "\t...propagated");
            }
        } else {
            // $@ is empty, use "Died"
            return new RuntimeScalar("Died");
        }
    }

    /**
     * Terminates the program by throwing PerlExitException.
     * <p>
     * This allows embedded/library use where the calling Java application
     * can catch the exception and continue execution. The CLI (Main.main())
     * catches this and converts it to a real System.exit() call.
     *
     * @param runtimeScalar with exit status
     * @return nothing (always throws)
     * @throws PerlExitException always thrown with the exit code
     */
    public static RuntimeScalar exit(RuntimeScalar runtimeScalar) {
        int exitCode = runtimeScalar.getInt();
        PerlRuntime runtime = PerlRuntime.current();
        if (runtime.perlThreadId() != 0 && runtime.perlThreadExitOnly()) {
            throw new PerlThreadExitException(new RuntimeArray(RuntimeScalarCache.scalarUndef));
        }
        // Set $? to the exit code before running END blocks (Perl 5 semantics).
        // From perlvar: "Inside an END subroutine $? contains the value that
        // is going to be given to exit(). You can modify $? in an END
        // subroutine to change the exit status of your program."
        getGlobalVariable("main::?").set(exitCode);
        Guard.runScopeGuardsForExit();
        // A compile-time phaser may exit after earlier UNITCHECK and CHECK
        // blocks have been queued.  The top-level parser must drain those
        // queues before END, without entering INIT or the main body.
        String phase = getGlobalVariable(GlobalContext.GLOBAL_PHASE).toString();
        if ("START".equals(phase) || "CHECK".equals(phase)) {
            throw new PerlExitException(exitCode);
        }
        // exit() bypasses the normal return epilogues of active Perl frames.
        // Retire those lexical owners before END blocks, as ordinary frame
        // unwinding does for other exceptional exits.
        MyVarCleanupStack.unwindTo(0);
        // Flush file-scoped lexical cleanup before END blocks
        MortalList.flush();
        // Match normal shutdown: destroy captures unrelated to END now, while
        // preserving values reachable by END/global CODE until END completes.
        MortalList.flushDeferredCapturesBeforeEnd();
        Throwable endFailure;
        try {
            endFailure = runEndBlocks(false);  // Don't reset $? - we just set it to the exit code
        } catch (PerlExitException exit) {
            // exit() called by an active END block recursively drains the
            // remaining END queue. Its exit is the program's normal exit, not
            // an END callback failure to report or replace with status 1.
            throw exit;
        } catch (Throwable t) {
            RuntimeRegex.emitCurrentRuntimeDebugFreeTraces();
            RuntimeIO.closeAllHandles();
            String errorMessage = ErrorMessageUtil.stringifyException(t);
            System.err.println(errorMessage);
            throw new PerlExitException(1);
        } finally {
            MortalList.flushDeferredCaptures();
        }
        RuntimeRegex.emitCurrentRuntimeDebugFreeTraces();
        // Global destruction: walk stashes for tracked blessed objects
        GlobalDestruction.runGlobalDestruction();
        RuntimeIO.closeAllHandles();
        if (endFailure != null) {
            throw new PerlExitException(SpecialBlock.END_FAILURE_EXIT_STATUS);
        }
        // Use $? as the final exit code - END blocks may have modified it
        int finalExitCode = getGlobalVariable("main::?").getInt();
        throw new PerlExitException(finalExitCode);
    }

    /**
     * Gets the current filehandle context for error messages.
     * Returns a string like ", <DATA> line 1" or ", <DATA> chunk 1" if a
     * filehandle is currently active. Uses "chunk" when $/ is set to ""
     * (paragraph mode), "line" otherwise. Matches Perl 5's behavior.
     *
     * @return String with filehandle context (including leading ", "), or null if no context
     */
    public static String getFilehandleContext() {
        // Keep the most recent source-level readline available for repeated
        // warnings. Closing the handle clears this context, so later warnings
        // after a lexical handle leaves scope do not inherit it.
        RuntimeIO handle = RuntimeIO.getLastReadlineHandle();
        if (handle == null || (handle.currentLineNumber == 0 && handle.currentChunkNumber == 0)) {
            return null;
        }
        String handleName = findFilehandleName(handle);
        if (handleName == null) {
            return null;
        }
        // Perl 5 uses "line" only when $/ is exactly "\n".
        // Everything else (undef, "", custom separator, ref) uses "chunk".
        String unit = "chunk";
        try {
            RuntimeScalar rs = GlobalVariable.getGlobalVariable("main::/");
            if (rs.type != RuntimeScalarType.UNDEF && "\n".equals(rs.toString())) {
                unit = "line";
            }
        } catch (Exception ignored) {
            // Default to "chunk" if we can't read $/
        }
        int recordNumber = "chunk".equals(unit)
                ? Math.max(handle.currentChunkNumber, handle.currentLineNumber)
                : handle.currentLineNumber;
        return ", <" + handleName + "> " + unit + " " + recordNumber;
    }

    /**
     * Attempts to find the variable name for a given filehandle.
     * Uses the glob name stored on the RuntimeIO handle.
     *
     * @param handle The RuntimeIO handle to find the name for
     * @return String with the bare handle name (e.g., "DATA", "STDIN"), or null if not found
     */
    private static String findFilehandleName(RuntimeIO handle) {
        if (DiamondIO.isDiamondReader(handle)) {
            return ""; // caller adds angle brackets: <> line N
        }
        if (handle.globName != null && !handle.globName.isEmpty()) {
            // Strip package prefix (e.g., "main::DATA" -> "DATA")
            String name = handle.globName;
            int colonIdx = name.lastIndexOf("::");
            if (colonIdx >= 0 && colonIdx + 2 < name.length()) {
                name = name.substring(colonIdx + 2);
            }
            return name;
        }
        if (handle.getDiagnosticReadlineHandleName() != null) {
            return handle.getDiagnosticReadlineHandleName();
        }
        // Fall back to the variable name set during the last readline (e.g., "$f")
        return RuntimeIO.getLastReadlineHandleName();
    }
}
