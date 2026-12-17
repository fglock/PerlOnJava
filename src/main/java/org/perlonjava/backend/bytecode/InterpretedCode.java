package org.perlonjava.backend.bytecode;

import org.perlonjava.frontend.astnode.OperatorNode;
import org.perlonjava.frontend.parser.ParserKeywordPlugin;
import org.perlonjava.runtime.WarningBitsRegistry;
import org.perlonjava.runtime.perlmodule.Strict;
import org.perlonjava.runtime.runtimetypes.*;

import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Interpreted bytecode that extends RuntimeCode.
 * <p>
 * This class represents Perl code that is interpreted rather than compiled to JVM bytecode.
 * It is COMPLETELY INDISTINGUISHABLE from compiled RuntimeCode to the rest of the system:
 * - Can be stored in global variables ($::func)
 * - Can be passed as code references
 * - Can capture variables (closures work both directions)
 * - Can be used in method dispatch, overload, @ISA, etc.
 * <p>
 * The ONLY difference is the execution engine:
 * - Compiled RuntimeCode uses MethodHandle to invoke JVM bytecode
 * - InterpretedCode overrides apply() to dispatch to BytecodeInterpreter
 */
public class InterpretedCode extends RuntimeCode implements PerlSubroutine {
    private static final int DEPARSE_SOURCE_TEXT_LIMIT = 64 * 1024;

    // Bytecode and metadata
    public final int[] bytecode;           // Instruction stream (opcodes + operands as ints)
    public final Object[] constants;       // Constant pool (RuntimeBase objects)
    public final String[] stringPool;      // String constants (variable names, etc.)
    /** Package-scalar pins for the global scalar opcodes, indexed by string-pool slot. */
    private ScalarPin[] scalarPins;

    /**
     * The pin this code's global scalar opcode at {@code nameIdx} reads through. Pins are
     * created on first execution and kept, so later calls keep the binding (see ScalarPin).
     */
    public ScalarPin scalarPin(int nameIdx) {
        ScalarPin[] pins = scalarPins;
        if (pins == null || pins.length != stringPool.length) {
            pins = new ScalarPin[stringPool.length];
            scalarPins = pins;
        }
        ScalarPin pin = pins[nameIdx];
        if (pin == null) {
            pin = GlobalVariable.pinScalar(stringPool[nameIdx]);
            pins[nameIdx] = pin;
        }
        return pin;
    }
    public int maxRegisters;               // Number of registers needed
    public RuntimeBase[] capturedVars;     // Closure support (captured from outer scope)
    /** Compile-time CODE attribute CV whose identity must be retained by CREATE_CLOSURE. */
    public RuntimeScalar compileTimeAttributeCodeRef;
    public final Map<String, Integer> variableRegistry; // Variable name → register index (for eval STRING)
    /** All lexical scalar names by register, including names from exited compiler scopes. */
    public Map<Integer, List<String>> myScalarNamesByRegister = Map.of();
    public final List<Map<String, Integer>> evalSiteRegistries; // Per-eval-site variable registries
    public final List<Map<String, OperatorNode>> evalSiteLexicalSubroutineBindings;
    public final List<Map<String, ParserKeywordPlugin>> evalSiteParserKeywordPlugins;
    public final List<int[]> evalSitePragmaFlags; // [strict, features, evalbytes, warningBitsPoolIndex, regexDebug, enhancedXx, tryOptions]

    // Optimization flags (set by compiler after construction)
    // If false, we can skip DynamicVariableManager.getLocalLevel/popToLocalLevel calls
    public boolean usesLocalization = true;
    public boolean futureAsyncAwaitSub;
    public String futureAsyncAwaitFutureClass;
    public int signatureMinArgs = -1;
    public int signatureMaxArgs = -1;
    public String signatureSubName;

    // Goto label map (set by compiler after construction for dynamic goto support)
    // Maps label name → bytecode PC offset
    public Map<String, Integer> gotoLabelPcs;
    // Labels compiled inside a loop body.  A non-local goto from eval may not
    // enter one because its iterator/control-block setup has not run.
    public Set<String> gotoLabelsInsideLoop;
    /** Labels inside deferred blocks, which an outer goto may not enter. */
    public Set<String> gotoLabelsInsideDefer;
    // Labels inside expression-level `do { ... }` blocks. Entering one with
    // goto skips the enclosing operator's setup and is forbidden by Perl.
    public Set<String> gotoLabelsInsideConstruct;
    /** Labels inside a given block, which goto may not enter. */
    public Set<String> gotoLabelsInsideGiven;
    public Map<String, int[]> gotoLabelLoopRanges;
    // Runtime package in effect at each goto-label PC. A goto can skip a
    // preceding `package` statement but must still resume in that package.
    public Map<Integer, String> gotoLabelPackages;

    // Pre-created InterpreterFrame to avoid allocation on every call
    // Created lazily on first use (after packageName/subName are set)
    public volatile InterpreterState.InterpreterFrame cachedFrame;

    /**
     * Allocate a fresh register array for execution.
     */
    public RuntimeBase[] getRegisters() {
        return new RuntimeBase[maxRegisters];
    }

    /**
     * No-op: register pooling was removed; kept for call-site compatibility.
     */
    public void releaseRegisters() {
    }

    // Lexical pragma state (for eval STRING to inherit)
    public final int strictOptions;        // Strict flags at compile time
    public final int featureFlags;         // Feature flags at compile time
    public final BitSet warningFlags;      // Warning flags at compile time
    public final String warningBitsString; // Perl 5 compatible warning bits string (for caller()[9])
    public final String compilePackage;    // Package at compile time (for eval STRING name resolution)

    // Debug information (optional)
    public final String sourceName;        // Source file name (for stack traces)
    public final int sourceLine;           // Source line number
    public final TreeMap<Integer, Integer> pcToTokenIndex;  // Map bytecode PC to tokenIndex for error reporting (TreeMap for floorEntry lookup)
    public final ErrorMessageUtil errorUtil; // For converting token index to line numbers

    // BitSet of register indices that are actual "my" variables (not temporaries).
    // Computed from scope-exit cleanup opcodes in the bytecode.
    // Used by early frame teardown (exceptions and non-local returns) to avoid
    // calling scopeExitCleanup on temporaries that may alias hash/array elements
    // (which would incorrectly decrement refCounts and cause premature DESTROY).
    public final BitSet myVarRegisters;

    /**
     * Scan bytecodes for scope-exit cleanup opcodes to identify registers
     * holding actual "my" variables. These are the registers that should get
     * scopeExitCleanup when early control flow bypasses ordinary block teardown.
     * <p>
     * Uses a simple scan: looks for the specific opcode values and reads the
     * next int as the register index. Since these opcodes have high values
     * (463 through 496) that are unlikely to appear as register indices, false
     * positives are extremely rare.
     */
    private static BitSet scanMyVarRegisters(int[] bytecode, int maxRegisters) {
        BitSet result = new BitSet();
        for (int i = 0; i < bytecode.length - 1; i++) {
            int opcode = bytecode[i];
            if (opcode == Opcodes.SCOPE_EXIT_CLEANUP
                    || opcode == Opcodes.SCOPE_EXIT_CLEANUP_HASH
                    || opcode == Opcodes.SCOPE_EXIT_CLEANUP_ARRAY
                    || opcode == Opcodes.RETURN_SCOPE_CLEANUP
                    || opcode == Opcodes.RETURN_SCOPE_CLEANUP_HASH
                    || opcode == Opcodes.RETURN_SCOPE_CLEANUP_ARRAY) {
                int register = bytecode[i + 1];
                // This lightweight scan also sees opcode-shaped values in
                // instruction operands. Never let a following sentinel (for
                // example -1 in an eval-generated Moo constructor) become a
                // BitSet index, and ignore operands outside the frame.
                if (register >= 0 && register < maxRegisters) {
                    result.set(register);
                }
                // RETURN_SCOPE_CLEANUP and RETURN_SCOPE_CLEANUP_ARRAY have
                // both a lexical register and a return-value register.
                i += opcode == Opcodes.RETURN_SCOPE_CLEANUP
                        || opcode == Opcodes.RETURN_SCOPE_CLEANUP_ARRAY ? 2 : 1;
            }
        }
        return result;
    }

    /**
     * Constructor for InterpretedCode.
     *
     * @param bytecode         The bytecode instructions
     * @param constants        Constant pool (RuntimeBase objects)
     * @param stringPool       String constants (variable names, etc.)
     * @param maxRegisters     Number of registers needed for execution
     * @param capturedVars     Captured variables for closure support (may be null)
     * @param sourceName       Source file name for debugging
     * @param sourceLine       Source line number for debugging
     * @param pcToTokenIndex   Map from bytecode PC to AST tokenIndex for error reporting
     * @param variableRegistry Variable name → register index mapping (for eval STRING)
     * @param errorUtil        Error message utility for line number lookup
     * @param strictOptions    Strict flags at compile time (for eval STRING inheritance)
     * @param featureFlags     Feature flags at compile time (for eval STRING inheritance)
     * @param warningFlags     Warning flags at compile time (for eval STRING inheritance)
     */
    public InterpretedCode(int[] bytecode, Object[] constants, String[] stringPool,
                           int maxRegisters, RuntimeBase[] capturedVars,
                           String sourceName, int sourceLine,
                           TreeMap<Integer, Integer> pcToTokenIndex,
                           Map<String, Integer> variableRegistry,
                           ErrorMessageUtil errorUtil,
                           int strictOptions, int featureFlags, BitSet warningFlags) {
        this(bytecode, constants, stringPool, maxRegisters, capturedVars,
                sourceName, sourceLine, pcToTokenIndex, variableRegistry, errorUtil,
                strictOptions, featureFlags, warningFlags, "main", null, null, null, null, null);
    }

    public InterpretedCode(int[] bytecode, Object[] constants, String[] stringPool,
                           int maxRegisters, RuntimeBase[] capturedVars,
                           String sourceName, int sourceLine,
                           TreeMap<Integer, Integer> pcToTokenIndex,
                           Map<String, Integer> variableRegistry,
                           ErrorMessageUtil errorUtil,
                           int strictOptions, int featureFlags, BitSet warningFlags,
                           String compilePackage) {
        this(bytecode, constants, stringPool, maxRegisters, capturedVars,
                sourceName, sourceLine, pcToTokenIndex, variableRegistry, errorUtil,
                strictOptions, featureFlags, warningFlags, compilePackage, null, null, null, null, null);
    }

    public InterpretedCode(int[] bytecode, Object[] constants, String[] stringPool,
                           int maxRegisters, RuntimeBase[] capturedVars,
                           String sourceName, int sourceLine,
                           TreeMap<Integer, Integer> pcToTokenIndex,
                           Map<String, Integer> variableRegistry,
                           ErrorMessageUtil errorUtil,
                           int strictOptions, int featureFlags, BitSet warningFlags,
                           String compilePackage,
                           List<Map<String, Integer>> evalSiteRegistries,
                           List<Map<String, OperatorNode>> evalSiteLexicalSubroutineBindings,
                           List<Map<String, ParserKeywordPlugin>> evalSiteParserKeywordPlugins,
                           List<int[]> evalSitePragmaFlags,
                           String warningBitsString) {
        this(bytecode, constants, stringPool, maxRegisters, capturedVars,
                sourceName, sourceLine, pcToTokenIndex, variableRegistry, errorUtil,
                strictOptions, featureFlags, warningFlags, compilePackage,
                evalSiteRegistries, evalSiteLexicalSubroutineBindings,
                evalSiteParserKeywordPlugins, evalSitePragmaFlags,
                warningBitsString, false, null);
    }

    private InterpretedCode(int[] bytecode, Object[] constants, String[] stringPool,
                            int maxRegisters, RuntimeBase[] capturedVars,
                            String sourceName, int sourceLine,
                            TreeMap<Integer, Integer> pcToTokenIndex,
                            Map<String, Integer> variableRegistry,
                            ErrorMessageUtil errorUtil,
                            int strictOptions, int featureFlags, BitSet warningFlags,
                            String compilePackage,
                            List<Map<String, Integer>> evalSiteRegistries,
                            List<Map<String, OperatorNode>> evalSiteLexicalSubroutineBindings,
                            List<Map<String, ParserKeywordPlugin>> evalSiteParserKeywordPlugins,
                            List<int[]> evalSitePragmaFlags,
                            String warningBitsString,
                            boolean reuseDeparseSourceText,
                            String inheritedDeparseSourceText) {
        super(null, java.util.Collections.emptyList());
        // Every InterpretedCode instance owns executable bytecode. The base
        // RuntimeCode flag is also used by B::CV source introspection to tell
        // an implemented CV from a forward declaration, so mark the body at
        // construction rather than only when Function::Parameters names it.
        this.hasBodyDefinition = true;
        this.bytecode = bytecode;
        this.constants = constants;
        this.stringPool = stringPool;
        this.maxRegisters = maxRegisters;
        this.capturedVars = capturedVars;
        this.sourceName = sourceName;
        this.sourceLine = sourceLine;
        this.pcToTokenIndex = pcToTokenIndex;
        this.variableRegistry = variableRegistry;
        this.evalSiteRegistries = evalSiteRegistries;
        this.evalSiteLexicalSubroutineBindings = evalSiteLexicalSubroutineBindings;
        this.evalSiteParserKeywordPlugins = evalSiteParserKeywordPlugins;
        this.evalSitePragmaFlags = evalSitePragmaFlags;
        this.errorUtil = errorUtil;
        this.strictOptions = strictOptions;
        this.lexicalHints = strictOptions;
        this.featureFlags = featureFlags;
        this.warningFlags = warningFlags;
        this.warningBitsString = warningBitsString;
        this.compilePackage = compilePackage;
        if (this.packageName == null && compilePackage != null) {
            this.packageName = compilePackage;
        }
        this.cvStartFile = sourceName;
        this.cvStartLine = sourceLine;
        this.deparseSourceText = reuseDeparseSourceText
                ? inheritedDeparseSourceText
                : shouldKeepRuntimeDeparseSource(sourceName)
                        ? sourceTextFromErrorUtil(errorUtil)
                        : null;
        int strictAll = Strict.HINT_STRICT_REFS | Strict.HINT_STRICT_SUBS | Strict.HINT_STRICT_VARS;
        if ((strictOptions & strictAll) == strictAll) {
            this.deparseFlags |= RuntimeCode.DEPARSE_FLAG_STRICT;
        }
        if (warningFlags != null && !warningFlags.isEmpty()) {
            this.deparseFlags |= RuntimeCode.DEPARSE_FLAG_WARNINGS;
        }
        // Scan bytecodes to find registers used by SCOPE_EXIT_CLEANUP opcodes.
        // These are the actual "my" variable registers that need cleanup during
        // exception propagation. Temporaries (hash element aliases, method return
        // values) are NOT in this set and should NOT get scopeExitCleanup.
        this.myVarRegisters = scanMyVarRegisters(bytecode, maxRegisters);
        retainCodeTemplateConstants();
    }

    /** Record this optree's owners for nested anonymous CODE templates. */
    private void retainCodeTemplateConstants() {
        if (constants == null || sourceName == null) return;
        for (Object constant : constants) {
            if (constant instanceof RuntimeScalar scalar
                    && scalar.value instanceof RuntimeCode template
                    && template.isOptreeCodeTemplate) {
                RuntimeCode.retainOptreeCodeTemplate(this, scalar);
            } else if (constant instanceof RuntimeCode template
                    && template.isOptreeCodeTemplate) {
                RuntimeCode.retainOptreeCodeTemplate(this, template);
            }
        }
    }

    private static String sourceTextFromErrorUtil(ErrorMessageUtil errorUtil) {
        if (errorUtil == null) {
            return null;
        }
        // Fast path: eval strings store the raw source directly to avoid token reconstruction.
        String raw = errorUtil.getRawSourceText();
        if (raw != null) {
            return raw.length() <= DEPARSE_SOURCE_TEXT_LIMIT ? raw : null;
        }
        String[] lines = errorUtil.extractSourceLines();
        if (lines == null || lines.length <= 1) {
            return null;
        }
        StringBuilder source = new StringBuilder();
        for (int i = 1; i < lines.length; i++) {
            if (i > 1) {
                source.append('\n');
            }
            source.append(lines[i]);
            if (source.length() > DEPARSE_SOURCE_TEXT_LIMIT) {
                return null;
            }
        }
        return source.toString();
    }

    private static boolean shouldKeepRuntimeDeparseSource(String sourceName) {
        if (sourceName == null || sourceName.isEmpty()) {
            return true;
        }
        if ("-e".equals(sourceName) || sourceName.charAt(0) == '(') {
            return true;
        }
        return !new java.io.File(sourceName).isFile();
    }

    /**
     * Attach the source span recorded for a subroutine by the parser.
     *
     * The interpreter normally avoids retaining source text when compiling a
     * real file because the file can be read on demand.  Deparse needs the
     * exact compiler span, however, and the ErrorMessageUtil already owns the
     * source used by the parser.  Keep that bounded source text here when the
     * compiler provides a span so both backends expose the same CV metadata.
     */
    public void setDeparseSourceSpan(int startOffset, int endOffset) {
        this.deparseSourceOffset = startOffset;
        this.deparseSourceEnd = endOffset;
        if (this.deparseSourceText == null) {
            this.deparseSourceText = sourceTextFromErrorUtil(this.errorUtil);
        }
    }

    // Legacy constructor for backward compatibility
    public InterpretedCode(int[] bytecode, Object[] constants, String[] stringPool,
                           int maxRegisters, RuntimeBase[] capturedVars,
                           String sourceName, int sourceLine,
                           java.util.Map<Integer, Integer> pcToTokenIndex) {
        this(bytecode, constants, stringPool, maxRegisters, capturedVars,
                sourceName, sourceLine,
                pcToTokenIndex instanceof TreeMap ? (TreeMap<Integer, Integer>) pcToTokenIndex : new TreeMap<>(pcToTokenIndex),
                null, null, 0, 0, new BitSet());
    }

    // Legacy constructor with variableRegistry but no errorUtil
    public InterpretedCode(int[] bytecode, Object[] constants, String[] stringPool,
                           int maxRegisters, RuntimeBase[] capturedVars,
                           String sourceName, int sourceLine,
                           java.util.Map<Integer, Integer> pcToTokenIndex,
                           Map<String, Integer> variableRegistry) {
        this(bytecode, constants, stringPool, maxRegisters, capturedVars,
                sourceName, sourceLine,
                pcToTokenIndex instanceof TreeMap ? (TreeMap<Integer, Integer>) pcToTokenIndex : new TreeMap<>(pcToTokenIndex),
                variableRegistry, null, 0, 0, new BitSet());
    }

    /**
     * Read a 32-bit integer from bytecode (stored as 1 int slot).
     * With int[] storage a full int fits in a single slot.
     */
    static int readInt(int[] bytecode, int pc) {
        return bytecode[pc];
    }

    /**
     * Get or create the cached InterpreterFrame for this code.
     * Uses double-checked locking for thread safety with minimal overhead.
     *
     * @param packageName    The package name (usually from this.packageName)
     * @param subroutineName The subroutine name (usually from this.subName)
     * @return The cached frame if names match, or a new frame if they don't
     */
    public InterpreterState.InterpreterFrame getOrCreateFrame(String packageName, String subroutineName) {
        InterpreterState.InterpreterFrame frame = cachedFrame;
        if (frame != null && frame.packageName().equals(packageName) && 
            java.util.Objects.equals(frame.subroutineName(), subroutineName)) {
            return frame;
        }
        // Create new frame (either first time, or names don't match)
        frame = new InterpreterState.InterpreterFrame(this, packageName, subroutineName);
        // Cache it if this is the "normal" case (using code's own names)
        String defaultPkg = this.packageName != null ? this.packageName : "main";
        String defaultSub = this.subName != null ? this.subName : "(eval)";
        if (packageName.equals(defaultPkg) && java.util.Objects.equals(subroutineName, defaultSub)) {
            cachedFrame = frame;
        }
        return frame;
    }

    /**
     * Override RuntimeCode.apply() to dispatch to interpreter.
     *
     * <p>This is the ONLY method that differs from compiled RuntimeCode.
     * The API signature is IDENTICAL, ensuring perfect compatibility.
     *
     * <p>Regex state save/restore is handled inside {@code BytecodeInterpreter.execute()}
     * (via {@code savedRegexState}/finally), not here.
     *
     * @param args        The arguments array (@_)
     * @param callContext The calling context (VOID/SCALAR/LIST)
     * @return RuntimeList containing the result (may be RuntimeControlFlowList)
     */
    @Override
    public RuntimeList apply(RuntimeArray args, int callContext) {
        if (codeReferenceUndefined) {
            if (hasDefinitionAfterUndef()) return super.apply(args, callContext);
            throw RuntimeCode.undefinedCodeReferenceException(this, null);
        }
        // Return cached constant value if this sub has been const-folded
        if (constantValue != null) {
            RuntimeCode.requireLvalueCallable(this, callContext, null);
            if (callContext == RuntimeContextType.LVALUE
                    || callContext == RuntimeContextType.LVALUE_LIST) {
                RuntimeList lvalueResult = lvalueConstantValue();
                RuntimeCode.requireInterpreterLvalueReturn(this, lvalueResult, callContext);
                return lvalueResult;
            }
            return isConstantCv
                    ? constantValue.cloneScalars() : new RuntimeList(constantValue);
        }
        RuntimeCode.requireLvalueCallable(this, callContext, null);
        validateAsyncSignature(args);
        int effectiveContext = futureAsyncAwaitSub
                ? RuntimeContextType.LIST
                : RuntimeCode.effectiveCallContext(this, callContext);
        // Push args for getCallerArgs() support (used by List::Util::any/all/etc.)
        // This matches what RuntimeCode.apply() does for JVM-compiled subs
        if (isMapGrepBlock) RuntimeCode.pushMapGrepBlockArgs(args);
        else RuntimeCode.pushArgs(args);
        RuntimeCode.pushCallContext(callContext);
        RuntimeCode.pushActiveCode(this);
        // Like JVM-created sub calls, readline's delayed diagnostic context is
        // scoped to the current Perl call. A helper that reads a file must not
        // decorate a later error after returning to its caller.
        RuntimeIO callerLastReadlineHandle = RuntimeIO.getLastReadlineHandle();
        RuntimeIO callerLastAccessedHandle = RuntimeIO.getLastAccessedHandle();
        String callerLastReadlineHandleName = RuntimeIO.getLastReadlineHandleName();
        try {
            enterCall();
        } catch (RuntimeException e) {
            exitCall();
            RuntimeCode.popActiveCode(this);
            RuntimeIO.setLastReadlineHandle(callerLastReadlineHandle);
            RuntimeIO.setLastAccessedHandle(callerLastAccessedHandle);
            RuntimeIO.setLastReadlineHandleName(callerLastReadlineHandleName);
            RuntimeCode.popArgs();
            throw e;
        }
        boolean signatureCall = enterSignatureCall();
        // Push warning bits for FATAL warnings support
        // This allows runtime code to check current warning context
        if (warningBitsString != null) {
            WarningBitsRegistry.pushCurrent(warningBitsString);
        }
        String savedRuntimeWarningBits = WarningBitsRegistry.getRuntimeWarningBits();
        WarningBitsRegistry.setRuntimeWarningBits(warningBitsString);
        Set<String> savedRuntimeDisabledWarnings =
                WarningBitsRegistry.getRuntimeDisabledWarningCategories();
        WarningBitsRegistry.setRuntimeDisabledWarningCategories(
                getLexicalDisabledWarningCategories());
        RuntimeScalar warningScopeScalar = GlobalVariable.getGlobalVariable(GlobalContext.WARNING_SCOPE);
        int savedRuntimeWarningScope = enterCalleeWarningScope(warningScopeScalar);
        int cleanupMark = MyVarCleanupStack.pushMark();
        try {
            validateNamedSignatureArguments(args);
            // Preserve the declared sub name for interpreter stack traces while
            // retaining async initial-result wrapping from master.
            RuntimeList result = BytecodeInterpreter.execute(
                    this, args, effectiveContext, this.subName);
            RuntimeCode.requireInterpreterLvalueReturn(this, result, callContext);
            if (result instanceof RuntimeControlFlowList flow
                    && flow.getControlFlowType() != ControlFlowType.TAILCALL) {
                // A non-local control marker leaves this interpreted frame
                // without reaching its normal block teardown opcodes. The
                // tailcall trampoline owns the separate argument transfer.
                MyVarCleanupStack.unwindTo(cleanupMark);
            }
            result = RuntimeCode.handleEscapingLoopControl(
                    result, generatedClassConstructor, classAdjustBlock);
            if (RuntimeCode.isLvalueCode(this)) {
                RuntimeCode.requireWritableLvalueReturn(callContext, result);
            }
            if (isSortComparator && result instanceof RuntimeControlFlowList flow) {
                if (flow.getControlFlowType() == ControlFlowType.TAILCALL) {
                    throw RuntimeCode.sortTailCallError();
                }
                if (flow.getControlFlowType() == ControlFlowType.GOTO) {
                    throw new PerlCompilerException("Can't \"goto\" out of a pseudo block at "
                            + flow.marker.fileName + " line " + flow.marker.lineNumber + ".\n");
                }
                throw new PerlCompilerException(flow.marker.buildErrorMessage() + ".\n");
            }
            RuntimeList returned;
            if (futureAsyncAwaitSub) {
                returned = FutureAsyncAwaitRuntime.wrapInitialResult(
                        effectiveContext, callContext, result, futureAsyncAwaitFutureClass);
            } else {
                returned = RuntimeCode.coerceScalarCallResult(
                        result, effectiveContext, callContext, !RuntimeCode.isLvalueCode(this));
            }
            MyVarCleanupStack.releaseOrTransferSocketOwnersOnReturn(cleanupMark, returned);
            return returned;
        } catch (PerlNonLocalReturnException e) {
            // The enclosing RuntimeCode boundary consumes the result; preserve
            // its mortal owners while this frame's lexical cleanup is queued.
            MyVarCleanupStack.unwindTo(cleanupMark);
            throw e;
        } catch (RuntimeException e) {
            if (!(e instanceof PerlExitException)) {
                MyVarCleanupStack.unwindTo(cleanupMark);
                MortalList.flush();
            }
            if (futureAsyncAwaitSub && !(e instanceof PerlExitException)) {
                return FutureAsyncAwaitRuntime.failedInitialResult(
                        e, effectiveContext, callContext, futureAsyncAwaitFutureClass);
            }
            throw e;
        } finally {
            exitSignatureCall(signatureCall);
            MyVarCleanupStack.popMark(cleanupMark);
            WarningBitsRegistry.setRuntimeWarningBits(savedRuntimeWarningBits);
            WarningBitsRegistry.setRuntimeDisabledWarningCategories(
                    savedRuntimeDisabledWarnings);
            restoreCallerWarningScope(warningScopeScalar, savedRuntimeWarningScope);
            if (warningBitsString != null) {
                WarningBitsRegistry.popCurrent();
            }
            exitCall();
            RuntimeCode.popActiveCode(this);
            RuntimeIO.setLastReadlineHandle(callerLastReadlineHandle);
            RuntimeIO.setLastAccessedHandle(callerLastAccessedHandle);
            RuntimeIO.setLastReadlineHandleName(callerLastReadlineHandleName);
            RuntimeCode.popArgs();
        }
    }

    @Override
    public RuntimeList apply(String subroutineName, RuntimeArray args, int callContext) {
        if (codeReferenceUndefined) {
            if (hasDefinitionAfterUndef()) return super.apply(subroutineName, args, callContext);
            throw RuntimeCode.undefinedCodeReferenceException(this, subroutineName);
        }
        // Return cached constant value if this sub has been const-folded
        if (constantValue != null) {
            RuntimeCode.requireLvalueCallable(this, callContext, subroutineName);
            if (callContext == RuntimeContextType.LVALUE
                    || callContext == RuntimeContextType.LVALUE_LIST) {
                RuntimeList lvalueResult = lvalueConstantValue();
                RuntimeCode.requireInterpreterLvalueReturn(this, lvalueResult, callContext);
                return lvalueResult;
            }
            return isConstantCv
                    ? constantValue.cloneScalars() : new RuntimeList(constantValue);
        }
        RuntimeCode.requireLvalueCallable(this, callContext, subroutineName);
        validateAsyncSignature(args);
        int effectiveContext = futureAsyncAwaitSub
                ? RuntimeContextType.LIST
                : RuntimeCode.effectiveCallContext(this, callContext);
        // Push args for getCallerArgs() support (used by List::Util::any/all/etc.)
        if (isMapGrepBlock) RuntimeCode.pushMapGrepBlockArgs(args);
        else RuntimeCode.pushArgs(args);
        RuntimeCode.pushCallContext(callContext);
        RuntimeCode.pushActiveCode(this);
        RuntimeIO callerLastReadlineHandle = RuntimeIO.getLastReadlineHandle();
        RuntimeIO callerLastAccessedHandle = RuntimeIO.getLastAccessedHandle();
        String callerLastReadlineHandleName = RuntimeIO.getLastReadlineHandleName();
        try {
            enterCall();
        } catch (RuntimeException e) {
            exitCall();
            RuntimeCode.popActiveCode(this);
            RuntimeIO.setLastReadlineHandle(callerLastReadlineHandle);
            RuntimeIO.setLastAccessedHandle(callerLastAccessedHandle);
            RuntimeIO.setLastReadlineHandleName(callerLastReadlineHandleName);
            RuntimeCode.popArgs();
            throw e;
        }
        boolean signatureCall = enterSignatureCall();
        // Push warning bits for FATAL warnings support
        if (warningBitsString != null) {
            WarningBitsRegistry.pushCurrent(warningBitsString);
        }
        String savedRuntimeWarningBits = WarningBitsRegistry.getRuntimeWarningBits();
        WarningBitsRegistry.setRuntimeWarningBits(warningBitsString);
        Set<String> savedRuntimeDisabledWarnings =
                WarningBitsRegistry.getRuntimeDisabledWarningCategories();
        WarningBitsRegistry.setRuntimeDisabledWarningCategories(
                getLexicalDisabledWarningCategories());
        RuntimeScalar warningScopeScalar = GlobalVariable.getGlobalVariable(GlobalContext.WARNING_SCOPE);
        int savedRuntimeWarningScope = enterCalleeWarningScope(warningScopeScalar);
        int cleanupMark = MyVarCleanupStack.pushMark();
        try {
            validateNamedSignatureArguments(args);
            RuntimeList result = BytecodeInterpreter.execute(
                    this, args, effectiveContext, subroutineName);
            RuntimeCode.requireInterpreterLvalueReturn(this, result, callContext);
            if (futureAsyncAwaitSub) {
                return FutureAsyncAwaitRuntime.wrapInitialResult(
                        effectiveContext, callContext, result, futureAsyncAwaitFutureClass);
            }
            return RuntimeCode.coerceScalarCallResult(
                    result, effectiveContext, callContext, !RuntimeCode.isLvalueCode(this));
        } catch (PerlNonLocalReturnException e) {
            // A map/grep return carries a value through this frame's unwind.
            throw e;
        } catch (RuntimeException e) {
            if (!(e instanceof PerlExitException)) {
                MyVarCleanupStack.unwindTo(cleanupMark);
                MortalList.flush();
            }
            if (futureAsyncAwaitSub && !(e instanceof PerlExitException)) {
                return FutureAsyncAwaitRuntime.failedInitialResult(
                        e, effectiveContext, callContext, futureAsyncAwaitFutureClass);
            }
            throw e;
        } finally {
            exitSignatureCall(signatureCall);
            MyVarCleanupStack.popMark(cleanupMark);
            WarningBitsRegistry.setRuntimeWarningBits(savedRuntimeWarningBits);
            WarningBitsRegistry.setRuntimeDisabledWarningCategories(
                    savedRuntimeDisabledWarnings);
            restoreCallerWarningScope(warningScopeScalar, savedRuntimeWarningScope);
            if (warningBitsString != null) {
                WarningBitsRegistry.popCurrent();
            }
            exitCall();
            RuntimeCode.popActiveCode(this);
            RuntimeIO.setLastReadlineHandle(callerLastReadlineHandle);
            RuntimeIO.setLastAccessedHandle(callerLastAccessedHandle);
            RuntimeIO.setLastReadlineHandleName(callerLastReadlineHandleName);
            RuntimeCode.popArgs();
        }
    }

    /**
     * InterpretedCode has executable bytecode instead of a methodHandle, so an
     * installed interpreted CV is defined while its CODE reference is valid.
     * `undef &name` explicitly retires that callable definition even though
     * the bytecode object remains available to existing Java references.
     */
    @Override
    public boolean defined() {
        return !codeReferenceUndefined || hasDefinitionAfterUndef();
    }

    /**
     * After `undef &$code`, Perl keeps the same CV and a later `sub NAME {...}`
     * for a glob holding it defines that CV in place. The new body is
     * installed in the RuntimeCode fields, not in this object's bytecode, so
     * an undefined interpreted CV with such a body behaves as a RuntimeCode.
     */
    private boolean hasDefinitionAfterUndef() {
        return codeReferenceUndefined && super.defined();
    }

    /**
     * Create an InterpretedCode with captured variables (for closures).
     *
     * @param capturedVars The variables to capture from outer scope
     * @return A new InterpretedCode with captured variables
     */
    public InterpretedCode withCapturedVars(RuntimeBase[] capturedVars) {
        // CREATE_CLOSURE supplies the capture array at runtime.  The template's
        // register count was computed before those values existed, so a
        // conservative/eval capture can be larger than the template's own
        // temporary-register count.  Captures are loaded at registers 3..N;
        // ensure the cloned frame has room for every supplied capture.
        int capturedRegisterCount = capturedVars == null ? 0 : 3 + capturedVars.length;
        InterpretedCode copy = new InterpretedCode(
                this.bytecode,
                this.constants,
                this.stringPool,
                Math.max(this.maxRegisters, capturedRegisterCount),
                capturedVars,
                this.sourceName,
                this.sourceLine,
                this.pcToTokenIndex,
                this.variableRegistry,
                this.errorUtil,
                this.strictOptions,
                this.featureFlags,
                this.warningFlags,
                this.compilePackage,
                this.evalSiteRegistries,
                this.evalSiteLexicalSubroutineBindings,
                this.evalSiteParserKeywordPlugins,
                this.evalSitePragmaFlags,
                this.warningBitsString,
                true,
                this.deparseSourceText
        );
        copy.installPadConstants(this.padConstants);
        copy.setMyScalarNamesByRegister(this.myScalarNamesByRegister);
        copy.prototype = this.prototype;
        copy.compileTimeAttributeCodeRef = this.compileTimeAttributeCodeRef;
        copy.isConstantCv = this.isConstantCv;
        copy.isLexicalConstantCv = this.isLexicalConstantCv;
        copy.constantValue = this.constantValue == null ? null : new RuntimeList(this.constantValue);
        copy.attributes = this.attributes;
        copy.subName = this.subName;
        copy.packageName = this.packageName;
        copy.forwardReferencePackageName = this.forwardReferencePackageName;
        copy.lexicalSubDisplayName = this.lexicalSubDisplayName;
        copy.deferredClosureWarning = this.deferredClosureWarning;
        copy.deferredClosureWarningLocation = this.deferredClosureWarningLocation;
        copy.deferredConstantCvError = this.deferredConstantCvError;
        copy.isTryExpressionWrapper = this.isTryExpressionWrapper;
        copy.isMapGrepBlock = this.isMapGrepBlock;
        copy.isSortComparator = this.isSortComparator;
        copy.inheritsSelfReference = this.inheritsSelfReference;
        copy.isRegexCallbackPseudoBlock = this.isRegexCallbackPseudoBlock;
        copy.isQuotedRegexCallback = this.isQuotedRegexCallback;
        copy.tracksRuntimeRegexLexicals = this.tracksRuntimeRegexLexicals;
        copy.attributesDispatchedAtCompileTime = this.attributesDispatchedAtCompileTime;
        copy.deferredConstAttribute = this.deferredConstAttribute;
        copy.cvStartFile = this.cvStartFile;
        copy.cvStartLine = this.cvStartLine;
        copy.cvEndFile = this.cvEndFile;
        copy.cvEndLine = this.cvEndLine;
        copy.setLexicalDisabledWarningCategories(
                this.getLexicalDisabledWarningCategories());
        copy.deparseSourceText = this.deparseSourceText;
        copy.deparseFlags = this.deparseFlags;
        copy.deparseSourceOffset = this.deparseSourceOffset;
        copy.deparseSourceEnd = this.deparseSourceEnd;
        copy.lexicalVariableNames = this.lexicalVariableNames == null
                ? null : new java.util.LinkedHashSet<>(this.lexicalVariableNames);
        copy.lexicalAliases = this.lexicalAliases == null
                ? null : new java.util.HashMap<>(this.lexicalAliases);
        if (capturedVars != null) {
            copy.closedOverVariables = new java.util.LinkedHashMap<>();
            for (Map.Entry<String, Integer> entry : this.variableRegistry.entrySet()) {
                int capturedIndex = entry.getValue() - 3;
                if (capturedIndex >= 0 && capturedIndex < capturedVars.length
                        && capturedVars[capturedIndex] != null) {
                    copy.closedOverVariables.put(entry.getKey(), capturedVars[capturedIndex]);
                }
            }
        }
        // Preserve compiler-set fields that are not passed through the constructor
        copy.gotoLabelPcs = this.gotoLabelPcs;
        copy.gotoLabelsInsideLoop = this.gotoLabelsInsideLoop;
        copy.gotoLabelsInsideDefer = this.gotoLabelsInsideDefer;
        copy.gotoLabelsInsideConstruct = this.gotoLabelsInsideConstruct;
        copy.gotoLabelsInsideGiven = this.gotoLabelsInsideGiven;
        copy.gotoLabelLoopRanges = this.gotoLabelLoopRanges;
        copy.gotoLabelPackages = this.gotoLabelPackages;
        copy.usesLocalization = this.usesLocalization;
        copy.futureAsyncAwaitSub = this.futureAsyncAwaitSub;
        copy.futureAsyncAwaitFutureClass = this.futureAsyncAwaitFutureClass;
        copy.signatureMinArgs = this.signatureMinArgs;
        copy.signatureMaxArgs = this.signatureMaxArgs;
        copy.signatureSubName = this.signatureSubName;
        copy.signatureKeyword = this.signatureKeyword;
        copy.signatureNamedParams = this.signatureNamedParams;
        copy.signatureRequiredNamedParams = this.signatureRequiredNamedParams;
        copy.signatureInvocants = this.signatureInvocants;
        copy.signaturePositionalRequired = this.signaturePositionalRequired;
        copy.signaturePositionalOptional = this.signaturePositionalOptional;
        copy.signatureNamedRequired = this.signatureNamedRequired;
        copy.signatureNamedOptional = this.signatureNamedOptional;
        copy.signatureParameterTypes = this.signatureParameterTypes;
        copy.signatureParameterTypeObjects = this.signatureParameterTypeObjects;
        copy.signatureParameterTypeObjectVariables =
                this.signatureParameterTypeObjectVariables;
        copy.signatureTypeReifier = this.signatureTypeReifier;
        copy.signaturePositionalCount = this.signaturePositionalCount;
        copy.signatureSlurpySigil = this.signatureSlurpySigil;
        copy.signatureSlurpyName = this.signatureSlurpyName;
        copy.signatureKeyword = this.signatureKeyword;
        return copy;
    }

    /**
     * Set captured variables in-place for eval STRING.
     * Only safe when this InterpretedCode is freshly compiled and exclusively owned —
     * i.e. the caller holds the only reference and will not share it before calling this.
     * Avoids allocating a copy via withCapturedVars, and skips the duplicate
     * scanMyVarRegisters call the copy constructor would make.
     */
    public void setEvalCapturedVars(RuntimeBase[] capturedVars) {
        if (capturedVars == null || capturedVars.length == 0) {
            return;
        }
        this.capturedVars = capturedVars;
        int capturedRegisterCount = 3 + capturedVars.length;
        if (capturedRegisterCount > this.maxRegisters) {
            this.maxRegisters = capturedRegisterCount;
        }
        // Build closedOverVariables for PadWalker support (same logic as withCapturedVars).
        this.closedOverVariables = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : this.variableRegistry.entrySet()) {
            int capturedIndex = entry.getValue() - 3;
            if (capturedIndex >= 0 && capturedIndex < capturedVars.length
                    && capturedVars[capturedIndex] != null) {
                this.closedOverVariables.put(entry.getKey(), capturedVars[capturedIndex]);
            }
        }
    }

    /** Preserve lexical names needed to unbind exact pad entries during exceptional unwind. */
    public void setMyScalarNamesByRegister(Map<Integer, List<String>> namesByRegister) {
        if (namesByRegister == null || namesByRegister.isEmpty()) {
            myScalarNamesByRegister = Map.of();
            return;
        }
        Map<Integer, List<String>> copy = new java.util.LinkedHashMap<>();
        for (Map.Entry<Integer, List<String>> entry : namesByRegister.entrySet()) {
            copy.put(entry.getKey(), List.copyOf(entry.getValue()));
        }
        myScalarNamesByRegister = Map.copyOf(copy);
    }

    private void validateAsyncSignature(RuntimeArray args) {
        if (!futureAsyncAwaitSub || signatureMinArgs < 0) {
            return;
        }
        int count = args.size();
        if (count < signatureMinArgs) {
            throw signatureError("Too few", count, signatureMinArgs);
        }
        if (signatureMaxArgs != Integer.MAX_VALUE && count > signatureMaxArgs) {
            throw signatureError("Too many", count, signatureMaxArgs);
        }
    }

    private PerlDieException signatureError(String kind, int got, int expected) {
        String name = signatureSubName == null ? "" : " for subroutine '" + signatureSubName + "'";
        return new PerlDieException(new RuntimeScalar(
                kind + " arguments" + name + " (got " + got + "; expected " + expected + ")\n"));
    }

    /**
     * Register this InterpretedCode as a global named subroutine.
     * This allows compiled code to call interpreted closures seamlessly.
     *
     * @param name Subroutine name (e.g., "main::closure_123")
     * @return RuntimeScalar CODE reference to this InterpretedCode
     */
    public RuntimeScalar registerAsNamedSub(String name) {
        // Extract package and sub name
        int lastColonIndex = name.lastIndexOf("::");
        if (lastColonIndex > 0) {
            this.packageName = name.substring(0, lastColonIndex);
            this.subName = name.substring(lastColonIndex + 2);
        } else {
            this.packageName = "main";
            this.subName = name;
        }

        // Register in global code refs (creates or gets existing RuntimeScalar)
        // Then set its value to this InterpretedCode
        RuntimeScalar codeRef = GlobalVariable.getGlobalCodeRef(name);
        codeRef.set(new RuntimeScalar(this));

        return codeRef;
    }

    /**
     * Get a human-readable representation for debugging.
     */
    @Override
    public String toString() {
        return "InterpretedCode{" +
                "sourceName='" + sourceName + '\'' +
                ", sourceLine=" + sourceLine +
                ", bytecode.length=" + bytecode.length +
                ", maxRegisters=" + maxRegisters +
                ", hasCapturedVars=" + (capturedVars != null && capturedVars.length > 0) +
                '}';
    }

    /**
     * Builder class for constructing InterpretedCode instances.
     */
    public static class Builder {
        private int[] bytecode;
        private Object[] constants = new Object[0];
        private String[] stringPool = new String[0];
        private int maxRegisters = 10;
        private RuntimeBase[] capturedVars = null;
        private String sourceName = "<eval>";
        private int sourceLine = 1;

        public Builder bytecode(int[] bytecode) {
            this.bytecode = bytecode;
            return this;
        }

        public Builder constants(Object[] constants) {
            this.constants = constants;
            return this;
        }

        public Builder stringPool(String[] stringPool) {
            this.stringPool = stringPool;
            return this;
        }

        public Builder maxRegisters(int maxRegisters) {
            this.maxRegisters = maxRegisters;
            return this;
        }

        public Builder capturedVars(RuntimeBase[] capturedVars) {
            this.capturedVars = capturedVars;
            return this;
        }

        public Builder sourceName(String sourceName) {
            this.sourceName = sourceName;
            return this;
        }

        public Builder sourceLine(int sourceLine) {
            this.sourceLine = sourceLine;
            return this;
        }

        public InterpretedCode build() {
            if (bytecode == null) {
                throw new IllegalStateException("Bytecode is required");
            }
            return new InterpretedCode(bytecode, constants, stringPool, maxRegisters,
                    capturedVars, sourceName, sourceLine, null, null);
        }
    }
}
