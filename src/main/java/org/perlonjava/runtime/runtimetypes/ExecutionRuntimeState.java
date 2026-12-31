package org.perlonjava.runtime.runtimetypes;

import org.perlonjava.backend.bytecode.InterpreterState;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Stack;
import java.util.Set;

/** Per-interpreter execution and dynamic-scope state migrated in Phase 5. */
public final class ExecutionRuntimeState {
    final PerlRuntime ownerRuntime;
    private final IdentityHashMap<Object, Boolean> suspendedContinuations =
            new IdentityHashMap<>();

    ExecutionRuntimeState(PerlRuntime ownerRuntime) {
        this.ownerRuntime = ownerRuntime;
    }

    /** Register one live continuation so reset cannot discard its active frame. */
    public synchronized void registerSuspendedContinuation(Object continuation) {
        if (continuation != null) suspendedContinuations.put(continuation, Boolean.TRUE);
    }

    /** Retire one continuation after its frame owners have been released. */
    public synchronized void unregisterSuspendedContinuation(Object continuation) {
        if (continuation != null) suspendedContinuations.remove(continuation);
    }

    /** Whether reset would discard a still-live suspended continuation. */
    public synchronized boolean hasSuspendedContinuations() {
        return !suspendedContinuations.isEmpty();
    }

    /** Set once the interpreter enters its global destruction phase. */
    boolean globalDestruction;

    final List<Object> callerStack = new ArrayList<>();
    final Deque<DynamicState> dynamicVariableStack = new ArrayDeque<>();
    final Deque<DynamicVariableManager.FrameCapture> dynamicFrameCaptures = new ArrayDeque<>();

    final Stack<RuntimeScalar> scalarDynamicStates = new Stack<>();
    final Stack<RuntimeArray> arrayDynamicStates = new Stack<>();
    RuntimeArray recycledMethodCallArguments;
    /** Internal staging only; each call still receives a fresh observable @_ array. */
    RuntimeCode.CallArguments recycledEmptyCallArguments;
    /**
     * Internal staging frames of completed method calls, indexed by capacity.
     * A frame enters this cache only when no argument stack, staging list, or
     * escaped {@code @_} can still refer to it.
     */
    final RuntimeCode.CallArguments[] recycledCallArguments =
            new RuntimeCode.CallArguments[RuntimeCode.RECYCLED_CALL_ARGUMENT_CAPACITY + 1];
    final Stack<RuntimeHash> hashDynamicStates = new Stack<>();
    final Stack<RuntimeStash> stashDynamicStates = new Stack<>();
    final Stack<Object> globSlotStates = new Stack<>();
    /** Glob ARRAY slots explicitly removed with {@code undef *glob}. */
    final Set<String> explicitlyUndefinedGlobArraySlots = new HashSet<>();
    final Stack<Object> globalScalarStates = new Stack<>();
    final Stack<Object> globalArrayStates = new Stack<>();
    final Stack<Object> globalHashStates = new Stack<>();
    final Stack<RuntimeHashProxyEntry.SavedHashElement> hashProxyStates = new Stack<>();
    final Stack<Integer> arrayProxyIndexStates = new Stack<>();
    final Stack<RuntimeScalar> arrayProxyStates = new Stack<>();
    final Stack<Integer> arrayProxySavedSizes = new Stack<>();
    final Stack<RuntimeArray> scalarLocalOwners = new Stack<>();
    final Stack<Integer> scalarLocalOwnerIndices = new Stack<>();
    final Stack<Integer> scalarLocalOwnerSizes = new Stack<>();
    final Stack<Boolean> scalarLocalOwnerExisted = new Stack<>();
    final Stack<Object> tiedHashProxyStates = new Stack<>();
    final Stack<Object> inputLineStates = new Stack<>();
    final Stack<Object> autoFlushStates = new Stack<>();
    final Stack<Object> currentFormatStates = new Stack<>();
    final Stack<Object> outputFormatVariableStates = new Stack<>();
    final Stack<Object> errnoStates = new Stack<>();
    final Stack<String> outputFieldSeparatorStates = new Stack<>();
    final Stack<String> outputRecordSeparatorStates = new Stack<>();
    String outputFieldSeparator = "";
    String outputRecordSeparator = "";

    final RuntimeArray endBlocks = new RuntimeArray();
    final RuntimeArray initBlocks = new RuntimeArray();
    final RuntimeArray checkBlocks = new RuntimeArray();

    public final RuntimeScalar currentPackage = new RuntimeScalar("main");
    public final RuntimeScalar currentCallerPackage = new RuntimeScalar("main");
    public final Deque<InterpreterState.InterpreterFrame> interpreterFrames = new ArrayDeque<>();
    public final ArrayList<int[]> interpreterPcs = new ArrayList<>();
    /** Package in effect at the call site of each interpreter frame, aligned with interpreterFrames. */
    public final ArrayList<String> interpreterCallerPackages = new ArrayList<>();

    /** Source strings of eval STRING invocations currently executing on this runtime. */
    public final Deque<RuntimeCode.EvalSourceFrame> activeEvalSources = new ArrayDeque<>();
    /** Source files whose top-level code is currently executing. */
    public final Deque<String> activeSourceFiles = new ArrayDeque<>();
    public final ArrayDeque<ArrayList<String>> syntheticCallerFrames = new ArrayDeque<>();
    final Deque<RuntimeCode> nativeFramesHiddenFromCaller = new ArrayDeque<>();
    public final ArgumentFrameStack argsStack = new ArgumentFrameStack();
    /** Whether each call frame inherited its caller's argument frame without pushing a duplicate. */
    final Deque<Boolean> inheritedArgumentFrames = new ArrayDeque<>();
    final Deque<List<RuntimeScalar.ArgumentAliasOwner>> argumentAliasOwnerFrames =
            new ArrayDeque<>();
    /** Source-frame alias owners awaiting adoption by a tail-call target frame. */
    final Deque<RuntimeCode.TailCallArgumentOwners> pendingTailCallArgumentOwners =
            new ArrayDeque<>();
    /** Counted owners for aggregates containing the active aliased argument slots. */
    final Deque<List<RuntimeCode.ArgumentContainerOwner>> argumentContainerOwnerFrames =
            new ArrayDeque<>();
    /** Explicit owners for staged arguments, retired by call completion or frame exit. */
    final ArrayList<RuntimeCode.CallArguments> callArgumentFrames =
            new ArrayList<>();
    /**
     * True while {@link #callArgumentFrames} is in non-decreasing order of
     * argument depth, which lets a frame exit find the staging frames of
     * deeper calls at the tail instead of scanning every active frame.
     */
    boolean callArgumentFramesDepthOrdered = true;
    /** Number of active call frames whose temporary argument cells are shielded from destruction. */
    int protectedTemporaryCellFrames;
    /** Temporary chained-method invocant owners active in the generated caller. */
    final ArrayList<RuntimeCode.MethodInvocantLease> methodInvocantHolds = new ArrayList<>();
    public final Deque<RuntimeCode> activeCodeStack = new ArrayDeque<>();
    /** Perl source callsites aligned with the active Perl code frames. */
    public final Deque<CallerStack.CallerInfo> activeCodeCallSites = new ArrayDeque<>();
    /** Source location supplied by the generated direct call entering next. */
    public final Deque<CallerStack.CallerInfo> pendingDirectCallSites = new ArrayDeque<>();
    /** Self references of active JVM-generated Perl methods. */
    public final Deque<RuntimeScalar> activeJvmSelfReferences = new ArrayDeque<>();
    /** Sort pseudo-block state for active JVM-generated Perl methods. */
    public final Deque<Boolean> activeJvmSortComparators = new ArrayDeque<>();
    /**
     * Dynamic state captured at entry to JVM-generated Perl method frames:
     * {@link RuntimeCode#JVM_FRAME_SNAPSHOT_WIDTH} ints per frame (self-reference
     * depth, sort-comparator depth, flush-suppression mark depth). Kept as a
     * primitive stack because every generated call pushes and pops one entry.
     */
    int[] activeJvmFrameSnapshots = new int[RuntimeCode.JVM_FRAME_SNAPSHOT_WIDTH * 32];
    /** Number of live entries in {@link #activeJvmFrameSnapshots}. */
    int activeJvmFrameDepth;
    /** Dynamic extent of a sort comparator invocation, including called subs. */
    public int activeSortComparatorInvocations;
    /** Combined Perl frame depth immediately before each sort comparator call. */
    public final Deque<Integer> sortComparatorFrameDepths = new ArrayDeque<>();
    final Deque<RuntimeCode.JvmClosureFrame> jvmClosureFrames = new ArrayDeque<>();
    /** Match-time callback locations, preserved through builtin wrapper frames. */
    public final Deque<String> activeRegexCallbackLocations = new ArrayDeque<>();
    public final Deque<String> activeRegexCallbackPackages = new ArrayDeque<>();
    public final Deque<Object> activeLexicalFrames = new ArrayDeque<>();
    /** Small per-runtime pool for active lexical frame wrappers. */
    /** One spare frame is enough because a frame is recycled only after a call returns. */
    public Object reusableActiveLexicalFrame;
    /** Lexical cells owned by the top-level compilation unit. */
    public final Map<String, RuntimeBase> topLevelLexicals = new LinkedHashMap<>();
    /** Owner identities for aggregate cells held by top-level lexical names. */
    final Map<String, PerlOwnerSlot> topLevelLexicalOwnerSlots = new LinkedHashMap<>();
    public final Deque<List<RuntimeScalar>> pristineArgsStack = new ArrayDeque<>();
    /** Identity membership for the argument cells captured when each frame entered. */
    final IdentityTokenMap<List<RuntimeScalar>, Set<RuntimeScalar>> pristineArgsIdentityIndex =
            new IdentityTokenMap<>();
    /** Reusable one-scalar return lists, populated only after scalar extraction. */
    final Deque<RuntimeList> availableScalarResultLists = new ArrayDeque<>();
    final IdentityHashMap<RuntimeBase, Boolean> deferredArgumentAggregateCleanup =
            new IdentityHashMap<>();
    public final Deque<Boolean> hasArgsStack = new ArrayDeque<>();
    /** One-shot caller()[4] overrides for methods entered through runtime dispatch. */
    public final Deque<Boolean> methodCallHasArgsOverrides = new ArrayDeque<>();
    public final Deque<Integer> callContextStack = new ArrayDeque<>();
    /** RHS values made visible while an lvalue subroutine is evaluated. */
    public final Deque<RuntimeBase> assignmentRhsStack = new ArrayDeque<>();
    /** Enclosing context visible to wantarray() from a map/grep callback. */
    public final Deque<Integer> mapGrepBlockWantArrayContexts = new ArrayDeque<>();
    /** Call-site packages pending association with the CV entered for each call context. */
    public final Deque<String> pendingCallerPackages = new ArrayDeque<>();
    public int evalDepth;
    /** Bit mask of observed eval backends, or -1 when observation is disabled. */
    int observedEvalBackends = -1;
    /** Compact stash entries materialized by an eval-held CODE assignment. */
    public final ArrayList<LinkedHashMap<String, RuntimeScalar>> evalPseudoConstantScopes =
            new ArrayList<>();
    public int tailCallTrampolineDepth;
    public final ArrayDeque<Runnable> futureResumeQueue = new ArrayDeque<>();
    public boolean futureResumeDraining;
    public int overloadStringifyDepth;
    public boolean taintMode;
    public boolean taintWarnings;
    public boolean joinTaint;
    /**
     * Errors whose $SIG{__DIE__} dispatch was already decided at the innermost
     * subroutine boundary. Weak keys: an error swallowed by Java code without
     * reaching catchEval must not stay reachable. Throwable keeps Object
     * identity equality, so this behaves as an identity map.
     */
    public final java.util.WeakHashMap<Throwable, Boolean> unhandledDieHandlerSeen =
            new java.util.WeakHashMap<>();
    public boolean insideUnhandledDieHandler;
    /** True while a Perl $SIG{__DIE__} callback is executing. */
    public boolean insideDieHandler;
    /** True when an uncaught die diagnostic was delivered before END blocks. */
    public boolean fatalDiagnosticWritten;
    /** Process status selected for an uncaught die before Perl sets $? to 255 for END blocks. */
    public int uncaughtDieExitStatus = Integer.MIN_VALUE;
    /** __WARN__ snapshot retained until an uncaught die reaches the ithread boundary. */
    public RuntimeScalar pendingThreadWarningHandler;
    ControlFlowMarker controlFlowMarker;

    final ArrayList<Object> myVarCleanupStack = new ArrayList<>();
    final java.util.Map<Object, Integer> registeredMyVarCounts = new IdentityTokenMap<>();
    Object lastRegisteredMyVarQuery;
    boolean lastRegisteredMyVarQueryResult;
    /** Optional diagnostic count of lexical cells examined by caller-frame checks. */
    boolean countCallerLexicalVisits;
    long callerLexicalVisits;

    private final IdentityHashMap<RuntimeCode, CallDepthState> callDepths = new IdentityHashMap<>();
    private RuntimeCode lastCallDepthCode;
    private CallDepthState lastCallDepthState;

    private static final int MAX_CACHED_CALL_DEPTHS = 256;
    private static final int PRUNE_CALL_DEPTHS_AT = 512;

    public CallDepthState callDepth(RuntimeCode code) {
        if (lastCallDepthCode == code) return lastCallDepthState;
        CallDepthState state = callDepths.get(code);
        if (state != null) {
            lastCallDepthCode = code;
            lastCallDepthState = state;
            return state;
        }
        if (callDepths.size() >= PRUNE_CALL_DEPTHS_AT) {
            var iterator = callDepths.entrySet().iterator();
            while (callDepths.size() > MAX_CACHED_CALL_DEPTHS && iterator.hasNext()) {
                var entry = iterator.next();
                if (entry.getValue().depth == 0) {
                    if (entry.getKey() == lastCallDepthCode) {
                        lastCallDepthCode = null;
                        lastCallDepthState = null;
                    }
                    iterator.remove();
                }
            }
        }
        state = new CallDepthState();
        callDepths.put(code, state);
        lastCallDepthCode = code;
        lastCallDepthState = state;
        return state;
    }

    public void releaseCallDepth(RuntimeCode code) {
        // Keep the reset state for hot subroutines. Removing it here caused
        // every non-recursive call to allocate a CallDepthState and a new
        // IdentityHashMap entry. Inactive entries are pruned on demand above.
    }

    public static final class CallDepthState {
        public int depth;
        public boolean warned;
    }
}
