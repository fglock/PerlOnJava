package org.perlonjava.backend.jvm;

import org.objectweb.asm.Label;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.perlonjava.frontend.astnode.NumberNode;
import org.perlonjava.frontend.astnode.StringNode;
import org.perlonjava.frontend.analysis.ReadOnlyArgumentUnpackAnalysis;
import org.perlonjava.frontend.semantic.ScopedSymbolTable;

import org.perlonjava.runtime.runtimetypes.RuntimeBase;

import java.util.*;

/**
 * Represents information about a Java class being generated.
 * This includes the class name, return label, stack level management,
 * and a stack of loop labels for managing nested loops.
 */
public class JavaClassInfo {

    /** Return-unwind state for an expression-level try/catch/finally wrapper. */
    public static final class TryFinallyContext {
        public record Transfer(int id, String kind, Object target) {}

        public final Label finallyStart;
        public final int returnValueSlot;
        public final int returnPendingSlot;
        public final int transferTargetSlot;
        public final Set<String> internalLabels;
        public final Set<LoopLabels> loopsAtEntry;
        public final List<Transfer> transfers;
        public final TryFinallyContext parent;

        public TryFinallyContext(Label finallyStart, int returnValueSlot,
                                 int returnPendingSlot, int transferTargetSlot,
                                 Set<String> internalLabels, Set<LoopLabels> loopsAtEntry,
                                 List<Transfer> transfers, TryFinallyContext parent) {
            this.finallyStart = finallyStart;
            this.returnValueSlot = returnValueSlot;
            this.returnPendingSlot = returnPendingSlot;
            this.transferTargetSlot = transferTargetSlot;
            this.internalLabels = internalLabels;
            this.loopsAtEntry = loopsAtEntry;
            this.transfers = transfers;
            this.parent = parent;
        }

        public Transfer registerTransfer(String kind, Object target) {
            for (Transfer transfer : transfers) {
                if (transfer.kind.equals(kind) && transfer.target == target) return transfer;
            }
            Transfer transfer = new Transfer(transfers.size() + 1, kind, target);
            transfers.add(transfer);
            return transfer;
        }
    }

    /** Active finally whose body must run before a Perl return leaves its wrapper. */
    public TryFinallyContext activeTryFinallyContext;

    /** Local slot holding this generated invocation's execution state. */
    public int jvmFrameStateSlot;

    /**
     * Outermost boolean short-circuit expression token used for caller().
     * Perl attributes calls anywhere in an &&/and/||/or expression to the
     * expression's first line. This state is shared by all context-specific
     * emitter visitors for the current generated method.
     */
    public int callerLineTokenOverride = -1;

    /**
     * Token index of the first token of the statement currently being emitted.
     * Perl keeps one COP (source line) per statement, so every call inside a
     * multi-line statement reports the statement's first line. -1 when unknown,
     * in which case the call's own expression start is used instead.
     */
    public int statementTokenIndex = -1;

    /**
     * The name of the Java class.
     */
    public String javaClassName;

    /** Static fields holding this class's package-scalar pins, keyed by the pinned name. */
    private Map<String, String> scalarPinFields;
    private Map<String, String> formatExpressionFields;
    private IdentityHashMap<StringNode, String> stringLiteralFields;
    private IdentityHashMap<NumberNode, String> integerLiteralFields;

    /** Optional proven read-only {@code my (...) = @_} fast path for this generated CV. */
    public ReadOnlyArgumentUnpackAnalysis.Candidate readOnlyArgumentCandidate;
    /** Unit root whose dominated scalar declarations may skip read materialization. */
    public org.perlonjava.frontend.astnode.Node lexicalDominanceRoot;
    /** Scalar names proven to hold no references, handles, or tied values. */
    public Set<String> integerOnlyLexicalNames = Set.of();
    /**
     * Nonzero while emitting the regular-operator fallback of a native integer
     * expression, so that fallback is not itself given a native path.
     */
    public int integerExpressionFallbackDepth;
    /** Runtime flag set when the live argument cells satisfy the fast-path guards. */
    public int readOnlyArgumentFlagSlot = -1;
    /** Borrowed argument cells cached in JVM locals for fast scalar reads. */
    public Map<String, Integer> readOnlyArgumentSlots = Collections.emptyMap();
    /** Stable literal hash cells cached in JVM locals for the guarded method body. */
    public Map<String, Integer> readOnlyArgumentHashFieldSlots = Collections.emptyMap();
    public Map<Integer, Integer> readOnlyArgumentArrayFieldSlots = Collections.emptyMap();
    /** The guarded candidate's sole final return expression is a fresh integer result. */
    public boolean readOnlyArgumentFreshScalarReturn;
    /** The emitted CV cannot change match state or call code that could change it. */
    public boolean skipRegexStateSnapshot;

    /** The subroutine returns only through a final arithmetic expression. */
    public boolean freshArithmeticReturn;
    /** Prevents the guarded fallback from recursively selecting the fast path. */
    public boolean emittingReadOnlyArgumentFallback;

    /** The pin field already declared for {@code name} in this class, or null. */
    public String scalarPinField(String name) {
        return scalarPinFields != null ? scalarPinFields.get(name) : null;
    }

    /** Reserve a pin field for {@code name} in this class and return its name. */
    public String registerScalarPinField(String name) {
        if (scalarPinFields == null) scalarPinFields = new LinkedHashMap<>();
        String field = "scalarPin$" + scalarPinFields.size();
        scalarPinFields.put(name, field);
        return field;
    }

    /** Reserve a static field initialized from a compiled format-expression template. */
    public String registerFormatExpressionField(String registryKey, ClassWriter cw) {
        if (formatExpressionFields != null) {
            String field = formatExpressionFields.get(registryKey);
            if (field != null) return field;
        } else {
            formatExpressionFields = new LinkedHashMap<>();
        }
        String field = "formatExpressions$" + formatExpressionFields.size();
        cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                field, "Ljava/util/List;", null, null).visitEnd();
        formatExpressionFields.put(registryKey, field);
        return field;
    }

    public Map<String, String> getFormatExpressionFields() {
        return formatExpressionFields != null
                ? Collections.unmodifiableMap(formatExpressionFields)
                : Collections.emptyMap();
    }

    /** Register an instance field for one compiled string literal occurrence. */
    public String stringLiteralField(StringNode node, ClassWriter cw) {
        if (stringLiteralFields != null) {
            String field = stringLiteralFields.get(node);
            if (field != null) return field;
        } else {
            stringLiteralFields = new IdentityHashMap<>();
        }
        String field = "stringLiteral$" + stringLiteralFields.size();
        stringLiteralFields.put(node, field);
        cw.visitField(Opcodes.ACC_PRIVATE, field,
                "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly;", null, null).visitEnd();
        return field;
    }

    /** Register an instance field for one boxed integer literal outside the shared cache. */
    public String integerLiteralField(NumberNode node, ClassWriter cw) {
        if (integerLiteralFields != null) {
            String field = integerLiteralFields.get(node);
            if (field != null) return field;
        } else {
            integerLiteralFields = new IdentityHashMap<>();
        }
        String field = "integerLiteral$" + integerLiteralFields.size();
        integerLiteralFields.put(node, field);
        cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_VOLATILE, field,
                "Lorg/perlonjava/runtime/runtimetypes/RuntimeScalarReadOnly;", null, null).visitEnd();
        return field;
    }

    /**
     * Whether executing this generated Perl body can create a JVM CODE object
     * whose captures need the invocation-scoped cleanup frame.
     */
    public boolean jvmClosureFrameRequired;

    /** Whether this generated Perl body needs copied pristine {@code @_} slots. */
    public boolean pristineArgsSnapshotRequired = true;

    /**
     * The label to return to after method execution.
     */
    public Label returnLabel;

    /**
     * Local variable slot used to spill the value returned by `return`, `goto` markers,
     * and other non-local control-flow paths before jumping to {@link #returnLabel}.
     * <p>
     * The {@link #returnLabel} join point must be stack-neutral: no incoming edge may
     * rely on operand stack contents.
     */
    public int returnValueSlot;

    /**
     * Local variable slot for tail call trampoline - stores codeRef.
     */
    public int tailCallCodeRefSlot;

    /**
     * Local variable slot for tail call trampoline - stores args.
     */
    public int tailCallArgsSlot;

    /**
     * Local variable slot for temporarily storing marked RuntimeControlFlowList during call-site checks.
     */
    public int controlFlowTempSlot;

    public int controlFlowActionSlot;

    /**
     * Local variable slot that stores the saved dynamic variable level from localSetup().
     * Used by goto &sub to call popToLocalLevel() before tail calls.
     */
    public int dynamicLevelSlot;

    /**
     * Flag indicating if this subroutine uses 'local' variables.
     * Used to optimize return statements - if true, return values must be cloned
     * to prevent aliasing issues with local variable teardown.
     */
    public boolean usesLocal;

    /**
     * Flag indicating if this subroutine is a defer block.
     * Control flow statements (last, next, redo, return, goto) are prohibited in defer blocks.
     */
    public boolean isInDeferBlock;

    /**
     * Flag indicating if this method is an eval block (eval { ... }).
     * goto &sub from eval blocks is prohibited ("Can't goto subroutine from an eval-block").
     */
    public boolean isInEvalBlock;
    /** True while emitting a normal subroutine body, rather than an eval block. */
    public boolean isSubroutineBody;
    /** A smartmatch RHS predicate CV cannot target a caller's loop or label. */
    public boolean isSmartmatchPredicate;

    /**
     * Flag indicating if this method is compiled for an eval string (eval 'string').
     * goto &sub from eval strings is prohibited ("Can't goto subroutine from an eval-string").
     */
    public boolean isInEvalString;

    /**
     * Flag indicating if this subroutine is a map/grep/all/any block.
     * When true, 'return' creates a non-local RETURN marker instead of a normal return,
     * so the return value propagates to the enclosing subroutine.
     */
    public boolean isMapGrepBlock;
    /** True when this generated method implements a sort BLOCK pseudo-block. */
    public boolean isSortComparator;

    /**
     * True when this generated method belongs to a subroutine with the
     * {@code :lvalue} attribute. Non-lvalue return copying must be disabled
     * for these subs so callers can assign through returned aliases.
     */
    public boolean isLvalueSubroutine;

    /** A synthetic lvalue wrapper must use the caller's context for returns. */
    public boolean isTryExpressionWrapper;

    /**
     * Counter tracking nesting depth inside finally blocks.
     * Control flow statements (last, next, redo, return, goto) are prohibited in finally blocks.
     * This is a counter rather than a boolean to handle nested finally blocks.
     */
    public int finallyBlockDepth;
    /** Label names scoped to each active finally body, innermost first. Lazy: null when no finally seen yet. */
    public Deque<Set<String>> finallyLabelScopes;

    public int[] spillSlots;
    public int spillTop;

    /**
     * True iff this subroutine's scope exits need the full cleanup
     * emission (scopeExitCleanup on scalars/hashes/arrays,
     * MyVarCleanupStack.unregister, MortalList flush).
     * <p>
     * Default true (safe). Flipped to false by
     * {@link org.perlonjava.frontend.analysis.CleanupNeededVisitor} when
     * the sub body is statically proven to have no bless / weaken /
     * local / nested-sub / defer activity — in which case scope-exit
     * emissions can be dropped to just the null-store sequence,
     * matching the fast path master uses for simple numeric loops.
     * <p>
     * {@link EmitStatement#emitScopeExitNullStores} honours this flag.
     * The env var {@code JPERL_FORCE_CLEANUP=1} forces this to true
     * globally for debugging suspected correctness regressions.
     */
    public boolean cleanupNeeded = true;

    /**
     * JVM local slots initialized from closure fields. These are aliases to
     * outer lexical variables, not my-variables declared by this generated
     * method, so scope-exit cleanup must not consume their refcount owners.
     */
    public Set<Integer> capturedVariableIndices = Collections.emptySet();

    public boolean isCapturedVariableIndex(int index) {
        return capturedVariableIndices.contains(index);
    }

    /**
     * JVM local variable indices of my-variables (scalar, hash, array) allocated
     * inside the eval body. Used by the eval catch handler to emit scope-exit
     * cleanup when die unwinds through eval. Populated during compilation by
     * {@link EmitStatement#emitScopeExitNullStores} when recording is active.
     */
    public List<Integer> evalCleanupLocals;

    /** Active-pad names paired with scalar locals for exact eval unwind cleanup. */
    public Map<Integer, String> evalCleanupScalarNames;


    /** Active chained-method invocant local slots for direct control-flow exits. */
    public final Deque<Integer> activeMethodInvocantHoldSlots = new ArrayDeque<>();

    /**
     * A stack of loop labels for managing nested loops.
     */
    public Deque<LoopLabels> loopLabelStack;
    public Deque<GotoLabels> gotoLabelStack;
    /** Labels structurally located in a loop body, which eval may not enter. */
    public Set<String> gotoLabelsInsideLoop;
    /** Source token of a loop-body label, used for Perl's destination diagnostic. */
    public Map<String, Integer> gotoLoopLabelTokenIndices;
    /** Labels in expression-level do blocks, which goto may not enter. */
    public Set<String> gotoLabelsInsideConstruct;
    /** Enclosing if contexts for each conditional label and goto expression. */
    public Map<String, Set<Integer>> gotoConditionalLabelContexts;
    public Map<Integer, Set<Integer>> gotoConditionalSourceContexts;
    /** Labels directly in if/elsif/else statement branches can be sibling goto targets. */
    public Set<String> gotoSimpleConditionalBranchLabels;
    /** Labels in binary or list expression operands, with Perl's specific diagnostic. */
    public Set<String> gotoLabelsInsideBinaryOrListExpression;
    /** Labels inside given blocks, which goto may not enter. */
    public Set<String> gotoLabelsInsideGiven;
    /** Labels inside deferred closures, which an outer goto may not enter. */
    public Set<String> gotoLabelsInsideDefer;
    /** Source token of a label inside a given block, used for Perl's destination diagnostic. */
    public Map<String, Integer> gotoGivenLabelTokenIndices;
    /**
     * Map of loop state signature to block-level dispatcher label.
     * Allows multiple call sites with the same visible loops to share one dispatcher.
     */
    public Map<String, Label> blockDispatcherLabels;

    /**
     * Identifier of the innermost JVM exception range that is open while code is
     * emitted, or 0 outside any. A block dispatcher is emitted inline at its first
     * use, so it must not be shared with call sites outside that range: the range's
     * handler would then merge frames from paths that never entered the range.
     */
    private int protectedRangeId;
    private int protectedRangeCounter;

    /** Opens a protected range; returns the value to pass to {@link #exitProtectedRange}. */
    public int enterProtectedRange() {
        int previous = protectedRangeId;
        protectedRangeId = ++protectedRangeCounter;
        return previous;
    }

    public void exitProtectedRange(int previous) {
        protectedRangeId = previous;
    }

    /** Key under which a dispatcher for the given loop state may be shared. */
    public String blockDispatcherKey(String loopStateSignature) {
        return protectedRangeId == 0 ? loopStateSignature : loopStateSignature + "@range" + protectedRangeId;
    }

    /**
     * Constants referenced via backslash (e.g., \"yay") inside this subroutine.
     * When the CODE slot of a glob is replaced, weak references to these constants
     * are cleared to emulate Perl 5's "optree reaping" behavior.
     */
    public List<RuntimeBase> padConstants;
    /** Constants owned by anonymous optrees embedded in this code body. */
    public final Map<String, RuntimeBase[]> embeddedPadConstants = new LinkedHashMap<>();
    /** Embedded optree descendant class names, grouped by their immediate template. */
    public final Map<String, Set<String>> embeddedPadConstantDescendants = new LinkedHashMap<>();

    /**
     * Constructs a new JavaClassInfo object.
     * Initializes the class name, stack level manager, and loop label stack.
     */
    public JavaClassInfo() {
        this.javaClassName = EmitterMethodCreator.generateClassName();
        this.returnLabel = null;
        this.returnValueSlot = -1;
        this.dynamicLevelSlot = -1;
        this.loopLabelStack = new ArrayDeque<>();
        // gotoLabelStack and finallyLabelScopes are lazy: only allocated when a
        // labeled block or finally block is compiled. Most eval strings have neither.
        // Goto-analysis collections are null until first use: most eval strings
        // contain no goto labels, so allocating 11 HashSet/HashMap objects per
        // eval call wastes ~11 allocations. Call ensureGotoCollections() before
        // any write or read of these fields.
        this.spillSlots = new int[0];
        this.spillTop = 0;
    }

    /**
     * Lazily allocates all 11 goto-analysis collections in one shot.
     * All 11 fields are always null or always non-null together.
     * Call this before any read or write of any goto collection field.
     */
    public void ensureGotoCollections() {
        if (gotoLabelsInsideLoop == null) {
            gotoLabelsInsideLoop = new HashSet<>();
            gotoLoopLabelTokenIndices = new HashMap<>();
            gotoLabelsInsideConstruct = new HashSet<>();
            gotoConditionalLabelContexts = new HashMap<>();
            gotoConditionalSourceContexts = new HashMap<>();
            gotoSimpleConditionalBranchLabels = new HashSet<>();
            gotoLabelsInsideBinaryOrListExpression = new HashSet<>();
            gotoLabelsInsideGiven = new HashSet<>();
            gotoLabelsInsideDefer = new HashSet<>();
            gotoGivenLabelTokenIndices = new HashMap<>();
            blockDispatcherLabels = new HashMap<>();
        }
    }

    /**
     * Records a cached constant that was referenced via backslash in this subroutine.
     */
    public int addPadConstant(RuntimeBase constant) {
        if (padConstants == null) {
            padConstants = new ArrayList<>();
        }
        padConstants.add(constant);
        return padConstants.size() - 1;
    }

    /** Retain an embedded anonymous optree's constants with this CV template. */
    public void addEmbeddedPadConstants(
            String className,
            RuntimeBase[] constants,
            Map<String, RuntimeBase[]> descendants,
            Map<String, Set<String>> descendantTrees) {
        if (className != null && !className.isEmpty()) {
            embeddedPadConstants.put(className,
                    constants == null ? new RuntimeBase[0] : constants.clone());
            Set<String> descendantsForClass = descendants == null
                    ? new LinkedHashSet<>() : new LinkedHashSet<>(descendants.keySet());
            embeddedPadConstantDescendants.put(className, descendantsForClass);
        }
        if (descendants != null) {
            descendants.forEach((nestedClassName, nestedConstants) ->
                    embeddedPadConstants.put(nestedClassName,
                            nestedConstants == null ? new RuntimeBase[0] : nestedConstants.clone()));
        }
        if (descendantTrees != null) {
            descendantTrees.forEach((nestedClassName, nestedClasses) ->
                    embeddedPadConstantDescendants.put(nestedClassName,
                            nestedClasses == null ? new LinkedHashSet<>()
                                    : new LinkedHashSet<>(nestedClasses)));
        }
    }

    public int acquireSpillSlot() {
        if (spillTop >= spillSlots.length) {
            return -1;
        }
        return spillSlots[spillTop++];
    }

    public void releaseSpillSlot() {
        if (spillTop > 0) {
            spillTop--;
        }
    }

    public SpillRef tryAcquirePooledSpillRef() {
        int slot = acquireSpillSlot();
        if (slot < 0) {
            return null;
        }
        return new SpillRef(slot, true);
    }

    public SpillRef acquireSpillRefOrAllocate(ScopedSymbolTable symbolTable) {
        int slot = acquireSpillSlot();
        if (slot >= 0) {
            return new SpillRef(slot, true);
        }
        return new SpillRef(symbolTable.allocateLocalVariable(), false);
    }

    public void storeSpillRef(MethodVisitor mv, SpillRef ref) {
        mv.visitVarInsn(Opcodes.ASTORE, ref.slot);
    }

    public void loadSpillRef(MethodVisitor mv, SpillRef ref) {
        mv.visitVarInsn(Opcodes.ALOAD, ref.slot);
    }

    public void releaseSpillRef(SpillRef ref) {
        if (ref.pooled) {
            releaseSpillSlot();
        }
    }

    /**
     * Pushes a new set of loop labels onto the loop label stack.
     *
     * @param labelName the name of the loop label
     * @param nextLabel the label for the next iteration
     * @param redoLabel the label for redoing the current iteration
     * @param lastLabel the label for exiting the loop
     */
    public void pushLoopLabels(String labelName, Label nextLabel, Label redoLabel, Label lastLabel, int context) {
        loopLabelStack.push(new LoopLabels(labelName, nextLabel, redoLabel, lastLabel, context));
    }

    /**
     * Pushes a new set of loop labels with isTrueLoop flag.
     *
     * @param labelName  the name of the loop label
     * @param nextLabel  the label for the next iteration
     * @param redoLabel  the label for redoing the current iteration
     * @param lastLabel  the label for exiting the loop
     * @param context    the context type
     * @param isTrueLoop whether this is a true loop (for/while/until) or pseudo-loop (do-while/bare)
     */
    public void pushLoopLabels(String labelName, Label nextLabel, Label redoLabel, Label lastLabel, int context, boolean isTrueLoop) {
        loopLabelStack.push(new LoopLabels(labelName, nextLabel, redoLabel, lastLabel, context, isTrueLoop));
    }

    public void pushLoopLabels(String labelName, Label nextLabel, Label redoLabel, Label lastLabel, int context, boolean isTrueLoop, boolean isUnlabeledControlFlowTarget) {
        loopLabelStack.push(new LoopLabels(labelName, nextLabel, redoLabel, lastLabel, context, isTrueLoop, isUnlabeledControlFlowTarget));
    }

    /**
     * Pushes a LoopLabels object onto the loop label stack.
     * This is useful when you've already constructed a LoopLabels object with a control flow handler.
     *
     * @param loopLabels the LoopLabels object to push
     */
    public void pushLoopLabels(LoopLabels loopLabels) {
        loopLabelStack.push(loopLabels);
    }

    /**
     * Pops the top set of loop labels from the loop label stack and returns it.
     *
     * @return the popped LoopLabels object
     */
    public LoopLabels popLoopLabels() {
        return loopLabelStack.pop();
    }

    /**
     * Gets the innermost (current) loop labels.
     * Returns null if not currently inside a loop.
     *
     * @return the innermost LoopLabels object, or null if none
     */
    public LoopLabels getInnermostLoopLabels() {
        return loopLabelStack.peek();
    }

    /**
     * Gets the parent loop labels (the loop containing the current loop).
     * Returns null if there's no parent loop.
     *
     * @return the parent LoopLabels object, or null if none
     */
    public LoopLabels getParentLoopLabels() {
        if (loopLabelStack.size() < 2) {
            return null;
        }
        // Convert deque to array to access second-to-top element
        LoopLabels[] array = loopLabelStack.toArray(new LoopLabels[0]);
        return array[array.length - 2];
    }

    /**
     * Finds loop labels by their name.
     *
     * @param labelName the name of the loop label to find
     * @return the LoopLabels object with the specified name, or the top of the stack if the name is null
     */
    public LoopLabels findLoopLabelsByName(String labelName) {
        if (labelName == null) {
            return loopLabelStack.peek();
        }
        for (LoopLabels loopLabels : loopLabelStack) {
            if (loopLabels.labelName != null && loopLabels.labelName.equals(labelName)) {
                return loopLabels;
            }
        }
        return null;
    }

    /**
     * Finds the innermost LoopLabels that is a true loop (for/while/until).
     *
     * @return the innermost LoopLabels with isTrueLoop=true, or null if none
     */
    public LoopLabels findInnermostTrueLoopLabels() {
        for (LoopLabels loopLabels : loopLabelStack) {
            if (loopLabels != null && loopLabels.isTrueLoop && loopLabels.isUnlabeledControlFlowTarget) {
                return loopLabels;
            }
        }
        return null;
    }

    /** Find the synthetic switch boundary used by a when clause. */
    public LoopLabels findInnermostImplicitWhenTarget() {
        for (LoopLabels loopLabels : loopLabelStack) {
            if (loopLabels != null && loopLabels.implicitWhenTarget) {
                return loopLabels;
            }
        }
        return null;
    }

    public void pushGotoLabels(String labelName, Label gotoLabel) {
        if (gotoLabelStack == null) gotoLabelStack = new ArrayDeque<>();
        gotoLabelStack.push(new GotoLabels(labelName, gotoLabel));
    }

    public GotoLabels findGotoLabelsByName(String labelName) {
        if (gotoLabelStack == null) return null;
        for (GotoLabels gotoLabels : gotoLabelStack) {
            if (gotoLabels.labelName.equals(labelName)) {
                return gotoLabels;
            }
        }
        return null;
    }

    public void popGotoLabels() {
        if (gotoLabelStack != null) gotoLabelStack.pop();
    }

    /**
     * Computes a unique signature for the control-flow state visible at a call
     * site.  A dispatcher can only be shared when both its loop targets and
     * its lexically visible goto labels agree.
     *
     * @return a string signature representing visible loop and goto targets
     */
    public String getLoopStateSignature() {
        StringBuilder sb = new StringBuilder();
        sb.append("LOOPS:");
        // Iterate from innermost to outermost (stack order)
        for (LoopLabels loop : loopLabelStack) {
            sb.append(loop.labelName != null ? loop.labelName : "UNLABELED");
            sb.append("@").append(System.identityHashCode(loop));
            sb.append("|");
        }
        sb.append("GOTOS:");
        if (gotoLabelStack != null) {
            for (GotoLabels label : gotoLabelStack) {
                sb.append(label.labelName);
                sb.append("@").append(System.identityHashCode(label.gotoLabel));
                sb.append("|");
            }
        }
        return sb.toString();
    }

    /**
     * Returns a string representation of the JavaClassInfo object.
     *
     * @return a string representation of the JavaClassInfo object
     */
    @Override
    public String toString() {
        return "JavaClassInfo{\n" +
                "    javaClassName='" + javaClassName + "',\n" +
                "    returnLabel=" + (returnLabel != null ? returnLabel.toString() : "null") + ",\n" +
                "    loopLabelStack=" + loopLabelStack + "\n" +
                "    gotoLabelStack=" + (gotoLabelStack != null ? gotoLabelStack : "[]") + "\n" +
                "}";
    }

    public record SpillRef(int slot, boolean pooled) {
    }
}
