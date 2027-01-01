package org.perlonjava.runtime.runtimetypes;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Identity for one Perl strong-owner slot or explicitly tracked runtime
 * compatibility hold.
 *
 * <p>The current runtime still uses selective {@link RuntimeBase#refCount}
 * transitions as its lifecycle bridge. This object records the slot identity
 * independently of the scalar wrapper that happens to implement it, so a
 * migrated owner can be transferred or released exactly once while that
 * bridge is retired incrementally.</p>
 */
public final class PerlOwnerSlot {
    private static final AtomicLong NEXT_ID = new AtomicLong();

    public enum Kind {
        CLOSURE_PAD,
        SCALAR_CAPTURE,
        SCALAR_CELL,
        CODE_SLOT,
        /** Compiled CODE optree retaining one backslash-addressable pad constant. */
        CODE_PAD_CONSTANT,
        /** Executable regex callback retaining its closure CODE object. */
        REGEX_CALLBACK,
        /** PerlIO::via layer retaining the object returned by PUSHED. */
        IO_VIA_LAYER,
        /** Tied-hash iterator retaining a key between FIRSTKEY/NEXTKEY calls. */
        TIED_HASH_ITERATOR_KEY,
        ARRAY_ELEMENT,
        /** RuntimeArray refalias binding retaining one scalar cell. */
        ARRAY_ALIAS_CELL,
        /** RuntimeHash refalias binding retaining one scalar cell. */
        HASH_ALIAS_CELL,
        HASH_ELEMENT,
        ARGUMENT_VALUE,
        /** Argument frame retaining the aggregate that contains an aliased lvalue. */
        ARGUMENT_CONTAINER,
        ARGUMENT_ALIAS,
        RETURN_VALUE,
        ACTIVE_CODE,
        TIE_HANDLER,
        /** Tied-element magic retained only for an active argument alias. */
        ARGUMENT_TIE_HANDLER,
        /** Package scalar table entry owning one scalar cell. */
        PACKAGE_SCALAR_SLOT,
        /** Package array or hash table entry owning one aggregate. */
        PACKAGE_AGGREGATE_SLOT,
        /** Named IO stash entry owning one typeglob. */
        PACKAGE_GLOB_SLOT,
        /** Named or temporarily displaced FORMAT slot owning its compiled format. */
        PACKAGE_FORMAT_SLOT,
        /** Detached typeglob slot retaining one scalar, aggregate, or CODE cell. */
        GLOB_COMPONENT_SLOT,
        /** RuntimeStash field retaining a deferred namespace move. */
        STASH_NAMESPACE_MOVE,
        /** Scalar value retaining a detached typeglob snapshot. */
        GLOB_VALUE,
        /** Active lexical frame or top-level pad entry owning a scalar cell or aggregate. */
        ACTIVE_LEXICAL,
        /** Strong value held by a lexical register in a suspended interpreter frame. */
        SUSPENDED_FRAME,
        /** Strong container edge whose referent is not on the legacy refcount bridge. */
        UNTRACKED_REFERENCE,
        /** Scalar slot retaining an anonymous IO glob's live resource. */
        IO_RESOURCE_HOLDER,
        /** Runtime snapshot root retained while a thread or graph snapshot is built. */
        TEMPORARY_ROOT,
        /** A Perl temporary expression value retained through its temp scope. */
        EXPRESSION_VALUE,
        /** Persistent scalar or aggregate state binding retained by a CODE object. */
        CODE_STATE,
        /** Scalar wrapper retaining the current contents of a referenced scalar cell. */
        SCALAR_REFERENCE_CONTENTS;

        /** Compatibility name used by temporary-root lifecycle tests. */
        public static final Kind EXPRESSION_TEMPORARY_ROOT = EXPRESSION_VALUE;
    }

    private Kind kind;
    private final RuntimeScalar padCell;
    private final long identity = NEXT_ID.incrementAndGet();

    /** Hash for identity indexes; equality stays reference identity. */
    int identityToken() {
        return (int) (identity * 0x9E3779B97F4A7C15L >>> 32);
    }

    /**
     * Hash-based sets keyed by slots would otherwise request an identity hash
     * for every freshly allocated slot, which leaves compiled code for the VM.
     * Equality remains reference identity.
     */
    @Override
    public int hashCode() {
        return identityToken();
    }
    private RuntimeBase referent;
    /** Scalar cell that owns an untracked value edge; weak to avoid retaining its source. */
    private WeakReference<RuntimeScalar> untrackedScalarOwner;
    /** Whether this slot contributes to its referent's transient-owner fast-path count. */
    private boolean transientUntrackedOwnerCounted;
    /** Weak back-reference to the scalar implementing a counted cell owner. */
    private WeakReference<RuntimeScalar> countedScalarOwner;
    /** Aggregate storage that owns an ARRAY_ELEMENT or HASH_ELEMENT edge. */
    private WeakReference<RuntimeBase> countedAggregateOwner;
    /** Scalar cell currently carrying a non-counted native resource identity. */
    private WeakReference<RuntimeScalar> resourceScalarOwner;
    /** Last carrier identity for diagnostics, retained after its wrapper is gone. */
    private int resourceScalarIdentity;
    /** CODE object that owns a closure-pad identity; weak to avoid a metadata cycle. */
    private WeakReference<RuntimeCode> captureOwner;
    /** Referenced scalar cell whose contents this wrapper keeps alive. */
    private WeakReference<RuntimeScalar> scalarReferenceCell;
    /** Scalar wrapper that currently carries this scalar-reference identity. */
    private WeakReference<RuntimeScalar> scalarContentsOwner;
    /** Lexical cell whose current value is retained by a suspended frame. */
    private WeakReference<RuntimeScalar> suspendedScalarOwner;
    /** Weak provenance for a detached glob's component edge. */
    private WeakReference<RuntimeGlob> globComponentOwner;
    /** Array whose refalias slot owns a scalar-cell identity. */
    private WeakReference<RuntimeArray> arrayAliasOwner;
    /** Hash whose refalias slot owns a scalar-cell identity. */
    private WeakReference<RuntimeHash> hashAliasOwner;
    private PerlRuntime ownerRuntime;
    private LifecycleRuntimeState ownerRuntimeState;
    private boolean registeredInOwnerLedger;
    /** Aggregate parent whose loss can invalidate an untracked proxy value edge. */
    private RuntimeBase proxyValueParent;
    /** Aggregate containers whose stored scalar value is this untracked edge. */
    private Set<RuntimeBase> untrackedContainerParents;
    /** True only for the direct, counted hold created for one method invocant. */
    private boolean methodInvocantOwner;
    /** Whether an IO_VIA_LAYER identity contributes its paired direct count. */
    private boolean countedNativeOwner;
    private int legacyCaptureCount;
    private volatile boolean nativeOwner;
    private long nextReleaseSequence;

    /** Provenance token carried with one queued legacy decrement. */
    public static final class PendingRelease {
        private final long ownerSlotIdentity;
        private final long sequence;
        private final Kind kind;
        private final AtomicBoolean completed = new AtomicBoolean();
        private final LifecycleRuntimeState retainedState;
        private final RuntimeBase retainedReferent;
        private final PerlOwnerSlot releaseAtCompletion;
        private final PerlOwnerSlot resourceReleaseAtCompletion;

        private PendingRelease(long ownerSlotIdentity, long sequence, Kind kind) {
            this(ownerSlotIdentity, sequence, kind, null, null);
        }

        private PendingRelease(long ownerSlotIdentity, long sequence, Kind kind,
                               RuntimeBase referent) {
            this(ownerSlotIdentity, sequence, kind, referent, null);
        }

        private PendingRelease(long ownerSlotIdentity, long sequence, Kind kind,
                               RuntimeBase referent, PerlOwnerSlot releaseAtCompletion) {
            this(ownerSlotIdentity, sequence, kind, referent, releaseAtCompletion, null);
        }

        private PendingRelease(long ownerSlotIdentity, long sequence, Kind kind,
                               RuntimeBase referent, PerlOwnerSlot releaseAtCompletion,
                               PerlOwnerSlot resourceReleaseAtCompletion) {
            this.ownerSlotIdentity = ownerSlotIdentity;
            this.sequence = sequence;
            this.kind = kind;
            this.releaseAtCompletion = releaseAtCompletion;
            this.resourceReleaseAtCompletion = resourceReleaseAtCompletion;
            PerlRuntime runtime = PerlRuntime.currentOrNull();
            boolean transfer = kind == Kind.ARGUMENT_VALUE || kind == Kind.RETURN_VALUE
                    || kind == Kind.CODE_SLOT;
            retainedReferent = transfer ? referent : null;
            retainedState = retainedReferent == null || runtime == null
                    ? null : runtime.retainOwnerSlotReferent(retainedReferent);
        }

        public long ownerSlotIdentity() {
            return ownerSlotIdentity;
        }

        public long sequence() {
            return sequence;
        }

        public Kind kind() {
            return kind;
        }

        public boolean isCompleted() {
            return completed.get();
        }

        void complete() {
            if (completed.compareAndSet(false, true)) {
                if (releaseAtCompletion != null) releaseAtCompletion.release();
                if (resourceReleaseAtCompletion != null) {
                    RuntimeScalar.releaseDeferredIoOwner(resourceReleaseAtCompletion);
                }
                PerlRuntime.releaseOwnerSlotReferent(retainedState, retainedReferent);
            }
        }
    }

    public PerlOwnerSlot(Kind kind) {
        this(kind, null);
    }

    PerlOwnerSlot(Kind kind, RuntimeScalar padCell) {
        this.kind = Objects.requireNonNull(kind, "kind");
        this.padCell = padCell;
    }

    public Kind kind() {
        return kind;
    }

    public long identity() {
        return identity;
    }

    /** Sequence the next deferred release of this stable storage identity will use. */
    synchronized long nextReleaseSequenceValue() {
        return nextReleaseSequence + 1;
    }

    RuntimeScalar padCell() {
        return padCell;
    }

    synchronized void associateUntrackedScalarOwner(RuntimeScalar scalar) {
        if (kind != Kind.UNTRACKED_REFERENCE) {
            throw new IllegalStateException("scalar owner association requires an untracked-reference slot");
        }
        untrackedScalarOwner = scalar == null ? null : new WeakReference<>(scalar);
        refreshTransientUntrackedOwnerClassification();
    }

    synchronized void associateUntrackedProxyValueParent(RuntimeBase parent) {
        if (kind != Kind.UNTRACKED_REFERENCE) {
            throw new IllegalStateException("proxy parent association requires an untracked-reference slot");
        }
        if (proxyValueParent == parent) return;
        RuntimeBase nextParent = parent != null && parent.addProxyValueOwnerSlot(this)
                ? parent : null;
        RuntimeBase previousParent = proxyValueParent;
        proxyValueParent = nextParent;
        if (previousParent != null) previousParent.removeProxyValueOwnerSlot(this);
    }

    /** Keep the reverse index from an aggregate to this scalar's untracked value edge. */
    synchronized void syncUntrackedContainerOwnerParents(List<RuntimeBase> parents) {
        if (kind != Kind.UNTRACKED_REFERENCE) {
            throw new IllegalStateException(
                    "container owner association requires an untracked-reference slot");
        }
        if (parents.isEmpty() && untrackedContainerParents == null) return;
        // This method is reached whenever a scalar value is refreshed, even
        // when its container membership has not changed. Avoid rebuilding the
        // identity set and reverse indexes on that hot path.
        if (untrackedContainerParents != null
                && untrackedContainerParents.size() == parents.size()) {
            boolean unchanged = true;
            for (RuntimeBase parent : parents) {
                if (parent == null || !untrackedContainerParents.contains(parent)) {
                    unchanged = false;
                    break;
                }
            }
            if (unchanged) return;
        }
        Set<RuntimeBase> nextParents =
                Collections.newSetFromMap(new IdentityHashMap<>());
        if (referent != null && registeredInOwnerLedger) {
            for (RuntimeBase parent : parents) {
                if (parent != null && parent.addUntrackedScalarContainerOwnerSlot(this)) {
                    nextParents.add(parent);
                }
            }
        }
        if (untrackedContainerParents != null) {
            for (RuntimeBase previous : untrackedContainerParents) {
                if (!nextParents.contains(previous)) {
                    previous.removeUntrackedScalarContainerOwnerSlot(this);
                }
            }
        }
        untrackedContainerParents = nextParents.isEmpty() ? null : nextParents;
    }

    private void clearUntrackedContainerOwnerParents() {
        if (untrackedContainerParents == null) return;
        for (RuntimeBase parent : new ArrayList<>(untrackedContainerParents)) {
            parent.removeUntrackedScalarContainerOwnerSlot(this);
        }
        untrackedContainerParents = null;
    }

    /** Reclassify the live edge when its scalar changes transient ownership state. */
    synchronized void refreshTransientUntrackedOwnerClassification() {
        RuntimeBase current = referent;
        RuntimeScalar scalar = untrackedScalarOwner == null ? null : untrackedScalarOwner.get();
        PerlRuntime runtime = PerlRuntime.currentOrNull();
        boolean weak = runtime != null && scalar != null && WeakRefRegistry.isweak(scalar);
        boolean shouldCount = kind == Kind.UNTRACKED_REFERENCE
                && registeredInOwnerLedger && current != null && scalar != null
                && scalar.untrackedReferenceOwnerSlot() == this
                && scalar.isTransientArgumentValueOwner()
                && !weak
                && (scalar.type & RuntimeScalarType.REFERENCE_BIT) != 0
                && scalar.value == current;
        if (shouldCount == transientUntrackedOwnerCounted) return;
        transientUntrackedOwnerCounted = shouldCount;
        current.adjustTransientUntrackedReferenceOwnerCount(shouldCount ? 1 : -1);
    }

    synchronized RuntimeScalar untrackedScalarOwner() {
        return untrackedScalarOwner == null ? null : untrackedScalarOwner.get();
    }

    synchronized boolean hasUntrackedScalarOwnerAssociation() {
        return untrackedScalarOwner != null;
    }

    boolean isNativeCaptureOwner() {
        return kind == Kind.CLOSURE_PAD && nativeOwner;
    }

    /** True while this active slot is counted directly by the semantic owner ledger. */
    public boolean isNativeOwner() {
        return nativeOwner && referent != null;
    }

    /** Mark a direct count paired with a native owner identity. */
    public synchronized void markCountedNativeOwner() {
        if ((kind != Kind.IO_VIA_LAYER && kind != Kind.REGEX_CALLBACK
                    && kind != Kind.TIED_HASH_ITERATOR_KEY
                    && kind != Kind.EXPRESSION_VALUE)
                || referent == null || !nativeOwner
                || countedNativeOwner) {
            throw new IllegalStateException("counted native owner requires an active supported slot");
        }
        countedNativeOwner = true;
    }

    /** Whether this active native slot contributes one direct count. */
    public synchronized boolean isCountedNativeOwner() {
        return (kind == Kind.IO_VIA_LAYER || kind == Kind.REGEX_CALLBACK
                    || kind == Kind.TIED_HASH_ITERATOR_KEY
                    || kind == Kind.EXPRESSION_VALUE)
                && referent != null && countedNativeOwner;
    }

    /** True if this slot uses native-ledger release semantics, including after release. */
    public boolean usesNativeOwnerLedger() {
        return nativeOwner;
    }

    public synchronized RuntimeBase referent() {
        return referent;
    }

    /** Source cell for a suspended-frame owner, if that register is scalar-backed. */
    public synchronized RuntimeScalar suspendedScalarOwner() {
        return suspendedScalarOwner == null ? null : suspendedScalarOwner.get();
    }

    synchronized void associateSuspendedScalarOwner(RuntimeScalar owner) {
        if (kind != Kind.SUSPENDED_FRAME) {
            throw new IllegalStateException("scalar association requires a suspended-frame slot");
        }
        suspendedScalarOwner = owner == null ? null : new WeakReference<>(owner);
    }

    /** Scalar cell implementing this counted edge, when it has one. */
    public synchronized RuntimeScalar countedScalarOwner() {
        return countedScalarOwner == null ? null : countedScalarOwner.get();
    }

    synchronized RuntimeBase countedAggregateOwner() {
        return countedAggregateOwner == null ? null : countedAggregateOwner.get();
    }

    synchronized void associateCountedAggregateOwner(RuntimeBase owner) {
        boolean matchingKind = kind == Kind.ARRAY_ELEMENT && owner instanceof RuntimeArray
                || kind == Kind.HASH_ELEMENT && owner instanceof RuntimeHash;
        if (!isCountedKind(kind) || (owner != null && !matchingKind)) {
            throw new IllegalStateException(
                    "aggregate owner association requires a matching element slot");
        }
        countedAggregateOwner = owner == null ? null : new WeakReference<>(owner);
    }

    synchronized void associateCountedAggregateOwnerIfAbsent(RuntimeBase owner) {
        boolean matchingKind = kind == Kind.ARRAY_ELEMENT && owner instanceof RuntimeArray
                || kind == Kind.HASH_ELEMENT && owner instanceof RuntimeHash;
        if (!isCountedKind(kind) || !matchingKind) {
            throw new IllegalStateException(
                    "aggregate owner association requires a matching element slot");
        }
        if (countedAggregateOwner == null || countedAggregateOwner.get() == null) {
            countedAggregateOwner = new WeakReference<>(owner);
        }
    }

    synchronized void associateResourceScalarOwner(RuntimeScalar scalar) {
        if (kind != Kind.IO_RESOURCE_HOLDER) {
            throw new IllegalStateException("resource scalar association requires an IO holder slot");
        }
        resourceScalarOwner = scalar == null ? null : new WeakReference<>(scalar);
        if (scalar != null) resourceScalarIdentity = System.identityHashCode(scalar);
    }

    synchronized RuntimeScalar resourceScalarOwner() {
        return resourceScalarOwner == null ? null : resourceScalarOwner.get();
    }

    synchronized int resourceScalarIdentity() {
        return resourceScalarIdentity;
    }

    synchronized RuntimeScalar scalarReferenceCell() {
        return scalarReferenceCell == null ? null : scalarReferenceCell.get();
    }

    synchronized RuntimeScalar scalarContentsOwner() {
        return scalarContentsOwner == null ? null : scalarContentsOwner.get();
    }

    synchronized void transferScalarReferenceContentsOwner(RuntimeScalar owner) {
        if (kind != Kind.SCALAR_REFERENCE_CONTENTS) {
            throw new IllegalStateException(
                    "scalar-reference owner transfer requires a scalar-contents slot");
        }
        if (referent == null) {
            throw new IllegalStateException("cannot transfer an inactive scalar-contents owner");
        }
        scalarContentsOwner = owner == null ? null : new WeakReference<>(owner);
    }

    synchronized void associateCountedScalarOwner(RuntimeScalar scalar) {
        if (!isCountedKind(kind)) {
            throw new IllegalStateException("scalar owner association requires a counted slot");
        }
        countedScalarOwner = scalar == null ? null : new WeakReference<>(scalar);
    }

    /** Acquire an ARGUMENT_VALUE identity for a direct method-invocant hold. */
    synchronized void acquireMethodInvocantIdentity(RuntimeBase target) {
        if (kind != Kind.ARGUMENT_VALUE || referent != null || nativeOwner
                || legacyCaptureCount != 0 || methodInvocantOwner) {
            throw new IllegalStateException("method-invocant slot is not available");
        }
        Objects.requireNonNull(target, "target");
        if (target.isPerlDestroyed()) {
            throw new IllegalStateException("cannot hold a destroyed method invocant");
        }
        methodInvocantOwner = true;
        transferWithoutRuntimeRoot(target, false);
    }

    /** Acquire the method-invocant slot and its paired selective count together. */
    public synchronized void acquireCountedMethodInvocantOwner(
            RuntimeBase target, String acquisitionSite) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(acquisitionSite, "acquisitionSite");
        if (!target.isRefCountTracked() || target.refCount == Integer.MAX_VALUE) {
            throw new IllegalStateException(
                    "method-invocant acquisition requires an available tracked count");
        }
        acquireMethodInvocantIdentity(target);
        target.acquireTrackedOwnerCount(acquisitionSite);
    }

    /** Acquire a bless-created temporary edge together with its selective count. */
    public synchronized void acquireCountedTemporaryOwner(
            RuntimeBase target, String acquisitionSite) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(acquisitionSite, "acquisitionSite");
        if (kind != Kind.SCALAR_CELL || referent != null || nativeOwner
                || legacyCaptureCount != 0 || methodInvocantOwner) {
            throw new IllegalStateException("temporary counted-owner slot is not available");
        }
        if (!target.isRefCountTracked() || target.refCount == Integer.MAX_VALUE) {
            throw new IllegalStateException(
                    "temporary-owner acquisition requires an available tracked count");
        }
        acquireCountedIdentity(target);
        target.acquireTrackedOwnerCount(acquisitionSite);
    }

    /** Whether this slot still represents its direct method-invocant hold. */
    synchronized boolean isMethodInvocantOwner(RuntimeBase target) {
        return methodInvocantOwner && kind == Kind.ARGUMENT_VALUE && referent == target;
    }

    public synchronized boolean isActive() {
        return referent != null;
    }

    public synchronized int legacyCaptureCount() {
        return legacyCaptureCount;
    }

    /** Acquire one closure-pad referent count through the legacy bridge. */
    public synchronized void acquireLegacyCapture(RuntimeBase target) {
        Objects.requireNonNull(target, "target");
        if (!target.isRefCountTracked()) {
            throw new IllegalStateException("closure capture bridge requires a tracked referent");
        }
        if (target.refCount == Integer.MAX_VALUE
                || legacyCaptureCount == Integer.MAX_VALUE) {
            throw new IllegalStateException("closure capture bridge count overflow");
        }
        if (referent != target) {
            if (legacyCaptureCount != 0) {
                throw new IllegalStateException("cannot transfer a closure pad with live legacy counts");
            }
            transferTo(target);
        }
        target.acquireTrackedOwnerCount("RuntimeScalar.retainClosureCaptureReferent");
        target.acquireTransientTraceOwner("closure capture", "RuntimeScalar.closureCapture");
        legacyCaptureCount++;
    }

    /** Acquire a captured aggregate pad as an explicit owner slot. */
    public synchronized void acquireCapture(RuntimeBase target) {
        acquireCapture(target, null);
    }

    /** Acquire an aggregate pad capture and record the CODE owner of this slot. */
    public synchronized void acquireCapture(RuntimeBase target, RuntimeCode owner) {
        if (kind != Kind.CLOSURE_PAD) {
            throw new IllegalStateException("capture acquisition requires a closure-pad slot");
        }
        acquireNativeOwner(target);
        captureOwner = owner == null ? null : new WeakReference<>(owner);
    }

    /** Acquire this slot as one semantic Perl owner, without touching refCount. */
    public synchronized void acquireNativeOwner(RuntimeBase target) {
        Objects.requireNonNull(target, "target");
        if (target.isPerlDestroyed()) {
            throw new IllegalStateException("cannot own a destroyed referent");
        }
        if (legacyCaptureCount != 0) {
            throw new IllegalStateException("cannot migrate a slot with pending legacy releases");
        }
        nativeOwner = true;
        transferTo(target);
    }

    /**
     * Acquire a native owner and its selective count as one slot transition.
     *
     * <p>Some runtime-owned Perl edges participate in the selective count while
     * others are represented only by the owner identity. This operation keeps
     * that distinction at the producer: a tracked referent gets exactly one
     * count paired with this slot; an untracked referent gets only the slot.</p>
     *
     * @return whether the referent's selective count was incremented
     */
    public synchronized boolean acquireCountedNativeOwner(
            RuntimeBase target, String acquisitionSite) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(acquisitionSite, "acquisitionSite");
        if (kind != Kind.IO_VIA_LAYER && kind != Kind.REGEX_CALLBACK
                && kind != Kind.TIED_HASH_ITERATOR_KEY
                && kind != Kind.EXPRESSION_VALUE) {
            throw new IllegalStateException("unsupported counted native owner slot: " + kind);
        }
        if (referent != null || nativeOwner || countedNativeOwner) {
            throw new IllegalStateException("counted native acquisition requires an empty slot");
        }
        if (target.isPerlDestroyed()) {
            throw new IllegalStateException("cannot own a destroyed referent");
        }
        boolean counted = target.isRefCountTracked();
        if (counted && target.refCount == Integer.MAX_VALUE) {
            throw new IllegalStateException("native owner count overflow");
        }

        try {
            acquireNativeOwner(target);
            if (!counted) return false;
            target.acquireTrackedOwnerCount(acquisitionSite);
            countedNativeOwner = true;
            return true;
        } catch (RuntimeException | Error failure) {
            if (referent == target) {
                if (countedNativeOwner) {
                    target.releaseTrackedOwnerCount(acquisitionSite + " (rollback)");
                    countedNativeOwner = false;
                }
                release();
            }
            throw failure;
        }
    }

    /** Release a native owner and its paired count through normal lifecycle cleanup. */
    public void releaseNativeOwner() {
        RuntimeBase target;
        boolean counted;
        synchronized (this) {
            if (referent == null) return;
            if (!nativeOwner) {
                throw new IllegalStateException("native release requires a native owner slot");
            }
            target = referent;
            counted = countedNativeOwner;
        }
        if (counted) MortalList.releaseCountedNativeOwner(target, this);
        else release();
    }

    /** Retire a regex callback count without dispatching referent destruction. */
    public void releaseRegexCallbackOwner(String releaseSite) {
        RuntimeBase target;
        synchronized (this) {
            if (referent == null) return;
            if (kind != Kind.REGEX_CALLBACK || !nativeOwner) {
                throw new IllegalStateException(
                        "regex callback release requires a regex callback owner slot");
            }
            target = referent;
        }
        MortalList.releaseRegexCallbackOwner(target, this, releaseSite);
    }

    /** Record one package scalar table entry as an identity-owned scalar cell. */
    synchronized void acquirePackageScalarIdentity(RuntimeScalar target) {
        if (kind != Kind.PACKAGE_SCALAR_SLOT) {
            throw new IllegalStateException("package scalar acquisition requires a package-slot identity");
        }
        Objects.requireNonNull(target, "target");
        if (legacyCaptureCount != 0) {
            throw new IllegalStateException("package scalar slot has pending legacy releases");
        }
        transferWithoutRuntimeRoot(target, true);
    }

    /** Record one compiled CODE optree's strong reference to a pad constant. */
    synchronized void acquireCodePadConstantIdentity(RuntimeBase target) {
        if (kind != Kind.CODE_PAD_CONSTANT) {
            throw new IllegalStateException("pad-constant acquisition requires a CODE-pad slot");
        }
        Objects.requireNonNull(target, "target");
        if (target.isPerlDestroyed()) {
            throw new IllegalStateException("cannot own a destroyed pad constant");
        }
        if (legacyCaptureCount != 0) {
            throw new IllegalStateException("pad-constant slot has pending legacy releases");
        }
        transferWithoutRuntimeRoot(target, false);
    }

    /** Record one package array/hash table entry as an identity-owned aggregate root. */
    synchronized void acquirePackageAggregateIdentity(RuntimeBase target) {
        if (kind != Kind.PACKAGE_AGGREGATE_SLOT) {
            throw new IllegalStateException("package aggregate acquisition requires an aggregate-slot identity");
        }
        Objects.requireNonNull(target, "target");
        if (legacyCaptureCount != 0) {
            throw new IllegalStateException("package aggregate slot has pending legacy releases");
        }
        transferWithoutRuntimeRoot(target, true);
    }

    /** Record one persistent CODE state binding as an identity-owned Perl edge. */
    synchronized void acquireCodeStateIdentity(RuntimeBase target, RuntimeCode owner) {
        if (kind != Kind.CODE_STATE) {
            throw new IllegalStateException("CODE state acquisition requires a CODE-state identity");
        }
        Objects.requireNonNull(target, "target");
        if (legacyCaptureCount != 0) {
            throw new IllegalStateException("CODE state slot has pending legacy releases");
        }
        transferWithoutRuntimeRoot(target, true);
        captureOwner = owner == null ? null : new WeakReference<>(owner);
    }

    /** Record one named IO stash entry as an identity-owned typeglob root. */
    synchronized void acquirePackageGlobIdentity(RuntimeGlob target) {
        if (kind != Kind.PACKAGE_GLOB_SLOT) {
            throw new IllegalStateException("package glob acquisition requires a glob-slot identity");
        }
        Objects.requireNonNull(target, "target");
        if (legacyCaptureCount != 0) {
            throw new IllegalStateException("package glob slot has pending legacy releases");
        }
        transferWithoutRuntimeRoot(target, true);
    }

    /** Record one FORMAT slot as an identity-owned format object. */
    synchronized void acquirePackageFormatIdentity(RuntimeFormat target) {
        if (kind != Kind.PACKAGE_FORMAT_SLOT) {
            throw new IllegalStateException("format acquisition requires a format-slot identity");
        }
        Objects.requireNonNull(target, "target");
        transferWithoutRuntimeRoot(target, true);
    }

    /** Record one detached typeglob's strong edge to a component slot. */
    void acquireGlobComponentIdentity(RuntimeGlob owner, RuntimeBase target) {
        acquireGlobComponentIdentity(owner, target, false);
    }

    /** Record a component that is the active storage owner of an aggregate. */
    synchronized void acquireGlobComponentIdentity(
            RuntimeGlob owner, RuntimeBase target, boolean ownsAggregateStorage) {
        if (kind != Kind.GLOB_COMPONENT_SLOT) {
            throw new IllegalStateException("glob component acquisition requires a glob-component slot");
        }
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(target, "target");
        if (legacyCaptureCount != 0) {
            throw new IllegalStateException("glob component slot has pending legacy releases");
        }
        globComponentOwner = new WeakReference<>(owner);
        transferWithoutRuntimeRoot(target, ownsAggregateStorage);
    }

    synchronized RuntimeGlob globComponentOwner() {
        return globComponentOwner == null ? null : globComponentOwner.get();
    }

    /** Record a stash field's strong edge to its deferred namespace move. */
    synchronized void acquireStashNamespaceMoveIdentity(RuntimeGlob target) {
        if (kind != Kind.STASH_NAMESPACE_MOVE) {
            throw new IllegalStateException("stash namespace-move acquisition requires a stash-move slot");
        }
        Objects.requireNonNull(target, "target");
        if (legacyCaptureCount != 0) {
            throw new IllegalStateException("stash namespace-move slot has pending legacy releases");
        }
        transferWithoutRuntimeRoot(target, true);
    }

    /** Record one scalar value's edge to a detached glob snapshot. */
    synchronized void acquireGlobValueIdentity(RuntimeGlob target) {
        if (kind != Kind.GLOB_VALUE) {
            throw new IllegalStateException("glob-value acquisition requires a glob-value slot");
        }
        Objects.requireNonNull(target, "target");
        if (legacyCaptureCount != 0) {
            throw new IllegalStateException("glob-value slot has pending legacy releases");
        }
        transferWithoutRuntimeRoot(target, false);
    }

    /** Record one active lexical pad entry that owns a scalar referent or aggregate. */
    synchronized void acquireActiveLexicalIdentity(RuntimeBase target) {
        if (kind != Kind.ACTIVE_LEXICAL) {
            throw new IllegalStateException("active lexical acquisition requires an active-lexical slot");
        }
        Objects.requireNonNull(target, "target");
        if (!(target instanceof RuntimeArray || target instanceof RuntimeHash)
                && !(target instanceof RuntimeScalar scalar
                    && scalar.referencedByScalarReference)) {
            throw new IllegalArgumentException(
                    "active lexical owner slots require an aggregate or scalar reference cell");
        }
        if (legacyCaptureCount != 0) {
            throw new IllegalStateException("active lexical slot has pending legacy releases");
        }
        transferWithoutRuntimeRoot(target, true);
    }

    /** Record one strong lexical value retained while its interpreter frame is suspended. */
    public synchronized void acquireSuspendedFrameIdentity(RuntimeBase target) {
        if (kind != Kind.SUSPENDED_FRAME) {
            throw new IllegalStateException("suspended-frame acquisition requires a suspended-frame slot");
        }
        Objects.requireNonNull(target, "target");
        if (target.isPerlDestroyed()) {
            throw new IllegalStateException("cannot own a destroyed suspended-frame value");
        }
        if (legacyCaptureCount != 0) {
            throw new IllegalStateException("suspended-frame slot has pending legacy releases");
        }
        transferWithoutRuntimeRoot(target, true);
    }

    /** Keep a suspended lexical owner synchronized with its mutable scalar cell. */
    synchronized void updateSuspendedFrameIdentity(RuntimeBase target) {
        if (kind != Kind.SUSPENDED_FRAME) {
            throw new IllegalStateException("suspended-frame update requires a suspended-frame slot");
        }
        if (target != null && target.isPerlDestroyed()) target = null;
        transferWithoutRuntimeRoot(target, target != null);
    }

    /** Record a strong edge without promoting an untracked referent's legacy count. */
    synchronized void acquireUntrackedIdentity(RuntimeBase target) {
        if (kind != Kind.UNTRACKED_REFERENCE) {
            throw new IllegalStateException("untracked acquisition requires an untracked-reference slot");
        }
        Objects.requireNonNull(target, "target");
        if (target.isPerlDestroyed()) {
            throw new IllegalStateException("cannot own a destroyed referent");
        }
        if (nativeOwner || legacyCaptureCount != 0) {
            throw new IllegalStateException("untracked identity cannot replace native or capture ownership");
        }
        transferWithoutRuntimeRoot(target, false);
        if (target.refCountTrace && RuntimeBase.refCountTraceEnabled()) {
            System.err.println("[REFCOUNT-UNTRACKED-ACQUIRE] base="
                    + System.identityHashCode(target) + " slot=" + identity);
            StackTraceElement[] stack = new Throwable().getStackTrace();
            for (int i = 1; i < Math.min(stack.length, 14); i++) {
                System.err.println("    at " + stack[i]);
            }
        }
    }

    /** Attach one scalar wrapper's identity to a referenced cell's contents. */
    synchronized void acquireScalarReferenceContents(
            RuntimeBase target, RuntimeScalar referenceCell, RuntimeScalar owner) {
        if (kind != Kind.SCALAR_REFERENCE_CONTENTS) {
            throw new IllegalStateException(
                    "scalar-reference acquisition requires a scalar-contents slot");
        }
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(referenceCell, "referenceCell");
        Objects.requireNonNull(owner, "owner");
        if (!target.isRefCountTracked()) {
            throw new IllegalStateException("scalar-reference contents must be tracked");
        }
        if (referent != null) {
            if (referent == target && scalarReferenceCell() == referenceCell
                    && scalarContentsOwner() == owner) return;
            throw new IllegalStateException("active scalar-contents owner cannot be reacquired");
        }

        boolean firstOwnerForCell = !referenceCell.hasScalarReferenceContentsOwner(this, target);
        if (firstOwnerForCell && target.refCount == Integer.MAX_VALUE) {
            throw new IllegalStateException("scalar-reference contents count overflow");
        }
        scalarReferenceCell = new WeakReference<>(referenceCell);
        scalarContentsOwner = new WeakReference<>(owner);
        referenceCell.registerScalarReferenceContentsOwner(this);
        transferWithoutRuntimeRoot(target, false);
        if (firstOwnerForCell) {
            target.acquireTrackedOwnerCount("PerlOwnerSlot.acquireScalarReferenceContents");
            target.acquireTransientTraceOwner(
                    "scalar-reference contents", "PerlOwnerSlot.scalarReferenceContents");
        }
    }

    /** Retarget this alias when its scalar cell receives new contents. */
    void retargetScalarReferenceContents(RuntimeBase nextTarget) {
        ScalarReferenceContentsRelease displaced =
                retargetScalarReferenceContentsSlot(nextTarget);
        if (displaced != null && displaced.release() != null) {
            MortalList.releaseCountedOwnerSlotImmediately(
                    displaced.referent(), displaced.release(), "scalar-reference contents",
                    "PerlOwnerSlot.retargetScalarReferenceContents");
        }
    }

    private synchronized ScalarReferenceContentsRelease retargetScalarReferenceContentsSlot(
            RuntimeBase nextTarget) {
        if (kind != Kind.SCALAR_REFERENCE_CONTENTS) {
            throw new IllegalStateException(
                    "scalar-reference retargeting requires a scalar-contents slot");
        }
        RuntimeBase previous = referent;
        if (previous == nextTarget) return null;
        RuntimeScalar referenceCell = scalarReferenceCell();
        if (referenceCell == null) {
            throw new IllegalStateException("active scalar-contents owner lost its reference cell");
        }
        if (nextTarget != null && !nextTarget.isRefCountTracked()) nextTarget = null;
        boolean firstOwnerForNextTarget = nextTarget != null
                && !referenceCell.hasScalarReferenceContentsOwner(this, nextTarget);
        if (firstOwnerForNextTarget && nextTarget.refCount == Integer.MAX_VALUE) {
            throw new IllegalStateException("scalar-reference contents count overflow");
        }
        if (firstOwnerForNextTarget) {
            nextTarget.acquireTrackedOwnerCount("PerlOwnerSlot.retargetScalarReferenceContents");
            nextTarget.acquireTransientTraceOwner(
                    "scalar-reference contents", "PerlOwnerSlot.scalarReferenceContents");
        }

        transferWithoutRuntimeRoot(nextTarget, false);
        if (nextTarget == null) {
            referenceCell.unregisterScalarReferenceContentsOwner(this);
            scalarReferenceCell = null;
            scalarContentsOwner = null;
        }
        if (previous != null
                && !referenceCell.hasScalarReferenceContentsOwner(this, previous)) {
            if (previous.refCount <= 0) {
                previous.releaseTransientTraceOwner(
                        "scalar-reference contents",
                        "PerlOwnerSlot.retargetScalarReferenceContents");
                return null;
            }
            return new ScalarReferenceContentsRelease(previous,
                    new PendingRelease(identity, ++nextReleaseSequence, kind, previous));
        }
        return null;
    }

    private record ScalarReferenceContentsRelease(RuntimeBase referent, PendingRelease release) {}

    /** Detach this alias and produce one count obligation for the final cell owner. */
    private synchronized ScalarReferenceContentsRelease detachScalarReferenceContents() {
        if (kind != Kind.SCALAR_REFERENCE_CONTENTS) {
            throw new IllegalStateException(
                    "scalar-reference release requires a scalar-contents slot");
        }
        RuntimeBase target = referent;
        RuntimeScalar referenceCell = scalarReferenceCell();
        if (referenceCell != null) referenceCell.unregisterScalarReferenceContentsOwner(this);
        boolean finalCellOwner = target != null && (referenceCell == null
                || !referenceCell.hasScalarReferenceContentsOwner(this, target));
        transferWithoutRuntimeRoot(null, false);
        scalarReferenceCell = null;
        scalarContentsOwner = null;
        if (!finalCellOwner || target == null) return null;
        if (target.refCount <= 0) {
            target.releaseTransientTraceOwner(
                    "scalar-reference contents", "PerlOwnerSlot.releaseScalarReferenceContents");
            return null;
        }
        return new ScalarReferenceContentsRelease(target,
                new PendingRelease(identity, ++nextReleaseSequence, kind, target));
    }

    /** Release this alias through the shared exact-slot lifecycle transition. */
    void releaseScalarReferenceContents() {
        ScalarReferenceContentsRelease detached = detachScalarReferenceContents();
        if (detached != null && detached.release() != null) {
            MortalList.releaseCountedOwnerSlotImmediately(
                    detached.referent(), detached.release(), "scalar-reference contents",
                    "PerlOwnerSlot.releaseScalarReferenceContents");
        }
    }

    /** Defer the final alias's shared contents decrement with its exact slot identity. */
    PendingRelease deferScalarReferenceContentsRelease() {
        ScalarReferenceContentsRelease detached = detachScalarReferenceContents();
        if (detached == null || detached.release() == null) return null;
        MortalList.deferOwnerSlotDecrement(
                detached.referent(), "scalar-reference contents", detached.release());
        return detached.release();
    }

    /** Record one direct value retained by a runtime temporary root. */
    synchronized void acquireTemporaryRootIdentity(RuntimeBase target) {
        if (kind != Kind.TEMPORARY_ROOT) {
            throw new IllegalStateException("temporary-root acquisition requires a temporary-root slot");
        }
        Objects.requireNonNull(target, "target");
        if (referent != null || nativeOwner || legacyCaptureCount != 0) {
            throw new IllegalStateException("temporary-root slot is already active");
        }
        if (target.isPerlDestroyed()) {
            throw new IllegalStateException("cannot retain a destroyed temporary root");
        }
        transferWithoutRuntimeRoot(target, false);
    }

    private void transferWithoutRuntimeRoot(RuntimeBase target, boolean nextNativeOwner) {
        if (referent == target) {
            if (ownerRuntimeState != null) {
                PerlRuntime.releaseOwnerSlotReferent(ownerRuntimeState, referent);
            }
            ownerRuntime = null;
            ownerRuntimeState = null;
            nativeOwner = nextNativeOwner;
            return;
        }
        RuntimeBase previous = referent;
        LifecycleRuntimeState previousState = ownerRuntimeState;
        boolean previousRegistered = registeredInOwnerLedger;
        if (transientUntrackedOwnerCounted) {
            transientUntrackedOwnerCounted = false;
            previous.adjustTransientUntrackedReferenceOwnerCount(-1);
        }
        referent = target;
        ownerRuntime = null;
        ownerRuntimeState = null;
        nativeOwner = nextNativeOwner;
        registeredInOwnerLedger = target != null;
        if (registeredInOwnerLedger) target.addOwnerSlot(this);
        refreshTransientUntrackedOwnerClassification();
        if (previous != null && previousRegistered) previous.removeOwnerSlot(this);
        if (previous != null && previousRegistered) {
            PerlRuntime.releaseOwnerSlotReferent(previousState, previous);
        }
        finishDeferredCodeRelease(previous);
        finishDeferredCodePadConstantRelease(previous, kind);
        finishDeferredScalarCellRelease(previous);
        WeakRefRegistry.onStrongOwnerSlotReleased(previous, kind);
    }

    /**
     * Record a scalar-capture identity held by its RuntimeCode owner. The
     * closure already strongly owns the pad cell through capturedScalars, so
     * registering a second runtime root would let an unreachable closure's
     * slot outlive the closure and retain request resources.
     */
    public synchronized void acquireCaptureIdentity(RuntimeBase target) {
        acquireCaptureIdentity(target, null);
    }

    /** Record a scalar-pad identity and the CODE object that owns the capture. */
    public synchronized void acquireCaptureIdentity(RuntimeBase target, RuntimeCode owner) {
        if (kind != Kind.SCALAR_CAPTURE) {
            throw new IllegalStateException("capture identity requires a scalar-capture slot");
        }
        Objects.requireNonNull(target, "target");
        if (referent != null || nativeOwner) {
            throw new IllegalStateException("capture identity is already active");
        }
        if (target.isPerlDestroyed()) {
            throw new IllegalStateException("cannot capture a destroyed pad cell");
        }
        referent = target;
        captureOwner = owner == null ? null : new WeakReference<>(owner);
        registeredInOwnerLedger = true;
        target.addOwnerSlot(this);
    }

    synchronized RuntimeCode captureOwner() {
        return captureOwner == null ? null : captureOwner.get();
    }

    synchronized void rebindCaptureOwner(RuntimeCode owner) {
        if (kind != Kind.SCALAR_CAPTURE && kind != Kind.CLOSURE_PAD
                && kind != Kind.CODE_STATE) {
            throw new IllegalStateException("only closure-pad slots have a CODE owner");
        }
        if (referent == null) return;
        captureOwner = owner == null ? null : new WeakReference<>(owner);
    }

    /** The active frame already retains the CV; no second global root is needed. */
    synchronized void acquireActiveCodeIdentity(RuntimeCode target) {
        if (kind != Kind.ACTIVE_CODE || referent != null) {
            throw new IllegalStateException("active CODE slot is not available");
        }
        referent = Objects.requireNonNull(target, "target");
        nativeOwner = true;
        registeredInOwnerLedger = true;
        target.addOwnerSlot(this);
    }

    /** Record an array refalias edge to a scalar cell without a legacy count. */
    synchronized void acquireArrayAliasCellIdentity(RuntimeScalar target, RuntimeArray owner) {
        if (kind != Kind.ARRAY_ALIAS_CELL || referent != null || nativeOwner) {
            throw new IllegalStateException("array alias-cell slot is not available");
        }
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(owner, "owner");
        if (target.isPerlDestroyed()) {
            throw new IllegalStateException("cannot alias a destroyed scalar cell");
        }
        arrayAliasOwner = new WeakReference<>(owner);
        transferWithoutRuntimeRoot(target, true);
    }

    RuntimeArray arrayAliasOwner() {
        return arrayAliasOwner == null ? null : arrayAliasOwner.get();
    }

    /** Record a hash refalias edge to a scalar cell without a legacy count. */
    synchronized void acquireHashAliasCellIdentity(RuntimeScalar target, RuntimeHash owner) {
        if (kind != Kind.HASH_ALIAS_CELL || referent != null || nativeOwner) {
            throw new IllegalStateException("hash alias-cell slot is not available");
        }
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(owner, "owner");
        if (target.isPerlDestroyed()) {
            throw new IllegalStateException("cannot alias a destroyed scalar cell");
        }
        hashAliasOwner = new WeakReference<>(owner);
        transferWithoutRuntimeRoot(target, true);
    }

    RuntimeHash hashAliasOwner() {
        return hashAliasOwner == null ? null : hashAliasOwner.get();
    }

    /** Identify a counted scalar or element edge without adding a global root. */
    public synchronized void acquireCountedIdentity(RuntimeBase target) {
        if (!isCountedKind(kind)) {
            throw new IllegalStateException("counted acquisition requires a scalar or element slot");
        }
        Objects.requireNonNull(target, "target");
        if (nativeOwner || legacyCaptureCount != 0) {
            throw new IllegalStateException("counted identity cannot replace native or capture ownership");
        }
        if (referent == target) return;

        // A stored value replacement is acquire-before-release. Keep this
        // slot's stable identity for pending-release provenance, but install
        // its new referent in the ledger before retiring the old edge so a
        // destructor or weak observer cannot see a gap in strong ownership.
        RuntimeBase previous = referent;
        LifecycleRuntimeState previousState = ownerRuntimeState;
        boolean previousRegistered = registeredInOwnerLedger;
        PerlRuntime nextRuntime = null;
        LifecycleRuntimeState nextState = null;
        if (kind == Kind.ARGUMENT_VALUE) {
            nextRuntime = PerlRuntime.currentOrNull();
            if (nextRuntime == null) nextRuntime = ownerRuntime;
            nextState = nextRuntime == null
                    ? null : nextRuntime.retainOwnerSlotReferent(target);
        }
        referent = target;
        registeredInOwnerLedger = true;
        target.addOwnerSlot(this);
        ownerRuntime = nextRuntime;
        ownerRuntimeState = nextState;

        if (previous != null && previousRegistered) {
            previous.removeOwnerSlot(this);
            PerlRuntime.releaseOwnerSlotReferent(previousState, previous);
        }
        finishDeferredCodeRelease(previous);
        finishDeferredCodePadConstantRelease(previous, kind);
        finishDeferredScalarCellRelease(previous);
        WeakRefRegistry.onStrongOwnerSlotReleased(previous, kind);
    }

    /** Acquire one scalar-backed Perl edge, pairing its identity with refCount. */
    synchronized void acquireCountedScalarOwner(
            RuntimeScalar scalar, RuntimeBase target, String acquisitionSite) {
        Objects.requireNonNull(scalar, "scalar");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(acquisitionSite, "acquisitionSite");
        if (!isCountedKind(kind) || scalar.refCountOwned || referent != null
                || !target.isRefCountTracked() || target.refCount == Integer.MAX_VALUE) {
            throw new IllegalStateException("invalid counted scalar owner acquisition");
        }
        acquireCountedIdentity(target);
        associateCountedScalarOwner(scalar);
        target.acquireTrackedOwnerCount(acquisitionSite);
        scalar.refCountOwned = true;
        target.recordOwner(scalar, acquisitionSite);
    }

    /**
     * Acquire a replacement edge while a scalar's stale aggregate slot is
     * still active until the new value is published. The caller installs this
     * fresh slot as the scalar's current identity after publication, then
     * retires the stale slot without decrementing its already-zero referent.
     */
    synchronized void acquireCountedScalarReplacementOwner(
            RuntimeScalar scalar, RuntimeBase target, String acquisitionSite) {
        Objects.requireNonNull(scalar, "scalar");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(acquisitionSite, "acquisitionSite");
        if (!isCountedKind(kind) || !scalar.refCountOwned || referent != null
                || nativeOwner || legacyCaptureCount != 0
                || !target.isRefCountTracked() || target.refCount == Integer.MAX_VALUE
                || target.isPerlDestroyed()) {
            throw new IllegalStateException("invalid counted scalar replacement owner acquisition");
        }
        acquireCountedIdentity(target);
        associateCountedScalarOwner(scalar);
        target.acquireTrackedOwnerCount(acquisitionSite);
        target.recordOwner(scalar, acquisitionSite);
    }

    /** Replace one scalar edge while acquiring the replacement count and release token. */
    synchronized PendingRelease replaceCountedScalarOwnerAndAcquire(
            RuntimeBase previous, RuntimeBase next, RuntimeScalar scalar,
            String acquisitionSite) {
        Objects.requireNonNull(previous, "previous");
        Objects.requireNonNull(next, "next");
        Objects.requireNonNull(scalar, "scalar");
        Objects.requireNonNull(acquisitionSite, "acquisitionSite");
        if (!isCountedKind(kind) || referent != previous
                || countedScalarOwner() != scalar || !scalar.refCountOwned
                || nativeOwner || legacyCaptureCount != 0) {
            throw new IllegalStateException(
                    "scalar replacement requires its current counted owner identity");
        }
        if (!next.isRefCountTracked() || next.refCount == Integer.MAX_VALUE) {
            throw new IllegalStateException(
                    "scalar replacement requires an available tracked reference count");
        }

        PerlOwnerSlot resourceRelease = next == previous ? null
                : RuntimeScalar.detachIoOwnerForDeferredRelease(scalar, previous);
        PendingRelease previousRelease = new PendingRelease(identity,
                ++nextReleaseSequence, kind, previous, null, resourceRelease);
        next.acquireTrackedOwnerCount(acquisitionSite);
        if (next != previous) acquireCountedIdentity(next);
        associateCountedScalarOwner(scalar);
        if (next != previous) {
            previous.releaseOwner(scalar, acquisitionSite + " displaced");
        }
        next.recordOwner(scalar, acquisitionSite);
        return previousRelease;
    }

    /**
     * Record an active {@code @_} alias to a scalar cell without adding a
     * second Perl-visible reference count for the aliased value.
     */
    synchronized void acquireArgumentAliasIdentity(RuntimeBase target) {
        if (kind != Kind.ARGUMENT_ALIAS) {
            throw new IllegalStateException("argument-alias acquisition requires an alias slot");
        }
        Objects.requireNonNull(target, "target");
        if (target.isPerlDestroyed()) {
            release();
            return;
        }
        if (nativeOwner || legacyCaptureCount != 0) {
            throw new IllegalStateException("argument alias cannot replace native ownership");
        }
        if (referent == target) return;

        // The call frame already strongly owns the scalar cell, which in turn
        // owns its current value. Record the slot identity on the referent for
        // cleanup decisions without adding a second runtime root.
        RuntimeBase previous = referent;
        LifecycleRuntimeState previousState = ownerRuntimeState;
        referent = target;
        ownerRuntime = null;
        ownerRuntimeState = null;
        if (previous != null && registeredInOwnerLedger) {
            previous.removeOwnerSlot(this);
            PerlRuntime.releaseOwnerSlotReferent(previousState, previous);
        }
        registeredInOwnerLedger = true;
        target.addOwnerSlot(this);
        finishDeferredScalarCellRelease(previous);
        WeakRefRegistry.onStrongOwnerSlotReleased(previous, kind);
    }

    synchronized void reclassifyCountedIdentity(Kind nextKind) {
        if (nativeOwner || !isCountedKind(kind) || !isCountedKind(nextKind)) {
            throw new IllegalStateException("only counted scalar and element slots can move storage");
        }
        Kind previousKind = kind;
        if (previousKind != nextKind) countedAggregateOwner = null;
        if (previousKind != nextKind && referent != null) {
            if (nextKind == Kind.ARGUMENT_VALUE) {
                ownerRuntime = PerlRuntime.currentOrNull();
                ownerRuntimeState = ownerRuntime == null
                        ? null : ownerRuntime.retainOwnerSlotReferent(referent);
            } else if (previousKind == Kind.ARGUMENT_VALUE) {
                PerlRuntime.releaseOwnerSlotReferent(ownerRuntimeState, referent);
                ownerRuntime = null;
                ownerRuntimeState = null;
            }
        }
        if (referent != null) {
            referent.reclassifyOwnerSlotKind(this, previousKind, nextKind);
        } else {
            kind = nextKind;
        }
    }

    /** Called under the referent ledger lock to keep its per-kind indexes aligned. */
    void setKindFromOwnerLedger(Kind nextKind) {
        kind = nextKind;
    }

    static boolean isCountedKind(Kind kind) {
        return kind != null && COUNTED_KINDS[kind.ordinal()];
    }

    /** Owner-ledger updates classify every slot; index by ordinal instead of comparing. */
    private static final boolean[] COUNTED_KINDS = countedKinds();

    private static boolean[] countedKinds() {
        boolean[] counted = new boolean[Kind.values().length];
        for (Kind kind : new Kind[] {Kind.SCALAR_CELL, Kind.CODE_SLOT, Kind.ARRAY_ELEMENT,
                Kind.HASH_ELEMENT, Kind.ARGUMENT_VALUE, Kind.ARGUMENT_CONTAINER,
                Kind.RETURN_VALUE, Kind.TIE_HANDLER, Kind.ARGUMENT_TIE_HANDLER}) {
            counted[kind.ordinal()] = true;
        }
        return counted;
    }

    /** Whether this identity represents a Perl strong reference to its referent. */
    static boolean isPerlOwnerKind(Kind kind) {
        return kind != Kind.TEMPORARY_ROOT && kind != Kind.IO_RESOURCE_HOLDER;
    }

    /** Retire this edge and carry its identity through one deferred decrement. */
    public synchronized PendingRelease releaseCountedIdentity() {
        return releaseCountedIdentity(false);
    }

    /**
     * Retire this edge after publishing its pending-release identity. The owner
     * observer runs synchronously from {@link #release()}; a CODE owner must see
     * the pending return edge before its last active scalar slot is detached.
     */
    synchronized PendingRelease releaseCountedIdentity(boolean pendingOwnerRelease) {
        if (referent == null) return null;
        if (nativeOwner || legacyCaptureCount != 0) {
            throw new IllegalStateException("counted release requires a counted identity");
        }
        RuntimeBase releasedReferent = referent;
        RuntimeScalar owner = countedScalarOwner();
        traceBaseResultSetOwnerRelease(releasedReferent, owner);
        PerlOwnerSlot resourceRelease = RuntimeScalar.detachIoOwnerForDeferredRelease(
                owner, releasedReferent);
        PendingRelease pending = new PendingRelease(
                identity, ++nextReleaseSequence, kind, releasedReferent, null, resourceRelease);
        if (pendingOwnerRelease) releasedReferent.registerPendingOwnerRelease(pending);
        release();
        return pending;
    }

    /**
     * Retire this edge like {@link #releaseCountedIdentity()} but defer building
     * its {@link PendingRelease} until the caller knows the release must be
     * carried to a later boundary; most releases complete immediately and then
     * need no object. The release sequence is reserved here so ordering matches
     * the eager form.
     *
     * @return the reserved sequence (always positive), 0 when the slot is
     *         already inactive, or -1 without changing anything when a scalar
     *         I/O owner must be detached, which requires the eager form
     */
    synchronized long retireCountedIdentityLazily() {
        if (referent == null) return 0;
        if (nativeOwner || legacyCaptureCount != 0) {
            throw new IllegalStateException("counted release requires a counted identity");
        }
        RuntimeBase releasedReferent = referent;
        RuntimeScalar owner = countedScalarOwner();
        if (owner != null && owner.ioOwnerSlot != null) return -1;
        traceBaseResultSetOwnerRelease(releasedReferent, owner);
        long sequence = ++nextReleaseSequence;
        release();
        return sequence;
    }

    /** Build the pending release for an edge retired by {@link #retireCountedIdentityLazily()}. */
    PendingRelease pendingReleaseForRetiredIdentity(long sequence, RuntimeBase releasedReferent) {
        return new PendingRelease(identity, sequence, kind, releasedReferent, null, null);
    }

    private void traceBaseResultSetOwnerRelease(RuntimeBase target, RuntimeScalar owner) {
        if (!RuntimeBase.refCountTraceEnabled() || !(target instanceof RuntimeHash)
                || target.refCount > 2
                || !"DBICTest::BaseResultSet".equals(NameNormalizer.getBlessStr(target.blessId))) {
            return;
        }
        RuntimeBase container = owner == null ? null : owner.getContainerOwner();
        String location = "";
        if (owner != null && container instanceof RuntimeHash hash && hash.elements != null) {
            for (var entry : hash.elements.entrySet()) {
                if (entry.getValue() == owner) {
                    location = " key=" + entry.getKey();
                    break;
                }
            }
        } else if (owner != null && container instanceof RuntimeArray array
                && array.elements != null) {
            location = " index=" + array.elements.indexOf(owner);
        }
        System.err.println("[RESULTSET-COUNTED-SLOT-RELEASE] referent="
                + System.identityHashCode(target) + " generation="
                + RuntimeBase.traceReferentGeneration(target) + " refCount=" + target.refCount
                + " aliasOwners="
                + target.ownerSlotCount(PerlOwnerSlot.Kind.ARGUMENT_ALIAS)
                + " slot=" + identity + " kind=" + kind + " owner="
                + (owner == null ? 0 : System.identityHashCode(owner)) + " ownerActive="
                + (owner != null && owner.refCountOwned) + " container="
                + (container == null ? 0 : System.identityHashCode(container)) + location);
        new Throwable().printStackTrace(System.err);
    }

    /**
     * Queue a counted edge whose owner remains live until its deferred release
     * is processed. The pending token retires this slot exactly once when
     * completed; ordinary overwritten or removed slots should continue to use
     * {@link #releaseCountedIdentity()} because their storage edge is already
     * gone when the decrement is queued.
     */
    public synchronized PendingRelease releaseCountedIdentityAtCompletion() {
        if (referent == null) return null;
        if (nativeOwner || legacyCaptureCount != 0) {
            throw new IllegalStateException("counted release requires a counted identity");
        }
        RuntimeScalar owner = countedScalarOwner();
        PerlOwnerSlot resourceRelease = RuntimeScalar.detachIoOwnerForDeferredRelease(owner, referent);
        return new PendingRelease(
                identity, ++nextReleaseSequence, kind, referent, this, resourceRelease);
    }

    /** Retire a counted native owner together with its paired direct count. */
    public synchronized PendingRelease releaseCountedNativeIdentity() {
        if (!isCountedNativeOwner()) return null;
        PendingRelease release = new PendingRelease(identity, ++nextReleaseSequence, kind);
        release();
        return release;
    }

    /** Replace this native slot's referent while retaining the slot identity. */
    public synchronized void replaceNativeOwner(RuntimeBase nextReferent) {
        if (!nativeOwner || referent == null) {
            throw new IllegalStateException("cannot replace a slot that is not a native owner");
        }
        Objects.requireNonNull(nextReferent, "nextReferent");
        if (nextReferent.isPerlDestroyed()) {
            throw new IllegalStateException("cannot own a destroyed referent");
        }
        transferTo(nextReferent);
    }

    /** Read the current referent as a borrow; this does not acquire ownership. */
    public synchronized RuntimeBase borrowReferent() {
        return referent;
    }

    /** Queue one closure-pad count release and retain its slot provenance. */
    public synchronized PendingRelease deferLegacyCaptureRelease(RuntimeBase target) {
        if (legacyCaptureCount <= 0) return null;
        legacyCaptureCount--;
        if (target == null || target.refCount <= 0) {
            if (target != null) {
                target.releaseTransientTraceOwner("closure capture", "PerlOwnerSlot.deferLegacyCaptureRelease");
            }
            return null;
        }
        PendingRelease release = new PendingRelease(identity, ++nextReleaseSequence, kind);
        MortalList.deferOwnerSlotDecrement(target, "closure capture", release);
        return release;
    }

    /** Acquire this slot for a referent, or transfer its identity to another. */
    public synchronized void transferTo(RuntimeBase nextReferent) {
        if (referent == nextReferent) return;
        if (legacyCaptureCount != 0) {
            throw new IllegalStateException("cannot transfer an owner slot with live legacy counts");
        }
        RuntimeBase previous = referent;
        PerlRuntime previousRuntime = ownerRuntime;
        LifecycleRuntimeState previousState = ownerRuntimeState;
        boolean previousRegistered = registeredInOwnerLedger;
        PerlRuntime nextRuntime = nextReferent == null
                ? null : PerlRuntime.currentOrNull();
        if (nextReferent != null && nextRuntime == null) nextRuntime = previousRuntime;

        referent = nextReferent;
        ownerRuntime = nextRuntime;
        ownerRuntimeState = nextRuntime == null || nextReferent == null
                ? null : nextRuntime.retainOwnerSlotReferent(nextReferent);
        registeredInOwnerLedger = nextReferent != null;
        if (registeredInOwnerLedger) nextReferent.addOwnerSlot(this);
        if (previous != null && previousRegistered) previous.removeOwnerSlot(this);
        if (previous != null && previousRegistered) {
            PerlRuntime.releaseOwnerSlotReferent(previousState, previous);
        }
        finishDeferredCodeRelease(previous);
        finishDeferredCodePadConstantRelease(previous, kind);
        finishDeferredScalarCellRelease(previous);
        WeakRefRegistry.onStrongOwnerSlotReleased(previous, kind);
    }

    /** Release this slot. Repeated releases are harmless. */
    public synchronized void release() {
        if (kind == Kind.SCALAR_REFERENCE_CONTENTS) {
            releaseScalarReferenceContents();
            return;
        }
        if (kind == Kind.UNTRACKED_REFERENCE) clearUntrackedContainerOwnerParents();
        RuntimeBase previous = referent;
        LifecycleRuntimeState previousState = ownerRuntimeState;
        RuntimeBase previousProxyParent = proxyValueParent;
        proxyValueParent = null;
        if (transientUntrackedOwnerCounted) {
            transientUntrackedOwnerCounted = false;
            previous.adjustTransientUntrackedReferenceOwnerCount(-1);
        }
        referent = null;
        methodInvocantOwner = false;
        countedNativeOwner = false;
        countedScalarOwner = null;
        countedAggregateOwner = null;
        captureOwner = null;
        scalarReferenceCell = null;
        scalarContentsOwner = null;
        suspendedScalarOwner = null;
        globComponentOwner = null;
        arrayAliasOwner = null;
        hashAliasOwner = null;
        ownerRuntime = null;
        ownerRuntimeState = null;
        if (previous != null && registeredInOwnerLedger) previous.removeOwnerSlot(this);
        if (previousProxyParent != null) {
            previousProxyParent.removeProxyValueOwnerSlot(this);
        }
        if (previous != null && registeredInOwnerLedger) {
            PerlRuntime.releaseOwnerSlotReferent(previousState, previous);
        }
        registeredInOwnerLedger = false;
        finishDeferredCodeRelease(previous);
        finishDeferredCodePadConstantRelease(previous, kind);
        finishDeferredScalarCellRelease(previous);
        WeakRefRegistry.onStrongOwnerSlotReleased(previous, kind);
        if (kind == Kind.ACTIVE_LEXICAL) {
            WeakRefRegistry.onActiveLexicalOwnerReleased(previous);
        }
    }

    private static void finishDeferredCodeRelease(RuntimeBase previous) {
        if (previous instanceof RuntimeCode code) {
            code.finishActiveCodeOwnerRelease();
        }
    }

    /** Clear an optree's exact compiled edges when its last pad-constant owner leaves. */
    private static void finishDeferredCodePadConstantRelease(RuntimeBase previous, Kind releasedKind) {
        if (releasedKind == Kind.CODE_PAD_CONSTANT && previous instanceof RuntimeCode code) {
            code.releasePadConstantsForUntrackedOwnerSlot();
        }
    }

    /** Retry escaped scalar-cell cleanup after its final Perl owner leaves. */
    static void finishDeferredScalarCellRelease(RuntimeBase previous) {
        if (!(previous instanceof RuntimeScalar scalar)
                || !scalar.referencedByScalarReference
                || scalar.perlLifecycleState() == RuntimeBase.PerlLifecycleState.DESTROYED
                || scalar.refCount > 0
                || scalar.hasClosureCaptureOwner()
                || scalar.localBindingExists
                || MyVarCleanupStack.isRegistered(scalar)
                || scalar.hasScalarCellOwner()
                || PerlRuntime.currentOrNull() == null) {
            return;
        }
        RuntimeScalar.scopeExitCleanup(scalar);
    }


}
