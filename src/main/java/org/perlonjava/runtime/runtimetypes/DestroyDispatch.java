package org.perlonjava.runtime.runtimetypes;

import org.perlonjava.runtime.mro.InheritanceResolver;
import org.perlonjava.runtime.operators.WarnDie;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Central DESTROY dispatch logic for blessed objects.
 * <p>
 * Handles:
 * - Checking whether a class defines DESTROY (or AUTOLOAD)
 * - Caching DESTROY method lookups per blessId
 * - Calling DESTROY with correct Perl semantics (exception → warning, save/restore globals)
 * - Cache invalidation when @ISA changes or methods are redefined
 */
public class DestroyDispatch {

    private static LifecycleRuntimeState state() {
        return PerlRuntime.current().lifecycleState;
    }

    public static boolean isInsideDestroy() {
        return state().currentDestroyTarget != null;
    }

    static RuntimeBase currentDestroyTarget() {
        return state().currentDestroyTarget;
    }

    static void markDestroyTargetRescued() {
        LifecycleRuntimeState state = state();
        state.destroyTargetRescued = true;
        if (state.currentDestroyTarget != null) {
            state.currentDestroyTarget.markPerlResurrected();
        }
    }

    public static void registerIfDestroyable(RuntimeBase referent, int blessId) {
        if (referent == null || blessId == 0) return;
        String className = NameNormalizer.getBlessStr(blessId);
        boolean hasDestroy = className != null && classHasDestroy(blessId, className);
        if (hasDestroy) state().globalDestroyables.add(referent);
        else state().globalDestroyables.remove(referent);
        boolean statementBoundaryCleanup = isStatementBoundaryCleanupClassName(className);
        if ((hasDestroy && className != null && className.endsWith("::Cursor"))
                || statementBoundaryCleanup) {
            state().destroyableObjects.add(referent);
        } else {
            state().destroyableObjects.remove(referent);
        }
        if (statementBoundaryCleanup) {
            state().statementBoundaryDestroyableObjects.add(referent);
            MortalList.noteBoundaryWork();
        } else {
            state().statementBoundaryDestroyableObjects.remove(referent);
        }
    }

    public static void unregisterDestroyable(RuntimeBase referent) {
        if (referent != null) {
            state().destroyableObjects.remove(referent);
            state().statementBoundaryDestroyableObjects.remove(referent);
            state().globalDestroyables.remove(referent);
        }
    }

    public static ArrayList<RuntimeBase> snapshotGlobalDestroyables() {
        return state().globalDestroyables.snapshot();
    }

    public static ArrayList<RuntimeBase> snapshotDestroyableObjects() {
        Set<RuntimeBase> objects = state().destroyableObjects;
        synchronized (objects) {
            return new ArrayList<>(objects);
        }
    }

    public static boolean hasDestroyableObjects() {
        return !state().destroyableObjects.isEmpty();
    }

    static boolean hasStatementBoundaryDestroyableObjects() {
        return !state().statementBoundaryDestroyableObjects.isEmpty();
    }

    static ArrayList<RuntimeBase> snapshotStatementBoundaryDestroyableObjects() {
        Set<RuntimeBase> objects = state().statementBoundaryDestroyableObjects;
        synchronized (objects) {
            return new ArrayList<>(objects);
        }
    }

    // Rescued objects stay in this lifecycle list until their exact owner slots
    // leave. The list is bookkeeping and never owns or traverses the object graph.
    public static boolean isRescued(RuntimeBase referent) {
        if (referent == null) return false;
        java.util.List<RuntimeBase> objects = state().rescuedObjects;
        synchronized (objects) {
            return objects.contains(referent);
        }
    }

    public static boolean hasRescuedObjects() {
        return !state().rescuedObjects.isEmpty();
    }

    /**
     * Check whether the class identified by blessId defines DESTROY (or AUTOLOAD).
     * Result is cached in the destroyClasses BitSet.
     *
     * @param blessId   the numeric class identity (from NameNormalizer.getBlessId)
     * @param className the Perl class name
     * @return true if DESTROY (or AUTOLOAD) is defined in the class hierarchy
     */
    public static boolean classHasDestroy(int blessId, String className) {
        LifecycleRuntimeState state = state();
        int idx = Math.abs(blessId);
        if (state.destroyClassesChecked.get(idx)) {
            return state.destroyClasses.get(idx);
        }
        // First time for this class — check hierarchy.
        // findMethodInHierarchy already falls through to AUTOLOAD if no explicit DESTROY exists.
        RuntimeScalar m = InheritanceResolver.findMethodInHierarchy("DESTROY", className, null, 0);
        state.destroyClassesChecked.set(idx);
        if (m != null && RuntimeCode.isCodeDefined(m)) {
            state.destroyClasses.set(idx);
            // Activate the mortal mechanism now that we know DESTROY classes exist
            MortalList.setActive(true);
            return true;
        }
        return false;
    }

    private static boolean isStatementBoundaryCleanupClassName(String className) {
        return "File::Temp".equals(className)
                || "File::Temp::Dir".equals(className);
    }

    /**
     * Called when inheritance changes (@ISA modified, methods redefined).
     * Clears both the destroyClasses BitSet and the DESTROY method cache.
     */
    /** Cache marker for a class whose method resolution found no DESTROY. */
    private static final RuntimeScalar NO_DESTROY_METHOD = new RuntimeScalar();

    public static void invalidateCache() {
        state().destroyClasses.clear();
        state().destroyClassesChecked.clear();
        state().destroyMethodCache.clear();
    }

    /**
     * Finish destruction for a referent whose final owner has been released.
     *
     * @param referent the RuntimeBase object to destroy
     */
    public static void callDestroy(RuntimeBase referent) {
        callDestroy(referent, false);
    }

    static void callDestroyFromCountedOwner(RuntimeBase referent) {
        callDestroy(referent, true);
    }

    private static void callDestroy(RuntimeBase referent, boolean finalCountedOwner) {
        if (referent instanceof RuntimeScalar cell
                && RuntimeCode.isProtectedTemporaryArgumentCell(cell)) {
            return;
        }
        if (referent instanceof RuntimeCode code && code.hasActiveCodeOwner()) {
            code.deferFinalReleaseToActiveCode();
            return;
        }
        // Resolve a shared glob's published class name before deciding whether
        // the IO holder should defer destruction. A blessed handle's DESTROY
        // method may be responsible for closing the handle, so dispatch that
        // method while the IO holder is still active.
        referent.synchronizePublishedSharedBlessing();
        if (referent instanceof RuntimeGlob glob && glob.ioHolderCount() > 0) {
            String className = NameNormalizer.getBlessStr(glob.blessId);
            boolean hasDestroy = className != null
                    && classHasDestroy(glob.blessId, className);
            if (!hasDestroy) {
                // An open anonymous IO handle is a lifecycle root even though
                // its resource holder is not a Perl-visible reference. If the
                // class has DESTROY, run it while the handle remains usable;
                // otherwise retry cleanup after the final holder is released.
                glob.deferDestructionUntilIoOwnersRelease();
                return;
            }
            // Classes such as IO::Handle and File::Temp close or unlink their
            // resources from DESTROY, so dispatch while the holder is active.
        }

        // A shared aggregate may have runtime-local fetch views. Canonical
        // deletion waits for those views; an otherwise-unowned fetch proxy
        // still clears weak references to its local Perl identity without
        // cascading into shared backing storage.
        RuntimeBase.SharedDestroyDisposition sharedDisposition =
                referent.sharedDestroyDisposition();
        if (sharedDisposition == RuntimeBase.SharedDestroyDisposition.DEFER) return;
        if (sharedDisposition == RuntimeBase.SharedDestroyDisposition.CLEAR_LOCAL_VIEW) {
            referent.beginPerlDestruction();
            WeakRefRegistry.clearWeakRefsTo(referent, finalCountedOwner);
            referent.markPerlDestroyed();
            return;
        }

        if (referent.perlLifecycleState() == RuntimeBase.PerlLifecycleState.DESTROYED) return;

        // Phase 3 (refcount_alignment_plan.md): Re-entry guard.
        // If this object is already inside its own DESTROY body, a transient
        // decrement-to-0 (local temp release, deferred MortalList flush,
        // @DB::args replacement across caller() calls) brought us back here.
        // Restore refCount to 0 so subsequent stores inside the ongoing
        // DESTROY can still track references, then return. The outer
        // doCallDestroy will handle final cleanup based on refCount when
        // its Perl body returns.
        if (referent.currentlyDestroying) return;
        unregisterDestroyable(referent);

        // Phase 3 (refcount_alignment_plan.md): Resurrection re-fire.
        // If a prior DESTROY left refCount > 0 (object resurrected by a
        // strong ref escaping DESTROY), the caller set MIN_VALUE only after
        // the later decrement brought refCount back to 0. Re-invoke the
        // Perl DESTROY now that the resurrected ref has been released.
        // Matches Perl 5's behavior of calling DESTROY multiple times for
        // resurrected objects (DBIC detected_reinvoked_destructor pattern).
        if (referent.destroyFired && referent.needsReDestroy) {
            referent.needsReDestroy = false;
            removeRescuedObject(referent);
            String cn = NameNormalizer.getBlessStr(referent.blessId);
            if (cn != null && !cn.isEmpty()) {
                doCallDestroy(referent, cn);
                return;
            }
            // Unblessed (rare): fall through to cleanup
        }

        // Perl 5 semantics: DESTROY CAN be called multiple times for resurrected
        // objects. However, in PerlOnJava, selective refCount inflation means
        // rescue detection fires more broadly than in Perl 5, so we keep
        // destroyFired=true after rescue to prevent infinite loops.
        // The destroyFired flag acts as a one-shot guard: once DESTROY has fired,
        // subsequent callDestroy invocations just do cleanup (weak ref clearing +
        // cascade) without re-calling the Perl DESTROY method.
        if (referent.destroyFired) {
            // A DESTROY-rescued object stays intact while its current Perl owner
            // slots remain. The rescue queue only schedules this exact owner check.
            if (state().rescuedObjects.contains(referent)) {
                referent.markPerlResurrected();
                return;
            }
            referent.beginPerlDestruction();
            WeakRefRegistry.clearWeakRefsTo(referent, finalCountedOwner);
            releaseTiedContainerOwner(referent);
            if (referent instanceof RuntimeHash hash) {
                MortalList.scopeExitCleanupDestroyedHash(hash);
                MortalList.flush();
            } else if (referent instanceof RuntimeArray arr) {
                MortalList.scopeExitCleanupDestroyedArray(arr);
                MortalList.flush();
            } else if (referent instanceof RuntimeScalar scalar) {
                RuntimeScalar.scopeExitCleanupDestroyed(scalar);
                MortalList.flush();
            } else if (referent instanceof RuntimeCode code) {
                code.releaseStateStorage();
                MortalList.flush();
            }
            referent.markPerlDestroyed();
            return;
        }

        // Release closure captures when a CODE ref's refCount hits 0.
        // This allows captured variables to be properly cleaned up
        // (e.g., blessed objects in captured scalars can fire DESTROY).
        // A current counted CODE_SLOT owner must still have its paired count.
        if (referent instanceof RuntimeCode code) {
            if (code.hasCountedCodeSlots || !code.hasStashCodeSlotOwner()) {
                if (SpecialBlock.hasPendingEndBlock(code)) {
                    // The current END queue cell is a strong owner even if
                    // its legacy count is unavailable. Defer cleanup until
                    // that exact queue slot transfers or releases the code.
                    code.deferFinalReleaseToActiveCode();
                    return;
                }
                code.releaseCaptures();
            }
        } else if (referent instanceof org.perlonjava.runtime.regex.RuntimeRegex regex) {
            regex.releaseExecutableCallbacks();
            if (referent.blessId == 0) {
                int regexpBlessId = NameNormalizer.getBlessId("Regexp");
                if (classHasDestroy(regexpBlessId, "Regexp")) {
                    // qr// is implicitly in class Regexp. Keep live wrappers
                    // unblessed for selective-lifetime compatibility, and
                    // expose the implicit class only at final destruction.
                    referent.blessId = regexpBlessId;
                }
            }
        }

        String className = NameNormalizer.getBlessStr(referent.blessId);
        if (className == null || className.isEmpty()) {
            // Unblessed object — clear weak refs immediately and cascade into elements
            // to decrement refCounts of any tracked references they hold.
            referent.beginPerlDestruction();
            WeakRefRegistry.clearWeakRefsTo(referent, finalCountedOwner);
            releaseTiedContainerOwner(referent);
            // This path can run inside another object's DESTROY callback.
            // Drain only the outgoing releases added by this dying referent
            // before returning to that Perl code; otherwise its B::REFCNT
            // checks observe child edges from a hash already marked destroyed.
            MortalList.pushMark();
            try {
                if (referent instanceof RuntimeHash hash) {
                    MortalList.scopeExitCleanupDestroyedHash(hash);
                } else if (referent instanceof RuntimeArray arr) {
                    MortalList.scopeExitCleanupDestroyedArray(arr);
                } else if (referent instanceof RuntimeScalar scalar) {
                    RuntimeScalar.scopeExitCleanupDestroyed(scalar);
                } else if (referent instanceof RuntimeCode code) {
                    code.releaseStateStorage();
                }
            } finally {
                MortalList.popAndFlush();
            }
            referent.markPerlDestroyed();
            return;
        }

        // Blessed object — DEFER clearWeakRefsTo until after DESTROY.
        // In Perl 5, weak references are only cleared after DESTROY if the object
        // was NOT resurrected. Schema::DESTROY relies on $source->{schema} (a weak
        // ref to the Schema) still being alive during DESTROY so it can find a
        // source with refcount > 1 and re-attach. Clearing weak refs before DESTROY
        // would break this self-save pattern.
        doCallDestroy(referent, className);
    }

    /**
     * Perform the actual DESTROY method call.
     */
    private static void doCallDestroy(RuntimeBase referent, String className) {
        LifecycleRuntimeState state = state();
        referent.beginPerlDestruction();
        int destroyBlessId = referent.blessId;
        // Use cached method if available
        RuntimeScalar destroyMethod = state.destroyMethodCache.get(referent.blessId);
        if (destroyMethod == NO_DESTROY_METHOD) {
            destroyMethod = null;
        } else if (destroyMethod == null) {
            destroyMethod = InheritanceResolver.findMethodInHierarchy(
                    "DESTROY", className, null, 0);
            // Cache absence too; invalidateCache() runs when @ISA, DESTROY or
            // AUTOLOAD changes, which are the only inputs to this lookup.
            state.destroyMethodCache.put(referent.blessId,
                    destroyMethod == null ? NO_DESTROY_METHOD : destroyMethod);
        }

        if (destroyMethod == null || !RuntimeCode.isCodeDefined(destroyMethod)) {
            // No DESTROY method — clear weak refs and cascade cleanup into elements
            // to decrement refCounts of any tracked references they hold.
            // Without this, blessed objects without DESTROY (e.g., Moo objects like
            // DBIx::Class::Storage::BlockRunner) leak their contained references.
            MortalList.pushMark();
            try {
                WeakRefRegistry.clearWeakRefsTo(referent);
                releaseTiedContainerOwner(referent);
                if (referent instanceof RuntimeHash hash) {
                    MortalList.scopeExitCleanupDestroyedHash(hash);
                } else if (referent instanceof RuntimeArray arr) {
                    MortalList.scopeExitCleanupDestroyedArray(arr);
                } else if (referent instanceof RuntimeScalar scalar) {
                    RuntimeScalar.scopeExitCleanupDestroyed(scalar);
                } else if (referent instanceof RuntimeCode code) {
                    code.releaseStateStorage();
                }
            } finally {
                // A no-DESTROY cleanup is a nested lifecycle boundary. Drain
                // only releases created while clearing this referent; a global
                // flush here can consume an unrelated RETURN_VALUE that the
                // enclosing expression has not transferred to its receiver.
                MortalList.popAndFlush();
            }
            referent.markPerlDestroyed();
            return;
        }

        // Snapshot explicit owner identities before invoking DESTROY so
        // callback argument slots are not mistaken for resurrection. This
        // decision is based on owner changes in every phase, not on whether
        // cleanup happens during a top-level flush.
        boolean checkingOwnerSlotDelta = true;
        Set<PerlOwnerSlot> ownerSlotsAtStart = Collections.newSetFromMap(
                new IdentityHashMap<>());
        for (PerlOwnerSlot ownerSlot : referent.ownerSlotSnapshot()) {
            if (ownerSlot.isActive()) ownerSlotsAtStart.add(ownerSlot);
        }

        // Mark as destroyed only once we will run Perl DESTROY. Setting destroyFired
        // before the null check above incorrectly skips PPI::Element::DESTROY (and
        // any other Perl destructor) when method resolution transiently returned null
        // or fell through without a CODE ref — leaving PPI::_PARENT keys orphaned.
        // Prevents re-entrant Perl DESTROY for the same object; see callDestroy.
        referent.destroyFired = true;

        // If findMethodInHierarchy returned an AUTOLOAD sub (because no explicit DESTROY
        // exists), we need to set $AUTOLOAD before calling it. The method resolver sets
        // autoloadVariableName on the RuntimeCode when it falls through to the AUTOLOAD pass.
        RuntimeCode code = (RuntimeCode) destroyMethod.value;
        if (code.autoloadVariableName != null) {
            String fullMethodName = className + "::DESTROY";
            GlobalVariable.getGlobalVariable(code.autoloadVariableName).set(fullMethodName);
        }

        // Perl requires: local($@) around DESTROY — save before try so it
        // is restored even when DESTROY throws (die inside DESTROY).
        RuntimeScalar savedDollarAt = new RuntimeScalar();
        RuntimeScalar dollarAt = GlobalVariable.getGlobalVariable("main::@");
        savedDollarAt.type = dollarAt.type;
        savedDollarAt.value = dollarAt.value;

        // Enable rescue detection: track the DESTROY target and reset the flag.
        // During DESTROY, if $self is stored in a hash element (e.g.,
        // Schema::DESTROY reattaching to a ResultSource), RuntimeHash.put
        // will detect the referent and set destroyTargetRescued = true.
        // After DESTROY, if rescued, skip cascade to keep internals alive.
        RuntimeBase savedTarget = state.currentDestroyTarget;
        boolean savedRescued = state.destroyTargetRescued;
        state.currentDestroyTarget = referent;
        state.destroyTargetRescued = false;

        boolean savedCurrentlyDestroying = referent.currentlyDestroying;
        referent.currentlyDestroying = true;

        boolean callbackCompleted = false;
        try {
            // Build $self reference to pass as $_[0]
            RuntimeScalar self = new RuntimeScalar();
            // Determine the reference type based on the referent's runtime class.
            // Order matters: RuntimeGlob extends RuntimeScalar, so check RuntimeGlob
            // BEFORE RuntimeScalar to avoid misclassifying globs as plain references.
            if (referent instanceof RuntimeHash) {
                self.type = RuntimeScalarType.HASHREFERENCE;
            } else if (referent instanceof RuntimeArray) {
                self.type = RuntimeScalarType.ARRAYREFERENCE;
            } else if (referent instanceof RuntimeGlob) {
                self.type = RuntimeScalarType.GLOBREFERENCE;
            } else if (referent instanceof RuntimeScalar) {
                self.type = RuntimeScalarType.REFERENCE;
            } else if (referent instanceof RuntimeCode) {
                self.type = RuntimeScalarType.CODE;
            } else {
                self.type = RuntimeScalarType.REFERENCE; // fallback
            }
            self.value = referent;
            self.destroySelfArgument = true;

            RuntimeArray args = new RuntimeArray();
            args.push(self);
            if (!args.elements.isEmpty()) {
                args.elements.get(args.elements.size() - 1).destroySelfArgument = true;
            }
            // Phase 3: Snapshot pending size so we can drain only the entries
            // added during apply (shift @_, $self scope exit) without
            // clobbering outer-scope pending entries.
            int pendingBefore = MortalList.pendingSize();
            try {
                RuntimeCode.apply(destroyMethod, args, RuntimeContextType.VOID);
            } finally {
                    try {
                    // Drain entries added by DESTROY even when the Perl body
                    // throws; scope cleanup must finish before its callback
                    // owner is released.
                    MortalList.drainPendingSince(pendingBefore);
                } finally {
                    // Balance the args.push(self) increment on both normal
                    // and exceptional exits. If DESTROY consumed the element
                    // via shift, args.elements is empty and MortalList already
                    // released that owner. Otherwise retire its exact slot and
                    // paired count without recursively entering callDestroy
                    // while the same referent is still in its DESTROY frame.
                    for (RuntimeScalar elem : args.elements) {
                        if (elem != null && elem.refCountOwned
                                && elem.value instanceof RuntimeBase) {
                            MortalList.releaseDestroySelfArgument(
                                    elem, "DestroyDispatch.doCallDestroy args balance");
                        }
                    }
                    args.elements.clear();
                    args.elementsOwned = false;
                }
            }

            callbackCompleted = true;
            finishDestroyOwnership(referent, className, destroyBlessId,
                    checkingOwnerSlotDelta, ownerSlotsAtStart);
        } catch (Exception e) {
            String msg = e.getMessage();
            if (msg == null) msg = e.getClass().getName();
            // Use the misc warning category while retaining WarnDie's normal
            // $SIG{__WARN__} delivery. In Perl, cleanup exceptions are
            // suppressible with `no warnings 'misc'`.
            // Perl 5 prefixes DESTROY warnings with \t. Do NOT add \n — let
            // WarnDie.warn() handle the " at file line N\n" suffix naturally.
            // If msg already ends with \n (e.g., die "msg\n"), warn suppresses
            // the suffix. If msg doesn't (e.g., die $ref), warn appends it.
            String warning = "\t(in cleanup) " + msg;
            String warningBits = e instanceof PerlDieException dieException
                    && dieException.getWarningBits() != null
                    ? dieException.getWarningBits()
                    : RuntimeCode.getWarningBitsForCode(code);
            try {
                if (!(e instanceof PerlDieException dieException
                        && dieException.isMiscWarningSuppressed())) {
                    WarnDie.warnWithCategoryFromCode(
                            new RuntimeScalar(warning),
                            new RuntimeScalar(""), "misc", warningBits);
                }
            } finally {
                if (!callbackCompleted) {
                    finishDestroyOwnership(referent, className, destroyBlessId,
                            checkingOwnerSlotDelta, ownerSlotsAtStart);
                }
            }
        } finally {
            if (referent.needsReDestroy || state.destroyTargetRescued
                    || state.rescuedObjects.contains(referent)) {
                referent.markPerlResurrected();
            } else {
                referent.markPerlDestroyed();
            }
            // Restore the DESTROY target and rescue flag for nested DESTROY calls
            state.currentDestroyTarget = savedTarget;
            state.destroyTargetRescued = savedRescued;
            // Phase 3: Exit DESTROY state. A weak slot promoted during the
            // callback acquires its paired count and owner identity through
            // the ordinary unweaken/store transition. Do not rebuild a count
            // from surviving storage here: that would hide a missing producer.
            referent.currentlyDestroying = savedCurrentlyDestroying;
            int newCurrentCountedOwners = countNewCurrentCountedOwnerSlots(
                    referent, ownerSlotsAtStart);
            if ((!referent.isRefCountTracked() || referent.refCount == 0)
                    && newCurrentCountedOwners != 0) {
                throw new IllegalStateException("DESTROY returned with "
                        + newCurrentCountedOwners + " newly acquired counted Perl owner slot(s) "
                        + "but refCount is zero for "
                        + referent.getClass().getSimpleName());
            }
            // Restore $@ — must happen whether DESTROY succeeded or threw.
            // Without this, die inside DESTROY would clobber the caller's $@.
            dollarAt.type = savedDollarAt.type;
            dollarAt.value = savedDollarAt.value;
        }
    }

    /** Final destruction releases magic even when an expression still borrows the container. */
    private static void releaseTiedContainerOwner(RuntimeBase referent) {
        if (referent instanceof RuntimeHash hash && hash.elements instanceof TieHash tieHash) {
            tieHash.releaseTiedObject();
        } else if (referent instanceof RuntimeArray array && array.elements instanceof TieArray tieArray) {
            tieArray.releaseTiedObject();
        }
    }

    /** The callback's success or failure does not change its ownership obligations. */
    private static void finishDestroyOwnership(
            RuntimeBase referent, String className, int destroyBlessId,
            boolean checkingGlobalOwnerDelta, Set<PerlOwnerSlot> ownerSlotsAtStart) {
        LifecycleRuntimeState state = state();
        if (referent.blessId != destroyBlessId) {
            String reblessedClassName = NameNormalizer.getBlessStr(referent.blessId);
            // Compare names: a same-class bless can receive a new runtime-local
            // ID without starting a new destruction lifecycle. Dispatch directly
            // while the current DESTROY frame still guards callDestroy reentry.
            if (reblessedClassName != null && !reblessedClassName.isEmpty()
                    && !reblessedClassName.equals(className)) {
                referent.destroyFired = false;
                doCallDestroy(referent, reblessedClassName);
                return;
            }
        }
        if (hasEscapedPerlOwner(referent, checkingGlobalOwnerDelta,
                ownerSlotsAtStart) && !state.destroyTargetRescued) {
            referent.needsReDestroy = true;
            warnIfResurrectedDuringGlobalDestruction(referent, className);
            return;
        }
        if (state.destroyTargetRescued) {
            if ("DESTRUCT".equals(GlobalVariable.getGlobalVariable(
                    GlobalContext.GLOBAL_PHASE).toString())) {
                warnIfResurrectedDuringGlobalDestruction(referent, className);
            }
            // A weak slot promoted to a rescuing strong owner keeps the
            // object's contents and observers until its rescue lifetime ends.
            // Its final release must dispatch DESTROY again, as Perl does for
            // an object whose first destructor installed a current Perl owner.
            // A rescue marker without an owner identity is only lifecycle
            // bookkeeping and should proceed directly to final cleanup.
            referent.needsReDestroy = hasLivePerlOwnerIdentity(referent);
            state.rescuedObjects.add(referent);
            return;
        }
        WeakRefRegistry.clearWeakRefsTo(referent);
        releaseTiedContainerOwner(referent);
        if (referent instanceof RuntimeHash hash) {
            MortalList.scopeExitCleanupDestroyedHash(hash);
        } else if (referent instanceof RuntimeArray array) {
            MortalList.scopeExitCleanupDestroyedArray(array);
        } else if (referent instanceof RuntimeScalar scalar) {
            RuntimeScalar.scopeExitCleanupDestroyed(scalar);
        } else if (referent instanceof RuntimeCode code) {
            // Blessed CVs may resurrect in DESTROY. Their state pad remains
            // intact through the callback and the resurrection decision.
            code.releaseStateStorage();
        } else {
            return;
        }
        MortalList.flush();
    }

    /**
     * Decide resurrection from Perl owner slots. Counts include runtime
     * temporaries and lifecycle bridges, so a positive value without a current
     * Perl owner identity is not evidence that DESTROY installed a reference.
     */
    static boolean hasEscapedPerlOwner(RuntimeBase referent,
                                       boolean checkingGlobalOwnerDelta,
                                       Set<PerlOwnerSlot> ownerSlotsAtStart) {
        if (checkingGlobalOwnerDelta) {
            return hasNewPerlOwnerSlot(referent, ownerSlotsAtStart);
        }
        Set<PerlOwnerSlot> ownerSlots = referent.ownerSlotSnapshot();
        if (hasCurrentPerlOwnerSlot(referent, ownerSlots)) return true;
        if (referent.hasSemanticCaptureOwner()) return true;
        return false;
    }

    static boolean hasNewPerlOwnerSlot(
            RuntimeBase referent, Set<PerlOwnerSlot> ownerSlotsAtStart) {
        for (PerlOwnerSlot ownerSlot : referent.ownerSlotSnapshot()) {
            if ((ownerSlotsAtStart == null || !ownerSlotsAtStart.contains(ownerSlot))
                    && isCurrentPerlOwnerSlot(referent, ownerSlot)) return true;
        }
        return false;
    }

    private static int countNewCurrentCountedOwnerSlots(
            RuntimeBase referent, Set<PerlOwnerSlot> ownerSlotsAtStart) {
        int count = 0;
        for (PerlOwnerSlot ownerSlot : referent.ownerSlotSnapshot()) {
            if (ownerSlotsAtStart != null && ownerSlotsAtStart.contains(ownerSlot)) continue;
            if (PerlOwnerSlot.isCountedKind(ownerSlot.kind())
                    && isCurrentPerlOwnerSlot(referent, ownerSlot)) {
                count++;
            }
        }
        return count;
    }

    static boolean hasCurrentPerlOwnerSlot(RuntimeBase referent) {
        return referent != null && referent.hasCurrentPerlOwnerSlotIdentity();
    }

    /**
     * Whether a live Perl owner remains apart from the rescued-object queue,
     * temporary roots, and compatibility counts. The rescued-object caller
     * uses this after an explicit overwrite to decide whether nested weak
     * callbacks still have an owning Perl path.
     */
    static boolean hasLivePerlOwnerIdentity(RuntimeBase referent) {
        return referent != null
                && (referent.localBindingExists
                    || referent.hasPendingReturnOwner()
                    || referent.hasSemanticCaptureOwner()
                    || hasCurrentPerlOwnerSlot(referent));
    }

    private static boolean hasCurrentPerlOwnerSlot(
            RuntimeBase referent, Set<PerlOwnerSlot> ownerSlots) {
        for (PerlOwnerSlot ownerSlot : ownerSlots) {
            if (isCurrentPerlOwnerSlot(referent, ownerSlot)) return true;
        }
        return false;
    }

    static boolean canProveCurrentPerlOwnership(PerlOwnerSlot.Kind kind) {
        return switch (kind) {
            case TEMPORARY_ROOT, IO_RESOURCE_HOLDER, ARGUMENT_ALIAS, ARGUMENT_VALUE,
                    RETURN_VALUE, ACTIVE_CODE -> false;
            default -> true;
        };
    }

    /**
     * Check one newly installed slot as an owner after DESTROY. Call and
     * return transfer slots, argument aliases, active frames, and temporary
     * roots are runtime scaffolding at this boundary. Durable counted slots
     * are checked against their current scalar or container storage;
     * identity-only slots are already tied to their
     * owning storage lifecycle.
     */
    static boolean isCurrentPerlOwnerSlot(RuntimeBase referent, PerlOwnerSlot slot) {
        if (slot == null || !slot.isActive() || slot.referent() != referent) return false;
        PerlOwnerSlot.Kind kind = slot.kind();
        if (!canProveCurrentPerlOwnership(kind)) return false;
        switch (kind) {
            case ARGUMENT_CONTAINER -> {
                RuntimeScalar owner = slot.countedScalarOwner();
                return owner != null && owner.isCurrentCountedScalarOwner(referent, slot);
            }
            case ARRAY_ELEMENT, HASH_ELEMENT -> {
                RuntimeScalar owner = slot.countedScalarOwner();
                return owner != null
                        && owner.hasCurrentAggregateElementPerlStorageOwner(referent, slot);
            }
            case SCALAR_CELL, CODE_SLOT, TIE_HANDLER, ARGUMENT_TIE_HANDLER -> {
                RuntimeScalar owner = slot.countedScalarOwner();
                return owner != null && owner.isCurrentCountedScalarOwner(referent, slot);
            }
            case UNTRACKED_REFERENCE -> {
                RuntimeScalar owner = slot.untrackedScalarOwner();
                return owner != null
                        && !owner.isTransientArgumentValueOwner()
                        && (owner.hasLiveDurableStrongValueSlot()
                            || ((referent.blessId != 0
                                    || referent.isWeaklyRefCountTracked())
                                && owner.hasCurrentAggregateStorageSlot()))
                        && !WeakRefRegistry.isweak(owner)
                        && (owner.type & RuntimeScalarType.REFERENCE_BIT) != 0
                        && owner.value == referent;
            }
            case SCALAR_REFERENCE_CONTENTS -> {
                RuntimeScalar owner = slot.scalarContentsOwner();
                RuntimeScalar scalarCell = slot.scalarReferenceCell();
                return owner != null && scalarCell != null
                        && !owner.isTransientArgumentValueOwner()
                        && owner.scalarReferenceContentsOwner == slot
                        && owner.hasLiveDurableStrongValueSlot()
                        && !WeakRefRegistry.isweak(owner)
                        && owner.type == RuntimeScalarType.REFERENCE
                        && owner.value == scalarCell
                        && !WeakRefRegistry.isweak(scalarCell)
                        && (scalarCell.type & RuntimeScalarType.REFERENCE_BIT) != 0
                        && scalarCell.value == referent;
            }
            case SCALAR_CAPTURE -> {
                RuntimeCode captureOwner = slot.captureOwner();
                return captureOwner != null && captureOwner.hasPerlOwnerForCapture();
            }
            case CLOSURE_PAD -> {
                return slot.isNativeCaptureOwner() || slot.legacyCaptureCount() > 0;
            }
            case IO_VIA_LAYER -> {
                return true;
            }
            case CODE_PAD_CONSTANT -> {
                return true;
            }
            default -> {
                return slot.isNativeOwner();
            }
        }
    }

    /**
     * Warn when a destructor revives an object during global teardown.
     *
     * The global phase is the lifecycle boundary. An ordinary statement-level
     * temporary flush must not make a RUN-phase resurrection look like teardown.
     */
    private static void warnIfResurrectedDuringGlobalDestruction(RuntimeBase referent, String className) {
        String phase = GlobalVariable.getGlobalVariable(GlobalContext.GLOBAL_PHASE).toString();
        if (!"DESTRUCT".equals(phase)) return;
        String name = className == null || className.isEmpty()
                ? NameNormalizer.getBlessStr(referent.blessId) : className;
        WarnDie.warn(new RuntimeScalar(
                        "DESTROY created new reference to dead object '" + name
                                + "' during global destruction.\n"),
                new RuntimeScalar(""));
    }

    /**
     * Recheck objects preserved after Perl DESTROY because their destructor may have
     * installed a new owner slot. The rescue list schedules these checks but is not itself
     * a Perl owner. An object with no current Perl owner can finish destruction now;
     * otherwise it stays queued until a later owner release.
     */
    public static void processRescuedObjects() {
        java.util.List<RuntimeBase> rescuedObjects = state().rescuedObjects;
        if (rescuedObjects.isEmpty()) return;
        // Snapshot and clear to avoid ConcurrentModificationException
        java.util.List<RuntimeBase> snapshot;
        synchronized (rescuedObjects) {
            snapshot = new java.util.ArrayList<>(rescuedObjects);
            rescuedObjects.clear();
        }
        boolean anyProcessed = false;
        for (RuntimeBase obj : snapshot) {
            if (obj.destroyFired && !hasLivePerlOwnerIdentity(obj)) {
                // The rescue list is lifecycle bookkeeping, not an owning
                // reference. A positive count can belong to a real promoted
                // slot, so only current Perl owner identities decide whether
                // the object is still alive.
                callDestroy(obj);
                anyProcessed = true;
            } else {
                // Keep tracking it until its last current Perl owner leaves.
                rescuedObjects.add(obj);
            }
        }
        if (anyProcessed) {
            MortalList.flush();
        }
    }

    private static void removeRescuedObject(RuntimeBase referent) {
        java.util.List<RuntimeBase> rescuedObjects = state().rescuedObjects;
        synchronized (rescuedObjects) {
            rescuedObjects.remove(referent);
        }
    }
}
