package org.perlonjava.runtime.runtimetypes;

import org.perlonjava.backend.bytecode.InterpreterState;
import org.perlonjava.backend.jvm.ByteCodeSourceMapper;

import java.util.ArrayList;
import java.util.HashMap;

/**
 * The ExceptionFormatter class provides utility methods for formatting exceptions.
 * It extracts and formats the stack trace of the innermost cause of a given Throwable.
 */
public class ExceptionFormatter {

    /**
     * Result of formatting a stack trace, including metadata about frame types.
     *
     * @param frames                    The formatted stack frames
     * @param firstFrameFromInterpreter True if the first frame was generated from interpreter
     *                                  CallerStack (already represents the call site), false if
     *                                  from JVM class (represents the sub's own location).
     *                                  This affects how caller() should skip frames.
     * @param callerStackConsumed       The number of CallerStack entries consumed during
     *                                  stack trace construction. This includes entries used for
     *                                  both compile-time frames (use/BEGIN) and interpreter frames.
     *                                  caller()'s fallback should skip this many entries.
     */
    public record StackTraceResult(
            ArrayList<ArrayList<String>> frames,
            boolean firstFrameFromInterpreter,
            int callerStackConsumed
    ) {
    }

    /**
     * Formats the innermost cause of the given Throwable into a structured stack trace.
     *
     * @param t The Throwable to format.
     * @return A list of lists, where each inner list contains the package name, source file name,
     * and line number of a stack trace element.
     */
    public static ArrayList<ArrayList<String>> formatException(Throwable t) {
        Throwable innermostCause = findInnermostCause(t);
        return formatThrowable(innermostCause).frames();
    }

    /**
     * Formats the innermost cause with metadata about frame types.
     * Used by caller() to determine correct frame skip behavior.
     *
     * @param t The Throwable to format.
     * @return StackTraceResult with frames and metadata.
     */
    public static StackTraceResult formatExceptionDetailed(Throwable t) {
        Throwable innermostCause = findInnermostCause(t);
        return formatThrowable(innermostCause);
    }

    /**
     * Formats a stack captured by {@link #captureCurrentStack()}.
     */
    public static StackTraceResult formatStackDetailed(StackTraceElement[] stack) {
        return formatFrames(stack);
    }

    private static final StackWalker STACK_WALKER = StackWalker.getInstance(
            java.util.Set.of(StackWalker.Option.SHOW_REFLECT_FRAMES,
                    StackWalker.Option.RETAIN_CLASS_REFERENCE));

    private static final StackTraceElement IRRELEVANT_FRAMES =
            new StackTraceElement("?", "?", null, -1);

    /** Frame relevance by class: 0 = never, 1 = always, otherwise the required method name. */
    private static final ClassValue<Object> FRAME_RELEVANCE = new ClassValue<>() {
        @Override
        protected Object computeValue(Class<?> type) {
            String className = type.getName();
            switch (className) {
                case "org.perlonjava.frontend.parser.SpecialBlockParser":
                    return "runSpecialBlock";
                case "org.perlonjava.frontend.parser.StatementParser":
                    return "parseUseDeclaration";
                case "org.perlonjava.backend.bytecode.InterpretedCode":
                    return "apply";
                case "org.perlonjava.backend.bytecode.BytecodeInterpreter":
                    return "execute";
                default:
                    return className.contains("org.perlonjava.anon")
                            || className.contains("org.perlonjava.runtime.perlmodule")
                            ? Boolean.TRUE : Boolean.FALSE;
            }
        }
    };

    /**
     * Captures the current thread's stack for caller-frame formatting.
     *
     * <p>Materializing a full {@code Throwable} stack resolves a source line
     * and interns class and method names for every Java frame, which
     * dominates frequent {@code caller()} calls. Relevance is decided from
     * the frame's class object, and only frames that {@link #formatFrames}
     * and {@code RuntimeCode.extractJavaClassNames} inspect are materialized.
     * Each run of other frames becomes a single placeholder so that the
     * adjacency checks on {@code runSpecialBlock} frames see the same
     * neighbours as with a full stack trace.
     */
    public static StackTraceElement[] captureCurrentStack() {
        return captureCurrentStack(Integer.MAX_VALUE);
    }

    /**
     * Like {@link #captureCurrentStack()}, but stops after
     * {@code maxRelevantFrames} materialized frames. The formatted prefix of a
     * truncated stack matches the full stack's, except that its final entry
     * may lack a correction applied by a later {@code runSpecialBlock} frame
     * and an outermost compile-time entry may be appended; callers must only
     * read entries well before the end.
     */
    public static StackTraceElement[] captureCurrentStack(int maxRelevantFrames) {
        return STACK_WALKER.walk(frames -> {
            ArrayList<StackTraceElement> out = new ArrayList<>();
            boolean lastIrrelevant = false;
            int relevantFrames = 0;
            for (var it = frames.iterator(); it.hasNext() && relevantFrames < maxRelevantFrames; ) {
                StackWalker.StackFrame f = it.next();
                Object relevance = FRAME_RELEVANCE.get(f.getDeclaringClass());
                boolean relevant = relevance == Boolean.TRUE
                        || (relevance instanceof String method && method.equals(f.getMethodName()));
                if (relevant) {
                    out.add(f.toStackTraceElement());
                    lastIrrelevant = false;
                    relevantFrames++;
                } else if (!lastIrrelevant) {
                    out.add(IRRELEVANT_FRAMES);
                    lastIrrelevant = true;
                }
            }
            return out.toArray(new StackTraceElement[0]);
        });
    }

    /**
     * Finds the innermost cause in the exception chain of the given Throwable.
     *
     * @param t The Throwable to inspect.
     * @return The innermost Throwable cause.
     */
    public static Throwable findInnermostCause(Throwable t) {
        Throwable cause = t;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    /**
     * Formats the stack trace of a Throwable, replacing specific entries with artificial caller stack entries.
     *
     * @param t The Throwable whose stack trace is to be formatted.
     * @return A list of lists, where each inner list represents a stack trace element with package name, source file, and line number.
     */
    private static StackTraceResult formatThrowable(Throwable t) {
        return formatFrames(t.getStackTrace());
    }

    private static StackTraceResult formatFrames(StackTraceElement[] elements) {
        var stackTrace = new ArrayList<ArrayList<String>>();
        int callerStackIndex = 0;
        String lastFileName = "";
        // Track whether the first Perl frame was from the interpreter (CallerStack).
        // Interpreter frames from CallerStack already represent the CALL SITE,
        // while JVM frames represent the sub's OWN location.
        // This distinction matters for caller()'s frame skip logic.
        boolean firstFrameFromInterpreter = false;

        var locationToClassName = new HashMap<ByteCodeSourceMapper.SourceLocation, String>();

        // Snapshot interpreter frames so we can consume them in order.
        // Each BytecodeInterpreter.execute() JVM frame corresponds to one Perl call
        // level; consuming them in order gives the correct nested call stack.
        var interpreterFrames = InterpreterState.getStack();
        var interpreterPcs = InterpreterState.getPcStack();
        var interpreterCallerPackages = InterpreterState.getCallerPackages();
        // Start at index 0 - caller() will skip this (the current function)
        int interpreterFrameIndex = 0;
        
        // Track whether we've added a frame for the current Perl call level.
        // Multiple execute() frames can occur for the same call level (for internal ops).
        // InterpretedCode.apply marks the END of a call level, so we reset after seeing it.
        boolean addedFrameForCurrentLevel = false;
        
        // Track consecutive runSpecialBlock frames to avoid consuming CallerStack entries
        // twice for the overloaded 3-arg/4-arg method pair.
        boolean lastWasRunSpecialBlock = false;

        for (var element : elements) {
            boolean isRunSpecialBlock = element.getClassName().equals("org.perlonjava.frontend.parser.SpecialBlockParser") &&
                    element.getMethodName().equals("runSpecialBlock");
            
            if (isRunSpecialBlock && !lastWasRunSpecialBlock) {
                // BEGIN/END/etc wrapper: the CallerStack entry pushed by runSpecialBlock has
                // the CORRECT package, file, and line for the BEGIN block context. Use it to
                // correct the preceding anon class frame, which may have wrong source mapper
                // data when its tokenIndex falls in a gap in ByteCodeSourceMapper entries.
                // Skip past any lazy (interpreter-pushed) CallerStack entries that sit on top
                // of the compile-time entry from runSpecialBlock.
                int lazyToSkip = CallerStack.countLazyFromTop(callerStackIndex);
                int effectiveIndex = callerStackIndex + lazyToSkip;
                var callerInfo = CallerStack.peek(effectiveIndex);
                if (callerInfo != null) {
                    if (!stackTrace.isEmpty()) {
                        var lastEntry = stackTrace.getLast();
                        String runSpecialPkg = callerInfo.packageName();
                        lastEntry.set(0, runSpecialPkg != null ? runSpecialPkg : "main");
                        if (callerInfo.filename() != null) {
                            lastEntry.set(1, callerInfo.filename());
                        }
                        lastEntry.set(2, String.valueOf(callerInfo.line()));
                    }
                    lastFileName = callerInfo.filename() != null ? callerInfo.filename() : "";
                    callerStackIndex = effectiveIndex + 1;
                }
                lastWasRunSpecialBlock = true;
                continue;
            }
            lastWasRunSpecialBlock = isRunSpecialBlock;
            // Skip the second (overloaded) runSpecialBlock frame
            if (isRunSpecialBlock) continue;
            
            if (element.getClassName().equals("org.perlonjava.frontend.parser.StatementParser") &&
                    element.getMethodName().equals("parseUseDeclaration")) {
                // Artificial caller stack entry created at `use` statement.
                // Skip past any lazy (interpreter-pushed) CallerStack entries that sit on top
                // of the compile-time entry from parseUseDeclaration.
                int lazyToSkip = CallerStack.countLazyFromTop(callerStackIndex);
                int effectiveIndex = callerStackIndex + lazyToSkip;
                var callerInfo = CallerStack.peek(effectiveIndex);
                if (callerInfo != null) {
                    // A compile-time `use` expands to require, the use wrapper, and
                    // import.  Perl exposes all three as caller frames, each at the
                    // source location of the use statement.  The Java parser has one
                    // parseUseDeclaration frame for that boundary, so materialize the
                    // three Perl-level frames here rather than collapsing the stack.
                    for (int useFrame = 0; useFrame < 3; useFrame++) {
                        var entry = new ArrayList<String>();
                        String ciPkg = callerInfo.packageName();
                        entry.add(ciPkg != null ? ciPkg : "main");
                        entry.add(callerInfo.filename());
                        entry.add(String.valueOf(callerInfo.line()));
                        entry.add(null);  // No subroutine name available for use statements
                        stackTrace.add(entry);
                    }
                    lastFileName = callerInfo.filename() != null ? callerInfo.filename() : "";
                    callerStackIndex = effectiveIndex + 1;
                }
            } else if (element.getClassName().equals("org.perlonjava.backend.bytecode.InterpretedCode") &&
                    element.getMethodName().equals("apply")) {
                // InterpretedCode.apply marks the END of a Perl call level.
                // After this, the next execute frame starts a new call level.
                if (addedFrameForCurrentLevel) {
                    interpreterFrameIndex++;
                    addedFrameForCurrentLevel = false;
                }
            } else if (element.getClassName().equals("org.perlonjava.backend.bytecode.BytecodeInterpreter") &&
                    element.getMethodName().equals("execute")) {
                // Only add an entry for the current Perl call level once
                if (!addedFrameForCurrentLevel) {
                    // Inline eval BLOCKs add virtual interpreter frames without
                    // adding a corresponding BytecodeInterpreter.execute Java
                    // frame. Emit every leading virtual frame, then consume the
                    // ordinary interpreter frame represented by this execute()
                    // entry. Consuming only one frame here shifts all outer
                    // caller names inward and drops named frames after nested
                    // eval/anonymous-sub combinations.
                    while (interpreterFrameIndex < interpreterFrames.size()) {
                        var frame = interpreterFrames.get(interpreterFrameIndex);
                        if (frame != null && frame.code() != null) {
                            // For interpreter frames, use tokenIndex/PC-based lookup to get
                            // the sub's own location. Unlike CallerStack entries (which may come
                            // from compile-time contexts like runSpecialBlock), the PC-based
                            // lookup always gives the correct location for this interpreter frame.
                            // The caller's location will come from the NEXT frame in the stack
                            // (either a JVM anon class or another interpreter frame), and
                            // caller() will skip this frame to reach it.

                            String pkg = null;
                            String filename = frame.code().sourceName;
                            String line = String.valueOf(frame.code().sourceLine);
                            // Get tokenIndex from PC mapping
                            Integer tokenIndex = null;
                            int pc = -1;
                            if (interpreterFrameIndex < interpreterPcs.size()) {
                                pc = interpreterPcs.get(interpreterFrameIndex);
                                if (frame.code().pcToTokenIndex != null && !frame.code().pcToTokenIndex.isEmpty()) {
                                    var entryPc = frame.code().pcToTokenIndex.floorEntry(pc);
                                    if (entryPc != null) {
                                        tokenIndex = entryPc.getValue();
                                    }
                                }
                            }
                            // Eval source labels such as "(eval 1)" are reused by
                            // independent loading files. Their global source-map entry
                            // can therefore describe a different eval. The active runtime
                            // package is authoritative: it keeps a package declaration
                            // inside eval STRING (and a generated exporter's target) rather
                            // than the eval code's defining package.
                            boolean isEvalSource = frame.code().sourceName != null
                                    && frame.code().sourceName.startsWith("(eval ");
                            String runtimePackage = InterpreterState.currentPackage.get().toString();
                            String sourceMappedPackage = tokenIndex != null && frame.code().sourceName != null
                                    ? ByteCodeSourceMapper.getPackageAtLocation(frame.code().sourceName, tokenIndex)
                                    : null;
                            if (isEvalSource && runtimePackage != null
                                    && !runtimePackage.isEmpty() && !"main".equals(runtimePackage)) {
                                pkg = runtimePackage;
                            } else if (isEvalSource && frame.packageName() != null
                                    && !frame.packageName().isEmpty()) {
                                // The parser records the package of this concrete eval
                                // frame, unlike the global mapper's reused `(eval N)` key.
                                pkg = frame.packageName();
                            } else if (sourceMappedPackage != null && !sourceMappedPackage.isEmpty()) {
                                // The forced interpreter backend leaves package state at its
                                // default for package declarations compiled inside eval. Its
                                // per-token parser metadata remains accurate in that case.
                                pkg = sourceMappedPackage;
                            } else if (isEvalSource && runtimePackage != null
                                    && !runtimePackage.isEmpty()) {
                                pkg = runtimePackage;
                            }
                            if (frame.code().isQuotedRegexCallback
                                    && frame.packageName() != null
                                    && !frame.packageName().isEmpty()) {
                                // Regex callbacks have a parser-captured lexical package.
                                // The source mapper is shared by the complete compilation
                                // unit and may retain a preceding package block at the
                                // callback's private token offset.
                                pkg = frame.packageName();
                            }
                            if (pkg == null) {
                                // Fallback: runtime package for innermost frame, compile-time for others
                                pkg = (interpreterFrameIndex == 0)
                                        ? InterpreterState.currentPackage.get().toString()
                                        : frame.packageName();
                            }
                            // An outer eval frame's package is the one in effect where it called
                            // the next inner frame. currentPackage belongs to the innermost frame
                            // only, so use the call-site package recorded when that inner frame
                            // was entered.
                            if (isEvalSource && interpreterFrameIndex > 0
                                    && !frame.code().isQuotedRegexCallback
                                    && interpreterFrameIndex - 1 < interpreterCallerPackages.size()) {
                                String callSitePackage = interpreterCallerPackages.get(interpreterFrameIndex - 1);
                                if (callSitePackage != null && !callSitePackage.isEmpty()) {
                                    pkg = callSitePackage;
                                }
                            }

                            // Use tokenIndex for line lookup
                            if (tokenIndex != null && frame.code().errorUtil != null) {
                                ErrorMessageUtil.SourceLocation loc = frame.code().errorUtil.getSourceLocationAccurate(tokenIndex);
                                filename = loc.fileName();
                                line = frame.code().errorUtil.getSourceLocationLineTextAccurate(tokenIndex);
                            }

                            String evalEntryFilename = filename;
                            String evalEntryLine = line;
                            boolean evalEntryHasHostSourceLocation = false;
                            if (frame.virtualEvalFrame() && frame.evalEntryPc() >= 0
                                    && frame.code().pcToTokenIndex != null
                                    && !frame.code().pcToTokenIndex.isEmpty()) {
                                var evalEntry = frame.code().pcToTokenIndex.floorEntry(
                                        frame.evalEntryPc());
                                if (evalEntry != null && frame.code().errorUtil != null) {
                                    ErrorMessageUtil.SourceLocation entryLocation =
                                            frame.code().errorUtil.getSourceLocationAccurate(
                                                    evalEntry.getValue());
                                    evalEntryFilename = entryLocation.fileName();
                                    // EVAL_TRY is mapped to the `eval` operator token,
                                    // which is already the caller-visible source line.
                                    evalEntryLine = Integer.toString(entryLocation.lineNumber());
                                    evalEntryHasHostSourceLocation = evalEntryFilename != null
                                            && !evalEntryFilename.startsWith("(eval");
                                }
                            }

                            String subName = frame.subroutineName();
                            if (!frame.virtualEvalFrame() && frame.code().hasBodyDefinition) {
                                // The interpreter's default label also covers code without a
                                // declared name. A subroutine body has a real callee frame.
                                if (frame.code().isSubroutineBody && frame.code().subName == null
                                        && "(eval)".equals(subName)) {
                                    subName = "__ANON__";
                                }
                                String localizedAnonName = RuntimeCode.localizedAnonymousCallerName(frame.code());
                                if (localizedAnonName != null) {
                                    // An anonymous CV compiled by eval can have the
                                    // same default frame label as the eval body.
                                    subName = localizedAnonName;
                                }
                            }
                            // Don't add package prefix if subName already contains "::" or is a special name like "(eval)".
                            // Explicitly renamed eval closures keep their original source package for location
                            // reporting, but caller()[3] must use the rename target's package.
                            if (subName != null && !subName.isEmpty() && !subName.contains("::") && !subName.startsWith("(")) {
                                String subPkg = frame.code().explicitlyRenamed
                                        ? (frame.packageName() != null ? frame.packageName() : "main")
                                        : pkg;
                                subName = subPkg + "::" + subName;
                            }

                            var entry = new ArrayList<String>();
                            entry.add(pkg != null ? pkg : "main");
                            entry.add(filename);
                            entry.add(line);
                            entry.add(subName);
                            if (frame.virtualEvalFrame()) {
                                entry.add("interpreter-virtual-eval");
                                // caller(EXPR)[9] describes the lexical warning
                                // state at this eval entry, not the enclosing
                                // InterpretedCode's function-wide default.
                                entry.add(frame.warningBits());
                                if (evalEntryHasHostSourceLocation) {
                                    entry.add(evalEntryFilename);
                                    entry.add(evalEntryLine);
                                }
                                // Unlike an ordinary interpreter frame, this
                                // synthetic inline-eval entry already is the Perl
                                // frame caller(0) must return. Do not apply the
                                // normal own-frame skip in RuntimeCode.caller().
                                if (stackTrace.isEmpty()) {
                                    firstFrameFromInterpreter = true;
                                }
                            } else {
                                // Keep the execution backend attached to the
                                // formatted frame. RuntimeCode.caller() needs this
                                // after synthetic/eval frame insertion, where a
                                // separately reconstructed Java-class list can no
                                // longer be assumed to have identical indexes.
                                entry.add("interpreter");
                            }
                            // Ordinary interpreter frames from tokenIndex/PC represent
                            // the sub's OWN location (like JVM frames), so caller()
                            // skips them to reach the actual caller.
                            stackTrace.add(entry);
                            lastFileName = filename != null ? filename : "";
                            if (frame.virtualEvalFrame()) {
                                interpreterFrameIndex++;
                                continue;
                            }
                            addedFrameForCurrentLevel = true;
                        }
                        break;
                    }
                }
            } else if (element.getClassName().contains("org.perlonjava.anon") ||
                    element.getClassName().contains("org.perlonjava.runtime.perlmodule")) {
                // parseStackTraceElement returns null if location already seen in a different class
                var loc = ByteCodeSourceMapper.parseStackTraceElement(element, locationToClassName);
                if (loc != null) {
                    // Skip frames with invalid line numbers (e.g., line -1 from compiler
                    // infrastructure like runSpecialBlock's anonymous sub wrappers).
                    // These frames don't represent real user-visible call sites.
                    if (loc.lineNumber() < 0) {
                        continue;
                    }

                    // Get subroutine name from the source location (now preserved in bytecode metadata)
                    String subName = loc.subroutineName();

                    // Prepend package name if subroutine name doesn't already include it
                    // Don't add package prefix for special names like "(eval)"
                    if (subName != null && !subName.isEmpty() && !subName.contains("::") && !subName.startsWith("(")) {
                        subName = loc.packageName() + "::" + subName;
                    }

                    var entry = new ArrayList<String>();
                    String pkgName = loc.packageName();
                    // Java-backed Perl module methods do not have source-mapper
                    // metadata, so parseStackTraceElement() returns an empty
                    // package and caller() historically exposed them as main.
                    // The active RuntimeCode stack is aligned with the Perl
                    // frames collected here and retains the registered Perl
                    // package (for example, Warnings.java -> warnings).
                    if ((pkgName == null || pkgName.isEmpty())
                            && element.getClassName().contains("org.perlonjava.runtime.perlmodule")) {
                        RuntimeCode nativeCode = RuntimeCode.getActiveCodeAt(stackTrace.size());
                        if (nativeCode != null && nativeCode.packageName != null
                                && !nativeCode.packageName.isEmpty()) {
                            pkgName = nativeCode.packageName;
                        }
                    }
                    String sourceFileName = loc.sourceFileName();
                    int sourceLineNumber = loc.lineNumber();
                    if ("Attributes.java".equals(element.getFileName())) {
                        // Compile-time attribute dispatch is a Perl `attributes` frame.
                        // Its source location is the declaration captured on CallerStack,
                        // not the Java bridge method that invokes the handler.
                        int lazyToSkip = CallerStack.countLazyFromTop(callerStackIndex);
                        var callerInfo = CallerStack.peek(callerStackIndex + lazyToSkip);
                        if (callerInfo != null && callerInfo.filename() != null) {
                            pkgName = "attributes";
                            sourceFileName = callerInfo.filename();
                            sourceLineNumber = callerInfo.line();
                        }
                    }
                    entry.add(pkgName != null ? pkgName : "main");
                    entry.add(sourceFileName);
                    entry.add(String.valueOf(sourceLineNumber));
                    entry.add(subName);  // Add subroutine name
                    stackTrace.add(entry);
                    lastFileName = sourceFileName != null ? sourceFileName : "";
                }
            }
        }

        // Compute the effective CallerStack index for the outermost entry.
        // Skip past any remaining lazy (interpreter-pushed) entries.
        int lazyToSkip = CallerStack.countLazyFromTop(callerStackIndex);
        int effectiveCallerStackIndex = callerStackIndex + lazyToSkip;

        // Add the outermost artificial stack entry if different from last file
        var callerInfo = CallerStack.peek(effectiveCallerStackIndex);
        if (callerInfo != null && callerInfo.filename() != null && !lastFileName.equals(callerInfo.filename())) {
            var entry = new ArrayList<String>();
            String outerPkg = callerInfo.packageName();
            entry.add(outerPkg != null ? outerPkg : "main");
            entry.add(callerInfo.filename());
            entry.add(String.valueOf(callerInfo.line()));
            entry.add(null);  // No subroutine name available
            stackTrace.add(entry);
            effectiveCallerStackIndex++;
        }
        return new StackTraceResult(stackTrace, firstFrameFromInterpreter, effectiveCallerStackIndex);
    }

}
