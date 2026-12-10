# Weaken & DESTROY - Architecture Guide

**Last Updated:** 2026-12-09
**Status:** PRODUCTION READY
- 841/841 Moo subtests (100%)
- 13858/13858 DBIx::Class subtests across 314 test files (100%, 0 Dubious) — measured on branch `perf/dbic-safe-port` at `2ef41907d`
- 2935/2935 Template-Toolkit subtests (100%)
- `dev/sandbox/destroy_weaken/*.t`: 213/213

Owner-slot model: [refcount-owner-ledger.md](refcount-owner-ledger.md).
See also [dev/design/refcount_alignment_plan.md](../design/refcount_alignment_plan.md),
[dev/design/refcount_alignment_progress.md](../design/refcount_alignment_progress.md),
[dev/design/refcount_alignment_52leaks_plan.md](../design/refcount_alignment_52leaks_plan.md),
[dev/design/perf-dbic-safe-port.md](../design/perf-dbic-safe-port.md), and
[dev/modules/moose_support.md](../modules/moose_support.md) (D-W6.7 → D-W6.18 walker-gate
investigation log) for the 2026-04 alignment work that closes the remaining Perl-parity gaps.

---

## Overview

PerlOnJava implements Perl 5's `DESTROY` and `Scalar::Util::weaken` semantics
using a **selective reference-counting overlay** on top of the JVM's tracing
garbage collector. The JVM already handles memory reclamation (including
circular references), so PerlOnJava does not need full Perl 5-style refcounting.
Instead, it tracks refcounts only when Perl-visible lifetime behavior depends
on deterministic release: objects blessed into a class with a `DESTROY`
method, weakened objects, and aggregates whose stored references participate
in observable destruction or resource ownership. An empty or plain-value
blessed hash or array stays untracked. Everything else is left to JVM graph
reachability with minimal bookkeeping. Weak
references (`weaken()`) are tracked in a separate registry (`WeakRefRegistry`)
and are cleared when a tracked object's refcount hits zero or when a
reachability sweep determines the object is unreachable from Perl roots.

The system is designed around three principles:

1. **Low cost when unused.** `MortalList.active` is always `true` (required for
   balanced refCount tracking on birth-tracked objects), but most operations
   are guarded by cheap checks (`refCount >= 0`, `refCountOwned`, empty
   pending list) that short-circuit for untracked objects.

2. **Correctness over completeness.** The system tracks only objects whose
   lifecycle is observable, avoiding the full Perl 5 reference-counting
   burden. Weak references are registered externally and cleared when their
   referent's lifetime ends.

3. **Perl-semantics first.** Ownership that affects deterministic destruction
   is recorded at the Perl scalar boundary. The reachability walker
   (`ReachabilityWalker` + opt-in `Internals::jperl_gc()`) remains a
   conservative cleanup aid for weak references, not the source of closure
   lifetime semantics.

---

## Core Concepts

### refCount State Machine

Every `RuntimeBase` (the superclass of `RuntimeHash`, `RuntimeArray`,
`RuntimeCode`, `RuntimeScalar` as referent) carries a `refCount` field:

```
                bless into DESTROY class
    -1 ───────────────────────────────────► 0
 (untracked)                            (birth-tracked)
    │                                       │
    │ weaken()                              │ setLarge() copies ref
    │ (heuristic,                           │ into a variable
    │  non-CODE only)                       │
    │                                       ▼
    ▼                                      1+
   -2                                   (N strong refs)
(WEAKLY_TRACKED)                            │
    │                                       │ last strong ref dropped
    │ explicit undef()                      │ (decrement hits 0)
    │ of a strong ref                       │
    │                                       ▼
    └──────────────────────────────────► MIN_VALUE
                                         (destroyed)
                                              │
                                              └──► DestroyDispatch.callDestroy()
                                                   WeakRefRegistry.clearWeakRefsTo()
```

During `DESTROY` execution (Phase 3 — 2026-04 alignment work), the lifecycle
temporarily expands:

```
    MIN_VALUE ─────► 0 (with currentlyDestroying = true)
                     │
                     │ DESTROY body runs. Increments/decrements work normally.
                     │ Re-entry into callDestroy while currentlyDestroying is
                     │ true resets refCount to 0 and returns (no re-invocation).
                     │
                     ▼
           refCount > 0 after DESTROY body (resurrection):
                     │    needsReDestroy = true; object stays alive.
                     │    When the next decrement hits 0, DESTROY fires again.
                     │
           refCount == 0 after DESTROY body (normal):
                     │    refCount = MIN_VALUE; weak refs cleared; cascade
                     │    cleanup into hash/array contents.
```

See `RuntimeBase.currentlyDestroying` and `RuntimeBase.needsReDestroy`, and
`DestroyDispatch.doCallDestroy()`.

**NOTE on WEAKLY_TRACKED (-2):**

This state is entered via **one** path: `weaken()` on an **untracked non-CODE
object** (refCount == -1). Since strong refs to untracked objects are never
counted, WEAKLY_TRACKED allows `undefine()` to clear weak refs when a strong
reference is explicitly dropped. This may clear weak refs too eagerly when
multiple strong refs exist, but unblessed objects have no DESTROY, so
over-eager clearing causes no side effects beyond the weak ref becoming undef.

**Why only `undefine()` clears:**  `setLarge()` and `scopeExitCleanup()` do
**not** clear weak refs for WEAKLY_TRACKED objects. Since WEAKLY_TRACKED objects
have no refCountOwned tracking on pre-existing strong refs, overwriting one
reference doesn't mean no other strong refs exist. Closures may capture copies
(e.g., Sub::Quote's `$_QUOTED` capture), so clearing on scope exit or overwrite
would break Sub::Quote/Moo constructor inlining.

**Why CODE refs are excluded:** CODE refs live in both lexicals AND the symbol
table (stash), but stash assignments (`*Foo::bar = $coderef`) bypass
`setLarge()`, making the stash reference invisible to refcounting. Transitioning
CODE refs to WEAKLY_TRACKED would cause premature clearing when a lexical
reference is overwritten — even though the CODE ref is still alive in the stash.
This would break Sub::Quote/Sub::Defer (which use `weaken()` for
back-references) and cascade to break Moo's accessor inlining.

| Value | Meaning |
|-------|---------|
| `-1` | **Untracked.** Default state. An object blessed into a class without DESTROY stays untracked unless it has weak observers, an existing counted owner, or observable aggregate children. `weaken()` transitions non-CODE objects to WEAKLY_TRACKED (-2) and registers the weak ref in WeakRefRegistry. CODE refs stay at -1. |
| `0` | **Birth-tracked.** A fresh object blessed into a DESTROY class, an anonymous aggregate containing reference elements, or a closure with captures. No variable holds a reference yet -- `setLarge()` will increment to 1 on first assignment. |
| `> 0` | **Tracked.** N strong references exist in named variables. Each `setLarge()` assignment increments; each scope exit or reassignment decrements. |
| `-2` | **WEAKLY_TRACKED.** Entered when `weaken()` is called on an untracked non-CODE object (refCount == -1). A heuristic allowing weak ref clearing when a strong ref is explicitly dropped via `undefine()`. `setLarge()` and `scopeExitCleanup()` do NOT clear weak refs for this state — only explicit `undefine()`. |
| `MIN_VALUE` | **Destroyed.** DESTROY has been called (or is in progress). Prevents double-destruction. |

### Scalar-reference temporaries

`RuntimeScalar.createReference()` birth-tracks an unbound scalar return value
when it has no lexical registration, closure capture, package-global root, or
aggregate owner. This makes `weaken(\(sub_return()))` clear immediately, as in
Perl, while references to named scalars and aggregate elements remain alive.

The promoted scalar is marked `ephemeralScalarReferenceReferent`. When its sole
counted reference is weakened, `WeakRefRegistry` can clear it directly without
calling `ReachabilityWalker`: the ownership checks performed at promotion prove
there is no hidden strong owner. This keeps the hot operation constant-time.

### Ownership: `refCountOwned`

Each `RuntimeScalar` has a `boolean refCountOwned` field. When true, this scalar
"owns" one increment on its referent's `refCount`. This prevents double-
decrement: only the owner decrements when the scalar is reassigned or goes out
of scope.

### Capture Count

`RuntimeScalar.captureCount` tracks how many closures capture this variable.
When `captureCount > 0`, `scopeExitCleanup()` behaviour depends on the type:

- **CODE refs:** The value's refCount is still decremented (falls through to
  `deferDecrementIfTracked`) so that the `RuntimeCode` is eventually destroyed
  and its `releaseCaptures()` fires. This is critical for eval STRING closures
  that capture all visible lexicals.

- **Non-CODE refs:** `scopeExitCleanup()` returns early. The closure keeps
  the value alive; premature decrement would clear weak refs in Sub::Quote.

- **Self-referential cycle:** If a CODE scalar captures itself (common with
  eval STRING), `scopeExitCleanup()` detects the cycle and removes the
  self-reference from the captures array, breaking the cycle.

`RuntimeScalar.scopeExited` is set to `true` when `scopeExitCleanup()` fires
on a captured variable. This tells `releaseCaptures()` that the variable's scope
has already exited, so it should call `deferDecrementIfTracked()` on that
variable to trigger destruction.

When a captured non-CODE scalar is a borrowed copy without its own
`refCountOwned` token, `retainClosureCapture()` gives the referent one
capture-owned token per closure. `releaseClosureCapture()` releases those
tokens when the closure is discarded; reassignment and `weaken()` release them
from the old referent as well. Weak slots, destroyed or `WEAKLY_TRACKED`
referents, and untracked values receive no token. Thus a live closure retains
the object reachable through its lexical pad, while generated capture metadata
and conservative JVM object graphs remain opaque to the lifetime accounting.

---

## System Components

### File Map

| File | Role |
|------|------|
| `RuntimeBase.java` | Defines `refCount`, `blessId`, `destroyFired`, `currentlyDestroying`, `needsReDestroy`, `localBindingExists`, `storedInPackageGlobal`, `activeOwners` fields on all referent types; `recordActiveOwner` / `releaseActiveOwner` / `reachableOwnerCount` |
| `RuntimeScalar.java` | `setLarge()` (increment/decrement), `scopeExitCleanup()`, `undefine()`, `incrementRefCountForContainerStore()` |
| `RuntimeList.java` | `setFromList()` -- list destructuring with materialized copy refcount undo |
| `RuntimeHash.java` | `createReferenceWithTrackedElements()` (birth-tracking for anonymous hashes), `delete()` with deferred decrement, `isGlobalPackageHash` flag |
| `RuntimeArray.java` | `createReferenceWithTrackedElements()` (element tracking), `setFromListAliased()` (Phase 2: `@DB::args` population without refCount inflation) |
| `WeakRefRegistry.java` | Weak reference tracking: forward set + reverse map; `snapshotWeakRefReferents()` for Phase 4 walker |
| `DestroyDispatch.java` | DESTROY method resolution, caching, invocation; Phase 3 state machine (`currentlyDestroying` / `needsReDestroy`); `snapshotRescuedForWalk()` for Phase 4 walker |
| `MortalList.java` | Deferred decrements (FREETMPS equivalent); Phase 3 `pendingSize()` / `drainPendingSince()` for DESTROY body's deferred decrements; property-based walker gate (D-W6.18) at `flush()` with per-flush reachable-set cache |
| `ReachabilityWalker.java` | Phase 4 mark-and-sweep from Perl roots; `sweepWeakRefs()` clears weak refs for unreachable objects; `findPathTo()` diagnostic; `isScalarReachable()` for owner-scalar liveness checks (D-W6.16) |
| `RuntimeBaseProxy.java` / `RuntimeHashProxyEntry.java` | Mark stored values as `storedInPackageGlobal` when the parent hash is a package-global (D-W6.18) |
| `GlobalDestruction.java` | End-of-program stash walking |
| `ReferenceOperators.java` | `bless()` -- activates tracking |
| `RuntimeGlob.java` | CODE slot replacement -- optree reaping emulation |
| `RuntimeCode.java` | `padConstants` registry, `releaseCaptures()`, eval BLOCK capture release in `apply()`, `caller()` populates `@DB::args` via `setFromListAliased` |
| `TiedVariableBase.java` | Tie wrapper refCount increment/decrement for DESTROY on `untie` |
| `RuntimeRegex.java` | `cloneTracked()` for qr// objects; per-callsite caching for m?PAT? |
| `EmitStatement.java` | Generates scope-exit `MortalList` bytecode (`pushMark`/`popAndFlush`/`scopeExitCleanup`) |
| `GlobalRuntimeScalar.java` | `dynamicSaveState()`/`dynamicRestoreState()` refCount displacement for `local` on globals |
| `Internals.java` (perlmodule) | `SvREFCNT`, `jperl_gc`, `jperl_refstate[_str]`, `jperl_trace_to` -- Perl-visible diagnostic and control API |

---

## Component Deep Dives

### 1. WeakRefRegistry

**Path:** `org.perlonjava.runtime.runtimetypes.WeakRefRegistry`

Manages all weak references using two identity-based data structures:

- **`weakScalars`** (`Set<RuntimeScalar>`) -- forward set of all scalars
  currently holding a weak reference.
- **`referentToWeakRefs`** (`IdentityHashMap<RuntimeBase, Set<RuntimeScalar>>`)
  -- reverse map from referent to its weak scalars. Used by
  `clearWeakRefsTo()` to null out all weak refs when a referent is destroyed.

**Key operations:**

| Method | What it does |
|--------|--------------|
| `weaken(ref)` | Validates ref is a reference (no-op for undef). If already weak, returns (idempotent -- prevents double-decrement). If referent is already destroyed (`MIN_VALUE`), immediately sets ref to `UNDEF/null` and returns. Otherwise, adds to both maps. Clears `ref.refCountOwned = false` to prevent spurious decrements on scope exit/overwrite. Adjusts refCount: if tracked (>0), decrements strong count; if it hits 0, sets `MIN_VALUE` and triggers DESTROY. If untracked (-1) and NOT a CODE ref, transitions to WEAKLY_TRACKED (-2) as a heuristic for weak ref clearing. CODE refs stay at -1 (stash refs bypass setLarge). |
| `isweak(ref)` | Returns `weakScalars.contains(ref)`. |
| `unweaken(ref)` | Removes from both maps. If referent is tracked (`refCount >= 0`), re-increments refCount and restores `refCountOwned = true`. If referent is untracked, destroyed, or WEAKLY_TRACKED, no refCount adjustment (unweaken is effectively a no-op for these states). |
| `removeWeakRef(ref, oldReferent)` | Called by `setLarge()` before decrementing. Returns true if the ref was weak, telling the caller to skip the refCount decrement. Cleans up empty entries in the reverse map. |
| `hasWeakRefsTo(referent)` | Returns true if any weak references point to the given referent. |
| `clearWeakRefsTo(referent)` | Called during destruction (before DESTROY method runs). Skips CODE referents (stash refs invisible to refcounting would cause false clears). For non-CODE: sets every weak scalar pointing at this referent to `UNDEF/null`. Removes all entries from both maps. |

**Design decision -- external maps, not per-scalar flags:** Weak refs are rare.
Using identity-based external maps avoids adding a field to every
`RuntimeScalar` and keeps the common (non-weak) path completely free of
branches.

### 2. DestroyDispatch

**Path:** `org.perlonjava.runtime.runtimetypes.DestroyDispatch`

Resolves and calls DESTROY methods. Uses two caches:

- **`destroyClasses`** (`BitSet`) -- indexed by `|blessId|`. Records which
  classes have been confirmed to have a DESTROY method (or AUTOLOAD that could
  handle it).
- **`destroyMethodCache`** (`ConcurrentHashMap<Integer, RuntimeScalar>`) --
  caches the resolved DESTROY `RuntimeCode` per `blessId`.

Both caches are invalidated by `invalidateCache()`, called whenever `@ISA`
changes or methods are redefined.

**`classHasDestroy(blessId, className)`:** Checks (via cache) whether a class
defines DESTROY or AUTOLOAD. Populates the `destroyClasses` BitSet on first
lookup per class. Called by `bless()` to decide whether to activate tracking.
Empty and plain-value blessed hashes and arrays remain untracked when the
class has no observable destructor. Aggregates containing references retain
owner tracking because destructor code, `B::SV::REFCNT`, and runtime-managed
resources can observe those edges. If an untracked blessed aggregate later
receives a tracked reference, its existing reference elements are reconciled
before counted tracking starts. Method and `@ISA` cache invalidation keeps
late destructor definitions visible to the release path.

**`callDestroy(referent)` flow:**

`callDestroy()` is the public entry point; `doCallDestroy()` does the actual
Perl-level DESTROY invocation. The flow is:

1. **Re-entry guard (Phase 3).** If `referent.currentlyDestroying` is true,
   a transient decrement-to-0 landed back here while the outer DESTROY body
   is still running. Reset `refCount` to 0 (so further stores inside the
   body keep working) and return without re-invoking the Perl DESTROY.
2. **Resurrection re-fire (Phase 3).** If `destroyFired && needsReDestroy`,
   the previous DESTROY left the object with escaping strong refs. Those
   have now been released (refCount reached 0 again), so re-invoke the Perl
   DESTROY a second time. Clear `needsReDestroy` first.
3. **Already-destroyed cleanup.** If `destroyFired` (and no resurrection):
   just clear weak refs and cascade into container elements; return.
4. **Unblessed objects.** Clear weak refs, cascade, return — no DESTROY
   method to call but internal refs still need decrementing.
5. **Blessed objects.** Fall through to `doCallDestroy()`.

**`doCallDestroy()` body (the Perl DESTROY invocation):**

1. Set `destroyFired = true`; reset `resurrectedAfterDestroy = false` (Phase 3).
2. Look up DESTROY method via cache or `InheritanceResolver`.
3. If no DESTROY method: clear weak refs, cascade, return.
4. Handle AUTOLOAD: set `$AUTOLOAD = "ClassName::DESTROY"`.
5. Save `$@` (Perl requires `local($@)` around DESTROY).
6. Enable rescue detection (`currentDestroyTarget`, `destroyTargetRescued`).
7. **Phase 3:** Enter active-destroying state. `currentlyDestroying = true`;
   transition `refCount` from `MIN_VALUE` → 0 so increments/decrements work.
8. Build `$self` reference (type-aware: HASH/ARRAY/GLOB/CODE/SCALAR).
9. Build `args`, push self, snapshot `MortalList.pendingSize()`.
10. Call `RuntimeCode.apply(destroyMethod, args, VOID)`.
11. **Phase 3:** `MortalList.drainPendingSince(snapshot)` — process deferred
    decrements queued during the DESTROY body (`shift @_` defer, `$self`
    scope exit defer), regardless of whether an outer flush is active.
12. **Phase 3:** Balance the `args.push(self)` increment by directly
    decrementing any still-owned element in `args`. Direct decrement avoids
    feedback-loop recursion through the MortalList pending queue.
13. **Phase 3:** Resurrection detection. If `refCount > 0 && !rescued`:
    a strong ref to `$self` escaped the DESTROY body. Set
    `needsReDestroy = true` and return without cleanup. When the escaping
    ref is later released, step 2 of `callDestroy` will re-invoke DESTROY.
14. **Rescue detection (pre-existing).** If `destroyTargetRescued` (set by
    `setLargeRefCounted` when `$source->{schema} = $self` pattern fires):
    add to `rescuedObjects`, return. Cleanup deferred to
    `clearRescuedWeakRefs()` at END time.
15. **Cascading destruction.** Clear weak refs, walk the destroyed object's
    contents via `MortalList.scopeExitCleanupHash/Array`, flush.
16. **Finally.** Restore `currentDestroyTarget` / `destroyTargetRescued` /
    `currentlyDestroying`. If `refCount == 0 && !needsReDestroy`: transition
    to `MIN_VALUE` so future `callDestroy` enters the normal cleanup path.
    Restore `$@`.
17. **Exception handling:** Catches exceptions, converts to
    `WarnDie.warn("(in cleanup) ...")` -- matching Perl 5 semantics.

### 3. MortalList (Deferred Decrements)

**Path:** `org.perlonjava.runtime.runtimetypes.MortalList`

Equivalent to Perl 5's `FREETMPS` / mortal stack. Provides deferred refCount
decrements at statement boundaries so that temporaries survive long enough to
be used.

**The `active` field:** A `boolean` that is always `true`. Birth-tracked
objects (anonymous aggregates with reference elements and closures with captures) need balanced refCount
tracking from the start, so the mortal system cannot be lazily activated.
Most operations are guarded by cheap checks (`refCount >= 0`,
`refCountOwned`, empty pending list) that make the overhead negligible for
programs that don't use DESTROY.

**Pending list:** `ArrayList<RuntimeBase>` of referents awaiting decrement.

**Mark stack:** `ArrayList<Integer>` for scoped flushing (SAVETMPS equivalent).

**Key operations:**

| Method | Purpose |
|--------|---------|
| `deferDecrement(base)` | Unconditionally adds to pending. |
| `deferDecrementIfTracked(scalar)` | Guarded: skips if `!active`, `!refCountOwned`, or referent's `refCount <= 0`. Clears `refCountOwned` before deferring. |
| `deferDecrementIfNotCaptured(scalar)` | If `captureCount > 0`, delegates to `RuntimeScalar.scopeExitCleanup()` (which handles CODE vs non-CODE captured vars differently). Otherwise behaves like `deferDecrementIfTracked`. Used by explicit `return`. |
| `deferDestroyForContainerClear(elements)` | For `%hash = ()` / `@array = ()`. Handles owned refs and never-stored blessed objects (bumps refCount 0 -> 1 to ensure DESTROY fires). |
| `scopeExitCleanupHash(hash)` | Recursively walks a hash's values, deferring refCount decrements for tracked blessed refs (including inside nested containers). Called at scope exit for `my %hash` and during cascading destruction in `callDestroy`. |
| `scopeExitCleanupArray(arr)` | Same as above but for arrays. Called at scope exit for `my @array` and during cascading destruction. |
| `flush()` | **Primary flush point.** Processes all pending entries: decrements refCount, fires DESTROY on those hitting 0. Uses index-based loop because DESTROY may add new entries. |
| `pushMark()` / `popAndFlush()` | Scoped flushing -- only processes entries added since the last mark. |
| `mortalizeForVoidDiscard(result)` | For void-context call results: ensures never-stored blessed objects still get DESTROY. |

**Flush points:** `MortalList.flush()` is called:
- After every reference assignment in `setLarge()`.
- After `undefine()`.
- After cascading destruction in `DestroyDispatch.doCallDestroy()`.

Scoped flushing via `pushMark()` / `popAndFlush()` is used:
- At scope exit via generated bytecode (only processes entries added within that scope).

### 4. RuntimeScalar -- Reference Tracking Integration

**Path:** `org.perlonjava.runtime.runtimetypes.RuntimeScalar`

Three methods form the core tracking integration:

#### `setLarge()` -- The Primary Assignment Path

Called for every scalar assignment that might involve a reference. Contains the
refCount tracking block:

```
1. Save old referent (if current value is a reference)
2. Check WeakRefRegistry: if this scalar is weak, skip decrement
3. Increment new referent's refCount (if >= 0), set refCountOwned = true
4. Perform the actual type/value assignment
5. Decrement old referent's refCount (if owned); DESTROY if it hits 0
6. WEAKLY_TRACKED objects: do NOT clear weak refs on overwrite.
   These objects have refCount == -2 and their strong refs don't have
   refCountOwned=true (they were set before tracking started).
   Overwriting ONE reference doesn't mean no other strong refs exist.
   Weak refs for WEAKLY_TRACKED objects are cleared only via undefine().
7. Update refCountOwned
8. MortalList.flush()
```

#### `scopeExitCleanup()` -- Lexical Scope Exit

Called by generated bytecode when a lexical variable goes out of scope:

1. If `captureCount > 0`:
   a. **Self-referential cycle detection:** If the scalar holds a CODE ref
      that captures this same scalar, removes the self-reference from
      `capturedScalars` and decrements `captureCount`. This breaks cycles
      caused by eval STRING closures that capture all visible lexicals.
   b. Sets `scopeExited = true` so `releaseCaptures()` knows the scope
      has already exited.
   c. **CODE refs:** Falls through to step 3 below (still decrements
      refCount on the RuntimeCode value so it is eventually destroyed and
      its `releaseCaptures()` fires).
   d. **Non-CODE refs:** Returns early. The closure keeps the value alive;
      premature decrement would clear weak refs in Sub::Quote.
2. Handles IO fd recycling for glob references.
3. Calls `MortalList.deferDecrementIfTracked()` to schedule a deferred
   decrement rather than decrementing immediately.
4. WEAKLY_TRACKED: does NOT clear weak refs on scope exit. Scope exit of
   ONE reference doesn't mean no other strong refs exist (closures may
   capture copies). Weak refs for WEAKLY_TRACKED objects are cleared only
   via explicit `undefine()`.

#### `undefine()` -- Explicit `undef $obj`

Handles explicit undef with special cases:
- CODE refs: releases captures, invalidates inheritance cache, replaces
  with empty `RuntimeCode`.
- Tracked (>0) with `refCountOwned`: decrements; sets `MIN_VALUE` and
  calls DESTROY if it hits 0. Scalars without `refCountOwned` skip the
  decrement (they don't own the refCount increment).
- WEAKLY_TRACKED (-2): sets `MIN_VALUE` and triggers callDestroy to clear
  weak refs. This is the primary clearing mechanism for WEAKLY_TRACKED
  objects. Safe because these are unblessed objects with no DESTROY method.
- Untracked (-1): no refCount action.
- In all cases, sets the scalar to `UNDEF/null` BEFORE the refCount
  decrement (Perl 5 semantics: DESTROY sees the new state of the variable).
- Flushes `MortalList` at the end.

#### `incrementRefCountForContainerStore()` -- Container Tracking

Called after storing a reference in a container (array/hash element).
Increments the referent's refCount for container ownership.

**Guard:** `!scalar.refCountOwned` -- skips elements whose refCount was
already incremented during creation (via `set()` → `setLarge()`). This
prevents double-counting when `RuntimeArray.setFromList()` calls
`addToArray()` (which uses `set()` → `setLarge()`, incrementing refCount)
and then `incrementRefCountForContainerStore()`.

### 4b. RuntimeList -- List Destructuring Refcount Undo

**Path:** `org.perlonjava.runtime.runtimetypes.RuntimeList`

The `setFromList()` method handles list destructuring (`($a, $b) = @array`).
When the RHS contains arrays, materialization goes through
`addToArray()` → `addToScalar()` → `set()` → `setLarge()`, which
increments refCount on each materialized copy. When a scalar target then
consumes the copy via `target.set(copy)`, `setLarge()` increments the
same referent's refCount a second time.

The materialized copies live in a local `rhs` array that is never
scope-exit-cleaned, so their refCount increments would leak. An **undo
block** after each scalar target assignment corrects this:

```java
if (assigned != null && assigned.refCountOwned
        && (assigned.type & REFERENCE_BIT) != 0
        && assigned.value instanceof RuntimeBase base && base.refCount > 0) {
    base.refCount--;
    assigned.refCountOwned = false;
}
```

**Plain** array targets don't need this undo because they take direct
ownership of the remaining materialized copies (the copies become the
container's elements and remain alive). However, **tied/autovivify array
targets** and **hash targets** DO have undo blocks because they create new
copies via `setFromList()`/`createHashForAssignment()`, so the materialized
copies' refCount increments would otherwise leak.

### 5. bless() -- Tracking Activation

**Path:** `org.perlonjava.runtime.operators.ReferenceOperators.bless()`

The `bless()` function is the entry point for refCount tracking:

| Scenario | refCount | refCountOwned |
|----------|----------|---------------|
| First bless into DESTROY class | `0` (birth-tracked) | unchanged |
| Re-bless from untracked class into DESTROY class | `1` | `true` |
| Re-bless (already tracked) into DESTROY class | unchanged | unchanged |
| Re-bless (already tracked) into class without DESTROY | `-1` (tracking dropped) | unchanged |
| Bless into class without DESTROY | `-1` (untracked) | unchanged |

**First bless sets refCount = 0**, not 1, because the blessing scalar hasn't
yet stored the reference via `setLarge()`. When the reference is assigned to a
variable, `setLarge()` increments to 1.

### 6. GlobalDestruction

**Path:** `org.perlonjava.runtime.runtimetypes.GlobalDestruction`

Handles end-of-program cleanup. Called from `WarnDie.java` during the normal
exit path (after END blocks, before `closeAllHandles`).

**`runGlobalDestruction()` flow:**

1. Sets `${^GLOBAL_PHASE}` to `"DESTRUCT"`.
2. Walks all global scalars -> `destroyIfTracked()`.
3. Walks all global arrays -> iterates elements -> `destroyIfTracked()`.
   Skips `TIED_ARRAY` containers (tie objects may be invalid at destruction time).
4. Walks all global hashes -> iterates values -> `destroyIfTracked()`.
   Skips `TIED_HASH` containers (same reason).

`destroyIfTracked()` checks if a scalar holds a reference (via `REFERENCE_BIT`)
with `refCount >= 0`, then sets `MIN_VALUE` and calls
`DestroyDispatch.callDestroy()`.

This catches objects that "escaped" into global/stash variables and were never
explicitly dropped.

### 7. Optree Reaping Emulation

**Path:** `RuntimeGlob.java`, `RuntimeCode.java`, `EmitOperator.java`, `EmitSubroutine.java`

In Perl 5, when a subroutine is replaced (`*foo = sub { ... }`), the old sub's
op-tree is freed, including compile-time string constants. If a weak reference
pointed to such a constant (via `\"string"`), it becomes undef.

PerlOnJava emulates this with "pad constants":

1. **Compile time** (`EmitOperator.handleCreateReference()`): When `\` is applied
   to a `StringNode`, the cached `RuntimeScalarReadOnly` index is recorded in
   `JavaClassInfo.padConstants`.
2. **Subroutine creation** (`EmitSubroutine.java`): Pad constants are
   transferred to `RuntimeCode.padConstantsByClassName`, from where
   `makeCodeObject()` reads them. `SubroutineParser.java` transfers them
   directly to the placeholder's `padConstants` field (bypassing the
   class-name registry).
3. **CODE slot replacement** (`RuntimeGlob.set()`): Before overwriting the CODE
   slot, calls `clearPadConstantWeakRefs()` on the old code, which clears any
   weak references to those cached constants.

### 8. RuntimeCode -- Capture Release and eval BLOCK

**Path:** `org.perlonjava.runtime.runtimetypes.RuntimeCode`

**`releaseCaptures()`:** Called when a CODE ref's refCount reaches 0 (via
`callDestroy()`, which explicitly calls `releaseCaptures()` for `RuntimeCode`
referents) or when a CODE ref is explicitly `undef`'d. Decrements
`captureCount` on each captured scalar. For captured scalars where
`scopeExited == true` (their declaring scope already exited), calls
`MortalList.deferDecrementIfTracked()` to trigger the deferred destruction
that `scopeExitCleanup()` couldn't perform earlier.

**Closure birth-tracking:** `makeCodeObject()` sets `code.refCount = 0` for
closures that have captures. Without this, closures wouldn't be tracked and
`callDestroy()` -> `releaseCaptures()` would never fire.

**`apply()` -- eval BLOCK capture release:** `eval BLOCK` is compiled as
`sub { ... }->()` with `useTryCatch=true`. The first `apply()` overload's
finally block calls `code.releaseCaptures()` when `code.isEvalBlock` is true.
This ensures captured variables' `captureCount` is decremented immediately
after the eval block completes, rather than waiting for GC. (eval STRING uses
`applyEval()`, which already calls `releaseCaptures()` in its own finally
block.) Without this, weak refs inside eval blocks wouldn't be cleared until
the next GC cycle.

**Note:** `apply()` does NOT call `flush()` at the top of the method.
Flushing happens at statement boundaries via `setLarge()` and scoped
`popAndFlush()` instead.

### 9. `@DB::args` Aliased Semantics (Phase 2)

**Path:** `RuntimeCode.apply()` → `caller()` block; `RuntimeArray.setFromListAliased()`

In Perl 5, `@DB::args` entries are **aliases** to the caller's `@_` slots,
not counted strong references. Modifying `$DB::args[0]` modifies the
caller's first argument; copying `@DB::args` into another array creates
real counted refs in the destination but leaves the alias slots untouched.

PerlOnJava previously populated `@DB::args` via `setFromList`, which
incremented each referent's refCount. This inflated refcount under the
DBIC / Devel::StackTrace pattern where user code captures `@DB::args` into
a persistent array — the object appeared to have 2+ counted owners when
Perl 5 only has 1 (the capture target).

`RuntimeArray.setFromListAliased()` clears existing element ownership
(via `deferDestroyForContainerClear`), copies new elements in WITHOUT
incrementing referent refCounts, marks each element `refCountOwned=false`,
and sets `elementsOwned=false` so `shift`/remove paths don't defer a
spurious decrement. `caller()` uses this path when populating `@DB::args`
(both the live `argsStack` and the `originalArgsStack` snapshot).

The DBIC `t/storage/txn_scope_guard.t` test 18
(`detected_reinvoked_destructor`) relies on this + Phase 3 resurrection
semantics to fire DESTROY twice when a strong ref escapes via `@DB::args`
and is later released.

### 10. ReachabilityWalker (Phase 4 + Phase B1)

**Path:** `org.perlonjava.runtime.runtimetypes.ReachabilityWalker`

Mark-and-sweep reachability walker for when selective refcount has
drifted beyond what `callDestroy` alone can reconcile. Walks the Perl-
visible object graph from roots and clears weak refs for referents that
no path reaches.

**Roots walked:**
- `GlobalVariable.globalVariables` (package scalars)
- `GlobalVariable.globalArrays` / `globalHashes` / `globalCodeRefs`
- `DestroyDispatch.rescuedObjects` (only when walker is run standalone;
  `sweepWeakRefs()` drains these up front since explicit `jperl_gc` means
  the caller wants aggressive cleanup)
- **Phase B1** (`refcount_alignment_52leaks_plan.md`):
  `ScalarRefRegistry.snapshot()` — every ref-holding RuntimeScalar that
  survived the last JVM GC cycle. These represent live lexicals whose
  JVM frame slots still hold the scalar. Without this, the walker
  misclassifies alive-via-lexical objects as unreachable and would
  incorrectly clear their weak refs. Scalars with `captureCount > 0`
  (closure captures) are skipped to avoid over-reaching.

**Not walked (intentionally, to avoid false-positive reachability):**
- `RuntimeCode.capturedScalars`. Sub::Quote/Moo accessor closures capture
  `$self` instances transitively, which would mark DBIC Schema objects as
  reachable even after they should be collected. Opt-in via
  `walker.withCodeCaptures(true)`.

**Key operations:**

| Method | Purpose |
|--------|---------|
| `walk()` | BFS from roots; returns set of reachable `RuntimeBase` instances. |
| `sweepWeakRefs()` | Forces `System.gc()` via `ScalarRefRegistry.forceGcAndSnapshot()` (3 passes with WeakReference sentinels), drains `rescuedObjects`, runs `walk()`, clears weak refs for unreachable referents, fires DESTROY on blessed ones. |
| `sweepWeakRefs(true)` | Quiet mode: clears weak refs but does NOT fire DESTROY — for use from safe-to-interrupt callers that must not run Perl code mid-operation. Currently only used by future Phase B2 work (none active). |
| `isScalarReachable(target)` | (D-W6.16) Walks roots looking for a specific `RuntimeScalar` identity (rather than a `RuntimeBase` referent). Skips weak refs and follows closure captures. Used by `RuntimeBase.reachableOwnerCount()` to filter the `activeOwners` set down to scalars that are actually live (not phantom entries left over after their JVM frame slot was nulled). |
| `findPathTo(target)` | Diagnostic: returns first path string (e.g. `"%DBIx::Class::Schema::{accessors}{schema}"` or `"<live-lexical#N>"`) found to the target, or null. |

**Auto-trigger from hot paths (D-W6.18 — property-based walker gate).**
A previous attempt at "auto-trigger from hot paths" (Phase B2) was reverted
because seeding the walker from globals + `rescuedObjects` alone misclassified
live-via-lexical objects as unreachable. That ground has now been recovered
with a far narrower trigger:

`MortalList.flush()` consults the walker before letting `refCount → 0`
fire DESTROY, **but only when** the referent satisfies all of:

1. `base.blessId != 0` — blessed object;
2. `base.storedInPackageGlobal` — currently held as a value of a
   package-global hash (set at `RuntimeBaseProxy.set` time when the
   parent `RuntimeHashProxyEntry`'s hash is `isGlobalPackageHash`);
3. `WeakRefRegistry.hasWeakRefsTo(base)` — at least one outstanding
   weak ref points at it.

When all three hold, the walker is consulted. If the object is still
reachable from Perl roots, `MortalList.flush()` rescues it (skips
DESTROY, restores `refCount = 1`, and re-marks it as owned by the
appropriate package-hash entry). Otherwise the normal destruction path
runs.

The same gate is mirrored in `RuntimeScalar.setLargeRefCounted` on the
overwrite path so a transient-zero during reassignment doesn't fire
DESTROY for a still-reachable package-global object.

This replaces the earlier class-name-based heuristic
(`DestroyDispatch.classNeedsWalkerGate`, hard-coded list of
`Class::MOP` / `Moose` / `Moo`) with a structural property that
correctly captures *why* those classes need rescuing: their metaclass
instances live as values in `our %METAS`-style package hashes whose
selective refcount transient-zeros mid-statement during method
dispatch. `classNeedsWalkerGate` is retained only for opt-in
diagnostic tracing (`PJ_REFCOUNT_TRACE` / `PJ_WEAKCLEAR_TRACE`); no
production code path consults it any more.

**Per-flush reachable-set cache.** Because the gate now fires for
DBIC's many blessed-into-package-globals objects (Schema,
ResultSource, Storage::DBI, …) under heavy weaken usage, an O(N×G)
naïve implementation (`isReachableFromRoots(target)` per gate fire,
where G = #globals and N = #flush targets) would surface as a 100%
CPU spin on `t/100populate*.t`. `MortalList.flush()` therefore walks
the reachable set **once** per outer flush invocation via
`ReachabilityWalker.walk()` and reuses it for O(1) membership lookups
on subsequent gate fires within the same flush. The cache is cleared
in the `finally` block so the next flush sees fresh global state.

**Manual sweep is still opt-in.** `Internals::jperl_gc()` remains the
only caller-driven full sweep. The auto-gate above only fires inside
`MortalList.flush()` on the narrow `storedInPackageGlobal` &
`hasWeakRefsTo` slice, which is safe to run from any flush point.

### 10a. ScalarRefRegistry (Phase B1)

**Path:** `org.perlonjava.runtime.runtimetypes.ScalarRefRegistry`

A `WeakHashMap<RuntimeScalar, Boolean>` populated at every
ref-assignment site (`setLarge`, `setLargeRefCounted`,
`incrementRefCountForContainerStore`). Because entries are
weakly keyed, JVM GC prunes scalars no longer held by any strong
reference — including scalars whose Perl lexical scope has exited
and whose JVM local slot has been nulled.

Seeding the `ReachabilityWalker` from the surviving entries gives
it a Perl-compatible view of "which lexicals are still alive",
which native Perl's refcount implicitly tracks.

`forceGcAndSnapshot()` runs 3 passes of `System.gc()` + WeakReference
sentinel waits to ensure multi-level cascades complete before the
walker reads the snapshot.

Opt out for benchmarking: `JPERL_NO_SCALAR_REGISTRY=1`.

### 10b. Active-Owner Tracking (D-W6.14 / D-W6.16)

**Path:** `RuntimeBase.activeOwners` / `recordActiveOwner` /
`releaseActiveOwner` / `activeOwnerCount` / `reachableOwnerCount`

A precise per-referent owner set, parallel to `refCount` but tracking
*which* `RuntimeScalar`s currently own each increment rather than just
the count. `activeOwners` is an `IdentityHashMap`-backed
`Set<RuntimeScalar>`, lazily allocated via `activateOwnerTracking()`.

Every `++base.refCount` increment site is paired with a
`base.recordActiveOwner(scalar)` call, and every `--base.refCount`
decrement site with a matching `base.releaseActiveOwner(scalar)`. The
audit covers the full set:

- `RuntimeScalar.setLargeRefCounted` (store + overwrite + undefine)
- `RuntimeScalar.incrementRefCountForContainerStore`
- `RuntimeArray.shift` / `pop` (deferred-decrement path)
- `RuntimeList` materialized-copy undo (4 sites: undef-target,
  scalar-target, array-target, hash-target)
- `Storable.releaseApplyArgs`
- `DestroyDispatch.doCallDestroy` (args.push balance)
- `MortalList.deferDecrementIfTracked` /
  `deferDecrementRecursive` / `deferDestroyForContainerClear`
- `WeakRefRegistry.weaken`
- `RuntimeStash.dynamicRestoreState`

`reachableOwnerCount()` walks `activeOwners`, filters to scalars that
still satisfy `refCountOwned == true && value == this`, and asks
`ReachabilityWalker.isScalarReachable(scalar)` whether each owning
scalar is reachable from Perl roots. The resulting count is a precise
"how many genuinely-live owners does this referent still have"
metric — strictly more accurate than raw `refCount`, which can be
inflated by JVM temporaries and stale-but-not-yet-GC'd lexicals.

**Status: instrumented but not yet activated as the production rescue
criterion.** The property-based walker gate in section 10 (which
checks `storedInPackageGlobal` + `hasWeakRefsTo`) is sufficient for
all currently-exercised modules (Class::MOP, Moose, Moo, DBIx::Class,
Template::Toolkit). `reachableOwnerCount()` is available for future
work that needs a finer-grained "is this referent really still
owned?" check — for example, replacing the `storedInPackageGlobal`
property with `reachableOwnerCount() > 0` once owner-set population
catches all increment sites that pre-date `activateOwnerTracking()`.

**Diagnostic tracing.** Three env-flag-gated tracers print to stderr:

- `PJ_REFCOUNT_TRACE` — per-`RuntimeBase` refCount transitions, with
  abbreviated stack snippets and owner record/release events. Activated
  at bless time for classes matching the legacy
  `DestroyDispatch.classNeedsWalkerGate` list (Class::MOP / Moose /
  Moo). A JVM shutdown hook dumps each tracked base's surviving
  `activeOwners` set.
- `PJ_WEAKCLEAR_TRACE` — `WeakRefRegistry.weaken` /
  `removeWeakRef` / `clearWeakRefsTo` events.
- `PJ_DESTROY_TRACE` — `DestroyDispatch.callDestroy` invocations.

All three are zero-cost when their env flags are unset (single
boolean check at the call site).

### 11. `Internals::*` Perl-Visible API

**Path:** `org.perlonjava.runtime.perlmodule.Internals`

| Perl call | Behavior |
|-----------|----------|
| `Internals::SvREFCNT($ref)` | Returns `0` for destroyed (MIN_VALUE), `1` for untracked or tracked-with-0-counted-owners, else raw `refCount`. Used by `B::SV::REFCNT` via `bundled-modules/B.pm`. |
| `Internals::SvREADONLY($ref [, $flag])` | Query or set readonly status. |
| `Internals::jperl_gc()` | Phase 4: opt-in reachability sweep. Returns count of weak refs cleared. Drains rescued objects. No-op under native Perl (not defined there). |
| `Internals::jperl_refstate($ref)` | Phase 0 diagnostic: returns a hashref with `refCount`, `localBindingExists`, `destroyFired`, `blessId`, `class_name`, `kind` (SCALAR/ARRAY/HASH/CODE/GLOB), `has_weak_refs`. |
| `Internals::jperl_refstate_str($ref)` | Phase 0: compact single-line form `"kind:class:refCount:flags"` where flags is any of `L` (localBindingExists), `D` (destroyFired), `W` (has weak refs). Subtracts 1 for the passed-in alias to match native Perl's REFCNT convention. |
| `Internals::jperl_trace_to($ref)` | Phase 4 diagnostic: first path from Perl roots to `$ref`, or `undef`. |

See `dev/sandbox/destroy_weaken/refcount_diff.pl` for a differential refcount inspector that
uses these primitives to compare jperl and native-perl refcount trajectories
at user-marked checkpoints (`Internals::jperl_refcount_checkpoint`).

---

## Lifecycle Examples

### Example 1: Basic DESTROY

```perl
{
    my $obj = bless {}, 'Foo';   # refCount: 0 -> 1 (via setLarge)
    my $ref = $obj;              # refCount: 1 -> 2
}
# scopeExitCleanup for $ref: defers decrement (2 -> 1)
# scopeExitCleanup for $obj: defers decrement (1 -> 0)
# MortalList.flush(): refCount hits 0 -> MIN_VALUE -> DESTROY called
```

### Example 2: Weak Reference Breaks Cycle

```perl
{
    my $a = bless {}, 'Node';    # refCount: 0 -> 1
    my $b = bless {}, 'Node';    # refCount: 0 -> 1
    $a->{peer} = $b;             # $b refCount: 1 -> 2
    $b->{peer} = $a;             # $a refCount: 1 -> 2
    weaken($b->{peer});          # $a refCount: 2 -> 1 (weak ref doesn't count)
}
# scope exit deferred: $b refCount 2 -> 1, $a refCount 1 -> 0 -> DESTROY
# During $a's DESTROY: clearWeakRefsTo($a) -> $b->{peer} = undef
# Cascading destruction of $a->{peer}: $b refCount 1 -> 0 -> DESTROY
```

### Example 3: Weak Ref to Untracked Object (WEAKLY_TRACKED Heuristic)

```perl
our $cache;
$cache = bless {}, 'Cached';    # refCount stays -1 (no DESTROY -> untracked)
weaken($weak = $cache);         # registers in WeakRefRegistry; refCount: -1 -> -2 (WEAKLY_TRACKED)
undef $cache;                   # undefine() sees WEAKLY_TRACKED -> callDestroy()
                                # callDestroy() clears weak refs: $weak = undef
                                # Matches Perl 5 behavior
```

Note: This is a heuristic. If multiple strong refs exist:
```perl
my $a = [1,2,3];               # refCount: -1 (untracked array)
my $b = $a;                    # refCount: still -1 (not tracked)
weaken($weak = $a);            # refCount: -1 -> -2 (WEAKLY_TRACKED)
undef $a;                      # WEAKLY_TRACKED -> callDestroy() -> $weak = undef
                               # $b still valid but $weak is gone -- may be too eager
                               # Perl 5 would keep $weak alive since $b is still strong
```
This over-eager clearing is accepted because unblessed objects have no
DESTROY method, so the only effect is the weak ref becoming undef slightly
earlier than Perl 5 would. No destructors are missed.

### Example 4: eval BLOCK Capture Release

```perl
my $weak;
{
    my $obj = bless {}, 'Foo';   # refCount: 0 -> 1
    $weak = $obj;                # refCount: 1 -> 2
    weaken($weak);               # refCount: 2 -> 1
    eval {
        # eval BLOCK compiled as sub { ... }->() with useTryCatch=true
        # The anonymous sub captures $obj and $weak (captureCount incremented)
        my $x = $obj;            # refCount: 1 -> 2
    };
    # apply() finally: releaseCaptures() since isEvalBlock=true
    # captureCount on $obj decremented back; $x scope-exited within eval
    # Without this fix: captureCount stays elevated, scopeExitCleanup
    # defers forever, weak ref never cleared
}
# scopeExitCleanup for $obj: defers decrement (refCount 1 -> 0 -> DESTROY)
# DESTROY clears $weak via clearWeakRefsTo
```

### Example 5: DESTROY Resurrection via `@DB::args` (Phase 3)

The `DBIx::Class::_Util::detected_reinvoked_destructor` pattern. A
`__WARN__` handler inside a `DESTROY` body captures `@DB::args` into
a persistent array; Perl 5 fires DESTROY a second time when that
capture is released.

```perl
package G;
sub new { bless { id => 1 }, 'G' }
sub DESTROY {
    my $self = shift;
    warn "cleanup\n";   # carp-style; fires __WARN__ handler
}

my @kept;
{
    my $g = G->new;
    local $SIG{__WARN__} = sub {
        package DB;
        my $fr;
        while (my @f = caller(++$fr)) {
            push @kept, @DB::args;   # captures $g transitively
        }
    };
    undef $g;
    # DESTROY fired once. $g's refCount climbed from 0 back to 1+ inside
    # DESTROY because @kept captured it (Phase 2: @DB::args is aliased, so
    # push into @kept creates real refs). Phase 3: needsReDestroy=true,
    # object stays alive.
}
# @kept still holds $g's object here.
@kept = ();
# Clearing @kept drops the last counted ref. refCount 1 -> 0. callDestroy
# sees destroyFired && needsReDestroy -> re-invokes Perl DESTROY. Second
# cleanup warning fires.
```

### Example 6: Reachability Sweep (Phase 4)

For leak-tracer-style scripts where selective refcount inflates beyond
what `callDestroy` alone resolves.

```perl
use Scalar::Util 'weaken';

my %registry;
sub register {
    my $ref = shift;
    my $addr = refaddr($ref);
    weaken( $registry{$addr}{weakref} = $ref );
}

{
    my $obj = DBICTest::Artist->new(...);
    register($obj);
    # ... lots of DBIC machinery creates JVM temporaries that inflate
    # $obj's selective refCount ...
}

# At this point $obj's lexical is gone, but refCount > 0 due to inflation.
# The weak ref in %registry is still defined.

my $cleared = Internals::jperl_gc();
# Walks globals + rescuedObjects. $obj is not reachable from any root,
# so jperl_gc clears its weak ref and fires DESTROY.

# Now $registry{$addr}{weakref} is undef as Perl 5 would have it.
```

---

## Performance Characteristics

### Zero-Cost Opt-Out

| Condition | Overhead |
|-----------|----------|
| Object is not blessed into a DESTROY class | Minimal. `refCount == -1` short-circuits all tracking in `setLarge()`. `MortalList.flush()` is a no-op when the pending list is empty. |
| Object blessed into DESTROY class | Full tracking: increment/decrement in `setLarge()`, deferred decrement in `scopeExitCleanup()`. |

### Hot Path Costs

- **`setLarge()` with untracked referent** (`refCount == -1`): One integer
  comparison per reference assignment, not taken. Plus `MortalList.flush()`
  at the end (one boolean + one `isEmpty()` check, trivially predicted).
- **`setLarge()` with tracked referent**: ~4 field reads + 1 increment +
  1 decrement + `MortalList.flush()` (usually a no-op if pending list is empty).
- **`WeakRefRegistry` checks**: Only in `setLarge()` when the scalar was
  previously holding a reference (checks `removeWeakRef` to decide whether
  to skip the refCount decrement).

### Benchmark Results (2026-04-08)

Measured on macOS (Apple Silicon), 3 runs per benchmark, median CPU time.
`master` = origin/master (no DESTROY/weaken), `branch` = feature/destroy-weaken.

| Benchmark | master (CPU s) | branch (CPU s) | Delta | Change |
|-----------|---------------|----------------|-------|--------|
| method (10M calls, uses `bless`) | 1.20 | 1.26 | +0.06 | +5.0% |
| closure (100M calls) | 5.79 | 5.72 | -0.07 | -1.2% (noise) |
| lexical (400M increments) | 2.55 | 2.29 | -0.26 | -10.2% (noise) |
| global (400M increments) | 12.74 | 12.76 | +0.02 | +0.2% (noise) |
| string (200M increments) | 3.42 | 3.30 | -0.12 | -3.5% (noise) |
| regex (40M matches) | 1.97 | 2.02 | +0.05 | +2.5% (noise) |
| life_bitpacked (5000 gens, 128x100) | 2.157 | 2.268 | +0.111 | +5.1% |

**Analysis:**

- **Method calls** (+5%): The only benchmark that uses `bless`. The `bless()`
  function now calls `DestroyDispatch.classHasDestroy()` to decide whether
  to activate tracking. Since `Foo` has no DESTROY method, tracking is not
  activated, but the class lookup still costs ~50ns per `bless`. This is a
  one-time cost per new blessId and is cached.

- **Non-OOP benchmarks** (closure, lexical, global, string, regex): All within
  +/-3.5%, consistent with normal JIT warmup variance. The `refCount == -1`
  short-circuit keeps these paths nearly zero-cost.

- **life_bitpacked** (+5.1%): Does not use `bless`, so this is likely JIT
  variance or cache effects from the additional fields on `RuntimeBase`
  (`refCount`, `blessId`). These fields increase object size by 8 bytes,
  which can affect cache line packing for reference-heavy workloads.

**Conclusion:** The DESTROY/weaken system has **near-zero overhead** for
non-OOP code. For OOP code using `bless`, there is a small (~5%) cost from
the `classHasDestroy()` check at bless time, which is cached per class. Code
that actually uses DESTROY classes pays the full tracking cost (increment/
decrement per reference assignment), but this is by design.

### Tracked-store optimization (2026-07-27)

`RuntimeScalar.setLargeRefCounted()` registered each newly owned reference
twice in `ScalarRefRegistry`. Once `weaken()` had activated the registry, each
registration was a synchronized `WeakHashMap.put()`, so tracked stores paid for
two monitor/map operations even though the second put replaced the same entry.

The optimized path:

- registers the scalar once, after DESTROY-rescue handling;
- uses the registry without a synchronization wrapper, consistent with
  PerlOnJava's documented single-threaded runtime model;
- removes empty reverse weak-reference buckets during `unweaken()`;
- includes `dev/bench/benchmark_refcount_store.pl` for repeatable measurement.

Median CPU time over three fresh JVM runs of the tracked-store benchmark:

| Revision | CPU time | Change |
|----------|----------|--------|
| `master` (`168466619`) | 2.71 s | baseline |
| optimized branch | 2.41 s | **-11.1%** |

The ordinary method benchmark was unchanged at approximately 2.35 CPU seconds,
showing no measurable regression before weak-reference bookkeeping is active.
Correctness validation completed with `make` and the full DBIx::Class suite:
314 files, 13,121 tests, all successful in 679 wall-clock seconds.

### Memory Overhead

- **Per-referent:** `refCount` (int, 4 bytes) and `blessId` (int, 4 bytes) on
  `RuntimeBase`. Always present but unused when untracked.
- **Per-scalar:** `refCountOwned` and
  `ephemeralScalarReferenceReferent` (booleans), plus `captureCount` (int,
  4 bytes), on `RuntimeScalar`. Always present; the JVM may pack the booleans
  into existing object-alignment padding.
- **WeakRefRegistry:** External identity maps. Only allocated when `weaken()`
  is called. Zero memory when no weak refs exist. Empty per-referent reverse
  buckets are removed by overwrite, clear, and `unweaken()` paths.
- **DestroyDispatch caches:** `BitSet` + `ConcurrentHashMap`. Negligible.

---

## Differences from Perl 5

| Aspect | Perl 5 | PerlOnJava |
|--------|--------|------------|
| Tracking scope | Every SV has a refcount | Only blessed-into-DESTROY objects, anonymous containers, closures with captures, and weaken targets |
| GC model | Deterministic refcounting + cycle collector | JVM tracing GC + selective refcounting overlay + opt-in reachability sweep |
| Circular references | Leak without weaken | Handled by JVM GC (weaken still needed for DESTROY timing) |
| `weaken()` on the only ref | Immediate DESTROY | Same behavior |
| DESTROY timing | Immediate when refcount hits 0 | Same for tracked objects; untracked objects rely on JVM GC |
| DESTROY resurrection | DESTROY called again when resurrected object is released | Same (Phase 3 `needsReDestroy`) |
| `@DB::args` / `@_` semantics | Alias entries, no refcount inflation | `@DB::args`: aliased via `setFromListAliased` (Phase 2). `@_` in normal subs: still counted copies (Phase 2 only covers the `caller()` path; wider `@_` aliasing not yet implemented) |
| Global destruction | Walks all SVs | Walks global stashes (scalars, arrays, hashes) |
| Leak detection | `Internals::SvREFCNT` accurate | `Internals::SvREFCNT` approximate; use `Internals::jperl_gc()` + `jperl_trace_to()` for precise leak diagnostics |
| `fork` | Supported | Not supported (JVM limitation) |
| DESTROY saves/restores | `local($@, $!, $?)` | Only `$@` is saved/restored; `$!` and `$?` are not yet localized around DESTROY calls |

---

## Limitations & Known Issues

1. **Weak refs to non-DESTROY objects: heuristic clearing.**
   `weaken()` on an untracked non-CODE object (refCount -1) transitions it
   to WEAKLY_TRACKED (-2). When a strong reference to the object is
   explicitly dropped via `undef`, weak refs are cleared. `setLarge()` and
   `scopeExitCleanup()` do NOT clear WEAKLY_TRACKED objects (overwriting or
   scope-exiting one reference doesn't mean no other strong refs exist).
   This is still a heuristic: if multiple strong refs exist and one is
   undef'd, the weak ref is cleared even though the object is still alive.
   Perl 5 would only clear when ALL strong refs are gone. This over-eager
   clearing is accepted because unblessed objects have no DESTROY, so the
   only effect is the weak ref becoming `undef` slightly earlier than Perl 5
   would. CODE refs are excluded from WEAKLY_TRACKED entirely (stash refs
   bypass setLarge).

2. **Hash/Array birth-tracking asymmetry.** Anonymous hashes (`{...}`) are
   birth-tracked (`refCount = 0` in `createReferenceWithTrackedElements`),
   so `weaken()` works precisely for unblessed hash refs via the refCount
   path. Anonymous arrays (`[...]`) are **not** birth-tracked -- they start
   at -1 and rely on the WEAKLY_TRACKED heuristic (see limitation 1).
   Adding array birth-tracking breaks Moo because Sub::Quote closure
   captures bypass `setLarge()`, causing refCount undercounting and
   premature destruction.

3. **Global variables bypass `setLarge()`.** Stash slots are assigned via
   `GlobalVariable` infrastructure, which doesn't always go through the
   refCount-tracking path. For blessed-with-DESTROY objects in global slots,
   `GlobalDestruction` catches them at program exit. For unblessed globals
   with weak refs, the weak refs persist (see limitation 1).

4. **No `DESTROY` for non-reference types.** Only hash, array, code, and scalar
   referents (via `RuntimeBase`) can be blessed and tracked.

5. **Single-threaded.** The refCount system is not thread-safe. This matches
   PerlOnJava's current single-threaded execution model.

6. **Dereference sites access `value` directly.** There are zero accessor
   methods for `RuntimeScalar.value` in reference context. This makes it
   infeasible to change how weak references store their referent without a
   prerequisite refactoring to introduce accessors.

7. **Reachability walker can't see arbitrary JVM-call-stack lexicals.** Phase
   4's `ReachabilityWalker` walks from globals, `rescuedObjects`, registered
   Perl lexicals, and explicit suspended-async roots, but not arbitrary
   per-frame Java locals. A *full* auto-triggered sweep is therefore still
   unsafe in general — it would clear weak refs to objects that are alive
   in some live lexical. The narrow auto-gate at `MortalList.flush()`
   (D-W6.18: blessed + `storedInPackageGlobal` + `hasWeakRefsTo`) is the
   exception: that triple guard is structurally restricted to objects
   whose canonical owner is a package-global hash entry, so reachability
   from globals is sufficient. `Internals::jperl_gc()` remains opt-in for
   the same reason — the caller is responsible for ensuring the current
   frame's lexicals aren't holding objects that should survive.

8. **Reachability walker does not follow `RuntimeCode.capturedScalars` by
   default.** Sub::Quote and Moo generate accessor closures that capture
   `$self`-ish refs transitively, so walking those edges marks DBIC Schema
   instances as reachable even when they should be collected. Native Perl
   doesn't hit this pitfall because its accurate refcount already tracks
   captures. Opt in via `ReachabilityWalker.withCodeCaptures(true)` if you
   need the more conservative traversal.

9. **`Internals::SvREFCNT` is approximate.** Selective refCount
   under-counts stack / JVM temporaries vs native Perl. `B::SV::REFCNT`
   (in `bundled-modules/B.pm`) relies on the +1 inflation from `$self->{ref}`
   hash storage to compensate for this under-counting; removing either
   bias would break DBIC's Schema rescue (`refcount > 1` check).

---

## Test Coverage

Tests are organized in four tiers:

| Directory / File | Files | Focus |
|------------------|-------|-------|
| `src/test/resources/unit/destroy.t` | 1 file, 14 subtests | Basic DESTROY semantics: scope exit, multiple refs, exceptions, inheritance, re-bless, void-context delete, untie DESTROY |
| `src/test/resources/unit/weaken.t` | 1 file, 4 subtests | Basic weaken: isweak flag, weak ref access, copy semantics, weaken+DESTROY interaction |
| `src/test/resources/unit/refcount/` | 8 files | Comprehensive: circular refs, self-refs, tree structures, return values, inheritance chains, edge cases (weaken on non-ref, resurrection, closures, deeply nested structures, multiple simultaneous weak refs) |
| `dev/sandbox/destroy_weaken/*.t` | 10 files, 213 subtests | Broad Perl-parity corpus including `known_broken_patterns.t` for DESTROY resurrection and `@DB::args` capture |

### Integration coverage

- **Moo 2.005005:** 841/841 subtests across 71 test files (100%)
- **DBIx::Class 0.082844:** 269/270 test files pass (1 pre-existing failure
  `t/storage/error.t`#49 unrelated to this subsystem)
  - `t/52leaks.t` — 0 real failures (was 9 before Phase 4 + DBIC LeakTracer patch)
  - `t/storage/txn.t` — 90/90
  - `t/storage/txn_scope_guard.t` — 18/18 (test 18 relies on Phase 3 resurrection)
- **Class-Method-Modifiers, Role-Tiny, etc.:** no regressions vs master

### Differential tooling

- `dev/sandbox/destroy_weaken/refcount_diff.pl` — runs a script under both `perl` and
  `./jperl` at user-marked checkpoints
  (`Internals::jperl_refcount_checkpoint($ref, $name)`) and prints a
  stream diff of refcount divergences.
- `dev/sandbox/destroy_weaken/destroy_semantics_report.pl` — pass/fail summary across the
  sandbox corpus.
- `dev/sandbox/destroy_weaken/phase1_verify.pl` — 10 simple scope-exit patterns confirmed
  byte-identical between jperl and perl.

---

## See Also

- [dev/design/destroy_weaken_plan.md](../design/destroy_weaken_plan.md) -- Design document with implementation history, strategy analysis, and evolution of the WEAKLY_TRACKED design
- [dev/design/refcount_alignment_plan.md](../design/refcount_alignment_plan.md) -- 2026-04 plan for aligning selective refcount with Perl semantics (phases 0-7)
- [dev/design/refcount_alignment_progress.md](../design/refcount_alignment_progress.md) -- Per-phase progress log
- [dev/design/perf-dbic-safe-port.md](../design/perf-dbic-safe-port.md) -- 2026-04-24 post-merge branch plan
- [dev/modules/moo.md](../modules/moo.md) -- Moo test tracking and category-by-category fix log
- [dev/modules/dbix_class.md](../modules/dbix_class.md) -- DBIC test tracking and historical failure analysis
- [dev/patches/cpan/DBIx-Class-0.082844/](../patches/cpan/DBIx-Class-0.082844/) -- DBIC patches (TxnScopeGuard + LeakTracer `jperl_gc` hook)
- [dev/architecture/dynamic-scope.md](dynamic-scope.md) -- Dynamic scoping (related: `local` interacts with refCount via `DynamicVariableManager`)
