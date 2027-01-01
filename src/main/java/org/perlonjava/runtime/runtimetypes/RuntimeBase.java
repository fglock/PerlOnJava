package org.perlonjava.runtime.runtimetypes;

import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Objects;

import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarUndef;

/**
 * The RuntimeBase class serves as an abstract base class for scalar, hash,
 * and array variables in the runtime environment. It provides common functionality
 * and interfaces for these entities.
 */
public abstract class RuntimeBase implements DynamicState, Iterable<RuntimeScalar> {
    /**
     * Whether the selective owner count is authoritative for this referent.
     * This state is separate from the numeric count: untracked and weak-tracked
     * referents still expose an ordinary nonnegative {@link #refCount}.
     */
    public enum RefCountTrackingState {
        UNTRACKED,
        TRACKED,
        WEAKLY_TRACKED
    }

    private volatile RefCountTrackingState refCountTrackingState =
            RefCountTrackingState.UNTRACKED;

    public RefCountTrackingState refCountTrackingState() {
        return refCountTrackingState;
    }

    public boolean isRefCountTracked() {
        return refCountTrackingState == RefCountTrackingState.TRACKED;
    }

    public boolean isRefCountUntracked() {
        return refCountTrackingState == RefCountTrackingState.UNTRACKED;
    }

    public boolean isWeaklyRefCountTracked() {
        return refCountTrackingState == RefCountTrackingState.WEAKLY_TRACKED;
    }

    /** Start selective counting after the caller has reconciled prior owners. */
    public void startRefCountTracking() {
        refCount = 0;
        refCountTrackingState = RefCountTrackingState.TRACKED;
    }

    /** Activate a blessed aggregate when a newly stored edge becomes observable. */
    void activateBlessedAggregateTrackingFor(
            java.util.Collection<RuntimeScalar> incomingValues) {
        if (blessId == 0 || !isRefCountUntracked()
                || (!(this instanceof RuntimeHash) && !(this instanceof RuntimeArray))
                || GlobalVariable.isPackageRootedAggregate(this)
                || GlobalVariable.hasDirectPackageRootReference(this)) return;

        String className = NameNormalizer.getBlessStr(blessId);
        boolean needed = className != null
                && DestroyDispatch.classHasDestroy(blessId, className);
        if (!needed && incomingValues != null) {
            for (RuntimeScalar value : incomingValues) {
                if (hasObservableReference(value)) {
                    needed = true;
                    break;
                }
            }
        }
        if (!needed) return;

        if (this instanceof RuntimeHash hash) {
            for (RuntimeScalar value : hash.elements.values()) {
                RuntimeScalar.incrementRefCountForContainerStore(
                        value, PerlOwnerSlot.Kind.HASH_ELEMENT);
            }
        } else if (this instanceof RuntimeArray array) {
            for (RuntimeScalar value : array.elements) {
                RuntimeScalar.incrementRefCountForContainerStore(
                        value, PerlOwnerSlot.Kind.ARRAY_ELEMENT);
            }
        }
        startRefCountTracking();
        promoteUntrackedScalarOwners();
        DestroyDispatch.registerIfDestroyable(this, blessId);
        MortalList.setActive(true);
    }

    private static boolean hasObservableReference(RuntimeScalar value) {
        if (value == null || !RuntimeScalarType.isReference(value)
                || !(value.value instanceof RuntimeBase child)) return false;
        if (child.isRefCountTracked() || child.isWeaklyRefCountTracked()
                || WeakRefRegistry.hasWeakRefsTo(child)
                || child instanceof RuntimeIO || child instanceof RuntimeGlob
                || child instanceof RuntimeCode
                || child instanceof org.perlonjava.runtime.regex.RuntimeRegex) return true;
        String childClass = child.blessId == 0
                ? null : NameNormalizer.getBlessStr(child.blessId);
        return childClass != null
                && DestroyDispatch.classHasDestroy(child.blessId, childClass);
    }

    /** Leave the selective bridge after its owner identities have been rebuilt. */
    public void markRefCountUntracked() {
        refCount = 0;
        refCountTrackingState = RefCountTrackingState.UNTRACKED;
    }

    /** Defer weak cleanup while some real strong slots remain outside the count. */
    public void markRefCountWeaklyTracked() {
        refCount = 0;
        refCountTrackingState = RefCountTrackingState.WEAKLY_TRACKED;
    }

    /** Set a known count and activate the selective count bridge. */
    public void setTrackedRefCount(int count) {
        if (count < 0) {
            throw new IllegalArgumentException("Perl refcount cannot be negative");
        }
        refCount = count;
        refCountTrackingState = RefCountTrackingState.TRACKED;
    }

    /** Restore a count and its tracking mode together after temporary mutation. */
    public void restoreRefCountState(int count, RefCountTrackingState state) {
        if (count < 0) {
            throw new IllegalArgumentException("Perl refcount cannot be negative");
        }
        Objects.requireNonNull(state, "state");
        if (state != RefCountTrackingState.TRACKED && count != 0) {
            throw new IllegalArgumentException(
                    "untracked referents cannot have a selective owner count");
        }
        refCount = count;
        refCountTrackingState = state;
    }

    /** Lifecycle is independent of the selective-count compatibility bridge. */
    public enum PerlLifecycleState {
        LIVE,
        DESTROYING,
        RESURRECTED,
        DESTROYED
    }

    private volatile PerlLifecycleState perlLifecycleState = PerlLifecycleState.LIVE;

    public PerlLifecycleState perlLifecycleState() {
        return perlLifecycleState;
    }

    public boolean isPerlDestroyed() {
        return perlLifecycleState == PerlLifecycleState.DESTROYED;
    }

    void beginPerlDestruction() {
        perlLifecycleState = PerlLifecycleState.DESTROYING;
    }

    void markPerlResurrected() {
        perlLifecycleState = PerlLifecycleState.RESURRECTED;
    }

    void markPerlDestroyed() {
        // A destroyed referent has no live Perl owner slots. Keep the public
        // count in its ordinary nonnegative domain; lifecycle is represented
        // only by perlLifecycleState.
        refCount = 0;
        perlLifecycleState = PerlLifecycleState.DESTROYED;
    }

    void restorePerlLifecycleState(PerlLifecycleState state) {
        perlLifecycleState = Objects.requireNonNull(state, "state");
    }

    /** Storage identity retained across ithread graph clones. */
    public volatile boolean threadShared;
    /**
     * Synchronization identity for {@code threads::shared}. Plain shared
     * containers are retained by identity, while tied variables are cloned as
     * runtime-local callback views and keep this token in common.
     */
    public volatile Object threadSharedIdentity;
    /** Canonical class name published with shared aggregate storage. */
    public volatile String threadSharedBlessName;
    /**
     * Cross-runtime lifetime shared by a canonical threads::shared aggregate
     * and the runtime-local proxy views fetched from aggregate slots.
     */
    public volatile SharedLifecycle threadSharedLifecycle;
    /** True only for a fetch-time proxy wrapper, never for canonical storage. */
    public boolean threadSharedFetchedView;
    /** True for one aggregate view cloned into another ithread runtime. */
    public boolean threadSharedRuntimeView;
    /** True after this wrapper has registered one live view with the lifecycle. */
    private boolean threadSharedViewRegistered;

    public static final class SharedLifecycle {
        final java.util.concurrent.atomic.AtomicInteger liveViews =
                new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicBoolean destroyPending =
                new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicBoolean destroyFired =
                new java.util.concurrent.atomic.AtomicBoolean();
        volatile boolean active;
        volatile String publishedBlessName;
    }

    enum SharedDestroyDisposition {
        CONTINUE,
        DEFER,
        CLEAR_LOCAL_VIEW
    }

    /**
     * Refresh an unchanged local shared view after another runtime explicitly
     * publishes a class through shared scalar/aggregate storage. A view that
     * has been reblessed locally keeps that local override until it is stored.
     */
    public void synchronizePublishedSharedBlessing() {
        SharedLifecycle lifecycle = threadSharedLifecycle;
        if (!threadShared || lifecycle == null) return;
        String published = lifecycle.publishedBlessName;

        // Canonical shared storage is one Java object across ithreads, while
        // bless IDs belong to a particular PerlRuntime. Re-intern the shared
        // class name in the runtime that is currently observing the value.
        if (!threadSharedFetchedView && !threadSharedRuntimeView) {
            threadSharedBlessName = published;
            int previousBlessId = blessId;
            blessId = published == null ? 0 : NameNormalizer.getBlessId(published);
            if (previousBlessId != blessId) refreshBlessedOwnerValueMembership();
            return;
        }

        // A runtime-local proxy can be privately reblessed. Refresh only a
        // view whose local class still matches its last published class.
        String localClass = blessId == 0 ? null : NameNormalizer.getBlessStr(blessId);
        if (!Objects.equals(localClass, threadSharedBlessName)) return;
        threadSharedBlessName = published;
        int previousBlessId = blessId;
        blessId = published == null ? 0 : NameNormalizer.getBlessId(published);
        if (previousBlessId != blessId) refreshBlessedOwnerValueMembership();
    }

    /** True while shared canonical storage has not published an initial class. */
    public boolean sharedBlessingUnpublished() {
        return threadShared && threadSharedLifecycle != null
                && threadSharedLifecycle.publishedBlessName == null;
    }

    void registerSharedFetchedView() {
        SharedLifecycle lifecycle = threadSharedLifecycle;
        if ((!threadSharedFetchedView && !threadSharedRuntimeView)
                || lifecycle == null || threadSharedViewRegistered) return;
        synchronized (this) {
            if (!threadSharedViewRegistered) {
                lifecycle.active = true;
                lifecycle.liveViews.incrementAndGet();
                threadSharedViewRegistered = true;
            }
        }
    }

    /** Decide whether this release owns canonical destruction or only a local view. */
    SharedDestroyDisposition sharedDestroyDisposition() {
        SharedLifecycle lifecycle = threadSharedLifecycle;
        if (!threadShared || lifecycle == null || !lifecycle.active) {
            return SharedDestroyDisposition.CONTINUE;
        }

        if (threadSharedFetchedView || threadSharedRuntimeView) {
            int remaining = lifecycle.liveViews.get();
            synchronized (this) {
                if (threadSharedViewRegistered) {
                    threadSharedViewRegistered = false;
                    remaining = lifecycle.liveViews.decrementAndGet();
                }
            }
            if (remaining == 0 && lifecycle.destroyPending.get()
                    && lifecycle.destroyFired.compareAndSet(false, true)) {
                return SharedDestroyDisposition.CONTINUE;
            }
            // A fetch proxy has a Perl-local identity even though its storage
            // is shared. Retire only its local weak observers; the canonical
            // object's DESTROY and element cleanup still belong to the
            // shared lifecycle. Runtime views retain the existing deferred
            // destruction behavior until their lifecycle is separated too.
            return threadSharedFetchedView
                    ? SharedDestroyDisposition.CLEAR_LOCAL_VIEW
                    : SharedDestroyDisposition.DEFER;
        }

        lifecycle.destroyPending.set(true);
        if (lifecycle.liveViews.get() > 0) return SharedDestroyDisposition.DEFER;
        return lifecycle.destroyFired.compareAndSet(false, true)
                ? SharedDestroyDisposition.CONTINUE
                : SharedDestroyDisposition.DEFER;
    }
    // Lazily assigned address token. System.identityHashCode is only 31 bits
    // and collides for large live object graphs, which makes two distinct
    // referents report the same address (Data::Dumper then dumps one as an
    // alias of the other). Tokens are a bijective scramble of a counter modulo
    // 2^31, so they are unique for the first 2^31 referenced objects and stay
    // non-negative like the identity hashes they replace.
    private static final java.util.concurrent.atomic.AtomicInteger ADDRESS_TOKEN_COUNTER =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicIntegerFieldUpdater<RuntimeBase> ADDRESS_TOKEN =
            java.util.concurrent.atomic.AtomicIntegerFieldUpdater.newUpdater(RuntimeBase.class, "addressToken");
    private volatile int addressToken;

    @Override
    public int hashCode() {
        return identityToken();
    }

    /**
     * Counter-assigned identity token, also used as this object's hash by
     * identity indexes. Unlike {@link #hashCode()}, subclasses never override
     * it.
     */
    final int identityToken() {
        int token = addressToken;
        if (token == 0) {
            int fresh;
            do {
                // Odd multiplier: counters nonzero modulo 2^31 map to distinct
                // nonzero tokens.
                fresh = (ADDRESS_TOKEN_COUNTER.incrementAndGet() * 0x9E3779B1) & 0x7FFFFFFF;
            } while (fresh == 0);
            token = ADDRESS_TOKEN.compareAndSet(this, 0, fresh) ? fresh : addressToken;
        }
        return token;
    }

    /** Whether {@link #identityToken()} has assigned this object's token. */
    final boolean hasIdentityToken() {
        return addressToken != 0;
    }

    // Index to the class that this reference belongs
    public int blessId;

    // Selective legacy count bridge used while owner producers are migrated.
    // Destruction and tracking mode are represented independently.
    public int refCount = 0;

    // ─────────────────────────────────────────────────────────────────────
    // Phase D-W6.10: targeted refCount transition tracing.
    // Activate at bless time for classes matching `classNeedsWalkerGate`
    // when env-flag PJ_REFCOUNT_TRACE is set. Writes a stderr line for
    // every increment/decrement, including a stack snippet, so we can
    // pinpoint which path causes the metaclass refCount underflow on
    // Class::MOP bootstrap (see dev/modules/moose_support.md D-W6.7).
    // ─────────────────────────────────────────────────────────────────────
    public boolean refCountTrace = false;

    // Temporary aliases installed by foreach loop variables such as $_.
    // They are visible to B::SV::REFCNT but are not persistent container owners.
    public int foreachAliasCount = 0;

    /**
     * D-W6.18: marks objects whose lifetime is "module-global metadata":
     * stored as the value of a package-global hash element (`$Foo::META{x}
     * = $meta`). Such objects' selective refCount may transient-zero
     * during the program run (mid-statement decrements before paired
     * increments fire), but they should NOT be destroyed because their
     * "real" lifetime is the duration of the package's existence.
     * <p>
     * Set in {@code RuntimeScalar.setLargeRefCounted} when the
     * destination scalar is detected to be an element of a hash that
     * appears in {@code GlobalVariable.globalHashes}. Once set, never
     * cleared (the object remains a module-global anchor for the
     * program's lifetime).
     * <p>
     * Replaces the class-name heuristic in
     * {@code DestroyDispatch.classNeedsWalkerGate}: instead of
     * approximating "module-global metadata" by hard-coded class names
     * (Class::MOP, Moose, Moo), we capture the underlying property
     * directly at store time.
     */
    public boolean storedInPackageGlobal = false;

    /** Marks a counted referent kept alive only until its uncounted owner slots leave. */
    boolean deferredFinalReleaseForUncountedOwners = false;

    /**
     * Number of live hash-element slots that directly own this referent.
     * This is separate from selective refCount because a returned method
     * value can be detached from its slot while the hash remains an owner.
     */
    public int hashSlotOwnerCount = 0;


    /**
     * Marks a scalar/container whose contents are reachable from package
     * globals. Owner and lifecycle operations use this flag to preserve the
     * package slot's Perl ownership semantics when values are replaced.
     */
    public boolean isPackageGlobalRoot = false;

    /**
     * An owned, non-empty aggregate stored in this object's hash was explicitly
     * replaced with an empty aggregate. Callback APIs use this operation to break
     * closure cycles before returning. Once observed, nested Perl call depth
     * must not by itself keep a weakened probe alive; real roots still do.
     */
    public boolean clearedOwnedAggregateElement = false;

    /**
     * Number of closures that capture this aggregate lexical directly
     * (currently RuntimeArray / RuntimeHash pads). While positive, scope-exit
     * cleanup of the aggregate's contents is deferred until the last closure
     * releases it.
     */
    public int captureCount = 0;
    public boolean scopeExited = false;
    private int legacyCaptureOwnerCount;
    private int pendingClosureCaptureReleases;

    /**
     * A lexical array whose scope has ended without an escaped {@code \@array}
     * reference.  A reference to its {@code $#array} lvalue must not keep the
     * array alive: Perl turns that lvalue into an orphaned undef scalar.
     */
    public boolean arrayLengthLvalueOrphaned = false;

    public synchronized void retainClosureCapture() {
        PerlOwnerSlot.Kind ownerKind = this instanceof RuntimeScalar
                ? PerlOwnerSlot.Kind.SCALAR_CAPTURE : PerlOwnerSlot.Kind.CLOSURE_PAD;
        verifyClosureCaptureOwnerCount(ownerKind);
        retainClosureCaptureCount(true);
        verifyClosureCaptureOwnerCount(ownerKind);
    }

    public synchronized int legacyCaptureOwnerCount() {
        return legacyCaptureOwnerCount;
    }

    final synchronized void beginPendingClosureCaptureRelease() {
        if (pendingClosureCaptureReleases == Integer.MAX_VALUE) {
            throw new IllegalStateException("pending closure capture release overflow");
        }
        pendingClosureCaptureReleases++;
    }

    final synchronized void endPendingClosureCaptureRelease() {
        if (pendingClosureCaptureReleases <= 0) {
            throw new IllegalStateException("unbalanced pending closure capture release");
        }
        pendingClosureCaptureReleases--;
    }

    protected final synchronized void retainClosureCaptureCount(boolean legacyOwner) {
        if (captureCount == Integer.MAX_VALUE
                || (legacyOwner && legacyCaptureOwnerCount == Integer.MAX_VALUE)) {
            throw new IllegalStateException("closure capture count overflow");
        }
        captureCount++;
        if (legacyOwner) legacyCaptureOwnerCount++;
    }

    protected final synchronized void releaseClosureCaptureCount(boolean legacyOwner) {
        if (legacyOwner) {
            if (legacyCaptureOwnerCount <= 0) {
                throw new IllegalStateException("release has no legacy closure capture owner");
            }
            legacyCaptureOwnerCount--;
        }
        if (captureCount <= 0) {
            throw new IllegalStateException("closure capture count underflow");
        }
        captureCount--;
    }

    final synchronized void verifyClosureCaptureOwnerCount(PerlOwnerSlot.Kind ownerKind) {
        if (pendingClosureCaptureReleases != 0) {
            throw new IllegalStateException("closure capture release is still pending");
        }
        int slotCount = ownerKind == PerlOwnerSlot.Kind.CLOSURE_PAD
                ? closurePadCaptureOwnerSlotCount() : ownerSlotCount(ownerKind);
        int legacyCount = legacyCaptureOwnerCount();
        if (captureCount != slotCount + legacyCount) {
            throw new IllegalStateException("closure capture owner mismatch: count="
                    + captureCount + ", slots=" + slotCount + ", legacy=" + legacyCount
                    + ", kind=" + ownerKind);
        }
    }

    private synchronized int closurePadCaptureOwnerSlotCount() {
        if (ownerSlots == null) return 0;
        int count = 0;
        for (PerlOwnerSlot slot : ownerSlots) {
            if (slot.isActive()
                    && slot.kind() == PerlOwnerSlot.Kind.CLOSURE_PAD
                    && slot.padCell() == null) {
                count++;
            }
        }
        return count;
    }

    /** Whether an explicit, compatibility, or in-flight capture owner remains. */
    public final synchronized boolean hasClosureCaptureOwner() {
        PerlOwnerSlot.Kind ownerKind = this instanceof RuntimeScalar
                ? PerlOwnerSlot.Kind.SCALAR_CAPTURE : PerlOwnerSlot.Kind.CLOSURE_PAD;
        return ownerSlotCount(ownerKind) != 0 || legacyCaptureOwnerCount() != 0
                || pendingClosureCaptureReleases != 0;
    }

    /** Retain one aggregate pad capture through an explicit owner slot. */
    public synchronized PerlOwnerSlot retainClosureCaptureOwner() {
        return retainClosureCaptureOwner(null);
    }

    /** Retain one aggregate pad capture and identify its owning CODE object. */
    public synchronized PerlOwnerSlot retainClosureCaptureOwner(RuntimeCode captureOwner) {
        verifyClosureCaptureOwnerCount(PerlOwnerSlot.Kind.CLOSURE_PAD);
        // A closure-pad slot is a semantic Perl owner even though it does not
        // contribute to the selective refcount. Reconcile stale bridge state
        // before adding another owner; a blessed or already-destroyed object
        // must never be revived here.
        PerlOwnerSlot ownerSlot = new PerlOwnerSlot(PerlOwnerSlot.Kind.CLOSURE_PAD);
        ownerSlot.acquireCapture(this, captureOwner);
        retainClosureCaptureCount(false);
        if (this instanceof RuntimeArray || this instanceof RuntimeHash) {
            verifyClosureCaptureOwnerCount(PerlOwnerSlot.Kind.CLOSURE_PAD);
        }
        return ownerSlot;
    }

    /** Release one aggregate pad capture, balancing its bridged count. */
    public synchronized void releaseClosureCaptureOwner(PerlOwnerSlot ownerSlot) {
        if (ownerSlot == null) {
            releaseClosureCapture();
            return;
        }
        if (ownerSlot.kind() != PerlOwnerSlot.Kind.CLOSURE_PAD) {
            throw new IllegalStateException("capture release requires a closure-pad slot");
        }
        if (!ownerSlot.isActive()) return;
        if (ownerSlot.referent() != this) {
            throw new IllegalStateException("closure-pad slot belongs to a different aggregate");
        }
        if (ownerSlot.isNativeCaptureOwner()) {
            // Captured aggregate pads are native owner slots. Remove the slot
            // before releasing the capture so a final release can dispatch
            // from the owner count without manufacturing a legacy decrement.
            beginPendingClosureCaptureRelease();
            try {
                ownerSlot.release();
            } finally {
                endPendingClosureCaptureRelease();
            }
            releaseClosureCapture(false);
            // The owner-slot removal above runs while this capture release is
            // marked pending, so its lifecycle callback correctly waits. Retry
            // now that the capture count and pending marker have both retired.
            WeakRefRegistry.onStrongOwnerSlotReleased(this);
            verifyClosureCaptureOwnerCount(PerlOwnerSlot.Kind.CLOSURE_PAD);
            return;
        }
        ownerSlot.deferLegacyCaptureRelease(this);
        try {
            releaseClosureCapture(false);
        } finally {
            ownerSlot.release();
        }
        verifyClosureCaptureOwnerCount(PerlOwnerSlot.Kind.CLOSURE_PAD);
    }

    /** Retain one persistent scalar or aggregate state binding owned by a CV. */
    synchronized PerlOwnerSlot retainCodeStateOwner(RuntimeCode owner) {
        PerlOwnerSlot ownerSlot = new PerlOwnerSlot(PerlOwnerSlot.Kind.CODE_STATE);
        ownerSlot.acquireCodeStateIdentity(this, owner);
        return ownerSlot;
    }

    /** Release one persistent CODE state binding identity. */
    synchronized void releaseCodeStateOwner(PerlOwnerSlot ownerSlot) {
        if (ownerSlot == null || !ownerSlot.isActive()) return;
        if (ownerSlot.kind() != PerlOwnerSlot.Kind.CODE_STATE || ownerSlot.referent() != this) {
            throw new IllegalArgumentException("CODE state release does not match this referent");
        }
        ownerSlot.release();
    }

    public synchronized void releaseClosureCapture() {
        if (!hasClosureCaptureOwner()) {
            if (captureCount != 0) {
                throw new IllegalStateException("closure capture has no recorded owner");
            }
            return;
        }
        releaseClosureCapture(true);
        verifyClosureCaptureOwnerCount(PerlOwnerSlot.Kind.CLOSURE_PAD);
    }

    private void releaseClosureCapture(boolean legacyOwner) {
        releaseClosureCaptureCount(legacyOwner);
        if (!hasClosureCaptureOwner() && scopeExited) {
            scopeExited = false;
            if (this instanceof RuntimeHash hash) {
                MortalList.scopeExitCleanupHash(hash);
            } else if (this instanceof RuntimeArray array) {
                MortalList.scopeExitCleanupArray(array);
            }
            // A closure pad capture is not a counted RV edge. Any positive
            // count belongs to scalar or container slots, which retire their
            // own count when those slots are released.
            if (blessId != 0 && refCount <= 0) DestroyDispatch.callDestroy(this);
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // D-W6.13: counted scalar owners are derived from the slot ledger below.
    // ─────────────────────────────────────────────────────────────────────
    /** Identity ledger for migrated slots; selective refCount remains the
     * lifecycle bridge while owner families move to this API. */
    private java.util.Set<PerlOwnerSlot> ownerSlots = null;
    // Keep the first candidate inline and validate its liveness outside the ledger lock.
    private volatile PerlOwnerSlot argumentOwnerCandidate;
    private LinkedHashSet<PerlOwnerSlot> otherArgumentOwnerCandidates;
    private static final PerlOwnerSlot[] EMPTY_OWNER_SLOT_ARRAY = new PerlOwnerSlot[0];
    private static final int OWNER_SLOT_KIND_COUNT = PerlOwnerSlot.Kind.values().length;
    /** Immutable one-owner count arrays, distinguished by one extra element. */
    private static final class SingleOwnerCounts {
        static final int[][] VALUES = create();

        private static int[][] create() {
            int[][] values = new int[OWNER_SLOT_KIND_COUNT][];
            for (int i = 0; i < values.length; i++) {
                int[] counts = new int[OWNER_SLOT_KIND_COUNT + 1];
                counts[i] = 1;
                values[i] = counts;
            }
            return values;
        }
    }

    private int[] ownerSlotCounts;
    private int countedOwnerSlots;
    private int transientUntrackedReferenceOwnerSlots;
    private java.util.Set<PerlOwnerSlot> untrackedReferenceOwnerSlots = null;
    /** A changed owner ledger requires one liveness pass over this referent's scalar edges. */
    private boolean untrackedReferentOwnersNeedRecheck;
    private java.util.Set<PerlOwnerSlot> codeSlotOwnerSlots = null;
    /** Untracked scalar values stored directly in this aggregate. */
    private java.util.Set<PerlOwnerSlot> untrackedScalarContainerOwnerSlots = null;
    /** Untracked proxy value edges whose lvalue parent is this aggregate. */
    private java.util.Set<PerlOwnerSlot> proxyValueOwnerSlots = null;
    private static final ThreadLocal<java.util.Set<RuntimeBase>> ACTIVE_VALUE_OWNER_RECHECKS =
            ThreadLocal.withInitial(IdentityTokenMap::newSet);
    /** Active semantic Perl owner identities; excludes temporary roots and IO leases. */
    private volatile int perlStrongOwnerSlots;
    private int pendingReturnOwners;
    private int pendingOwnerReleases;
    /** Counted Perl edges whose slots retired but whose refCount release is queued. */
    private int pendingCountedOwnerReleases;

    synchronized boolean hasPendingReturnOwner() {
        return pendingReturnOwners != 0;
    }

    /** A queued Perl owner release has retired its live slot but not its count yet. */
    synchronized boolean hasPendingOwnerRelease() {
        return pendingOwnerReleases != 0;
    }

    /** Explicit call-transfer owners remain authoritative during the legacy bridge. */
    synchronized boolean hasCallTransferOwner() {
        return pendingReturnOwners != 0
                || ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_VALUE) != 0
                || ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_CONTAINER) != 0;
    }

    /** A referenced scalar cell is owned by its lexical binding or capture slots. */
    boolean hasScalarCellOwner() {
        return this instanceof RuntimeScalar scalar && scalar.referencedByScalarReference
                && (scalar.localBindingExists
                    || hasOwnerSlots() || hasPendingReturnOwner()
                    || scalar.hasLiveCurrentAggregateStorageOwner());
    }

    /** Storage identities that own a scalar cell itself, excluding its value edges. */
    boolean hasScalarCellStorageOwnerSlotIdentity() {
        return ownerSlotCount(PerlOwnerSlot.Kind.SCALAR_CELL) != 0
                || ownerSlotCount(PerlOwnerSlot.Kind.CODE_SLOT) != 0
                || ownerSlotCount(PerlOwnerSlot.Kind.SCALAR_CAPTURE) != 0
                || ownerSlotCount(PerlOwnerSlot.Kind.ARRAY_ALIAS_CELL) != 0
                || ownerSlotCount(PerlOwnerSlot.Kind.ACTIVE_LEXICAL) != 0
                || ownerSlotCount(PerlOwnerSlot.Kind.SUSPENDED_FRAME) != 0
                || ownerSlotCount(PerlOwnerSlot.Kind.SCALAR_REFERENCE_CONTENTS) != 0;
    }

    synchronized void registerPendingOwnerRelease(
            PerlOwnerSlot.PendingRelease release) {
        pendingOwnerReleases++;
        if (release != null && PerlOwnerSlot.isCountedKind(release.kind())) {
            pendingCountedOwnerReleases++;
        }
        if (release != null && release.kind() == PerlOwnerSlot.Kind.RETURN_VALUE) {
            pendingReturnOwners++;
        }
    }

    synchronized void addOwnerSlot(PerlOwnerSlot slot) {
        if (ownerSlots == null) {
            ownerSlots = IdentityTokenMap.newSet();
        }
        if (ownerSlots.add(slot)) {
            PerlOwnerSlot.Kind kind = slot.kind();
            // An ACTIVE_CODE slot is held only for the duration of one call
            // and is released before the frame returns, so its add/release
            // pair leaves the untracked reference owners exactly as they were.
            if (kind != PerlOwnerSlot.Kind.ACTIVE_CODE) {
                untrackedReferentOwnersNeedRecheck = true;
            }
            adjustIndexedOwnerSlotCount(kind, 1);
            if (DestroyDispatch.canProveCurrentPerlOwnership(kind)) addArgumentOwnerCandidate(slot);
            if (PerlOwnerSlot.isCountedKind(kind)) countedOwnerSlots++;
            if (PerlOwnerSlot.isPerlOwnerKind(kind)) perlStrongOwnerSlots++;
            if (kind == PerlOwnerSlot.Kind.CODE_SLOT) {
                if (codeSlotOwnerSlots == null) {
                    codeSlotOwnerSlots = java.util.concurrent.ConcurrentHashMap.newKeySet();
                }
                codeSlotOwnerSlots.add(slot);
            }
            if (kind == PerlOwnerSlot.Kind.UNTRACKED_REFERENCE) {
                if (untrackedReferenceOwnerSlots == null) {
                    // PerlOwnerSlot has identity equality. The concurrent set
                    // lets hot read paths iterate this narrow index without
                    // copying it or holding the referent lock while examining
                    // slot state.
                    untrackedReferenceOwnerSlots = java.util.concurrent.ConcurrentHashMap
                            .newKeySet();
                }
                untrackedReferenceOwnerSlots.add(slot);
            }
        }
    }

    synchronized void removeOwnerSlot(PerlOwnerSlot slot) {
        if (ownerSlots != null && ownerSlots.remove(slot)) {
            PerlOwnerSlot.Kind kind = slot.kind();
            adjustIndexedOwnerSlotCount(kind, -1);
            if (DestroyDispatch.canProveCurrentPerlOwnership(kind)) removeArgumentOwnerCandidate(slot);
            if (PerlOwnerSlot.isCountedKind(kind)) countedOwnerSlots--;
            if (PerlOwnerSlot.isPerlOwnerKind(kind)) perlStrongOwnerSlots--;
            if (kind == PerlOwnerSlot.Kind.CODE_SLOT) {
                if (codeSlotOwnerSlots != null) {
                    codeSlotOwnerSlots.remove(slot);
                    if (codeSlotOwnerSlots.isEmpty()) codeSlotOwnerSlots = null;
                }
            }
            if (kind == PerlOwnerSlot.Kind.UNTRACKED_REFERENCE
                    && untrackedReferenceOwnerSlots != null) {
                untrackedReferenceOwnerSlots.remove(slot);
                if (untrackedReferenceOwnerSlots.isEmpty()) {
                    untrackedReferenceOwnerSlots = null;
                }
            }
        }
    }

    /**
     * Register an untracked scalar-proxy owner whose value slot is backed by
     * this aggregate. The index lets aggregate owner release recheck proxy
     * values after this parent loses its final Perl storage owner.
     */
    synchronized boolean addProxyValueOwnerSlot(PerlOwnerSlot slot) {
        if (threadShared || !(this instanceof RuntimeArray || this instanceof RuntimeHash)) {
            return false;
        }
        if (proxyValueOwnerSlots == null) {
            proxyValueOwnerSlots = java.util.Collections.newSetFromMap(
                    new java.util.IdentityHashMap<>());
        }
        proxyValueOwnerSlots.add(slot);
        return true;
    }

    synchronized void removeProxyValueOwnerSlot(PerlOwnerSlot slot) {
        if (proxyValueOwnerSlots != null && proxyValueOwnerSlots.remove(slot)
                && proxyValueOwnerSlots.isEmpty()) {
            proxyValueOwnerSlots = null;
        }
    }

    /** Index an untracked scalar value stored in this aggregate. */
    synchronized boolean addUntrackedScalarContainerOwnerSlot(PerlOwnerSlot slot) {
        if (threadShared || !(this instanceof RuntimeArray || this instanceof RuntimeHash)) {
            return false;
        }
        if (untrackedScalarContainerOwnerSlots == null) {
            untrackedScalarContainerOwnerSlots =
                    java.util.concurrent.ConcurrentHashMap.newKeySet();
        }
        untrackedScalarContainerOwnerSlots.add(slot);
        return true;
    }

    synchronized void removeUntrackedScalarContainerOwnerSlot(PerlOwnerSlot slot) {
        if (untrackedScalarContainerOwnerSlots != null
                && untrackedScalarContainerOwnerSlots.remove(slot)
                && untrackedScalarContainerOwnerSlots.isEmpty()) {
            untrackedScalarContainerOwnerSlots = null;
        }
    }

    /** Revalidate indexed scalar value edges after this aggregate loses storage. */
    void recheckUntrackedScalarValueOwnersIfUnowned() {
        recheckUntrackedScalarValueOwnersIfUnowned(false);
    }

    /** Revalidate this referent's exact scalar owners after a non-scalar owner leaves. */
    void recheckUntrackedScalarValueOwnersIfUnowned(boolean checkReferentOwners) {
        if (threadShared || (!checkReferentOwners
                && !(this instanceof RuntimeArray || this instanceof RuntimeHash))) return;
        // Do not allocate a recursion guard when the locked snapshot proves
        // there is no work, including no pending referent recheck to clear.
        synchronized (this) {
            boolean mayRecheckReferentOwners = checkReferentOwners
                    && !(this instanceof RuntimeArray || this instanceof RuntimeHash)
                    && untrackedReferentOwnersNeedRecheck
                    && refCount <= pendingCountedOwnerReleases;
            if (!mayRecheckReferentOwners
                    && (untrackedScalarContainerOwnerSlots == null
                        || untrackedScalarContainerOwnerSlots.isEmpty())
                    && (proxyValueOwnerSlots == null || proxyValueOwnerSlots.isEmpty())) return;
            // An aggregate never rechecks referent owners, and a live counted
            // storage edge makes the scalar and proxy passes below return
            // before doing any work. Skip the recursion guard and snapshot
            // for that common case, which every call-frame owner release of a
            // held object reaches.
            if ((this instanceof RuntimeArray || this instanceof RuntimeHash)
                    && refCount > pendingCountedOwnerReleases) return;
        }
        java.util.Set<RuntimeBase> active = ACTIVE_VALUE_OWNER_RECHECKS.get();
        if (!active.add(this)) return;
        try {
            java.util.Set<PerlOwnerSlot> scalarOwnerSlots;
            java.util.Set<PerlOwnerSlot> referentOwnerSlots;
            java.util.List<PerlOwnerSlot> snapshot;
            synchronized (this) {
                scalarOwnerSlots = untrackedScalarContainerOwnerSlots;
                boolean recheckReferentOwners = checkReferentOwners
                        && !(this instanceof RuntimeArray || this instanceof RuntimeHash)
                        && untrackedReferentOwnersNeedRecheck
                        && refCount <= pendingCountedOwnerReleases;
                referentOwnerSlots = recheckReferentOwners
                        ? untrackedReferenceOwnerSlots : null;
                if (recheckReferentOwners) untrackedReferentOwnersNeedRecheck = false;
                if ((referentOwnerSlots == null || referentOwnerSlots.isEmpty())
                        && (scalarOwnerSlots == null || scalarOwnerSlots.isEmpty())
                        && (proxyValueOwnerSlots == null || proxyValueOwnerSlots.isEmpty())) return;
                snapshot = proxyValueOwnerSlots == null
                        ? java.util.List.of() : new java.util.ArrayList<>(proxyValueOwnerSlots);
            }
            if (PerlRuntime.currentOrNull() == null) return;
            if (referentOwnerSlots != null) {
                for (PerlOwnerSlot slot : referentOwnerSlots) {
                    recheckUntrackedReferentOwnerSlot(slot);
                }
            }
            if (hasCurrentPerlStorageOwner()) return;
            if (scalarOwnerSlots != null) {
                for (PerlOwnerSlot slot : scalarOwnerSlots) {
                    recheckUntrackedScalarContainerOwnerSlot(slot);
                }
            }
            for (PerlOwnerSlot slot : snapshot) {
                if (!slot.isActive() || slot.kind() != PerlOwnerSlot.Kind.UNTRACKED_REFERENCE) {
                    removeProxyValueOwnerSlot(slot);
                    continue;
                }
                RuntimeScalar owner = slot.untrackedScalarOwner();
                if (owner == null || owner.untrackedReferenceOwnerSlot() != slot) {
                    slot.release();
                } else {
                    owner.refreshUntrackedReferenceOwner();
                }
            }
        } finally {
            active.remove(this);
            if (active.isEmpty()) ACTIVE_VALUE_OWNER_RECHECKS.remove();
        }
    }

    private void recheckUntrackedScalarContainerOwnerSlot(PerlOwnerSlot slot) {
        if (!slot.isActive() || slot.kind() != PerlOwnerSlot.Kind.UNTRACKED_REFERENCE) {
            removeUntrackedScalarContainerOwnerSlot(slot);
            return;
        }
        RuntimeScalar owner = slot.untrackedScalarOwner();
        if (owner == null || owner.untrackedReferenceOwnerSlot() != slot) {
            slot.release();
        } else {
            owner.refreshUntrackedReferenceOwner();
        }
    }

    private void recheckUntrackedReferentOwnerSlot(PerlOwnerSlot slot) {
        if (!slot.isActive() || slot.kind() != PerlOwnerSlot.Kind.UNTRACKED_REFERENCE
                || slot.referent() != this) return;
        RuntimeScalar owner = slot.untrackedScalarOwner();
        if (owner == null && !slot.hasUntrackedScalarOwnerAssociation()) {
            return;
        }
        if (owner == null || owner.untrackedReferenceOwnerSlot() != slot) {
            slot.release();
        } else if (WeakRefRegistry.isweak(owner)
                || !owner.hasLiveCurrentStrongValueSlot()) {
            owner.releaseUntrackedReferenceOwner(this);
        } else {
            owner.refreshUntrackedReferenceOwner();
        }
    }

    /** Update hot per-kind counts and the narrow untracked-reference index. */
    synchronized void reclassifyOwnerSlotKind(
            PerlOwnerSlot slot, PerlOwnerSlot.Kind oldKind, PerlOwnerSlot.Kind newKind) {
        if (ownerSlots != null && ownerSlots.contains(slot)) {
            untrackedReferentOwnersNeedRecheck = true;
            adjustIndexedOwnerSlotCount(oldKind, -1);
            adjustIndexedOwnerSlotCount(newKind, 1);
            boolean oldArgumentCandidate = DestroyDispatch.canProveCurrentPerlOwnership(oldKind);
            boolean newArgumentCandidate = DestroyDispatch.canProveCurrentPerlOwnership(newKind);
            if (!oldArgumentCandidate && newArgumentCandidate) addArgumentOwnerCandidate(slot);
            if (oldArgumentCandidate && !newArgumentCandidate) removeArgumentOwnerCandidate(slot);
            if (PerlOwnerSlot.isCountedKind(oldKind) != PerlOwnerSlot.isCountedKind(newKind)) {
                countedOwnerSlots += PerlOwnerSlot.isCountedKind(newKind) ? 1 : -1;
            }
            if (PerlOwnerSlot.isPerlOwnerKind(oldKind)
                    != PerlOwnerSlot.isPerlOwnerKind(newKind)) {
                perlStrongOwnerSlots += PerlOwnerSlot.isPerlOwnerKind(newKind) ? 1 : -1;
            }
            if (oldKind == PerlOwnerSlot.Kind.CODE_SLOT) {
                if (codeSlotOwnerSlots != null) {
                    codeSlotOwnerSlots.remove(slot);
                    if (codeSlotOwnerSlots.isEmpty()) codeSlotOwnerSlots = null;
                }
            }
            if (newKind == PerlOwnerSlot.Kind.CODE_SLOT) {
                if (codeSlotOwnerSlots == null) {
                    codeSlotOwnerSlots = java.util.concurrent.ConcurrentHashMap.newKeySet();
                }
                codeSlotOwnerSlots.add(slot);
            }
            if (oldKind == PerlOwnerSlot.Kind.UNTRACKED_REFERENCE) {
                if (untrackedReferenceOwnerSlots != null) {
                    untrackedReferenceOwnerSlots.remove(slot);
                    if (untrackedReferenceOwnerSlots.isEmpty()) {
                        untrackedReferenceOwnerSlots = null;
                    }
                }
            }
            if (newKind == PerlOwnerSlot.Kind.UNTRACKED_REFERENCE) {
                if (untrackedReferenceOwnerSlots == null) {
                    untrackedReferenceOwnerSlots = java.util.concurrent.ConcurrentHashMap
                            .newKeySet();
                }
                untrackedReferenceOwnerSlots.add(slot);
            }
        }
        slot.setKindFromOwnerLedger(newKind);
    }

    private void adjustIndexedOwnerSlotCount(PerlOwnerSlot.Kind kind, int delta) {
        int index = kind.ordinal();
        int[] counts = ownerSlotCounts;
        if (counts == null) {
            if (delta < 0) throw new IllegalStateException("owner-slot count underflow for " + kind);
            if (delta == 1) {
                ownerSlotCounts = SingleOwnerCounts.VALUES[index];
                return;
            }
            ownerSlotCounts = counts = new int[OWNER_SLOT_KIND_COUNT];
        }
        int next = counts[index] + delta;
        if (next < 0) {
            throw new IllegalStateException("owner-slot count underflow for " + kind);
        }
        if (counts.length != OWNER_SLOT_KIND_COUNT) {
            if (next == 0) {
                ownerSlotCounts = null;
                return;
            }
            ownerSlotCounts = counts = java.util.Arrays.copyOf(counts, OWNER_SLOT_KIND_COUNT);
        }
        counts[index] = next;
    }

    private int indexedOwnerSlotCount(PerlOwnerSlot.Kind kind) {
        int[] counts = ownerSlotCounts;
        return counts == null ? 0 : counts[kind.ordinal()];
    }

    boolean hasOwnerSlots() {
        return perlStrongOwnerSlots > 0;
    }

    /** O(1) candidate bound for queries that validate exact owner identities. */
    private synchronized int currentPerlOwnerSlotCandidatesOtherThan(
            PerlOwnerSlot excluded) {
        int candidates = perlStrongOwnerSlots;
        if (candidates == 0) return 0;
        if (excluded != null && ownerSlots != null && ownerSlots.contains(excluded)
                && PerlOwnerSlot.isPerlOwnerKind(excluded.kind())) {
            candidates--;
        }
        return candidates;
    }

    /**
     * Whether the legacy count or a direct Perl owner slot proves this value
     * is still owned. Runtime temporary roots and IO resource leases are
     * runtime bookkeeping, not Perl references, and are deliberately excluded.
     */
    public boolean hasPerlStrongOwner() {
        return refCount > 0 || hasPerlStrongOwnerIdentity();
    }

    /** Count temporary referent slots held only by active Perl argument frames. */
    public int currentArgumentFrameReferentOwnerCount() {
        PerlRuntime runtime = PerlRuntime.currentOrNull();
        if (runtime == null) return 0;
        java.util.List<RuntimeArray> activeArgs = RuntimeCode.snapshotArgsStack();
        int count = 0;
        for (PerlOwnerSlot slot : ownerSlotSnapshot()) {
            if (!slot.isActive()) continue;
            if (slot.kind() == PerlOwnerSlot.Kind.ARGUMENT_CONTAINER) {
                count++;
                continue;
            }
            RuntimeScalar owner = slot.countedScalarOwner();
            if (owner == null || owner.value != this
                    || !(owner.containerOwner instanceof RuntimeArray array)) continue;
            for (int depth = 0; depth < activeArgs.size(); depth++) {
                if (activeArgs.get(depth) != array) continue;
                RuntimeCode activeCode = RuntimeCode.getActiveCodeAt(depth);
                boolean destroyInvocant = activeCode != null
                        && "DESTROY".equals(activeCode.subName)
                        && !array.elements.isEmpty() && array.elements.get(0) == owner;
                if (!destroyInvocant) count++;
                break;
            }
        }
        return count;
    }

    /**
     * Whether current Perl owner identities, apart from the legacy count,
     * prove that this value is still owned. Temporary roots, IO resource leases,
     * and compatibility count pins are not Perl owners.
     */
    boolean hasPerlStrongOwnerIdentity() {
        if (localBindingExists || hasClosureCaptureOwner() || hasPendingReturnOwner()) {
            return true;
        }
        return perlStrongOwnerSlots > 0;
    }

    /**
     * Whether this value has a durable Perl owner independent of temporary
     * call-frame and result-transfer holds. This is used when deciding whether
     * an aliased scalar cell is already kept alive by its aggregate container.
     */
    boolean hasPersistentPerlStrongOwnerIdentity() {
        PerlRuntime runtime = PerlRuntime.currentOrNull();
        if (localBindingExists || isPackageGlobalRoot || hasClosureCaptureOwner()
                || (runtime != null && MyVarCleanupStack.isRegistered(this))) return true;

        int temporaryCountedOwners = ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_VALUE)
                + ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_CONTAINER)
                + ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_TIE_HANDLER)
                + ownerSlotCount(PerlOwnerSlot.Kind.RETURN_VALUE)
                + ownerSlotCount(PerlOwnerSlot.Kind.EXPRESSION_VALUE);
        if (refCount > temporaryCountedOwners) return true;

        for (PerlOwnerSlot slot : ownerSlotSnapshot()) {
            if (!slot.isActive() || !PerlOwnerSlot.isPerlOwnerKind(slot.kind())) continue;
            switch (slot.kind()) {
                case ARGUMENT_VALUE, ARGUMENT_CONTAINER, ARGUMENT_ALIAS,
                        ARGUMENT_TIE_HANDLER, RETURN_VALUE, ACTIVE_CODE,
                        EXPRESSION_VALUE -> { }
                case UNTRACKED_REFERENCE, SCALAR_REFERENCE_CONTENTS,
                        ARRAY_ELEMENT, HASH_ELEMENT -> {
                    if (DestroyDispatch.isCurrentPerlOwnerSlot(this, slot)) return true;
                }
                default -> { return true; }
            }
        }
        return false;
    }

    /** Whether a current Perl owner identity other than one slot remains. */
    boolean hasCurrentPerlOwnerIdentityOtherThan(PerlOwnerSlot excluded) {
        if (localBindingExists || hasClosureCaptureOwner()
                || hasPendingReturnOwner() || hasPendingOwnerRelease()) {
            return true;
        }
        if (currentPerlOwnerSlotCandidatesOtherThan(excluded) == 0) return false;
        for (PerlOwnerSlot slot : ownerSlotSnapshot()) {
            if (slot == excluded || !slot.isActive()
                    || !PerlOwnerSlot.isPerlOwnerKind(slot.kind())) {
                continue;
            }
            if (slot.kind() == PerlOwnerSlot.Kind.ARGUMENT_ALIAS
                    || slot.isMethodInvocantOwner(this)
                    || slot.isCountedNativeOwner()) {
                return true;
            }
            RuntimeScalar scalarOwner = slot.countedScalarOwner();
            if (scalarOwner != null) {
                PerlOwnerSlot.Kind kind = slot.kind();
                boolean currentCountedOwner =
                        (kind == PerlOwnerSlot.Kind.ARRAY_ELEMENT
                                || kind == PerlOwnerSlot.Kind.HASH_ELEMENT)
                        ? scalarOwner.isCurrentAggregateElementOwner(this, slot)
                        : scalarOwner.isCurrentCountedScalarOwner(this, slot);
                if (currentCountedOwner) return true;
                continue;
            }
            if (DestroyDispatch.isCurrentPerlOwnerSlot(this, slot)) return true;
        }
        return false;
    }

    /** Whether a non-counted owner slot proves Perl ownership of this value. */
    boolean hasUncountedPerlOwnerSlotIdentity() {
        for (PerlOwnerSlot slot : ownerSlotSnapshot()) {
            if (slot.isActive()
                    && !PerlOwnerSlot.isCountedKind(slot.kind())
                    && !slot.isCountedNativeOwner()
                    && PerlOwnerSlot.isPerlOwnerKind(slot.kind())) {
                return true;
            }
        }
        return false;
    }

    /** A snapshot lease delays lifecycle cleanup without becoming a Perl owner. */
    boolean hasTemporaryRootOwnerSlotIdentity() {
        for (PerlOwnerSlot slot : ownerSlotSnapshot()) {
            if (slot.isActive() && slot.kind() == PerlOwnerSlot.Kind.TEMPORARY_ROOT) {
                return true;
            }
        }
        return false;
    }

    /** Whether a current uncounted slot proves Perl ownership of this value. */
    boolean hasCurrentUncountedPerlOwnerSlotIdentity() {
        for (PerlOwnerSlot slot : ownerSlotSnapshot()) {
            if (!PerlOwnerSlot.isCountedKind(slot.kind())
                    && !slot.isCountedNativeOwner()
                    && PerlOwnerSlot.isPerlOwnerKind(slot.kind())
                    && DestroyDispatch.isCurrentPerlOwnerSlot(this, slot)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a live lexical scalar directly owns this referent through the
     * untracked-reference bridge, without an intervening aggregate slot.
     */
    boolean hasCurrentUntrackedLexicalScalarOwnerSlotIdentity() {
        for (PerlOwnerSlot slot : ownerSlotSnapshot()) {
            if (!slot.isActive()
                    || slot.kind() != PerlOwnerSlot.Kind.UNTRACKED_REFERENCE) continue;
            RuntimeScalar owner = slot.untrackedScalarOwner();
            if (owner == null || owner.getContainerOwner() != null
                    || owner.scopeExited || !MyVarCleanupStack.isRegistered(owner)) {
                continue;
            }
            if (DestroyDispatch.isCurrentPerlOwnerSlot(this, slot)) return true;
        }
        return false;
    }

    /** Whether any active Perl owner slot still proves a current storage edge. */
    boolean hasCurrentPerlOwnerSlotIdentity() {
        if (perlStrongOwnerSlots == 0) {
            LifecycleHotPathDiagnostics.ownerSlotIdentityFastPath();
            return false;
        }
        for (PerlOwnerSlot slot : ownerSlotSnapshot()) {
            if (DestroyDispatch.isCurrentPerlOwnerSlot(this, slot)) return true;
        }
        return false;
    }

    /** Whether this aggregate has a current Perl storage or call-transfer owner. */
    boolean hasCurrentPerlStorageOwner() {
        PerlRuntime runtime = PerlRuntime.currentOrNull();
        synchronized (this) {
            if (refCount > pendingCountedOwnerReleases) return true;
        }
        if (localBindingExists || hasClosureCaptureOwner()
                || hasPendingReturnOwner()
                || ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_VALUE) != 0
                || ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_CONTAINER) != 0
                || ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_TIE_HANDLER) != 0
                || ownerSlotCount(PerlOwnerSlot.Kind.RETURN_VALUE) != 0) {
            return true;
        }
        if ((this instanceof RuntimeArray || this instanceof RuntimeHash)
                && (GlobalVariable.isPackageRootedAggregate(this)
                    || (runtime != null && MyVarCleanupStack.isRegistered(this)))) {
            return true;
        }
        if (hasTransientUntrackedContainerTransferOwner()) return true;
        return hasCurrentPerlOwnerSlotIdentity();
    }

    private boolean hasTransientUntrackedContainerTransferOwner() {
        return transientUntrackedReferenceOwnerCount() != 0;
    }

    boolean hasDirectOwnerSlotProofForReleasedWeakReferent() {
        if (perlStrongOwnerSlots == 0) {
            LifecycleHotPathDiagnostics.ownerSlotIdentityFastPath();
            return false;
        }
        for (PerlOwnerSlot slot : ownerSlotSnapshot()) {
            if (!slot.isActive() || !PerlOwnerSlot.isPerlOwnerKind(slot.kind())) continue;
            if (slot.kind() == PerlOwnerSlot.Kind.ARRAY_ELEMENT
                    || slot.kind() == PerlOwnerSlot.Kind.HASH_ELEMENT) {
                RuntimeScalar scalar = slot.countedScalarOwner();
                if (scalar != null && scalar.getContainerOwner() == null) continue;
            }
            if (slot.kind() == PerlOwnerSlot.Kind.UNTRACKED_REFERENCE) {
                RuntimeScalar scalar = slot.untrackedScalarOwner();
                if (scalar != null && scalar.hasPackageAggregateUntrackedReferenceOwner()) {
                    continue;
                }
            }
            return true;
        }
        return false;
    }

    /**
     * Whether a durable scalar value owns this referent outside its count.
     * Refresh each exact owner first so a stale scalar cell cannot pin a
     * referent after that cell has lost its Perl-visible slot.
     */
    boolean hasUntrackedReferenceOwnerSlotIdentity() {
        for (PerlOwnerSlot slot : ownerSlotSnapshot()) {
            if (slot.kind() != PerlOwnerSlot.Kind.UNTRACKED_REFERENCE || !slot.isActive()) continue;
            RuntimeScalar owner = slot.untrackedScalarOwner();
            if (owner != null) {
                if (owner.hasLiveDurableStrongValueSlot()
                        || ((blessId != 0 || isWeaklyRefCountTracked())
                            && owner.hasCurrentAggregateStorageSlot())) {
                    owner.refreshUntrackedReferenceOwner();
                } else {
                    owner.releaseUntrackedReferenceOwner(this);
                }
            } else {
                slot.release();
                WeakRefRegistry.onStrongOwnerSlotReleased(this);
            }
        }
        return ownerSlotCount(PerlOwnerSlot.Kind.UNTRACKED_REFERENCE) != 0;
    }

    /** Promote existing scalar-cell owners when this referent enters counted tracking. */
    public void promoteUntrackedScalarOwners() {
        for (PerlOwnerSlot slot : ownerSlotSnapshot()) {
            if (slot.kind() != PerlOwnerSlot.Kind.UNTRACKED_REFERENCE || !slot.isActive()) continue;
            RuntimeScalar owner = slot.untrackedScalarOwner();
            if (owner == null || WeakRefRegistry.isweak(owner)
                    || !owner.hasLiveDurableStrongValueSlot()) continue;
            RuntimeScalar.incrementRefCountForContainerStore(owner, owner.countedOwnerKind());
        }
    }

    boolean hasUntrackedReferenceOwnerSlotIdentity(int scalarType) {
        if (!hasUntrackedReferenceOwnerSlotIdentity()) return false;
        for (PerlOwnerSlot slot : ownerSlotSnapshot()) {
            if (slot.kind() != PerlOwnerSlot.Kind.UNTRACKED_REFERENCE || !slot.isActive()) continue;
            RuntimeScalar owner = slot.untrackedScalarOwner();
            if (owner != null && owner.type == scalarType
                    && owner.hasLiveDurableStrongValueSlot()
                    && !owner.hasPackageAggregateUntrackedReferenceOwner()) {
                return true;
            }
        }
        return false;
    }

    /** Whether another current scalar slot holds this referent strongly. */
    public boolean hasLiveStrongScalarOwnerSlotOtherThan(RuntimeScalar excluded) {
        for (PerlOwnerSlot slot : ownerSlotSnapshot()) {
            if (!slot.isActive() || slot.referent() != this) continue;
            RuntimeScalar owner;
            boolean ownerSlotMatches;
            if (slot.kind() == PerlOwnerSlot.Kind.UNTRACKED_REFERENCE) {
                owner = slot.untrackedScalarOwner();
                ownerSlotMatches = owner != null
                        && owner.untrackedReferenceOwnerSlot() == slot;
            } else {
                owner = slot.countedScalarOwner();
                ownerSlotMatches = owner != null
                        && owner.countedOwnerSlot() == slot
                        && owner.refCountOwned;
            }
            if (ownerSlotMatches && owner != excluded
                    && MyVarCleanupStack.isRegistered(owner)
                    && !WeakRefRegistry.isweak(owner)
                    && !owner.scopeExited
                    && owner.value == this) {
                return true;
            }
        }
        return false;
    }

    /** Whether an aggregate has a surviving owner outside the legacy count. */
    boolean hasUncountedAggregateOwnerSlotIdentity() {
        return (this instanceof RuntimeArray || this instanceof RuntimeHash)
                && hasUncountedPerlOwnerSlotIdentity();
    }

    boolean hasNonPackageAggregateUncountedOwnerSlotIdentity() {
        if (!(this instanceof RuntimeArray || this instanceof RuntimeHash)) return false;
        for (PerlOwnerSlot slot : ownerSlotSnapshot()) {
            if (!slot.isActive()
                    || PerlOwnerSlot.isCountedKind(slot.kind())
                    || !PerlOwnerSlot.isPerlOwnerKind(slot.kind())) {
                continue;
            }
            if (slot.kind() == PerlOwnerSlot.Kind.UNTRACKED_REFERENCE) {
                RuntimeScalar scalar = slot.untrackedScalarOwner();
                boolean currentScalarSlot = scalar != null
                        && scalar.untrackedReferenceOwnerSlot() == slot
                        && DestroyDispatch.isCurrentPerlOwnerSlot(this, slot);
                if (!currentScalarSlot) {
                    if (scalar != null && scalar.untrackedReferenceOwnerSlot() == slot) {
                        scalar.releaseUntrackedReferenceOwner(this);
                    } else {
                        slot.release();
                    }
                    continue;
                }
                if (scalar != null && scalar.hasPackageAggregateUntrackedReferenceOwner()) {
                    continue;
                }
            }
            return true;
        }
        return false;
    }

    void deferFinalReleaseToUncountedOwnerSlots() {
        if (!hasUncountedPerlOwnerSlotIdentity()
                && !hasRawUntrackedReferenceOwnerSlotIdentity()
                && !(blessId != 0 && hasUntrackedReferenceOwnerSlotIdentity())) return;
        markRefCountWeaklyTracked();
        deferredFinalReleaseForUncountedOwners = true;
    }

    private boolean hasRawUntrackedReferenceOwnerSlotIdentity() {
        for (PerlOwnerSlot slot : ownerSlotSnapshot()) {
            if (slot.isActive()
                    && slot.kind() == PerlOwnerSlot.Kind.UNTRACKED_REFERENCE
                    && slot.referent() == this
                    && !slot.hasUntrackedScalarOwnerAssociation()) return true;
        }
        return false;
    }

    /** Defer a zero-count lifecycle transition without encoding it as a count. */
    void deferZeroCountFinalReleaseToUncountedOwnerSlots() {
        if (!isRefCountTracked() || refCount != 0) {
            throw new IllegalStateException("zero-count owner release requires refCount=0");
        }
        if (!hasUncountedPerlOwnerSlotIdentity()) return;
        deferredFinalReleaseForUncountedOwners = true;
    }

    /** Hold weak cleanup until an explicit runtime snapshot lease is released. */
    void deferFinalReleaseToTemporaryRootSlots() {
        if (!isRefCountTracked() || refCount != 0) {
            throw new IllegalStateException("temporary-root release requires refCount=0");
        }
        if (!hasTemporaryRootOwnerSlotIdentity()) return;
        markRefCountWeaklyTracked();
        deferredFinalReleaseForUncountedOwners = true;
    }

    /** Check whether a live owner identity besides the slot being replaced remains. */
    boolean hasOwnerSlotsOtherThan(PerlOwnerSlot excluded) {
        for (PerlOwnerSlot slot : ownerSlotSnapshot()) {
            if (slot != excluded && slot.isActive()) return true;
        }
        return false;
    }

    public boolean hasSemanticCaptureOwner() {
        return ownerSlotCount(PerlOwnerSlot.Kind.CLOSURE_PAD) != 0;
    }

    /** Number of active slots of the requested kind that own this referent. */
    public synchronized int ownerSlotCount(PerlOwnerSlot.Kind kind) {
        return indexedOwnerSlotCount(kind);
    }

    /** Live concurrent view of untracked edges; callers never allocate a copied set. */
    synchronized java.util.Set<PerlOwnerSlot> untrackedReferenceOwnerSlotsView() {
        return untrackedReferenceOwnerSlots == null
                ? java.util.Collections.emptySet() : untrackedReferenceOwnerSlots;
    }

    /** Snapshot owner identities without constructing a hash-backed set. */
    synchronized PerlOwnerSlot[] ownerSlotArraySnapshot() {
        if (ownerSlots == null || ownerSlots.isEmpty()) return EMPTY_OWNER_SLOT_ARRAY;
        LifecycleHotPathDiagnostics.ownerSlotsVisited(ownerSlots.size());
        return ownerSlots.toArray(PerlOwnerSlot[]::new);
    }

    /** Live narrow index for CODE slots; callers that need identities avoid a full snapshot. */
    synchronized java.util.Set<PerlOwnerSlot> codeSlotOwnerSlotsView() {
        return codeSlotOwnerSlots == null
                ? java.util.Collections.emptySet() : codeSlotOwnerSlots;
    }

    /** Number of active slot identities whose releases balance refCount. */
    synchronized int countedOwnerSlotCount() {
        return countedOwnerSlots;
    }

    /** Maintain the transient untracked-owner fast-path proof without rescanning slots. */
    synchronized void adjustTransientUntrackedReferenceOwnerCount(int delta) {
        int next = transientUntrackedReferenceOwnerSlots + delta;
        if (next < 0) {
            throw new IllegalStateException(
                    "transient untracked owner count would become negative");
        }
        transientUntrackedReferenceOwnerSlots = next;
    }

    synchronized int transientUntrackedReferenceOwnerCount() {
        return transientUntrackedReferenceOwnerSlots;
    }

    private void addArgumentOwnerCandidate(PerlOwnerSlot slot) {
        if (argumentOwnerCandidate == null) {
            argumentOwnerCandidate = slot;
            return;
        }
        if (otherArgumentOwnerCandidates == null) {
            otherArgumentOwnerCandidates = new LinkedHashSet<>();
        }
        otherArgumentOwnerCandidates.add(slot);
    }

    private void removeArgumentOwnerCandidate(PerlOwnerSlot slot) {
        if (argumentOwnerCandidate == slot) {
            argumentOwnerCandidate = otherArgumentOwnerCandidates == null
                    ? null : otherArgumentOwnerCandidates.removeFirst();
        } else if (otherArgumentOwnerCandidates != null) {
            otherArgumentOwnerCandidates.remove(slot);
        }
        if (otherArgumentOwnerCandidates != null && otherArgumentOwnerCandidates.isEmpty()) {
            otherArgumentOwnerCandidates = null;
        }
    }

    synchronized PerlOwnerSlot[] remainingArgumentOwnerCandidates(PerlOwnerSlot checked) {
        PerlOwnerSlot first = argumentOwnerCandidate;
        LinkedHashSet<PerlOwnerSlot> others = otherArgumentOwnerCandidates;
        if (first == checked || first == null) {
            return others == null ? EMPTY_OWNER_SLOT_ARRAY : others.toArray(PerlOwnerSlot[]::new);
        }
        if (others == null) return new PerlOwnerSlot[] { first };
        PerlOwnerSlot[] candidates = new PerlOwnerSlot[1 + others.size()];
        candidates[0] = first;
        int offset = 1;
        for (PerlOwnerSlot slot : others) {
            candidates[offset++] = slot;
        }
        return candidates;
    }

    private synchronized void preferArgumentOwnerCandidate(PerlOwnerSlot slot) {
        if (otherArgumentOwnerCandidates != null && otherArgumentOwnerCandidates.remove(slot)) {
            otherArgumentOwnerCandidates.add(argumentOwnerCandidate);
            argumentOwnerCandidate = slot;
        }
    }

    /** Whether a current Perl storage identity already owns this value. */
    boolean hasIndependentPerlOwnerSlotForArgument() {
        LifecycleHotPathDiagnostics.argumentOwnerLookup();
        PerlOwnerSlot first = argumentOwnerCandidate;
        if (first == null) return false;
        // A registered identity can be stale. Validation takes slot locks and
        // must never run while holding this referent's ledger lock.
        if (DestroyDispatch.isCurrentPerlOwnerSlot(this, first)) return true;
        PerlOwnerSlot[] others = remainingArgumentOwnerCandidates(first);
        LifecycleHotPathDiagnostics.argumentOwnerFallback(others.length);
        for (PerlOwnerSlot slot : others) {
            if (slot != first && DestroyDispatch.isCurrentPerlOwnerSlot(this, slot)) {
                preferArgumentOwnerCandidate(slot);
                return true;
            }
        }
        return false;
    }

    /** Number of distinct captured pad slots that own this referent. */
    public int semanticCaptureOwnerCount() {
        return ownerSlotCount(PerlOwnerSlot.Kind.CLOSURE_PAD);
    }

    /** Count captured aggregate pads whose lifetime is owned natively by slots. */
    public synchronized int nativeCaptureOwnerCount() {
        if (ownerSlots == null) return 0;
        int count = 0;
        for (PerlOwnerSlot slot : ownerSlots) {
            if (slot.kind() == PerlOwnerSlot.Kind.CLOSURE_PAD
                    && slot.isNativeCaptureOwner()) {
                count++;
            }
        }
        return count;
    }

    /** Count all slots whose owners are represented directly by the owner ledger. */
    public synchronized int nativeOwnerSlotCount() {
        if (ownerSlots == null) return 0;
        int count = 0;
        for (PerlOwnerSlot slot : ownerSlots) {
            if (slot.isNativeOwner()) count++;
        }
        return count;
    }

    /** Number of active counted native owner slots of the requested kind. */
    public synchronized int countedNativeOwnerSlotCount(PerlOwnerSlot.Kind kind) {
        if (ownerSlots == null) return 0;
        int count = 0;
        for (PerlOwnerSlot slot : ownerSlots) {
            LifecycleHotPathDiagnostics.ownerSlotsVisited(1);
            if (slot.kind() == kind && slot.isCountedNativeOwner()) count++;
        }
        return count;
    }

    public void recordActiveOwner(RuntimeScalar scalar) {
        scalar.recordCountedOwner(this);
    }

    /** Compatibility no-op: counted owner identities are recorded eagerly. */
    public void activateOwnerTracking() {
    }

    public void releaseActiveOwner(RuntimeScalar scalar) {
        retireCountedOwnerIdentity(scalar, "RuntimeBase.releaseActiveOwner");
    }

    /**
     * Retire a stale scalar owner identity after a nested-call guard preserved
     * the referent at selective count zero. The count was already consumed by
     * the guard, so this transition clears only the scalar's mirrored ownership
     * flag, trace entry, and exact Perl owner slot.
     */
    final void retireZeroCountOwnerIdentity(RuntimeScalar scalar, String releaseSite) {
        Objects.requireNonNull(scalar, "scalar");
        Objects.requireNonNull(releaseSite, "releaseSite");
        if (!isRefCountTracked() || refCount != 0) {
            throw new IllegalStateException(
                    "zero-count owner identity retirement requires refCount=0 at " + releaseSite);
        }
        retireCountedOwnerIdentity(scalar, releaseSite);
    }

    private void retireCountedOwnerIdentity(RuntimeScalar scalar, String releaseSite) {
        if (scalar.releaseCountedOwnerIdentity(this, releaseSite, true) == null) {
            throw new IllegalStateException(
                    "counted owner identity retirement requires its active PerlOwnerSlot at "
                            + releaseSite);
        }
    }

    public int activeOwnerCount() {
        return activeOwnerSnapshot().size();
    }

    /** Snapshot current counted scalar owners by their authoritative slot identities. */
    public java.util.Set<RuntimeScalar> activeOwnerSnapshot() {
        java.util.Set<RuntimeScalar> snapshot = java.util.Collections.newSetFromMap(
                new java.util.IdentityHashMap<>());
        for (PerlOwnerSlot slot : ownerSlotSnapshot()) {
            if (!slot.isActive() || slot.referent() != this
                    || !PerlOwnerSlot.isCountedKind(slot.kind())) {
                continue;
            }
            RuntimeScalar scalar = slot.countedScalarOwner();
            if (scalar != null && scalar.countedOwnerSlot() == slot
                    && scalar.refCountOwned && scalar.value == this) {
                snapshot.add(scalar);
            }
        }
        return snapshot;
    }

    /** Snapshot semantic owner-slot identities, including closure pads. */
    public synchronized java.util.Set<PerlOwnerSlot> ownerSlotSnapshot() {
        if (ownerSlots == null || ownerSlots.isEmpty()) {
            return java.util.Collections.emptySet();
        }
        LifecycleHotPathDiagnostics.ownerSlotsVisited(ownerSlots.size());
        java.util.Set<PerlOwnerSlot> snapshot = java.util.Collections.newSetFromMap(
                new java.util.IdentityHashMap<>());
        snapshot.addAll(ownerSlots);
        return snapshot;
    }

    private synchronized java.util.List<PerlOwnerSlot> closureCaptureOwnerSnapshot() {
        if (ownerSlots == null || ownerSlots.isEmpty()) return java.util.List.of();
        LifecycleHotPathDiagnostics.ownerSlotsVisited(ownerSlots.size());
        java.util.ArrayList<PerlOwnerSlot> snapshot = new java.util.ArrayList<>();
        for (PerlOwnerSlot slot : ownerSlots) {
            PerlOwnerSlot.Kind kind = slot.kind();
            if (kind == PerlOwnerSlot.Kind.SCALAR_CAPTURE
                    || kind == PerlOwnerSlot.Kind.CLOSURE_PAD) {
                snapshot.add(slot);
            }
        }
        return snapshot.isEmpty() ? java.util.List.of() : snapshot;
    }

    /** Release closure pads whose CODE owners have no surviving owner identity. */
    void releaseUnownedClosureCaptures() {
        for (PerlOwnerSlot ownerSlot : closureCaptureOwnerSnapshot()) {
            if (!ownerSlot.isActive()) continue;
            RuntimeCode captureOwner = ownerSlot.captureOwner();
            if (captureOwner != null
                    && !captureOwner.hasPerlOwnerForCaptureOtherThan(null)) {
                captureOwner.releaseCaptures();
            }
        }
    }

    private static final boolean REFCOUNT_TRACE_ENV =
            System.getenv("PJ_REFCOUNT_TRACE") != null;

    static {
        if (REFCOUNT_TRACE_ENV) {
            Runtime.getRuntime().addShutdownHook(new Thread(RuntimeBase::dumpTraceOwners));
        }
    }

    public static boolean refCountTraceEnabled() {
        return REFCOUNT_TRACE_ENV;
    }

    public void traceRefCount(int delta, String reason) {
        if (!refCountTrace || !REFCOUNT_TRACE_ENV) return;
        int after = this.refCount + delta;
        StringBuilder sb = new StringBuilder();
        sb.append("[REFCOUNT] base=").append(System.identityHashCode(this))
          .append(" (").append(this.getClass().getSimpleName()).append(")")
          .append(" blessId=").append(this.blessId)
          .append(" ").append(this.refCount).append(" -> ").append(after)
          .append("   ").append(reason);
        StackTraceElement[] st = new Throwable().getStackTrace();
        for (int i = 1; i < Math.min(st.length, 6); i++) {
            sb.append("\n      at ").append(st[i]);
        }
        System.err.println(sb);
    }

    /** Apply the shared counter half of a tracked Perl-owner acquisition. */
    final void acquireTrackedOwnerCount(String acquisitionSite) {
        if (!isRefCountTracked() || refCount == Integer.MAX_VALUE) {
            throw new IllegalStateException("tracked owner count is unavailable at " + acquisitionSite);
        }
        traceRefCount(+1, acquisitionSite);
        refCount++;
        hadCountedReference = true;
    }

    /** Apply one exact tracked-owner decrement; returns true at zero. */
    final boolean releaseTrackedOwnerCount(String releaseSite) {
        if (!isRefCountTracked() || refCount <= 0) {
            throw new IllegalStateException("tracked owner count is not positive at " + releaseSite);
        }
        traceRefCount(-1, releaseSite);
        return --refCount == 0;
    }

    // ─────────────────────────────────────────────────────────────────────
    // D-W6.11 Step 1: per-scalar ownership tracking (debug-only).
    // When refCountTrace is on, every setLargeRefCounted increment records
    // the owning RuntimeScalar identity. Every paired decrement removes it.
    // At end of run, surviving owners are printed — if the count !=
    // expected (e.g. metaclass should have 1 owner = $METAS slot but
    // shows 0), we know the underflow site by elimination.
    // ─────────────────────────────────────────────────────────────────────
    private static final java.util.concurrent.atomic.AtomicLong nextTraceReferentGeneration =
            new java.util.concurrent.atomic.AtomicLong();
    // Trace-only identity: keep it out of every RuntimeBase instance when
    // PJ_REFCOUNT_TRACE is disabled.
    private static final java.util.Map<RuntimeBase, Long> traceReferentGenerations =
        new java.util.IdentityHashMap<>();

    private static final java.util.Map<RuntimeBase, java.util.LinkedHashMap<Integer, OwnerTrace>> traceOwners
        = new java.util.IdentityHashMap<>();
    private static final java.util.Map<RuntimeBase, java.util.ArrayList<PendingOwnerRelease>>
        pendingTraceOwnerReleases = new java.util.IdentityHashMap<>();
    // Non-scalar holds (method dispatch, blessing temporaries, tie wrappers,
    // and similar runtime edges) have no RuntimeScalar identity. Keep their
    // trace-only balance separately so a selected snapshot can account for
    // every direct refCount increment while tracing is enabled.
    private static final java.util.Map<RuntimeBase, java.util.LinkedHashMap<String, Integer>>
        transientTraceOwners = new java.util.IdentityHashMap<>();

    private static final class OwnerTrace {
        final int scalarIdentity;
        final String acquireSite;

        OwnerTrace(RuntimeScalar scalar, String acquireSite) {
            this.scalarIdentity = System.identityHashCode(scalar);
            this.acquireSite = acquireSite;
        }
    }

    /**
     * Completion token retained between queueing and draining an owner release
     * or zero-count lifecycle boundary. It deliberately does not retain the
     * scalar itself: source identity and acquisition site are enough for
     * shutdown diagnosis, and a trace facility must not change Perl/JVM
     * reachability. Completion is idempotent so the pending count and optional
     * owner-slot token retire exactly once.
     */
    static final class PendingOwnerRelease {
        final int scalarIdentity;
        final long referentGeneration;
        final String acquireSite;
        final String queueSite;
        final PerlOwnerSlot.PendingRelease ownerSlotRelease;
        final boolean lifecycleOnlyAtZero;
        final java.util.concurrent.atomic.AtomicBoolean completed =
                new java.util.concurrent.atomic.AtomicBoolean();

        PendingOwnerRelease(int scalarIdentity, long referentGeneration,
                            String acquireSite, String queueSite) {
            this(scalarIdentity, referentGeneration, acquireSite, queueSite, null);
        }

        PendingOwnerRelease(int scalarIdentity, long referentGeneration,
                            String acquireSite, String queueSite,
                            PerlOwnerSlot.PendingRelease ownerSlotRelease) {
            this(scalarIdentity, referentGeneration, acquireSite, queueSite,
                    ownerSlotRelease, false);
        }

        PendingOwnerRelease(int scalarIdentity, long referentGeneration,
                            String acquireSite, String queueSite,
                            PerlOwnerSlot.PendingRelease ownerSlotRelease,
                            boolean lifecycleOnlyAtZero) {
            this.scalarIdentity = scalarIdentity;
            this.referentGeneration = referentGeneration;
            this.acquireSite = acquireSite;
            this.queueSite = queueSite;
            this.ownerSlotRelease = ownerSlotRelease;
            this.lifecycleOnlyAtZero = lifecycleOnlyAtZero;
        }

        boolean identifiesReleasedOwnerEdge() {
            return ownerSlotRelease != null;
        }

        boolean isLifecycleOnlyAtZero() {
            return lifecycleOnlyAtZero;
        }
    }

    static long traceReferentGeneration(RuntimeBase base) {
        return traceReferentGenerations.computeIfAbsent(base,
                ignored -> nextTraceReferentGeneration.incrementAndGet());
    }

    public synchronized void recordOwner(RuntimeScalar owner, String site) {
        if (!refCountTrace || !REFCOUNT_TRACE_ENV) return;
        traceOwners
            .computeIfAbsent(this, k -> new java.util.LinkedHashMap<>())
            .put(System.identityHashCode(owner), new OwnerTrace(owner, site));
        StackTraceElement[] st = new Throwable().getStackTrace();
        PerlOwnerSlot slot = owner.countedOwnerSlot();
        RuntimeBase aggregateOwner = slot == null ? null : slot.countedAggregateOwner();
        StringBuilder sb = new StringBuilder();
        sb.append("[REFCOUNT-RECORD] base=").append(System.identityHashCode(this))
          .append(" owner=").append(System.identityHashCode(owner))
          .append(" kind=").append(slot == null ? "<none>" : slot.kind())
          .append(" slot=").append(slot == null ? 0 : slot.identity())
          .append(" aggregate=").append(aggregateOwner == null ? 0
                  : System.identityHashCode(aggregateOwner))
          .append(" transient=").append(owner.isTransientArgumentValueOwner())
          .append("   ").append(site);
        for (int i = 1; i < Math.min(st.length, 12); i++) {
            sb.append("\n      at ").append(st[i]);
        }
        System.err.println(sb);
    }

    public synchronized void releaseOwner(RuntimeScalar owner, String site) {
        if (!refCountTrace || !REFCOUNT_TRACE_ENV) return;
        java.util.LinkedHashMap<Integer, OwnerTrace> owners = traceOwners.get(this);
        if (owners == null) return;
        OwnerTrace prev = owners.remove(System.identityHashCode(owner));
        if (prev == null) {
            System.err.println("[REFCOUNT-OWNER] *** UNPAIRED RELEASE *** base="
                + System.identityHashCode(this)
                + " owner=" + System.identityHashCode(owner)
                + " release-site=" + site);
            new Throwable().printStackTrace(System.err);
        }
    }

    /** Move an active owner trace into the deferred-decrement queue. */
    public PendingOwnerRelease queueOwnerRelease(RuntimeScalar owner, String queueSite) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(queueSite, "queueSite");
        PerlOwnerSlot currentSlot = owner.countedOwnerSlot();
        boolean scalarClaimedCountedOwner = owner.refCountOwned;
        PerlOwnerSlot.PendingRelease slotRelease = owner.deferCountedOwnerRelease(this);
        if (slotRelease == null
                && (currentSlot != null
                    || (scalarClaimedCountedOwner && hadCountedReference))) {
            throw new IllegalStateException(
                    "counted owner release lost its PerlOwnerSlot before queueing: "
                            + owner.getClass().getSimpleName() + " -> "
                            + getClass().getSimpleName() + " at " + queueSite);
        }
        if (slotRelease == null) {
            // Compatibility for synthetic or pre-tracking scalars only. The
            // validation above ensures a real tracked owner cannot use this.
            owner.refCountOwned = false;
            registerPendingOwnerRelease(null);
        }
        if (!refCountTrace || !REFCOUNT_TRACE_ENV) {
            return new PendingOwnerRelease(
                    owner.identityToken(), 0, "counted owner-slot", queueSite, slotRelease);
        }
        return queueTracedOwnerRelease(owner, queueSite, slotRelease);
    }

    /** Queue a zero-count lifecycle boundary without fabricating an owner count. */
    synchronized PendingOwnerRelease queueLifecycleOnlyAtZero(String queueSite) {
        registerPendingOwnerRelease(null);
        return new PendingOwnerRelease(0,
                REFCOUNT_TRACE_ENV ? traceReferentGeneration(this) : 0,
                "zero-count lifecycle", queueSite, null, true);
    }

    private synchronized PendingOwnerRelease queueTracedOwnerRelease(
            RuntimeScalar owner, String queueSite, PerlOwnerSlot.PendingRelease slotRelease) {
        int scalarIdentity = System.identityHashCode(owner);
        java.util.LinkedHashMap<Integer, OwnerTrace> owners = traceOwners.get(this);
        OwnerTrace ownerTrace = owners == null ? null : owners.remove(scalarIdentity);
        String acquireSite = ownerTrace == null ? "<missing active owner trace>" : ownerTrace.acquireSite;
        PendingOwnerRelease release = new PendingOwnerRelease(
                scalarIdentity, traceReferentGeneration(this), acquireSite, queueSite, slotRelease);
        pendingTraceOwnerReleases
                .computeIfAbsent(this, k -> new java.util.ArrayList<>())
                .add(release);
        return release;
    }

    /** Queue provenance for a deferred owner-slot decrement. */
    synchronized PendingOwnerRelease queueOwnerSlotRelease(
            PerlOwnerSlot.PendingRelease ownerSlotRelease) {
        registerPendingOwnerRelease(ownerSlotRelease);
        PendingOwnerRelease release = new PendingOwnerRelease(
                0, REFCOUNT_TRACE_ENV ? traceReferentGeneration(this) : 0,
                "owner-slot", "MortalList.deferOwnerSlotDecrement", ownerSlotRelease);
        if (REFCOUNT_TRACE_ENV) {
            pendingTraceOwnerReleases.computeIfAbsent(this, ignored -> new java.util.ArrayList<>())
                    .add(release);
        }
        return release;
    }

    /** Mark the exact queued trace record as drained without relying on scalar state. */
    public synchronized boolean completeQueuedOwnerRelease(
            PendingOwnerRelease release, String releaseSite) {
        if (release == null || !release.completed.compareAndSet(false, true)) return false;
        if (release.ownerSlotRelease != null) {
            if (PerlOwnerSlot.isCountedKind(release.ownerSlotRelease.kind())) {
                pendingCountedOwnerReleases--;
                if (pendingCountedOwnerReleases < 0) {
                    throw new IllegalStateException("pending counted owner release underflow");
                }
            }
            if (release.ownerSlotRelease.kind() == PerlOwnerSlot.Kind.RETURN_VALUE) {
                pendingReturnOwners--;
            }
            release.ownerSlotRelease.complete();
        }
        pendingOwnerReleases--;
        if (!REFCOUNT_TRACE_ENV) return true;
        java.util.ArrayList<PendingOwnerRelease> releases = pendingTraceOwnerReleases.get(this);
        if (releases != null) {
            releases.remove(release);
            if (releases.isEmpty()) pendingTraceOwnerReleases.remove(this);
        }
        System.err.println("[REFCOUNT-OWNER-RELEASE] base=" + System.identityHashCode(this)
                + " scalar=" + release.scalarIdentity
                + " referent-generation=" + release.referentGeneration
                + " acquire-site=" + release.acquireSite
                + " queue-site=" + release.queueSite
                + " release-site=" + releaseSite);
        return true;
    }

    public void cancelQueuedOwnerRelease(PendingOwnerRelease release, String cancelSite) {
        completeQueuedOwnerRelease(release, cancelSite + " (cancelled)");
    }

    /** Record a non-scalar owner token for trace attribution only. */
    public synchronized void acquireTransientTraceOwner(String kind, String site) {
        if (kind == null || !refCountTrace || !REFCOUNT_TRACE_ENV) return;
        transientTraceOwners.computeIfAbsent(this, ignored -> new java.util.LinkedHashMap<>())
                .merge(kind + " @ " + site, 1, Integer::sum);
    }

    /** Release the matching trace-only non-scalar owner token. */
    public synchronized void releaseTransientTraceOwner(String kind, String site) {
        if (kind == null || !refCountTrace || !REFCOUNT_TRACE_ENV) return;
        java.util.LinkedHashMap<String, Integer> owners = transientTraceOwners.get(this);
        if (owners == null) return;
        String prefix = kind + " @ ";
        String matchingKey = null;
        for (String key : owners.keySet()) {
            if (key.startsWith(prefix)) {
                matchingKey = key;
                break;
            }
        }
        if (matchingKey == null) {
            System.err.println("[REFCOUNT-TRANSIENT] *** UNPAIRED RELEASE *** base="
                    + System.identityHashCode(this) + " kind=" + kind
                    + " release-site=" + site);
            return;
        }
        int count = owners.get(matchingKey);
        if (count == 1) owners.remove(matchingKey);
        else owners.put(matchingKey, count - 1);
        if (owners.isEmpty()) transientTraceOwners.remove(this);
    }

    /**
     * Return an assertion-boundary view of the trace-only owner ledger for
     * this referent.  This is intentionally a string rather than a graph of
     * runtime objects: diagnostics must not keep an owner, a pad, or a
     * deferred scalar alive merely by inspecting it.
     *
     * <p>The view is useful while a Perl test is still at the assertion that
     * observed an unexpected count.  Shutdown dumps are too late because a
     * queued decrement may already have drained and unrelated referents make
     * the output difficult to attribute.  Active entries are scalar-store
     * tokens; pending entries are the immutable provenance retained after a
     * token is queued for deferred release.</p>
     */
    public synchronized String ownerTraceSnapshot() {
        StringBuilder result = new StringBuilder();
        result.append("base=").append(System.identityHashCode(this))
                // Do not register a static trace identity merely because a
                // program queried this diagnostic with tracing disabled.
                // The diagnostic itself must remain observational in normal
                // runtimes.
                .append(" generation=").append(REFCOUNT_TRACE_ENV
                        ? traceReferentGeneration(this) : 0)
                .append(" refCount=").append(refCount)
                .append(" active=");
        java.util.LinkedHashMap<Integer, OwnerTrace> owners = traceOwners.get(this);
        if (owners == null || owners.isEmpty()) {
            result.append("[]");
        } else {
            result.append('[');
            boolean first = true;
            for (OwnerTrace owner : owners.values()) {
                if (!first) result.append(", ");
                first = false;
                result.append("scalar=").append(owner.scalarIdentity)
                        .append(" acquire=").append(owner.acquireSite);
            }
            result.append(']');
        }
        result.append(" state=").append(perlLifecycleState())
                .append(" destroyFired=").append(destroyFired)
                .append(" needsReDestroy=").append(needsReDestroy)
                .append(" hasWeakRefs=").append(WeakRefRegistry.hasWeakRefsTo(this))
                .append(" capturePads=");
        if (ownerSlots == null || ownerSlots.isEmpty()) {
            result.append("[]");
        } else {
            result.append('[');
            boolean first = true;
            for (PerlOwnerSlot slot : ownerSlots) {
                if (slot.kind() != PerlOwnerSlot.Kind.CLOSURE_PAD) continue;
                RuntimeScalar pad = slot.padCell();
                if (!first) result.append(", ");
                first = false;
                result.append("scalar=").append(System.identityHashCode(pad))
                        .append(" type=").append(pad.type)
                        .append(" captureCount=").append(pad.captureCount)
                        .append(" captureRefCountOwned=").append(pad.captureRefCountOwned())
                        .append(" scopeExited=").append(pad.scopeExited)
                        .append(" slotOwnsReferent=").append(pad.refCountOwned)
                        .append(" value=");
                if (pad.value instanceof RuntimeBase valueBase) {
                    result.append(valueBase.getClass().getSimpleName())
                            .append('#').append(System.identityHashCode(valueBase));
                } else if (pad.value == null) {
                    result.append("null");
                } else {
                    result.append(pad.value.getClass().getSimpleName());
                }
                result.append(" capturedBy=[");
                boolean firstCaptureOwner = true;
                for (PerlOwnerSlot padOwner : pad.ownerSlotSnapshot()) {
                    if (padOwner.kind() != PerlOwnerSlot.Kind.SCALAR_CAPTURE) continue;
                    if (!firstCaptureOwner) result.append(", ");
                    firstCaptureOwner = false;
                    RuntimeCode code = padOwner.captureOwner();
                    if (code == null) {
                        result.append("unknown");
                    } else {
                        result.append(System.identityHashCode(code)).append(':')
                                .append(code.packageName == null ? "" : code.packageName)
                                .append("::").append(code.subName == null ? "" : code.subName)
                                .append('@').append(code.cvStartFile == null ? "" : code.cvStartFile)
                                .append(':').append(code.cvStartLine);
                    }
                }
                result.append(']');
                RuntimeCode captureOwner = slot.captureOwner();
                if (captureOwner != null) {
                    result.append(" ownerCode=").append(System.identityHashCode(captureOwner))
                            .append(" name=")
                            .append(captureOwner.packageName == null ? "" : captureOwner.packageName)
                            .append("::")
                            .append(captureOwner.subName == null ? "" : captureOwner.subName)
                            .append(" source=")
                            .append(captureOwner.cvStartFile == null ? "" : captureOwner.cvStartFile)
                            .append(':').append(captureOwner.cvStartLine);
                }
            }
            result.append(']');
        }
        result.append(" ownerSlots=[");
        boolean firstOwnerSlot = true;
        for (PerlOwnerSlot ownerSlot : ownerSlotSnapshot()) {
            if (!ownerSlot.isActive()) continue;
            if (!firstOwnerSlot) result.append(", ");
            firstOwnerSlot = false;
            result.append(ownerSlot.kind()).append('#').append(ownerSlot.identity());
            int resourceOwnerIdentity = ownerSlot.resourceScalarIdentity();
            if (resourceOwnerIdentity != 0) {
                result.append(" resourceScalarId=").append(resourceOwnerIdentity);
                if (ownerSlot.resourceScalarOwner() == null) result.append(" carrierCollected");
            }
            RuntimeScalar owner = ownerSlot.countedScalarOwner();
            if (owner == null) owner = ownerSlot.untrackedScalarOwner();
            if (owner == null) owner = ownerSlot.scalarContentsOwner();
            if (owner == null) owner = ownerSlot.suspendedScalarOwner();
            if (owner == null) owner = ownerSlot.resourceScalarOwner();
            if (owner != null) {
                result.append(" scalar=").append(System.identityHashCode(owner))
                        .append(" type=").append(owner.type)
                        .append(" scopeExited=").append(owner.scopeExited)
                        .append(" owns=").append(owner.refCountOwned)
                        .append(" weak=").append(WeakRefRegistry.isweak(owner))
                        .append(" durable=").append(owner.hasLiveDurableStrongValueSlot())
                        .append(" transientArg=").append(owner.isTransientArgumentValueOwner())
                        .append(" localBinding=").append(owner.localBindingExists)
                        .append(" registeredLexical=").append(MyVarCleanupStack.isRegistered(owner))
                        .append(" packageRoot=").append(owner.isPackageGlobalRoot)
                        .append(" closureOwner=").append(owner.hasClosureCaptureOwner())
                        .append(" scalarRef=").append(owner.referencedByScalarReference)
                        .append(" codeSlot=").append(owner.hasCodeSlotBinding())
                        .append(" scalarContents=").append(owner.hasScalarReferenceContentsOwner())
                        .append(" scalarCellOwner=").append(owner.hasScalarCellOwner())
                        .append(" ioOwner=").append(owner.hasIoOwner())
                        .append(" pendingReturn=").append(owner.hasPendingReturnOwner())
                        .append(" packageScalarSlots=")
                        .append(owner.ownerSlotCount(PerlOwnerSlot.Kind.PACKAGE_SCALAR_SLOT))
                        .append(" globComponentSlots=")
                        .append(owner.ownerSlotCount(PerlOwnerSlot.Kind.GLOB_COMPONENT_SLOT))
                        .append(" argumentValueSlots=")
                        .append(owner.ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_VALUE))
                        .append(" argumentContainerSlots=")
                        .append(owner.ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_CONTAINER))
                        .append(" returnValueSlots=")
                        .append(owner.ownerSlotCount(PerlOwnerSlot.Kind.RETURN_VALUE))
                        .append(" tieHandlerSlots=")
                        .append(owner.ownerSlotCount(PerlOwnerSlot.Kind.TIE_HANDLER))
                        .append(" argumentTieHandlerSlots=")
                        .append(owner.ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_TIE_HANDLER))
                        .append(" packageNames=");
                appendPackageScalarNames(result, owner);
                result.append(" ownerClass=").append(owner.getClass().getSimpleName());
                result.append(" containerHistory=").append(owner.debugContainerOwners());
                RuntimeBase container = owner.containerOwner;
                if (container != null) {
                    result.append(" container=").append(container.getClass().getSimpleName())
                            .append('#').append(System.identityHashCode(container));
                    if (container instanceof RuntimeArray array) {
                        PerlRuntime runtime = PerlRuntime.currentOrNull();
                        boolean activeArgs = runtime != null
                                && runtime.executionState().argsStack.contains(array);
                        result.append(" arraySize=").append(array.elements.size())
                                .append(" aliased=").append(array.elementsAliased)
                                .append(" owned=").append(array.elementsOwned)
                                .append(" activeArgs=").append(activeArgs);
                        if (activeArgs) {
                            for (int depth = 0; ; depth++) {
                                RuntimeArray activeFrame = RuntimeCode.getActiveArgsAt(depth);
                                if (activeFrame == null) break;
                                if (activeFrame != array) continue;
                                RuntimeCode activeCode = RuntimeCode.getActiveCodeAt(depth);
                                result.append(" argsFrameDepth=").append(depth)
                                        .append(" activeCode=");
                                if (activeCode == null) {
                                    result.append("none");
                                } else {
                                    result.append(activeCode.packageName).append("::")
                                            .append(activeCode.subName)
                                            .append('@').append(activeCode.cvStartFile)
                                            .append(':').append(activeCode.cvStartLine);
                                }
                                break;
                            }
                        }
                        for (int i = 0; i < array.elements.size(); i++) {
                            if (array.elements.get(i) == owner) {
                                result.append(" index=").append(i);
                                break;
                            }
                        }
                        result.append(" arrayRefCount=").append(array.refCount)
                                .append(" arrayOwners=[");
                        boolean firstArrayOwner = true;
                        for (PerlOwnerSlot arrayOwner : array.ownerSlotSnapshot()) {
                            if (!arrayOwner.isActive()) continue;
                            if (!firstArrayOwner) result.append(", ");
                            firstArrayOwner = false;
                            result.append(arrayOwner.kind()).append('#').append(arrayOwner.identity());
                            RuntimeScalar arrayOwnerCell = arrayOwner.countedScalarOwner();
                            if (arrayOwnerCell == null) {
                                arrayOwnerCell = arrayOwner.untrackedScalarOwner();
                            }
                            if (arrayOwnerCell != null) {
                                result.append(" scalar=")
                                        .append(System.identityHashCode(arrayOwnerCell));
                            }
                        }
                        result.append(']');
                    } else if (container instanceof RuntimeHash hash) {
                        appendHashOwnerContext(result, hash, owner, " hash");
                        result.append(" hashOwners=[");
                        boolean firstHashOwner = true;
                        for (PerlOwnerSlot hashOwner : hash.ownerSlotSnapshot()) {
                            if (!hashOwner.isActive()) continue;
                            if (!firstHashOwner) result.append(", ");
                            firstHashOwner = false;
                            result.append(hashOwner.kind()).append('#')
                                    .append(hashOwner.identity());
                            RuntimeScalar hashOwnerCell = hashOwner.countedScalarOwner();
                            if (hashOwnerCell == null) {
                                hashOwnerCell = hashOwner.untrackedScalarOwner();
                            }
                            if (hashOwnerCell != null) {
                                result.append(" scalar=")
                                        .append(System.identityHashCode(hashOwnerCell))
                                        .append(" ownerCellOwnsCount=")
                                        .append(hashOwnerCell.refCountOwned)
                                        .append(" ownerCellLocalBinding=")
                                        .append(hashOwnerCell.localBindingExists)
                                        .append(" ownerCellScopeExited=")
                                        .append(hashOwnerCell.scopeExited)
                                        .append(" ownerCellPackageRoot=")
                                        .append(hashOwnerCell.isPackageGlobalRoot)
                                        .append(" ownerCellPackageScalarSlots=")
                                        .append(hashOwnerCell.ownerSlotCount(
                                                PerlOwnerSlot.Kind.PACKAGE_SCALAR_SLOT))
                                        .append(" ownerCellClosure=")
                                        .append(hashOwnerCell.hasClosureCaptureOwner())
                                        .append(" ownerCellPackageNames=");
                                appendPackageScalarNames(result, hashOwnerCell);
                                result.append(" ownerCellCountedSlot=");
                                PerlOwnerSlot countedCellOwner = hashOwnerCell.countedOwnerSlot();
                                if (countedCellOwner == null) result.append("none");
                                else result.append(countedCellOwner.kind()).append('#')
                                        .append(countedCellOwner.identity())
                                        .append(countedCellOwner.isActive() ? ":active" : ":inactive");
                                result.append(" ownerCellReferent=");
                                if (hashOwnerCell.value instanceof RuntimeBase cellReferent) {
                                    result.append(cellReferent.getClass().getSimpleName())
                                            .append('#').append(System.identityHashCode(cellReferent))
                                            .append("/refCount=").append(cellReferent.refCount);
                                } else {
                                    result.append("none");
                                }
                                RuntimeBase ownerContainer = hashOwnerCell.containerOwner;
                                if (ownerContainer != null) {
                                    result.append(" ownerContainer=")
                                            .append(ownerContainer.getClass().getSimpleName())
                                            .append('#').append(System.identityHashCode(ownerContainer));
                                    if (ownerContainer instanceof RuntimeHash ownerHash) {
                                        appendHashOwnerContext(result, ownerHash,
                                                hashOwnerCell, " ownerHash");
                                    }
                                }
                            }
                        }
                        result.append(']');
                    }
                }
                if (owner.isPackageGlobalRoot) result.append(" packageRoot");
                if (owner.localBindingExists) result.append(" localBinding");
            }
        }
        result.append(']');
        result.append(" pending=");
        java.util.ArrayList<PendingOwnerRelease> pending = pendingTraceOwnerReleases.get(this);
        if (pending == null || pending.isEmpty()) {
            result.append("[]");
        } else {
            result.append('[');
            for (int i = 0; i < pending.size(); i++) {
                if (i != 0) result.append(", ");
                PendingOwnerRelease release = pending.get(i);
                if (release.ownerSlotRelease != null) {
                    result.append("ownerSlot=").append(release.ownerSlotRelease.ownerSlotIdentity())
                            .append(" sequence=").append(release.ownerSlotRelease.sequence())
                            .append(" kind=").append(release.ownerSlotRelease.kind());
                } else {
                    result.append("scalar=").append(release.scalarIdentity)
                            .append(" generation=").append(release.referentGeneration)
                            .append(" acquire=").append(release.acquireSite)
                            .append(" queued=").append(release.queueSite);
                }
            }
            result.append(']');
        }
        result.append(" transient=");
        java.util.LinkedHashMap<String, Integer> transientOwners = transientTraceOwners.get(this);
        if (transientOwners == null || transientOwners.isEmpty()) {
            result.append("[]");
        } else {
            result.append('[');
            boolean first = true;
            for (java.util.Map.Entry<String, Integer> owner : transientOwners.entrySet()) {
                if (!first) result.append(", ");
                first = false;
                result.append(owner.getKey()).append(" count=").append(owner.getValue());
            }
            result.append(']');
        }
        result.append(" semanticCaptureOwners=").append(semanticCaptureOwnerCount());
        result.append(" matchingArgumentFrames=[");
        boolean firstMatchingArgumentFrame = true;
        int argumentFrameDepth = 0;
        for (RuntimeArray argumentFrame : RuntimeCode.snapshotArgsStack()) {
            boolean matches = false;
            for (RuntimeScalar argument : argumentFrame.elements) {
                if (argument != null && argument.value == this) {
                    matches = true;
                    break;
                }
            }
            if (matches) {
                if (!firstMatchingArgumentFrame) result.append(", ");
                firstMatchingArgumentFrame = false;
                RuntimeCode activeCode = RuntimeCode.getActiveCodeAt(argumentFrameDepth);
                result.append(argumentFrameDepth).append(':');
                if (activeCode == null) {
                    result.append("none");
                } else {
                    result.append(activeCode.packageName).append("::")
                            .append(activeCode.subName)
                            .append('@').append(activeCode.cvStartFile)
                            .append(':').append(activeCode.cvStartLine);
                }
            }
            argumentFrameDepth++;
        }
        result.append(']');
        return result.toString();
    }

    private static void appendHashOwnerContext(StringBuilder result, RuntimeHash hash,
                                               RuntimeScalar owner, String prefix) {
        result.append(prefix).append("Size=").append(hash.elements.size())
                .append(prefix).append("RefCount=").append(hash.refCount)
                .append(prefix).append("ScopeExited=").append(hash.scopeExited)
                .append(prefix).append("BlessId=").append(hash.blessId)
                .append(prefix).append("Class=").append(NameNormalizer.getBlessStr(hash.blessId))
                .append(prefix).append("DestroyFired=").append(hash.destroyFired)
                .append(prefix).append("NeedsReDestroy=").append(hash.needsReDestroy)
                .append(prefix).append("LocalBinding=").append(hash.localBindingExists)
                .append(prefix).append("PerlState=").append(hash.perlLifecycleState())
                .append(prefix).append("OwnerSlots=[");
        boolean firstOwner = true;
        for (PerlOwnerSlot ownerSlot : hash.ownerSlotSnapshot()) {
            if (!ownerSlot.isActive()) continue;
            if (!firstOwner) result.append(',');
            firstOwner = false;
            result.append(ownerSlot.kind()).append('#').append(ownerSlot.identity());
            RuntimeScalar ownerCell = ownerSlot.countedScalarOwner();
            if (ownerCell == null) ownerCell = ownerSlot.untrackedScalarOwner();
            if (ownerCell != null) {
                result.append(":scalar=").append(System.identityHashCode(ownerCell))
                        .append(":ownsCount=").append(ownerCell.refCountOwned)
                        .append(":localBinding=").append(ownerCell.localBindingExists)
                        .append(":scopeExited=").append(ownerCell.scopeExited)
                        .append(":packageRoot=").append(ownerCell.isPackageGlobalRoot)
                        .append(":packageScalarSlots=").append(ownerCell.ownerSlotCount(
                                PerlOwnerSlot.Kind.PACKAGE_SCALAR_SLOT))
                        .append(":closure=").append(ownerCell.hasClosureCaptureOwner())
                        .append(":packageNames=");
                appendPackageScalarNames(result, ownerCell);
                result.append(":value=");
                if (ownerCell.value instanceof RuntimeBase valueBase) {
                    result.append(valueBase.getClass().getSimpleName()).append('#')
                            .append(System.identityHashCode(valueBase));
                    if (REFCOUNT_TRACE_ENV) {
                        result.append("/generation=").append(traceReferentGeneration(valueBase));
                    }
                    result.append("/refCount=").append(valueBase.refCount);
                } else {
                    result.append("none");
                }
                if (ownerCell instanceof RuntimeBaseProxy proxy) {
                    result.append(":proxyClass=").append(ownerCell.getClass().getSimpleName())
                            .append(":proxyHasLvalue=").append(proxy.hasLvalue())
                            .append(":proxyLiveValue=").append(proxy.hasLivePerlValueOwner())
                            .append(":proxyLivePersistentValue=")
                            .append(proxy.hasLivePerlValueOwner(true));
                    RuntimeBase proxyParent = proxy instanceof RuntimeHashProxyEntry hashProxy
                            ? hashProxy.getParent()
                            : proxy instanceof RuntimeArrayProxyEntry arrayProxy
                                    ? arrayProxy.getParent() : null;
                    if (proxyParent != null) {
                        result.append(":proxyParent=")
                                .append(proxyParent.getClass().getSimpleName()).append('#')
                                .append(System.identityHashCode(proxyParent))
                                .append("/refCount=").append(proxyParent.refCount)
                                .append("/state=").append(proxyParent.perlLifecycleState())
                                .append("/perOwner=").append(proxyParent.hasPerlStrongOwnerIdentity())
                                .append("/persistentOwner=")
                                .append(proxyParent.hasPersistentPerlStrongOwnerIdentity())
                                .append("/registered=").append(MyVarCleanupStack.isRegistered(proxyParent))
                                .append("/global=")
                                .append(GlobalVariable.findGlobalAggregateName(proxyParent));
                    }
                }
                RuntimeBase cellContainer = ownerCell.containerOwner;
                if (cellContainer != null) {
                    result.append(":container=")
                            .append(cellContainer.getClass().getSimpleName()).append('#')
                            .append(System.identityHashCode(cellContainer));
                    result.append(":globalContainer=")
                            .append(GlobalVariable.findGlobalAggregateName(cellContainer));
                    if (REFCOUNT_TRACE_ENV) {
                        result.append("/generation=").append(traceReferentGeneration(cellContainer));
                    }
                    if (cellContainer instanceof RuntimeHash cellHash) {
                        result.append("/refCount=").append(cellHash.refCount)
                                .append("/state=").append(cellHash.perlLifecycleState())
                                .append("/keys=[");
                        boolean firstKey = true;
                        for (java.util.Map.Entry<String, RuntimeScalar> entry
                                : cellHash.elements.entrySet()) {
                            if (entry.getValue() != ownerCell) continue;
                            if (!firstKey) result.append(',');
                            firstKey = false;
                            result.append(entry.getKey());
                        }
                        result.append(']');
                    } else if (cellContainer instanceof RuntimeArray cellArray) {
                        result.append("/refCount=").append(cellArray.refCount)
                                .append("/state=").append(cellArray.perlLifecycleState())
                                .append("/scopeExited=").append(cellArray.scopeExited)
                                .append("/localBinding=").append(cellArray.localBindingExists)
                                .append("/elementsAliased=").append(cellArray.elementsAliased)
                                .append("/elementsOwned=").append(cellArray.elementsOwned)
                                .append("/packageRoot=").append(cellArray.isPackageGlobalRoot)
                                .append("/hasPerlOwner=").append(cellArray.hasPerlStrongOwner())
                                .append("/size=").append(cellArray.elements.size())
                                .append("/ownerSlots=[");
                        boolean firstArraySlot = true;
                        for (PerlOwnerSlot arraySlot : cellArray.ownerSlotSnapshot()) {
                            if (!arraySlot.isActive()) continue;
                            if (!firstArraySlot) result.append(',');
                            firstArraySlot = false;
                            result.append(arraySlot.kind()).append('#').append(arraySlot.identity());
                            RuntimeScalar arrayOwnerCell = arraySlot.countedScalarOwner();
                            if (arrayOwnerCell == null) {
                                arrayOwnerCell = arraySlot.untrackedScalarOwner();
                            }
                            if (arrayOwnerCell != null) {
                                result.append(":scalar=")
                                        .append(System.identityHashCode(arrayOwnerCell))
                                        .append(":weak=").append(WeakRefRegistry.isweak(arrayOwnerCell))
                                        .append(":owns=").append(arrayOwnerCell.refCountOwned)
                                        .append(":scopeExited=").append(arrayOwnerCell.scopeExited)
                                        .append(":value=");
                                if (arrayOwnerCell.value instanceof RuntimeBase arrayValue) {
                                    result.append(arrayValue.getClass().getSimpleName())
                                            .append('#').append(System.identityHashCode(arrayValue));
                                } else {
                                    result.append(arrayOwnerCell.value == null ? "null"
                                            : arrayOwnerCell.value.getClass().getSimpleName());
                                }
                                RuntimeBase parentContainer = arrayOwnerCell.containerOwner;
                                if (parentContainer != null) {
                                    result.append(":parent=")
                                            .append(parentContainer.getClass().getSimpleName())
                                            .append('#').append(System.identityHashCode(parentContainer));
                                    if (parentContainer instanceof RuntimeArray parentArray) {
                                        PerlRuntime runtime = PerlRuntime.currentOrNull();
                                        result.append("/size=").append(parentArray.elements.size())
                                                .append("/activeArgs=").append(runtime != null
                                                        && runtime.executionState().argsStack.contains(parentArray));
                                        for (int i = 0; i < parentArray.elements.size(); i++) {
                                            if (parentArray.elements.get(i) == arrayOwnerCell) {
                                                result.append("/index=").append(i);
                                                break;
                                            }
                                        }
                                        result.append("/blessId=").append(parentArray.blessId)
                                                .append("/class=")
                                                .append(NameNormalizer.getBlessStr(parentArray.blessId))
                                                .append("/ownerPaths=[");
                                        boolean firstParentOwner = true;
                                        for (PerlOwnerSlot parentSlot : parentArray.ownerSlotSnapshot()) {
                                            if (!parentSlot.isActive()) continue;
                                            if (!firstParentOwner) result.append(',');
                                            firstParentOwner = false;
                                            result.append(parentSlot.kind()).append('#')
                                                    .append(parentSlot.identity());
                                            RuntimeScalar parentOwnerCell = parentSlot.countedScalarOwner();
                                            if (parentOwnerCell == null) {
                                                parentOwnerCell = parentSlot.untrackedScalarOwner();
                                            }
                                            if (parentOwnerCell == null) continue;
                                            result.append(":scalar=")
                                                    .append(System.identityHashCode(parentOwnerCell))
                                                    .append(":type=").append(parentOwnerCell.type)
                                                    .append(":value=");
                                            if (parentOwnerCell.value instanceof RuntimeBase parentValue) {
                                                result.append(parentValue.getClass().getSimpleName())
                                                        .append('#').append(System.identityHashCode(parentValue));
                                            } else {
                                                result.append(parentOwnerCell.value == null ? "null"
                                                        : parentOwnerCell.value.getClass().getSimpleName());
                                            }
                                            RuntimeBase rootContainer = parentOwnerCell.containerOwner;
                                            if (rootContainer != null) {
                                                result.append(":root=")
                                                        .append(rootContainer.getClass().getSimpleName())
                                                        .append('#').append(System.identityHashCode(rootContainer));
                                                if (rootContainer instanceof RuntimeArray rootArray) {
                                                    result.append("/size=").append(rootArray.elements.size())
                                                            .append("/activeArgs=").append(runtime != null
                                                                    && runtime.executionState().argsStack.contains(rootArray));
                                                    for (int i = 0; i < rootArray.elements.size(); i++) {
                                                        if (rootArray.elements.get(i) == parentOwnerCell) {
                                                            result.append("/index=").append(i);
                                                            break;
                                                        }
                                                    }
                                                } else if (rootContainer instanceof RuntimeHash rootHash) {
                                                    result.append("/blessId=").append(rootHash.blessId)
                                                            .append("/class=")
                                                            .append(NameNormalizer.getBlessStr(rootHash.blessId))
                                                            .append("/size=").append(rootHash.elements.size())
                                                            .append("/refCount=").append(rootHash.refCount)
                                                            .append("/keys=[");
                                                    boolean firstRootKey = true;
                                                    for (java.util.Map.Entry<String, RuntimeScalar> rootEntry
                                                            : rootHash.elements.entrySet()) {
                                                        if (rootEntry.getValue() != parentOwnerCell) continue;
                                                        if (!firstRootKey) result.append(',');
                                                        firstRootKey = false;
                                                        result.append(rootEntry.getKey());
                                                    }
                                                    result.append("]/ownerPaths=[");
                                                    boolean firstRootOwner = true;
                                                    for (PerlOwnerSlot rootSlot : rootHash.ownerSlotSnapshot()) {
                                                        if (!rootSlot.isActive()) continue;
                                                        if (!firstRootOwner) result.append(',');
                                                        firstRootOwner = false;
                                                        result.append(rootSlot.kind()).append('#')
                                                                .append(rootSlot.identity());
                                                        RuntimeScalar rootOwnerCell = rootSlot.countedScalarOwner();
                                                        if (rootOwnerCell == null) {
                                                            rootOwnerCell = rootSlot.untrackedScalarOwner();
                                                        }
                                                        if (rootOwnerCell == null) continue;
                                                        result.append(":scalar=")
                                                                .append(System.identityHashCode(rootOwnerCell))
                                                                .append(":value=");
                                                        if (rootOwnerCell.value instanceof RuntimeBase rootValue) {
                                                            result.append(rootValue.getClass().getSimpleName())
                                                                    .append('#').append(System.identityHashCode(rootValue));
                                                        } else {
                                                            result.append(rootOwnerCell.value == null ? "null"
                                                                    : rootOwnerCell.value.getClass().getSimpleName());
                                                        }
                                                        RuntimeBase rootParent = rootOwnerCell.containerOwner;
                                                        if (rootParent != null) {
                                                            result.append(":parent=")
                                                                    .append(rootParent.getClass().getSimpleName())
                                                                    .append('#').append(System.identityHashCode(rootParent));
                                                            if (rootParent instanceof RuntimeArray rootParentArray) {
                                                                result.append("/size=")
                                                                        .append(rootParentArray.elements.size())
                                                                        .append("/activeArgs=").append(runtime != null
                                                                                && runtime.executionState().argsStack
                                                                                        .contains(rootParentArray));
                                                            } else if (rootParent instanceof RuntimeHash rootParentHash) {
                                                                result.append("/blessId=")
                                                                        .append(rootParentHash.blessId)
                                                                        .append("/class=")
                                                                        .append(NameNormalizer.getBlessStr(
                                                                                rootParentHash.blessId));
                                                                result.append("/ownerSlots=[");
                                                                boolean firstCursorOwner = true;
                                                                for (PerlOwnerSlot cursorSlot
                                                                        : rootParentHash.ownerSlotSnapshot()) {
                                                                    if (!cursorSlot.isActive()) continue;
                                                                    if (!firstCursorOwner) result.append(',');
                                                                    firstCursorOwner = false;
                                                                    result.append(cursorSlot.kind()).append('#')
                                                                            .append(cursorSlot.identity());
                                                                    RuntimeScalar cursorOwnerCell =
                                                                            cursorSlot.countedScalarOwner();
                                                                    if (cursorOwnerCell == null) {
                                                                        cursorOwnerCell = cursorSlot.untrackedScalarOwner();
                                                                    }
                                                                    if (cursorOwnerCell != null) {
                                                                        result.append(":cell=")
                                                                                .append(System.identityHashCode(cursorOwnerCell))
                                                                                .append(":owns=")
                                                                                .append(cursorOwnerCell.refCountOwned)
                                                                                .append(":value=");
                                                                        if (cursorOwnerCell.value instanceof RuntimeBase cursorValue) {
                                                                            result.append(cursorValue.getClass().getSimpleName())
                                                                                    .append('#')
                                                                                    .append(System.identityHashCode(cursorValue));
                                                                        } else {
                                                                            result.append(cursorOwnerCell.value == null
                                                                                    ? "null"
                                                                                    : cursorOwnerCell.value.getClass()
                                                                                            .getSimpleName());
                                                                        }
                                                                        RuntimeBase cursorOwnerContainer =
                                                                                cursorOwnerCell.containerOwner;
                                                                        if (cursorOwnerContainer != null) {
                                                                            result.append(":container=")
                                                                                    .append(cursorOwnerContainer.getClass()
                                                                                            .getSimpleName())
                                                                                    .append('#')
                                                                                    .append(System.identityHashCode(
                                                                                            cursorOwnerContainer));
                                                                            if (cursorOwnerContainer instanceof RuntimeHash
                                                                                    cursorOwnerHash) {
                                                                                result.append(":keys=[");
                                                                                boolean firstCursorKey = true;
                                                                                for (java.util.Map.Entry<String,
                                                                                        RuntimeScalar> cursorEntry
                                                                                        : cursorOwnerHash.elements
                                                                                                .entrySet()) {
                                                                                    if (cursorEntry.getValue()
                                                                                            != cursorOwnerCell) continue;
                                                                                    if (!firstCursorKey) {
                                                                                        result.append(',');
                                                                                    }
                                                                                    firstCursorKey = false;
                                                                                    result.append(cursorEntry.getKey());
                                                                                }
                                                                                result.append(']');
                                                                            }
                                                                        }
                                                                    }
                                                                }
                                                                result.append(']');
                                                                result.append("/keys=[");
                                                                boolean firstKey = true;
                                                                for (java.util.Map.Entry<String, RuntimeScalar> entry
                                                                        : rootParentHash.elements.entrySet()) {
                                                                    if (entry.getValue() != rootOwnerCell) continue;
                                                                    if (!firstKey) result.append(',');
                                                                    firstKey = false;
                                                                    result.append(entry.getKey());
                                                                }
                                                                result.append(']');
                                                            }
                                                        }
                                                    }
                                                    result.append(']');
                                                }
                                            }
                                        }
                                        result.append(']');
                                    } else if (parentContainer instanceof RuntimeHash parentHash) {
                                        result.append("/blessId=").append(parentHash.blessId)
                                                .append("/class=")
                                                .append(NameNormalizer.getBlessStr(parentHash.blessId));
                                        result.append("/refCount=").append(parentHash.refCount)
                                                .append("/state=").append(parentHash.perlLifecycleState())
                                                .append("/ownerSlots=[");
                                        boolean firstContainerOwner = true;
                                        for (PerlOwnerSlot containerSlot : parentHash.ownerSlotSnapshot()) {
                                            if (!containerSlot.isActive()) continue;
                                            if (!firstContainerOwner) result.append(',');
                                            firstContainerOwner = false;
                                            result.append(containerSlot.kind()).append('#')
                                                    .append(containerSlot.identity());
                                            RuntimeScalar containerCell = containerSlot.countedScalarOwner();
                                            if (containerCell == null) {
                                                containerCell = containerSlot.untrackedScalarOwner();
                                            }
                                            if (containerCell != null) {
                                                result.append(":cell=")
                                                        .append(System.identityHashCode(containerCell))
                                                        .append(":owns=").append(containerCell.refCountOwned)
                                                        .append(":value=");
                                                if (containerCell.value instanceof RuntimeBase containerValue) {
                                                    result.append(containerValue.getClass().getSimpleName())
                                                            .append('#').append(System.identityHashCode(containerValue));
                                                } else {
                                                    result.append(containerCell.value == null ? "null"
                                                            : containerCell.value.getClass().getSimpleName());
                                                }
                                                RuntimeBase ownerContainer = containerCell.containerOwner;
                                                if (ownerContainer != null) {
                                                    result.append(":container=")
                                                            .append(ownerContainer.getClass().getSimpleName())
                                                            .append('#').append(System.identityHashCode(ownerContainer));
                                                    if (ownerContainer instanceof RuntimeHash ownerHash) {
                                                        result.append(":keys=");
                                                        for (java.util.Map.Entry<String, RuntimeScalar> ownerEntry
                                                                : ownerHash.elements.entrySet()) {
                                                            if (ownerEntry.getValue() == containerCell) {
                                                                result.append(ownerEntry.getKey());
                                                                break;
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        result.append("]");
                                        result.append("/keys=[");
                                        boolean firstParentKey = true;
                                        for (java.util.Map.Entry<String, RuntimeScalar> parentEntry
                                                : parentHash.elements.entrySet()) {
                                            if (parentEntry.getValue() != arrayOwnerCell) continue;
                                            if (!firstParentKey) result.append(',');
                                            firstParentKey = false;
                                            result.append(parentEntry.getKey());
                                        }
                                        result.append(']');
                                    }
                                }
                            }
                        }
                        result.append(']');
                    }
                }
            }
        }
        result.append(']')
                .append(prefix).append("Keys=[");
        boolean firstKey = true;
        for (java.util.Map.Entry<String, RuntimeScalar> entry : hash.elements.entrySet()) {
            if (entry.getValue() != owner) continue;
            if (!firstKey) result.append(", ");
            firstKey = false;
            result.append(entry.getKey());
        }
        result.append(']');
    }

    private static void appendPackageScalarNames(StringBuilder result, RuntimeScalar owner) {
        result.append('[');
        boolean first = true;
        for (java.util.Map.Entry<String, RuntimeScalar> entry
                : GlobalVariable.globalVariables.entrySet()) {
            if (entry.getValue() != owner) continue;
            if (!first) result.append(',');
            first = false;
            result.append(entry.getKey());
        }
        result.append(']');
    }

    public static void dumpTraceOwners() {
        if (!REFCOUNT_TRACE_ENV) return;
        for (java.util.Map.Entry<RuntimeBase, java.util.LinkedHashMap<Integer, OwnerTrace>> e
                : traceOwners.entrySet()) {
            RuntimeBase b = e.getKey();
            if (e.getValue().isEmpty()) continue;
            System.err.println("[REFCOUNT-OWNERS] base=" + System.identityHashCode(b)
                + " (" + b.getClass().getSimpleName() + ")"
                + " blessId=" + b.blessId
                + " refCount=" + b.refCount
                + " owners=" + e.getValue().size());
            for (java.util.Map.Entry<Integer, OwnerTrace> own : e.getValue().entrySet()) {
                System.err.println("    owner=" + own.getKey() + " from " + own.getValue().acquireSite);
            }
            System.err.println("    " + b.ownerTraceSnapshot());
        }
        for (java.util.Map.Entry<RuntimeBase, java.util.ArrayList<PendingOwnerRelease>> e
                : pendingTraceOwnerReleases.entrySet()) {
            RuntimeBase b = e.getKey();
            for (PendingOwnerRelease release : e.getValue()) {
                System.err.println("[REFCOUNT-PENDING-OWNER] base=" + System.identityHashCode(b)
                        + " scalar=" + release.scalarIdentity
                        + " referent-generation=" + release.referentGeneration
                        + " acquire-site=" + release.acquireSite
                        + " queue-site=" + release.queueSite
                        + " release-site=<pending>");
            }
        }
    }

    /**
     * True if this container (hash or array) was created as a named variable
     * ({@code my %hash} or {@code my @array}) and a reference to it was created
     * via the {@code \} operator. This flag indicates that a JVM local variable
     * slot holds a strong reference that is NOT counted in {@code refCount}.
     * <p>
     * When {@code refCount} reaches 0, this flag prevents premature destruction:
     * the local variable may still be alive, so the container is not truly
     * unreferenced. The flag is cleared by {@code scopeExitCleanupHash/Array}
     * when the local variable's scope ends, allowing subsequent refCount==0
     * to correctly trigger callDestroy.
     */
    public boolean localBindingExists = false;

    /**
     * True once a scalar/container slot has taken a counted reference to this
     * base. If later refcount drift leaves the count at zero during scope
     * cleanup, this lets queueing verify that the scalar still has its exact
     * counted owner slot.
     */
    public boolean hadCountedReference = false;

    /**
     * True once DESTROY has been called for this object. Perl 5 semantics:
     * if an object is resurrected by DESTROY (stored somewhere during DESTROY),
     * and its refCount later reaches 0 again, DESTROY is NOT called a second time.
     * The object is simply freed with weak ref clearing and cascading cleanup.
     * This prevents infinite DESTROY cycles from self-referential patterns like
     * Schema::DESTROY re-attaching to a ResultSource.
     */
    public boolean destroyFired = false;

    /**
     * Phase 3 (refcount_alignment_plan.md): True while DESTROY is actively
     * running on this object. Used as a re-entry guard: when refCount drops
     * to 0 during the DESTROY body (via deferred decrements from MortalList
     * flush, closure releases, etc.), the caller transitions refCount to
     * MIN_VALUE and calls callDestroy. callDestroy detects
     * {@code currentlyDestroying == true} and restores refCount to 0 (so
     * subsequent stores can still track refs) then returns without entering
     * the Perl DESTROY body a second time.
     */
    public boolean currentlyDestroying = false;

    /**
     * Phase 3 (refcount_alignment_plan.md): True when a previous DESTROY
     * body left the object with a strong reference count > 0 (resurrection
     * via an escaped strong ref). Matches Perl 5's semantics for
     * re-invoking DESTROY when the resurrected object is finally released.
     * Checked in callDestroy to decide whether to invoke Perl DESTROY a
     * second time. Required for DBIC detected_reinvoked_destructor pattern
     * (t/storage/txn_scope_guard.t test 18).
     */
    public boolean needsReDestroy = false;

    /**
     * Global flag: true once any object has been blessed (blessId set to non-zero).
     * Used by MortalList.scopeExitCleanupArray/Hash to skip expensive container
     * walks when no blessed objects have ever been created in this JVM instance.
     * Once set to true, it stays true forever (conservative but safe).
     */
    public static boolean blessedObjectExists() {
        return PerlRuntime.current().lifecycleState.blessedObjectExists;
    }

    static void noteBlessedObject() {
        PerlRuntime.current().lifecycleState.blessedObjectExists = true;
    }

    /**
     * Adds this entity to the specified RuntimeList.
     *
     * @param list the RuntimeList to which this entity will be added
     */
    public void addToList(RuntimeList list) {
        list.add(this);
    }

    /**
     * Adds itself to a RuntimeArray.
     *
     * @param array the RuntimeArray object to which this entity will be added
     */
    public abstract void addToArray(RuntimeArray array);

    /**
     * Retrieves a RuntimeScalar instance.
     *
     * @return a RuntimeScalar object representing the scalar value
     */
    public abstract RuntimeScalar scalar();

    /**
     * Retrieves a RuntimeList instance.
     * This is always called at the end of a subroutine to transform the return value to RuntimeList.
     *
     * @return a RuntimeList object representing the list of elements
     */
    public abstract RuntimeList getList();

    /**
     * Retrieves the array value of the object as aliases.
     * This method initializes a new RuntimeArray and sets it as the alias for this entity.
     *
     * @return a RuntimeArray representing the array of aliases for this entity
     */
    public RuntimeArray getArrayOfAlias() {
        RuntimeArray arr = new RuntimeArray();
        this.setArrayOfAlias(arr);
        arr.elementsAliased = true;
        arr.elementsOwned = arr.ownedAliasElements != null && !arr.ownedAliasElements.isEmpty();
        return arr;
    }

    /**
     * Returns the iterator used by an implicit-topic foreach loop.
     * Non-array list expressions retain their evaluated membership snapshot.
     */
    public Iterator<RuntimeScalar> foreachAliasIterator() {
        return getArrayOfAlias().iterator();
    }

    /**
     * Retrieves the argument array for {@code goto &sub}. Most values use
     * ordinary aliasing, but RuntimeArray overrides this to transfer ownership
     * of any refs inserted into the current frame's {@code @_}.
     */
    public RuntimeArray getTailCallArrayOfAlias() {
        return getArrayOfAlias();
    }

    /**
     * Gets the total number of elements in all elements of the list as a RuntimeScalar.
     * This method provides a count of elements, useful for determining the size of collections.
     *
     * @return a RuntimeScalar representing the count of elements
     */
    public RuntimeScalar count() {
        return new RuntimeScalar(countElements());
    }

    /**
     * Abstract method to set the array of aliases for this entity.
     * Subclasses should provide an implementation for this method.
     *
     * @param arr the RuntimeArray to be set as the array of aliases
     */
    public abstract RuntimeArray setArrayOfAlias(RuntimeArray arr);

    /**
     * Abstract method to count the elements within this entity.
     * Subclasses should provide an implementation for this method.
     *
     * @return the number of elements as an integer
     */
    public abstract int countElements();

    public void setBlessId(int blessId) {
        int previousBlessId = this.blessId;
        this.blessId = blessId;
        if (blessId != 0) noteBlessedObject();
        if (previousBlessId != blessId) refreshBlessedOwnerValueMembership();
    }

    private void refreshBlessedOwnerValueMembership() {
        for (PerlOwnerSlot slot : ownerSlotSnapshot()) {
            RuntimeScalar ownerCell = slot.countedScalarOwner();
            if (ownerCell == null && slot.kind() == PerlOwnerSlot.Kind.UNTRACKED_REFERENCE) {
                ownerCell = slot.untrackedScalarOwner();
            }
            if (ownerCell != null) ownerCell.refreshDestroyableHashMembership();
        }
    }

    /**
     * Gets the first element of the list.
     * For arrays and hashes, returns their first element using iteration.
     *
     * @return The first element as a RuntimeBase, or `undef` if empty
     */
    public RuntimeScalar getFirst() {
        Iterator<RuntimeScalar> iterator = this.iterator();
        if (iterator.hasNext()) {
            return iterator.next();
        }
        return scalarUndef;
    }

    public String toStringRef() {
        registerReferenceAddress();
        return this.toString();
    }

    protected final String referenceAddressHex() {
        return Long.toHexString(PerlRuntime.referenceAddress(this));
    }

    protected final void registerReferenceAddress() {
        PerlRuntime runtime = PerlRuntime.currentOrNull();
        if (runtime != null) {
            runtime.registerReferenceAddress(this);
        }
    }

    public double getDoubleRef() {
        return this.hashCode();
    }

    /**
     * Retrieves the boolean value of the object.
     *
     * @return a boolean representing the truthiness of the object
     */
    public abstract boolean getBoolean();

    /**
     * Boolean conversion with lexical operator overloading disabled.
     * Aggregate runtime values have no overload dispatch of their own, so the
     * default implementation is identical to ordinary boolean conversion.
     */
    public boolean getBooleanNoOverload() {
        return getBoolean();
    }

    /**
     * Retrieves the defined boolean value of the object.
     *
     * @return a boolean indicating whether the object is defined
     */
    public abstract boolean getDefinedBoolean();

    /**
     * Creates a reference to the current object.
     *
     * @return a RuntimeScalar representing the reference
     */
    public abstract RuntimeScalar createReference();

    /**
     * Creates a reference for an operation that only inspects its target.
     * Aggregate element proxies override this so {@code tied $hash{missing}}
     * and {@code untie $hash{missing}} do not materialize a hash slot.
     */
    public RuntimeScalar createReferenceNoVivify() {
        return createReference();
    }

    /**
     * Creates a reference and tracks refCounts for contained elements.
     * Used for anonymous array/hash construction ([...], {...}) where elements
     * need refCount tracking to prevent premature destruction of referents.
     * Default implementation delegates to createReference().
     *
     * @return a RuntimeScalar representing the reference
     */
    public RuntimeScalar createReferenceWithTrackedElements() {
        return createReference();
    }

    /**
     * Undefines the elements of the object.
     *
     * @return the object after undefining its elements
     */
    public abstract RuntimeBase undefine();

    /**
     * Adds itself to a RuntimeScalar.
     *
     * @param scalar the RuntimeScalar object to which this entity will be added
     * @return the updated RuntimeScalar object
     */
    public abstract RuntimeScalar addToScalar(RuntimeScalar scalar);

    /**
     * Sets itself from a RuntimeList.
     *
     * @param list the RuntimeList object from which this entity will be set
     * @return the updated RuntimeArray object
     */
    public abstract RuntimeArray setFromList(RuntimeList list);

    /**
     * Retrieves the result of keys() as a RuntimeArray instance.
     *
     * @return a RuntimeArray object representing the keys
     */
    public abstract RuntimeArray keys();

    /**
     * Context-aware keys() operator.
     *
     * <p>Default implementation materializes the key list via {@link #keys()}.
     * Subclasses may override to avoid allocation in scalar/void contexts.</p>
     */
    public RuntimeBase keys(int ctx) {
        RuntimeArray list = keys();
        if (ctx == RuntimeContextType.SCALAR) {
            return list.scalar();
        }
        return list;
    }

    /** Return the scalar value used when {@code keys} is tested for truth. */
    public RuntimeScalar keysBoolean() {
        return scalar();
    }

    /**
     * Retrieves the result of values() as a RuntimeArray instance.
     *
     * @return a RuntimeArray object representing the values
     */
    public abstract RuntimeArray values();

    /**
     * Retrieves the result of each() as a RuntimeList instance.
     *
     * @return a RuntimeList object representing the key-value pairs
     */
    public abstract RuntimeList each(int ctx);

    /**
     * Performs the chop operation on the object.
     *
     * @return a RuntimeScalar representing the result of the chop operation
     */
    public abstract RuntimeScalar chop();

    /**
     * Performs the chomp operation on the object.
     *
     * @return a RuntimeScalar representing the result of the chomp operation
     */
    public abstract RuntimeScalar chomp();
}
