# Memory Management and Deterministic `DESTROY`

## Deterministic `DESTROY` on a tracing garbage collector

> **Question:** *"How do you handle deterministic `DESTROY` semantics on top of
> the JVM's tracing garbage collector without breaking CPAN modules that rely
> on RAII (Resource Acquisition Is Initialization) patterns?"*

### Short answer

PerlOnJava does **not** use JVM finalizers or `java.lang.ref.Cleaner` — neither
gives scope-exit timing. Instead, it runs a **selective reference-counting
overlay** on top of the JVM's tracing garbage collector
([dev/architecture/weaken-destroy.md](../../dev/architecture/weaken-destroy.md)).
Objects whose lifetime is Perl-observable (blessed into a class with `DESTROY`,
weak-reference targets, and aggregates holding tracked references) are
reference-counted and destroyed synchronously at scope exit or reassignment.
Plain data and untracked objects — including circular graphs of ordinary data —
stay on the JVM's tracing GC with near-zero bookkeeping.

### Architecture: how selective reference counting works

1. **Per-object `refCount` state machine on `RuntimeBase`:**
   - **`-1` (Untracked, default):** Plain scalars, arrays, hashes, and objects
     blessed into classes with no `DESTROY` (and no `AUTOLOAD` that could
     handle `DESTROY`). Reference assignments short-circuit on a single integer
     check (`refCount == -1`), and the JVM GC reclaims memory and cycles.
   - **`0` (Birth-tracked):** Activated at `bless()` time when
     `DestroyDispatch.classHasDestroy()` (cached in a `BitSet` and
     `ConcurrentHashMap`, invalidated whenever `@ISA` or methods change) reports
     a destructor; also used for closures with captures and anonymous aggregates
     holding tracked references.
   - **`> 0` (Tracked):** Counted strong references. Each `RuntimeScalar` has a
     `boolean refCountOwned` token so only the owning slot decrements on
     reassignment or scope exit, preventing double-decrements.
   - **`MIN_VALUE` (Destroyed):** Prevents double-destruction — while still
     supporting Perl's **resurrection** semantics (`currentlyDestroying` and
     `needsReDestroy`): if a strong reference to `$self` escapes during
     `DESTROY` (such as via `@DB::args` in a `__WARN__` handler), the object
     stays alive and fires `DESTROY` again when the escaping reference is
     finally released.
2. **Scope-exit hooks and `MortalList` (`FREETMPS` equivalent):**
   - Both the JVM compiler (`EmitStatement`) and the bytecode interpreter emit
     lexical scope-exit cleanup (`scopeExitCleanup()` / `pushMark()` /
     `popAndFlush()`) so `my $guard`, `my @list`, and `my %map` release their
     owned references at the closing brace `}`, early `return`, or exception
     unwind.
   - `MortalList` defers decrements to statement/scope boundaries so temporaries
     survive through the expression that uses them, then decrements and invokes
     `DestroyDispatch.callDestroy()` the instant `refCount` reaches `0`.
   - `DestroyDispatch` localizes `$@` around `DESTROY` and turns exceptions
     thrown inside `DESTROY` into `(in cleanup) ...` warnings, matching Perl 5.
3. **Lexical filehandles:** Ordinary lexical filehandles flush buffered writes
   and close descriptors deterministically when the last lexical handle leaves
   scope on both backends
   ([Feature Matrix — I/O Operations](../reference/feature-matrix.md#basic-io-operators)).
4. **Weak references (`Scalar::Util::weaken`, `isweak`, `unweaken`):**
   - Tracked in an external identity-based `WeakRefRegistry` (forward set +
     reverse map), avoiding extra fields on ordinary `RuntimeScalar` objects.
   - Cleared synchronously during destruction before `DESTROY` runs.
   - Calling `weaken()` on an untracked non-CODE object transitions it to
     **`-2` (`WEAKLY_TRACKED`)**, allowing explicit `undef $ref` to clear weak
     references without paying full refcounting on all plain data.
5. **Closure captures & global destruction:**
   - `RuntimeScalar.captureCount` prevents premature destruction while a
     closure holds a variable, and `RuntimeCode.releaseCaptures()` releases
     those tokens when the closure itself is discarded (with immediate release
     in `finally` for `eval BLOCK` and `eval STRING`).
   - At normal program exit (after `END` blocks, before closing handles),
     `GlobalDestruction.runGlobalDestruction()` sets
     `${^GLOBAL_PHASE} = "DESTRUCT"` and walks global stashes to destroy
     tracked objects that escaped into globals.

### Real-world RAII verification

This is tested against CPAN distributions that rely heavily on deterministic
RAII guards, weak back-references, and destructor edge cases (figures from
[dev/architecture/weaken-destroy.md](../../dev/architecture/weaken-destroy.md) and
[docs/reference/bundled-modules.md](../reference/bundled-modules.md)):

- **`DBIx::Class` 0.082843:** **314/314 test files, 13,858/13,858 subtests
  (100%)**, including `t/storage/txn_scope_guard.t` (which exercises RAII
  transaction rollback guards, aliased `@DB::args`, and `DESTROY` resurrection
  on reinvoked destructors).
- **`Moo`:** **841/841 subtests (100%)**.
- **`Template-Toolkit`:** **2,935/2,935 subtests (100%)**.
- **`Moose` 2.4000 (`DEMOLISH` built on `DESTROY`):** **~99%** of upstream
  assertions (`>= 13,413 / 13,550`).
- **Bundled `Guard`** (`scope_guard`, `guard`) and core **`defer` blocks**
  pass their suites on both backends.

### Honest trade-offs and known boundaries

1. **Strong reference cycles among tracked `DESTROY` objects:** Just like
   standard C `perl`, a strong cycle between tracked objects keeps `refCount > 0`
   until global destruction unless broken with `weaken()`. By contrast, cycles
   among plain untracked objects are collected automatically by the JVM GC.
2. **Over-eager weak clearing on `-2` (`WEAKLY_TRACKED`) untracked objects:**
   Because strong references to unblessed/non-`DESTROY` objects are not counted,
   explicit `undef $a` clears weak refs even if another strong variable `$b`
   still points to the same array/hash. `scopeExitCleanup()` and reassignment
   intentionally do *not* clear `-2` targets, and CODE refs stay `-1` (because
   stash assignments bypass `setLarge()`), avoiding breakage in `Sub::Quote`
   and `Moo`.
3. **Selective refcount drift and `ReachabilityWalker`:** Under heavy metaclass
   `weaken()` patterns, JVM temporaries can occasionally cause refcount
   inflation or transient-zero on package-global objects (`our %METAS`, DBIC
   schemas). `MortalList.flush()` guards against transient-zero via a narrow
   property-based `ReachabilityWalker` gate (triggered only when an object is
   blessed, stored in a package-global hash, and has weak refs; cached once per
   flush). For leak-tracer scripts where selective refcount inflates past zero,
   PerlOnJava provides an opt-in `Internals::jperl_gc()` reachability sweep.
4. **Approximate `Internals::SvREFCNT`:** Returns `1` for untracked objects
   rather than C Perl's exact count; only tracked objects report counted
   ownership.
5. **Measured hot-path overhead:** Untracked paths short-circuit on a single
   integer check and an empty-list check. In the 2026-04-08 benchmark
   ([dev/architecture/weaken-destroy.md](../../dev/architecture/weaken-destroy.md#benchmark-results-2026-04-08)),
   enabling `DESTROY`/`weaken` added **+5.0%** CPU time on a 10M `bless`-heavy
   method loop and was within measurement noise on closure, lexical, and global
   increment loops.

## References

- [Weaken & DESTROY Architecture Guide](../../dev/architecture/weaken-destroy.md)
- [Owner-Slot Refcount Model](../../dev/architecture/refcount-owner-ledger.md)
- [Feature Matrix — Objects and I/O](../reference/feature-matrix.md#objects)
