package org.perlonjava.runtime.runtimetypes;

import org.perlonjava.backend.jvm.ByteCodeSourceMapper;
import org.perlonjava.frontend.parser.DataSection;
import org.perlonjava.runtime.CompilationRuntimeState;
import org.perlonjava.runtime.ForkOpenState;
import org.perlonjava.runtime.debugger.DebugRuntimeState;
import org.perlonjava.runtime.io.IOHandle;
import org.perlonjava.runtime.io.IORuntimeRegistryState;
import org.perlonjava.runtime.io.StandardIO;
import org.perlonjava.runtime.mro.MroRuntimeState;
import org.perlonjava.runtime.mro.InheritanceResolver;
import org.perlonjava.runtime.operators.Time;
import org.perlonjava.runtime.operators.Random;
import org.perlonjava.runtime.operators.ScalarFlipFlopOperator;
import org.perlonjava.runtime.operators.ScalarGlobOperator;
import org.perlonjava.runtime.operators.FileTestOperator;
import org.perlonjava.runtime.perlmodule.FilterRuntimeState;
import org.perlonjava.runtime.perlmodule.NetSSLeay;
import org.perlonjava.runtime.nativ.ExtendedNativeUtils;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.ArrayDeque;
import java.util.Deque;
import java.lang.ref.WeakReference;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Identity and scoped thread binding for one Perl interpreter instance.
 *
 * <p>Runtime subsystems migrate into this object in independently tested phases.
 * Bindings are explicit and scoped:
 * they do not inherit into child or executor threads, whose tasks must capture
 * and bind the intended runtime themselves.</p>
 */
public final class PerlRuntime implements AutoCloseable {
    private static final ThreadLocal<PerlRuntime> CURRENT = new ThreadLocal<>();

    /** One thread's binding, published only by that thread. */
    private record BoundRuntime(Thread thread, PerlRuntime runtime) {
    }

    /**
     * Most recently published thread binding. Runtime operations look up the
     * current runtime very frequently, and a ThreadLocal lookup is a hash
     * probe each time. A thread only ever publishes its own current binding
     * (on bind, unbind, or a cache miss), so an entry naming the calling
     * thread is always that thread's binding; other threads fall back to
     * {@link #CURRENT}.
     */
    private static volatile BoundRuntime lastBound;

    private static void publishBinding(PerlRuntime runtime) {
        lastBound = new BoundRuntime(Thread.currentThread(), runtime);
    }
    private static final ThreadLocal<BindingFrame> CURRENT_BINDING = new ThreadLocal<>();
    public final long pid = ProcessHandle.current().pid();
    String currentDirectory = System.getProperty("user.dir");
    private final ReentrantLock executionLock = new ReentrantLock();
    private final Object lifecycleMonitor = new Object();
    private final AtomicInteger activeBindings = new AtomicInteger();
    private final AtomicInteger activeSharedLocks = new AtomicInteger();
    private final AtomicInteger activeSharedWaiters = new AtomicInteger();
    private volatile boolean initialized;
    private volatile boolean closed;
    private volatile boolean resetting;
    private volatile Thread resetOwner;
    private final PerlThreadRegistry threadRegistry;
    private final long perlThreadId;
    private volatile int perlThreadContext = RuntimeContextType.SCALAR;
    private volatile long perlThreadStackSize;
    private volatile boolean perlThreadExitOnly;

    public ExecutionRuntimeState executionState = new ExecutionRuntimeState(this);
    public RuntimeRegexState regexState = new RuntimeRegexState();
    public MroRuntimeState mroState = new MroRuntimeState();
    public GlobalRuntimeState globalState = new GlobalRuntimeState();
    public RuntimeCodeRuntimeState runtimeCodeState = new RuntimeCodeRuntimeState();
    public CompilationRuntimeState compilationState = new CompilationRuntimeState();
    public ByteCodeSourceMapper.State sourceMapperState = new ByteCodeSourceMapper.State();
    public FilterRuntimeState filterState = new FilterRuntimeState();
    public Time.State timeState = new Time.State();
    public PerlSignalQueue.State signalState = new PerlSignalQueue.State();
    public Random.State randomState = new Random.State();
    public DataSection.State dataSectionState = new DataSection.State();
    public final Map<Integer, ScalarFlipFlopOperator> flipFlopState = new HashMap<>();
    public final Map<Integer, ScalarGlobOperator> scalarGlobState = new HashMap<>();
    public final Map<Integer, String> pointerPackState = new HashMap<>();
    final Map<Integer, WeakReference<RuntimeBase>> bObjectState = new HashMap<>();
    public IORuntimeRegistryState ioRegistryState = new IORuntimeRegistryState();
    public FileTestOperator.State fileTestState = new FileTestOperator.State();
    public DebugRuntimeState debugState = new DebugRuntimeState();
    public DiamondIO.State diamondIOState = new DiamondIO.State();
    public ExtendedNativeUtils.State nativeState = new ExtendedNativeUtils.State();
    public final Deque<Long> netSslErrorQueue = new ArrayDeque<>();
    public NetSSLeay.State netSslState = new NetSSLeay.State();
    public ForkOpenState.PendingForkOpen pendingForkOpen;
    public int forkOpenOccurrence;
    public RuntimeArray libOriginalInc;
    public boolean storableLastOpInNetorder;
    public final Set<String> xsShimLoadingInProgress = new HashSet<>();
    public final Set<String> runtimeOverridesInProgress = ConcurrentHashMap.newKeySet();
    private final Map<Long, WeakReference<RuntimeBase>> referenceAddresses = new ConcurrentHashMap<>();
    private final Set<RootSnapshot> retainedRootSnapshots = Collections.synchronizedSet(
            Collections.newSetFromMap(new IdentityHashMap<>()));

    RuntimeIO ioStdout;
    RuntimeIO ioStderr;
    RuntimeIO ioStdin;
    RuntimeIO ioSelectedHandle;
    RuntimeScalar ioSelectedHandleValue;
    RuntimeIO ioLastWrittenHandle;
    RuntimeIO ioLastAccessedHandle;
    String ioLastReadlineHandleName;
    final Map<IOHandle, Boolean> ioOpenHandles = new LinkedHashMap<>(RuntimeIO.MAX_OPEN_HANDLES, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<IOHandle, Boolean> eldest) {
            if (size() <= RuntimeIO.MAX_OPEN_HANDLES) {
                return false;
            }
            try {
                eldest.getKey().flush();
            } catch (Exception ignored) {
                // Eviction is best-effort; the handle remains externally owned.
            }
            return true;
        }
    };
    private final Map<String, RuntimeGlob> standardIOGlobs = new HashMap<>();
    private final Set<String> hiddenStandardIOGlobs = new HashSet<>();
    final Map<String, Boolean> stateVariableInitialized = new HashMap<>();
    LifecycleRuntimeState lifecycleState = new LifecycleRuntimeState();
    NameNormalizer.State nameNormalizerState = new NameNormalizer.State();

    public PerlRuntime() {
        this(new PerlThreadRegistry(), 0);
    }

    private PerlRuntime(PerlThreadRegistry threadRegistry, long perlThreadId) {
        this.threadRegistry = Objects.requireNonNull(threadRegistry, "threadRegistry");
        this.perlThreadId = perlThreadId;
        ioStdout = new RuntimeIO(new StandardIO(
                ForkOpenState.isReplayProcess()
                        ? java.io.OutputStream.nullOutputStream()
                        : System.out,
                true));
        ioStderr = new RuntimeIO(new StandardIO(System.err, false));
        ioStderr.autoFlush = true;
        // A no-command fork-open child replays the program up to the selected
        // open.  Its OS stdin is already the new parent-to-child pipe, but real
        // fork semantics do not expose that pipe until the fork point.  Mute it
        // during replay so pre-fork input probes cannot consume the data the
        // parent will send to the output filter.
        ioStdin = new RuntimeIO(new StandardIO(
                ForkOpenState.isReplayProcess()
                        ? java.io.InputStream.nullInputStream()
                        : System.in));
        ioSelectedHandle = ioStdout;
        ioSelectedHandleValue = new RuntimeScalar("main::STDOUT");
        ioLastWrittenHandle = ioStdout;

        installInitialStandardGlob("main::STDOUT", ioStdout);
        installInitialStandardGlob("main::stdout", ioStdout);
        installInitialStandardGlob("main::STDERR", ioStderr);
        installInitialStandardGlob("main::stderr", ioStderr);
        installInitialStandardGlob("main::STDIN", ioStdin);
        installInitialStandardGlob("main::stdin", ioStdin);
        ioStdout.globName = "main::STDOUT";
        ioStderr.globName = "main::STDERR";
        ioStdin.globName = "main::STDIN";
    }

    /** Make replay-child output visible once execution reaches its fork point. */
    public void activateForkOpenChildStdout() {
        RuntimeIO muted = ioStdout;
        RuntimeIO stdout = new RuntimeIO(new StandardIO(System.out, true));
        // A replay child has already run the pre-fork setup against its muted
        // STDOUT.  Activating the real stream must retain the filehandle-
        // scoped format state ($=, $-, and $%) established there.
        stdout.formatPageLength = muted.formatPageLength;
        stdout.formatLinesLeft = muted.formatLinesLeft;
        stdout.formatPageNumber = muted.formatPageNumber;
        RuntimeIO stdin = new RuntimeIO(new StandardIO(System.in));
        replaceStandardHandle("main::STDOUT", stdout);
        replaceStandardHandle("main::stdout", stdout);
        replaceStandardHandle("main::STDIN", stdin);
        replaceStandardHandle("main::stdin", stdin);
        if (ioSelectedHandle == muted) {
            ioSelectedHandle = stdout;
            ioSelectedHandleValue = new RuntimeScalar("main::STDOUT");
        }
        if (ioLastWrittenHandle == muted) ioLastWrittenHandle = stdout;
        GlobalVariable.getGlobalVariable("main::$").set(pid);
        GlobalVariable.getGlobalHash("main::ENV").elements.remove(ForkOpenState.REPLAY_ENV);
    }

    /** Return the runtime bound to this thread, failing clearly when absent. */
    public static PerlRuntime current() {
        PerlRuntime runtime = currentOrNull();
        if (runtime == null) {
            throw new IllegalStateException(
                    "No PerlRuntime is bound to the current thread; use PerlRuntime.bind() in a scoped block");
        }
        return runtime;
    }

    /** Return the runtime bound to this thread, or {@code null}. */
    public static PerlRuntime currentOrNull() {
        BoundRuntime bound = lastBound;
        if (bound != null && bound.thread == Thread.currentThread()) {
            return bound.runtime;
        }
        PerlRuntime runtime = CURRENT.get();
        publishBinding(runtime);
        return runtime;
    }

    /**
     * The per-referent count behind {@link #positiveOwnerSlotReferentCount} is
     * read only by diagnostics and tests, so it is maintained only when Java
     * assertions are enabled, as in the test JVMs. Production runs skip the
     * synchronized identity-map update on every retained call edge.
     */
    private static final boolean TRACK_POSITIVE_OWNER_REFERENTS =
            PerlRuntime.class.desiredAssertionStatus();

    LifecycleRuntimeState retainOwnerSlotReferent(RuntimeBase referent) {
        if (!TRACK_POSITIVE_OWNER_REFERENTS) return null;
        LifecycleRuntimeState state = lifecycleState;
        synchronized (state) {
            state.positiveOwnerReferents.merge(referent, 1, Integer::sum);
        }
        return state;
    }

    static void releaseOwnerSlotReferent(
            LifecycleRuntimeState state, RuntimeBase referent) {
        if (state == null || referent == null) return;
        synchronized (state) {
            Integer count = state.positiveOwnerReferents.get(referent);
            if (count == null) return;
            if (count <= 1) state.positiveOwnerReferents.remove(referent);
            else state.positiveOwnerReferents.put(referent, count - 1);
        }
    }

    private void retainRootSnapshot(RootSnapshot snapshot) {
        retainedRootSnapshots.add(snapshot);
    }

    private void releaseRootSnapshot(RootSnapshot snapshot) {
        executionLock.lock();
        try {
            if (snapshot.ownersReleased()) return;
            retainedRootSnapshots.remove(snapshot);
            if (closed) {
                snapshot.releaseOwnerSlots();
                return;
            }
            try (Binding ignored = bind()) {
                snapshot.releaseOwnerSlots();
            }
        } finally {
            executionLock.unlock();
        }
    }

    /** Release every external root lease before clearing or replacing this runtime. */
    private void releaseRetainedRootSnapshots() {
        List<RootSnapshot> snapshots;
        synchronized (retainedRootSnapshots) {
            snapshots = new ArrayList<>(retainedRootSnapshots);
            retainedRootSnapshots.clear();
        }
        Throwable pendingException = null;
        for (int i = snapshots.size() - 1; i >= 0; i--) {
            RootSnapshot snapshot = snapshots.get(i);
            pendingException = attemptCleanup(pendingException, snapshot::releaseOwnerSlots);
        }
        rethrowCleanupFailure(pendingException);
    }

    private static void rethrowCleanupFailure(Throwable failure) {
        if (failure == null) return;
        if (failure instanceof RuntimeException runtimeException) {
            throw runtimeException;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new RuntimeException(failure);
    }

    private static Throwable attemptCleanup(Throwable pendingException, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (Throwable failure) {
            if (pendingException == null) return failure;
            if (pendingException != failure) pendingException.addSuppressed(failure);
        }
        return pendingException;
    }

    private static Throwable closeSnapshotAfterFailure(
            RootSnapshot snapshot, Throwable pendingException) {
        try {
            snapshot.close();
        } catch (Throwable cleanupFailure) {
            pendingException = cleanupFailure;
        }
        return closeRuntimeAfterFailure(snapshot.runtime(), pendingException);
    }

    private static Throwable closeRuntimeAfterFailure(
            PerlRuntime runtime, Throwable pendingException) {
        try {
            runtime.close();
        } catch (Throwable cleanupFailure) {
            pendingException = cleanupFailure;
        }
        return pendingException;
    }

    int positiveOwnerSlotReferentCount(RuntimeBase referent) {
        LifecycleRuntimeState state = lifecycleState;
        synchronized (state) {
            return state.positiveOwnerReferents.getOrDefault(referent, 0);
        }
    }

    boolean retainsPositiveOwnerSlotReferent(RuntimeBase referent) {
        return positiveOwnerSlotReferentCount(referent) > 0;
    }

    /** Record the address exposed by Perl reference stringification for B introspection. */
    public void registerReferenceAddress(RuntimeBase value) {
        registerReferenceAddress(referenceAddress(value), value);
    }

    public static long referenceAddress(RuntimeBase value) {
        // Perl exposes the same pointer token through both reference
        // stringification and numeric reference coercion. Runtime types may
        // override hashCode() to implement that established token (notably
        // typeglobs), so the B/refaddr registry must use it as well.
        return Integer.toUnsignedLong(value.hashCode());
    }

    /** Record an inherited address token for the corresponding cloned referent. */
    public void registerReferenceAddress(long address, RuntimeBase value) {
        referenceAddresses.put(address, new WeakReference<>(value));
    }

    /** Resolve an address previously exposed in this interpreter instance. */
    public RuntimeBase resolveReferenceAddress(long address) {
        WeakReference<RuntimeBase> reference = referenceAddresses.get(address);
        RuntimeBase value = reference == null ? null : reference.get();
        if (reference != null && value == null) {
            referenceAddresses.remove(address, reference);
        }
        return value;
    }

    Map<Long, RuntimeBase> snapshotReferenceAddresses() {
        Map<Long, RuntimeBase> snapshot = new HashMap<>();
        referenceAddresses.forEach((address, reference) -> {
            RuntimeBase value = reference.get();
            if (value != null) snapshot.put(address, value);
        });
        return snapshot;
    }

    /** Bind this runtime until the returned scope is closed. */
    public Binding bind() {
        // Fast path: already bound to this runtime on this thread (re-entrant eval etc.).
        // Skip the synchronized lifecycle check — the outer bind validated the runtime is open.
        // Still push a BindingFrame so LIFO-order close() checks remain intact.
        BindingFrame existing = CURRENT_BINDING.get();
        if (existing != null && existing.runtime == this) {
            activeBindings.incrementAndGet();
            BindingFrame frame = new BindingFrame(this, existing);
            CURRENT_BINDING.set(frame);
            return new Binding(frame, Thread.currentThread(), this);
        }
        synchronized (lifecycleMonitor) {
            if (closed) {
                throw new IllegalStateException("PerlRuntime is closed");
            }
            if (resetting && resetOwner != Thread.currentThread()) {
                throw new IllegalStateException("PerlRuntime is resetting");
            }
            activeBindings.incrementAndGet();
        }
        BindingFrame frame = new BindingFrame(this, CURRENT_BINDING.get());
        CURRENT.set(this);
        CURRENT_BINDING.set(frame);
        publishBinding(this);
        return new Binding(frame, Thread.currentThread(), this);
    }

    /** Convenience form for {@code runtime.bind()}. */
    public static Binding bind(PerlRuntime runtime) {
        return Objects.requireNonNull(runtime, "runtime").bind();
    }

    /**
     * Bind the existing runtime again, or create a temporary runtime when
     * called at a public Java entry point. Closing always restores the exact
     * prior state, including absence.
     */
    public static Binding bindCurrentOrNew() {
        PerlRuntime runtime = currentOrNull();
        return (runtime != null ? runtime : new PerlRuntime()).bind();
    }

    public ExecutionRuntimeState executionState() {
        return executionState;
    }

    public RuntimeRegexState regexState() {
        return regexState;
    }

    public MroRuntimeState mroState() {
        return mroState;
    }

    public GlobalRuntimeState globalState() {
        return globalState;
    }

    public RuntimeCodeRuntimeState runtimeCodeState() {
        return runtimeCodeState;
    }

    public PerlThreadRegistry threadRegistry() {
        return threadRegistry;
    }

    public long perlThreadId() {
        return perlThreadId;
    }

    public int perlThreadContext() { return perlThreadContext; }
    public void setPerlThreadContext(int context) { perlThreadContext = context; }
    public long perlThreadStackSize() { return perlThreadStackSize; }
    public void setPerlThreadStackSize(long size) { perlThreadStackSize = size; }
    public long defaultPerlThreadStackSize() { return threadRegistry.defaultStackSize(); }
    public void setDefaultPerlThreadStackSize(long size) { threadRegistry.setDefaultStackSize(size); }
    public boolean perlThreadExitOnly() { return perlThreadExitOnly; }
    public void setPerlThreadExitOnly(boolean value) { perlThreadExitOnly = value; }
    public boolean defaultPerlThreadExitOnly() { return threadRegistry.defaultExitOnly(); }
    public void setDefaultPerlThreadExitOnly(boolean value) { threadRegistry.setDefaultExitOnly(value); }

    /** Initialize this independent interpreter's globals and runtime services. */
    public PerlRuntime initialize() {
        executionLock.lock();
        try {
            if (closed) throw new IllegalStateException("PerlRuntime is closed");
            if (initialized) return this;
            try (Binding ignored = bind()) {
                org.perlonjava.app.scriptengine.PerlLanguageProvider.resetAll();
            }
            initialized = true;
            return this;
        } finally {
            executionLock.unlock();
        }
    }

    /** Execute one operation while enforcing exclusive runtime ownership. */
    public <T> T execute(Callable<T> operation) throws Exception {
        Objects.requireNonNull(operation, "operation");
        executionLock.lock();
        try {
            if (!initialized) {
                // Public provider/JSR entry points may have initialized this
                // runtime before it was adopted by the managed lifecycle API.
                // Never reset that live package graph just to mark ownership.
                if (globalState.coreGlobalsInitialized()) {
                    initialized = true;
                } else {
                    initialize();
                }
            }
            try (Binding ignored = bind()) {
                return operation.call();
            }
        } finally {
            executionLock.unlock();
        }
    }

    /** Execute a void operation while enforcing exclusive runtime ownership. */
    public void execute(Runnable operation) {
        Objects.requireNonNull(operation, "operation");
        try {
            execute(() -> {
                operation.run();
                return null;
            });
        } catch (RuntimeException | Error error) {
            throw error;
        } catch (Exception impossible) {
            throw new IllegalStateException("Runnable execution failed", impossible);
        }
    }

    public boolean isInitialized() {
        return initialized;
    }

    public boolean isClosed() {
        return closed;
    }

    /**
     * Return this runtime to fresh-initialized state without changing its Java identity.
     * Reset is rejected rather than delayed whenever observable work is still active.
     * A failure after the transition starts permanently poisons the runtime.
     */
    public PerlRuntime reset() {
        if (!executionLock.tryLock()) {
            throw new IllegalStateException("PerlRuntime reset requires exclusive execution ownership");
        }
        try {
            synchronized (lifecycleMonitor) {
                if (closed) throw new IllegalStateException("PerlRuntime is closed");
                if (resetting) throw new IllegalStateException("PerlRuntime is already resetting");
                if (activeBindings.get() != 0) {
                    throw new IllegalStateException("PerlRuntime reset requires all bindings to be closed");
                }
                if (executionState.hasSuspendedContinuations()) {
                    throw new IllegalStateException(
                            "PerlRuntime reset requires suspended async frames to finish");
                }
                if (threadRegistry.size() != 0) {
                    throw new IllegalStateException("PerlRuntime reset requires all child threads to finish");
                }
                if (activeSharedLocks.get() != 0 || activeSharedWaiters.get() != 0) {
                    throw new IllegalStateException(
                            "PerlRuntime reset requires shared locks and waiters to be quiescent");
                }
                if (org.perlonjava.app.scriptengine.PerlLanguageProvider.COMPILE_LOCK.isLocked()) {
                    throw new IllegalStateException("PerlRuntime reset requires compilation to be quiescent");
                }
                resetting = true;
                resetOwner = Thread.currentThread();
            }

            try {
                try (Binding ignored = bind()) {
                    releaseResettableResources();
                    releaseRetainedRootSnapshots();
                }
                replaceRuntimeState();
                initialized = false;
                initialize();
                threadRegistry.clearTerminalStateForReset();
                return this;
            } catch (Throwable failure) {
                closed = true;
                if (failure instanceof RuntimeException runtime) throw runtime;
                if (failure instanceof Error error) throw error;
                throw new IllegalStateException("PerlRuntime reset failed", failure);
            } finally {
                synchronized (lifecycleMonitor) {
                    resetting = false;
                    resetOwner = null;
                }
            }
        } finally {
            executionLock.unlock();
        }
    }

    /**
     * Clone this interpreter's package graph for a new ithread. Execution,
     * lifecycle, alarm, signal, native and I/O state starts fresh in the child.
     */
    public PerlRuntime snapshotClone() {
        return snapshotCloneInternal(new PerlThreadRegistry(), 0, java.util.List.of()).runtime();
    }

    /** Snapshot this runtime and clone additional non-global roots through the same graph map. */
    public RootSnapshot snapshotCloneWithRoots(java.util.List<? extends RuntimeBase> roots) {
        Objects.requireNonNull(roots, "roots");
        return snapshotCloneInternal(new PerlThreadRegistry(), 0, roots);
    }

    /** A runtime snapshot and the explicit temporary owner slots for its external roots. */
    public static final class RootSnapshot implements AutoCloseable {
        private final PerlRuntime runtime;
        private final List<RuntimeBase> roots;
        private final List<PerlOwnerSlot> ownerSlots;
        private final java.util.function.Consumer<PerlOwnerSlot> ownerSlotReleaser;
        private final java.util.concurrent.atomic.AtomicBoolean ownersReleased =
                new java.util.concurrent.atomic.AtomicBoolean();

        RootSnapshot(
                PerlRuntime runtime, List<RuntimeBase> roots, List<PerlOwnerSlot> ownerSlots) {
            this(runtime, roots, ownerSlots, PerlOwnerSlot::release);
        }

        RootSnapshot(
                PerlRuntime runtime, List<RuntimeBase> roots, List<PerlOwnerSlot> ownerSlots,
                java.util.function.Consumer<PerlOwnerSlot> ownerSlotReleaser) {
            this.runtime = Objects.requireNonNull(runtime, "runtime");
            this.roots = Collections.unmodifiableList(new ArrayList<>(roots));
            this.ownerSlots = List.copyOf(ownerSlots);
            this.ownerSlotReleaser = Objects.requireNonNull(
                    ownerSlotReleaser, "ownerSlotReleaser");
            runtime.retainRootSnapshot(this);
        }

        public PerlRuntime runtime() { return runtime; }
        public List<RuntimeBase> roots() { return roots; }

        private boolean ownersReleased() { return ownersReleased.get(); }

        private void releaseOwnerSlots() {
            if (!ownersReleased.compareAndSet(false, true)) return;
            Throwable pendingException = null;
            // A cloned scalar root is followed by a lease on its referent.
            // Release in acquisition order so the scalar's root edge retires
            // before its referent lease can trigger final lifecycle work.
            for (int i = 0; i < ownerSlots.size(); i++) {
                PerlOwnerSlot owner = ownerSlots.get(i);
                pendingException = attemptCleanup(
                        pendingException, () -> ownerSlotReleaser.accept(owner));
            }
            rethrowCleanupFailure(pendingException);
        }

        /** Release this snapshot's external root identities before the runtime closes. */
        @Override
        public void close() {
            runtime.releaseRootSnapshot(this);
        }
    }

    RootSnapshot snapshotCloneForThread(
            PerlThreadRegistry registry, long threadId,
            java.util.List<? extends RuntimeBase> roots) {
        return snapshotCloneInternal(registry, threadId, roots);
    }

    private RootSnapshot snapshotCloneInternal(
            PerlThreadRegistry registry, long threadId,
            java.util.List<? extends RuntimeBase> roots) {
        executionLock.lock();
        try {
            if (closed) throw new IllegalStateException("PerlRuntime is closed");
            if (!initialized) {
                if (globalState.coreGlobalsInitialized()) {
                    initialized = true;
                } else {
                    initialize();
                }
            }

            java.util.List<CloneSkipHook> cloneSkipHooks;
            // Lazy compilation mutates package and compiler metadata. A cloned
            // CV may materialize its source definition from a descendant thread,
            // so the source execution lock cannot protect this transaction: the
            // source may be blocked in join while still owning that lock. Use the
            // process-wide reentrant compiler lock shared by every compilation
            // path. Capture CLONE_SKIP callbacks here, but invoke that user code
            // only after releasing the compiler lock.
            org.perlonjava.app.scriptengine.PerlLanguageProvider.COMPILE_LOCK.lock();
            try {
                try (Binding ignored = bind()) {
                    materializeLazyCodeDefinitions();
                    cloneSkipHooks = captureCloneSkipHooks();
                }
            } finally {
                org.perlonjava.app.scriptengine.PerlLanguageProvider.COMPILE_LOCK.unlock();
            }

            Set<String> skipped;
            try (Binding ignored = bind()) {
                skipped = invokeCloneSkipHooks(cloneSkipHooks);
            }

            RootSnapshot snapshot;
            org.perlonjava.app.scriptengine.PerlLanguageProvider.COMPILE_LOCK.lock();
            try {
                PerlRuntime child = new PerlRuntime(registry, threadId);
                try {
                    nameNormalizerState.snapshotInto(child.nameNormalizerState);
                    RuntimeGraphCloner cloner = new RuntimeGraphCloner(this, child, skipped);
                    try (Binding ignored = bind()) {
                        globalState.snapshotInto(child.globalState, cloner);
                        cloner.cloneCompilationHints(compilationState, child.compilationState);
                        cloner.cloneCompilationWarnings(compilationState, child.compilationState);
                        runtimeCodeState.snapshotCompiledMetadataInto(child.runtimeCodeState);
                        sourceMapperState.snapshotInto(child.sourceMapperState);
                        regexState.snapshotInto(child.regexState);
                    }
                    try (Binding ignored = child.bind()) {
                        child.globalState.rebuildPackageScalarOwnerSlots();
                        child.globalState.rebuildPackageAggregateOwnerSlots();
                        child.globalState.rebuildPackageIoGlobOwnerSlots();
                    }
                    RuntimeGraphCloner.SnapshotRoots clonedRoots =
                            cloner.cloneSnapshotRoots(roots);
                    snapshot = new RootSnapshot(
                            child, clonedRoots.roots(), clonedRoots.ownerSlots());
                    try {
                        cloner.finishSnapshot();
                    } catch (RuntimeException | Error failure) {
                        rethrowCleanupFailure(closeSnapshotAfterFailure(snapshot, failure));
                        throw failure;
                    }
                    child.currentDirectory = currentDirectory;
                    child.initialized = true;
                } catch (RuntimeException | Error failure) {
                    rethrowCleanupFailure(closeRuntimeAfterFailure(child, failure));
                    throw failure;
                }
            } finally {
                org.perlonjava.app.scriptengine.PerlLanguageProvider.COMPILE_LOCK.unlock();
            }

            try (Binding ignored = snapshot.runtime().bind()) {
                snapshot.runtime().runCloneHooks();
            } catch (RuntimeException | Error failure) {
                rethrowCleanupFailure(closeSnapshotAfterFailure(snapshot, failure));
                throw failure;
            }
            return snapshot;
        } finally {
            executionLock.unlock();
        }
    }

    private record CloneSkipHook(String packageName, RuntimeScalar hook) {}

    /** Capture effective CLONE_SKIP callbacks while compiler metadata is stable. */
    private java.util.List<CloneSkipHook> captureCloneSkipHooks() {
        java.util.List<CloneSkipHook> hooks = new java.util.ArrayList<>();
        // Perl calls the effective CLONE_SKIP method once for each class that
        // has live blessed values in the snapshot. Walking every defined hook
        // invoked callbacks long before any object of that class existed; only
        // checking direct package hooks missed inherited CLONE_SKIP on A2/B2.
        Set<String> liveClasses = new TreeSet<>(nameNormalizerState.blessStrCache.values());
        liveClasses.remove("");
        liveClasses.remove("__ANON__");
        for (String packageName : liveClasses) {
            RuntimeScalar hook = InheritanceResolver.findMethodInHierarchy(
                    "CLONE_SKIP", packageName, null, 0, false);
            if (hook == null || !(hook.value instanceof RuntimeCode code) || !code.defined()) continue;
            hooks.add(new CloneSkipHook(packageName, hook));
        }
        return java.util.List.copyOf(hooks);
    }

    /** Invoke captured user callbacks without retaining the global compiler lock. */
    private Set<String> invokeCloneSkipHooks(java.util.List<CloneSkipHook> hooks) {
        Set<String> skipped = new HashSet<>();
        for (CloneSkipHook candidate : hooks) {
            String packageName = candidate.packageName();
            RuntimeArray args = new RuntimeArray(new RuntimeScalar(packageName));
            if (RuntimeCode.apply(candidate.hook(), args, RuntimeContextType.SCALAR)
                    .scalar().getBoolean()) {
                skipped.add(packageName);
            }
        }
        return skipped;
    }

    private void materializeLazyCodeDefinitions() {
        for (Map.Entry<String, RuntimeScalar> entry
                : new java.util.ArrayList<>(globalState.codeRefs().entrySet())) {
            String fqn = entry.getKey();
            boolean cloneHook = fqn.endsWith("::CLONE") || fqn.endsWith("::CLONE_SKIP");
            RuntimeScalar hook = entry.getValue();
            if (hook == null || !(hook.value instanceof RuntimeCode code)) continue;
            // A lazy named sub that closes over lexicals must be materialized
            // while the parent capture cells are authoritative. Non-capturing
            // subs stay lazy, avoiding the large test.pl eager-compilation
            // regression that originally motivated this narrow preflight.
            boolean capturesLexicals = code.closedOverVariables != null
                    && !code.closedOverVariables.isEmpty();
            if (!cloneHook && !fqn.startsWith("threads::") && !capturesLexicals) continue;
            if (code.compilerSupplier != null) {
                try {
                    code.compilerSupplier.get();
                } catch (PerlCompilerException expectedAtUseSite) {
                    // Snapshot preflight must not turn an expected-invalid lazy
                    // helper into a require-time failure. The definition stays
                    // lazy and reports its compile error when user code invokes
                    // it. CLONE hooks are part of snapshot itself and must fail.
                    if (cloneHook) throw expectedAtUseSite;
                }
            }
        }
    }

    private void runCloneHooks() {
        for (String fqn : new TreeSet<>(globalState.codeRefs().keySet())) {
            if (!fqn.endsWith("::CLONE") || fqn.endsWith("::CLONE_SKIP")) continue;
            RuntimeScalar hook = globalState.codeRefs().get(fqn);
            if (hook == null || !(hook.value instanceof RuntimeCode code) || !code.defined()) continue;
            String packageName = fqn.substring(0, fqn.length() - "::CLONE".length());
            RuntimeCode.apply(hook, new RuntimeArray(new RuntimeScalar(packageName)),
                    RuntimeContextType.VOID);
        }
    }

    /** Release runtime-owned I/O, alarms, signals, and lifecycle registries. */
    @Override
    public void close() {
        executionLock.lock();
        try {
            if (closed) return;
            Throwable pendingException = null;
            try {
                try (Binding ignored = bind()) {
                    pendingException = attemptCleanup(
                            pendingException, Time::cancelCurrentAlarm);
                    pendingException = attemptCleanup(
                            pendingException, PerlSignalQueue::clearSignals);
                    pendingException = attemptCleanup(
                            pendingException, RuntimeIO::closeAllHandles);
                    pendingException = attemptCleanup(pendingException, NetSSLeay::resetState);
                    pendingException = attemptCleanup(
                            pendingException, this::releaseRetainedRootSnapshots);
                    pendingException = attemptCleanup(
                            pendingException, MortalList::clearCurrentRuntimeState);
                    pendingException = attemptCleanup(
                            pendingException, stateVariableInitialized::clear);
                    pendingException = attemptCleanup(pendingException, ioRegistryState::clear);
                    pendingException = attemptCleanup(pendingException, nativeState::clear);
                    pendingException = attemptCleanup(pendingException, flipFlopState::clear);
                    pendingException = attemptCleanup(pendingException, scalarGlobState::clear);
                    pendingException = attemptCleanup(pendingException, pointerPackState::clear);
                    pendingException = attemptCleanup(pendingException, referenceAddresses::clear);
                }
            } catch (Throwable bindingFailure) {
                pendingException = bindingFailure;
            } finally {
                closed = true;
            }
            rethrowCleanupFailure(pendingException);
        } finally {
            executionLock.unlock();
        }
    }

    private void releaseResettableResources() {
        MortalList.flush();
        MortalList.flushDeferredCapturesBeforeEnd();
        Throwable endFailure;
        try {
            endFailure = SpecialBlock.runEndBlocks(false);
        } finally {
            MortalList.flushDeferredCaptures();
            org.perlonjava.runtime.regex.RuntimeRegex.emitCurrentRuntimeDebugFreeTraces();
        }
        GlobalDestruction.runGlobalDestruction();
        Time.cancelCurrentAlarm();
        PerlSignalQueue.clearSignals();
        RuntimeIO.closeAllHandles();
        NetSSLeay.resetState();
        MortalList.clearCurrentRuntimeState();
        if (endFailure instanceof RuntimeException runtimeException) {
            throw runtimeException;
        }
        if (endFailure instanceof Error error) {
            throw error;
        }
        if (endFailure != null) {
            throw new RuntimeException(endFailure);
        }
    }

    private void replaceRuntimeState() {
        executionState = new ExecutionRuntimeState(this);
        regexState = new RuntimeRegexState();
        mroState = new MroRuntimeState();
        globalState = new GlobalRuntimeState();
        runtimeCodeState = new RuntimeCodeRuntimeState();
        compilationState = new CompilationRuntimeState();
        sourceMapperState = new ByteCodeSourceMapper.State();
        filterState = new FilterRuntimeState();
        timeState = new Time.State();
        signalState = new PerlSignalQueue.State();
        randomState = new Random.State();
        dataSectionState = new DataSection.State();
        ioRegistryState = new IORuntimeRegistryState();
        fileTestState = new FileTestOperator.State();
        debugState = new DebugRuntimeState();
        diamondIOState = new DiamondIO.State();
        nativeState = new ExtendedNativeUtils.State();
        lifecycleState = new LifecycleRuntimeState();
        nameNormalizerState = new NameNormalizer.State();

        flipFlopState.clear();
        scalarGlobState.clear();
        pointerPackState.clear();
        bObjectState.clear();
        netSslErrorQueue.clear();
        netSslState = new NetSSLeay.State();
        xsShimLoadingInProgress.clear();
        runtimeOverridesInProgress.clear();
        referenceAddresses.clear();
        stateVariableInitialized.clear();
        pendingForkOpen = null;
        libOriginalInc = null;
        storableLastOpInNetorder = false;
        currentDirectory = System.getProperty("user.dir");
        perlThreadContext = RuntimeContextType.SCALAR;
        perlThreadStackSize = 0;
        perlThreadExitOnly = false;
        resetStandardIOState();
    }

    private void resetStandardIOState() {
        ioOpenHandles.clear();
        standardIOGlobs.clear();
        hiddenStandardIOGlobs.clear();
        ioStdout = new RuntimeIO(new StandardIO(System.out, true));
        ioStderr = new RuntimeIO(new StandardIO(System.err, false));
        ioStderr.autoFlush = true;
        ioStdin = new RuntimeIO(new StandardIO(System.in));
        ioSelectedHandle = ioStdout;
        ioSelectedHandleValue = new RuntimeScalar("main::STDOUT");
        ioLastWrittenHandle = ioStdout;
        ioLastAccessedHandle = null;
        ioLastReadlineHandleName = null;
        installInitialStandardGlob("main::STDOUT", ioStdout);
        installInitialStandardGlob("main::stdout", ioStdout);
        installInitialStandardGlob("main::STDERR", ioStderr);
        installInitialStandardGlob("main::stderr", ioStderr);
        installInitialStandardGlob("main::STDIN", ioStdin);
        installInitialStandardGlob("main::stdin", ioStdin);
        ioStdout.globName = "main::STDOUT";
        ioStderr.globName = "main::STDERR";
        ioStdin.globName = "main::STDIN";
    }

    private void releaseBinding() {
        activeBindings.decrementAndGet();
    }

    void sharedLockAcquired() { activeSharedLocks.incrementAndGet(); }
    void sharedLockReleased() { activeSharedLocks.decrementAndGet(); }
    boolean hasSharedLock() { return activeSharedLocks.get() > 0; }
    void sharedWaiterEntered() { activeSharedWaiters.incrementAndGet(); }
    void sharedWaiterExited() { activeSharedWaiters.decrementAndGet(); }

    RuntimeGlob standardIOGlob(String name) {
        return standardIOGlobs.get(name);
    }

    Set<String> standardIOGlobNames() {
        return standardIOGlobs.keySet();
    }

    boolean isStandardIOGlobVisible(String name) {
        return standardIOGlobs.containsKey(name) && !hiddenStandardIOGlobs.contains(name);
    }

    void hideStandardIOGlob(String name) {
        if (standardIOGlobs.containsKey(name)) {
            hiddenStandardIOGlobs.add(name);
        }
    }

    void showStandardIOGlob(String name) {
        hiddenStandardIOGlobs.remove(name);
    }

    void hideStandardIOGlobsWithPrefix(String prefix) {
        for (String name : standardIOGlobs.keySet()) {
            if (name.startsWith(prefix)) {
                hiddenStandardIOGlobs.add(name);
            }
        }
    }

    void resetStandardIOGlobVisibility() {
        hiddenStandardIOGlobs.clear();
    }

    void replaceStandardIOGlob(String name, RuntimeGlob glob) {
        standardIOGlobs.put(name, glob);
        if (glob != null && glob.IO != null && glob.IO.value instanceof RuntimeIO io) {
            replaceStandardHandle(name, io);
        }
    }

    void replaceStandardHandle(String name, RuntimeIO io) {
        switch (name) {
        case "main::STDOUT" -> {
            ioStdout = io;
            updateStandardGlobHandle(name, io);
            io.globName = name;
        }
        case "main::STDERR" -> {
            ioStderr = io;
            updateStandardGlobHandle(name, io);
            io.globName = name;
        }
        case "main::STDIN" -> {
            ioStdin = io;
            updateStandardGlobHandle(name, io);
            io.globName = name;
        }
        // Lowercase standard names are aliases.  They must not overwrite the
        // canonical name carried by the shared RuntimeIO: format defaults
        // derive $~ from that name, so a replay child would otherwise look up
        // a nonexistent `stdout` format instead of `STDOUT`.
        case "main::stdout", "main::stderr", "main::stdin" ->
            updateStandardGlobHandle(name, io);
        default -> throw new IllegalArgumentException("Not a standard I/O glob: " + name);
        }
    }

    private void installInitialStandardGlob(String name, RuntimeIO io) {
        RuntimeGlob glob = new RuntimeGlob(name);
        glob.replaceIOScalar(new RuntimeScalar(io));
        standardIOGlobs.put(name, glob);
    }

    private void updateStandardGlobHandle(String name, RuntimeIO io) {
        RuntimeGlob glob = standardIOGlobs.get(name);
        if (glob != null) {
            glob.replaceIOScalar(new RuntimeScalar(io));
        }
    }

    private record BindingFrame(PerlRuntime runtime, BindingFrame previous) {
    }

    /** Owns exactly one binding frame and restores the prior frame on close. */
    public static final class Binding implements AutoCloseable {
        private final BindingFrame frame;
        private final Thread owner;
        private final PerlRuntime runtime;
        private boolean closed;

        private Binding(BindingFrame frame, Thread owner, PerlRuntime runtime) {
            this.frame = frame;
            this.owner = owner;
            this.runtime = runtime;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (Thread.currentThread() != owner) {
                throw new IllegalStateException("PerlRuntime binding must be closed by its owning thread");
            }
            if (CURRENT_BINDING.get() != frame) {
                throw new IllegalStateException("PerlRuntime bindings must be closed in LIFO order");
            }
            if (frame.previous == null) {
                CURRENT.remove();
                CURRENT_BINDING.remove();
                publishBinding(null);
            } else {
                CURRENT.set(frame.previous.runtime);
                CURRENT_BINDING.set(frame.previous);
                publishBinding(frame.previous.runtime);
            }
            runtime.releaseBinding();
        }
    }
}
