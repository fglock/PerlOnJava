# Performance improvements handoff

Status: Active (updated 2026-12-11)

## Goal

Every measured workload must be at least 30% faster than release v5.44.1 on
the JVM backend: a workload passes when the lower bound of its paired 95%
bootstrap interval is at least 1.30. The workloads are the twelve general-call
workloads of `dev/bench/performance_workload.pl` (`call_*`, `closure_constant`,
`method_*`, `object_construct_release`, `small_array_construct_push`) and the
portfolio groups life, closure, dispatch, numeric, string, regex, and json.
The work covers [#2366](https://github.com/fglock/PerlOnJava/issues/2366)
through [#2370](https://github.com/fglock/PerlOnJava/issues/2370) in one PR.

## Current state

[Draft PR #2375](https://github.com/fglock/PerlOnJava/pull/2375), branch
`perf/issues-2368-2370`, head `f09a1da9c`. Check live PR, issue, and master
state before resuming. The PR stays draft until the acceptance table below is
complete and every workload passes.

The head passed `nice -n 19 make` and `make test-bundled-modules` locally
(gate logs `/tmp/r/gate8-make.log` and `/tmp/r/gate8-bundled.log`, not
durable). CI results for this head have not been reviewed. Every change since
`2a93af7eb` has a changelog entry under `## Work in progress` in
`docs/about/changelog.md`; that list is the authoritative summary of the PR.
The main groups:

- Call and ownership costs: lazy argument frames, staged argument reads,
  cached method invocant holds, liveness-based JVM slot reuse, lexical
  declaration dominance, a `DESTROY`-absence cache, class-name method call
  caching, and plain-value staging for list assignment and `push`.
- Native 64-bit evaluation of small integer expressions on the JVM backend
  (`EmitIntegerExpression`, `IntegerExpressionFastPath`).
- Regex and `substr` costs: unmodified `qr//` operands at dynamic match sites,
  one capture-variable snapshot per concatenation operand, and parent
  observation only for `substr` proxies that can outlive their expression.
- Benchmark tooling: the release JAR is measured as shipped, and an interpreter
  fallback note no longer disqualifies a pair; backend use is reported per unit.
- Bug fixes found on the way, each with a unit test validated on standard Perl
  and both backends: modifying operators on `substr` lvalues, `__DIE__` order
  and leaf-sub lexical release on exceptions, forward `goto` past `my` in the
  interpreter, `CORE::` coderef aliases in the interpreter, interpreter
  uninitialized warnings for arithmetic, trailing `::` in string class names,
  `caller()` context inside cached method calls, lexical pragmas after a
  nested block in a JVM `foreach` body, and `warnings::enabled` ignoring a
  block-level `no warnings` on the JVM backend.

## Measured state

### Acceptance run in progress

A full paired run on the gate8 JAR (`f09a1da9c`) started 2026-12-11 15:15 with
host load about 14. Output: `/tmp/r/accept-g8.json`, log
`/tmp/r/accept-g8.log` (not durable). If it is lost, rerun it on the final
head with no build running on the host:

```bash
nice -n 19 make                                  # produces target/perlonjava-5.44.2.jar
cp target/perlonjava-5.44.2.jar /tmp/cand.jar
timeout 36000 .venv/bin/python dev/bench/performance_over_perl.py \
  --output /tmp/accept.json --jperl-jar /tmp/cand.jar \
  --reference-jperl-jar target/perlonjava-5.44.1.jar --pairs 7 \
  --workloads call_lexical_implicit call_lexical_explicit call_literal \
    closure_constant method_get_implicit method_get_self method_add_lexical \
    method_add_literal method_add_unused_arg method_return_self \
    object_construct_release small_array_construct_push \
    life closure dispatch numeric string regex json
```

Benchmarks must run unsandboxed so the harness can verify process niceness.

### Last paired results (older head `13cf55e72`)

Nine pairs per workload, busy host. Superseded by the run above once it
completes.

| Workload | Ratio | Interval | Passes |
|---|---:|---|---|
| call_lexical_explicit | 1.90 | 1.85-1.95 | yes |
| call_lexical_implicit | 1.84 | 1.81-1.87 | yes |
| call_literal | 1.64 | 1.58-1.71 | yes |
| method_add_lexical | 1.88 | 1.81-1.97 | yes |
| method_add_unused_arg | 1.60 | 1.32-1.78 | yes |
| method_get_implicit | 2.10 | 2.02-2.22 | yes |
| method_get_self | 1.46 | 1.40-1.51 | yes |
| method_return_self | 1.47 | 1.42-1.52 | yes |
| closure_constant | 1.28 | 1.21-1.34 | no |
| method_add_literal | 1.29 | 1.24-1.35 | no |
| object_construct_release | 1.27 | 1.21-1.32 | no |

### Indicative single-run ratios on later builds

CPU-time throughput ratios against v5.44.1 from `performance_workload.pl`,
measured at host loads between 28 and 234. These are not acceptance evidence.

| Workload | Ratio | Build |
|---|---:|---|
| call_lexical_implicit / explicit / literal | 1.72 / 1.83 / 1.55 | before class cache |
| closure_constant | 1.79 | before class cache |
| method_get_implicit / get_self / return_self | 1.72 / 1.34 / 1.44 | before class cache |
| method_add_lexical / literal / unused_arg | 1.62 / 1.56 / 1.86 | before class cache |
| object_construct_release | 1.28, then +8% from the class-name cache | gate8 |
| small_array_construct_push | 1.28, then +20% from plain-value staging | gate8 |
| dispatch / string / regex / json | 1.63 / 1.76 / 1.42 / 2.25 | before class cache |
| numeric / life | about 2.0 / about 1.5 | native integer expressions |

Weakest by these numbers: object_construct_release,
small_array_construct_push, method_get_self, and method_return_self.

## Next steps

0. **Resume in-flight work.** (a) Finish the stash-name fix described in the
   bug list. (b) Check the background agent's branch for uninitialized
   warnings (worktree `.claude/worktrees/agent-a1440f1a9efbe429c`, branch
   `worktree-agent-a1440f1a9efbe429c` or `fix/uninit-warning-gaps`): verify
   its tests with `perl`, the parent failure, and both backends. (c)
   Cherry-pick `96e3f6efc`, `49f1304c9`, the stash-name fix, and the warnings
   commits onto `perf/issues-2368-2370` in the main checkout, add changelog
   entries, and run `nice -n 19 make`, `make test-bundled-modules`, and
   `make check-links` there (not under `/tmp`), then push.
1. **Read the acceptance run.** Summarize each workload's ratio, interval, and
   eligible pair count from `/tmp/r/accept-g8.json` (or rerun as above).
   Replace the tables above with the result and the head it measured.
2. **Close any workload below 1.30.** Profile with async-profiler
   (`asprof -d 10 -e cpu -o collapsed` against the worker JVM) and fix the
   root cause in the runtime. Current leads:
   - method_get_self and method_return_self: the cost is ownership work around
     `my ($self) = @_` (`popArgs`, `attemptCleanup`,
     `releaseExitedArgumentArrayContainerOwners`, `setFromListVoid`, alias
     owner slots). `ReadOnlyArgumentUnpackAnalysis` accepts only the
     two-target hash-plus-integer shape; extending it to a single read-only
     `$self` would remove most of this but touches the JVM emitter's argument
     slot machinery (`EmitterMethodCreator`, `readOnlyArgument*` fields).
   - object_construct_release: `my ($class, %args) = @_`
     (`RuntimeHash.setFromList`), `MyVarCleanupStack` registration and
     identity-map lookups. The `bless` stash setup is addressed by
     `25556d3b4` (see the bug list).
   - small_array_construct_push: scope-exit cleanup of the array. Replacing
     the identity sets in `transitionContainerSlots` with linear scans for
     small lists showed no measurable gain over eight pairs and was dropped
     (patch kept at `/tmp/r/cc/discarded-transition-small-scan.patch`).
   - regex: a Joni ASCII character-class fast path is parked; in ISO-8859-1
     mode the codec marks wide scalars with `?<hex>`, so the fast path must
     still consult the codec. Estimated 4-5%.
3. **Fix every bug in [Bugs found during this work](#bugs-found-during-this-work)**,
   each with a regression test, and add any bug found later to that list
   before working on it. The PR is not complete while that list is non-empty.
4. **Gate and push** each change: new unit test validated with `perl` first,
   evidence that it fails on the parent where it is a fix, both backends,
   `nice -n 19 make`, `make test-bundled-modules`, `make check-links` for
   Markdown, then push to the PR branch.
5. **Finish the deliverables.** Regenerate
   `dev/bench/three_engine_comparison.md`; update this document with the final
   table; refresh the claims and a short checkpoint on #2366-#2370 (ask the
   maintainer before posting outside existing claims); move this plan to
   `dev/archive/design/` and the current behavior to `dev/architecture/` once
   the goal is met.
6. **Cleanup.** Remove the worktree `/tmp/poj-wt-dom`, the local branches
   `perf/classcache`, `perf/classcache-backup`, `perf/classcache2`,
   `perf/next`, and `perf/lexical-dominance` (all merged into the PR), and the
   agent worktrees under `.claude/worktrees/` with their branches. Kill only
   JVMs you started.

## Bugs found during this work

Every bug identified during this work must get a regression test and a fix
before the work is complete; recording it here is not a substitute. For each
one, add a focused test under `src/test/resources/unit/`, validate it with
standard `perl`, show that it fails on the unfixed parent, fix the root cause,
and confirm the test passes on both the JVM and interpreter backends. Remove
an entry from this list only when its test and fix are on the PR branch. Open
bugs:

- Package names with root qualifiers (fixed locally, not yet gated or on the
  PR): Perl treats `main::Foo`, `::Foo` and `::main::Foo` as `Foo` for
  class-name strings, `bless`, `isa`/`can`/`DOES`, and qualified symbols
  (`@{"main::Other::ISA"}`, `&{"main::Other::f"}`); the "perhaps you forgot to
  load" hint was missing for a missing package named with a trailing `::`.
  Fix: commit `96e3f6efc` on local branch `perf/classcache2` (worktree
  `/tmp/poj-wt-dom`), test `package_name_root_qualifiers.t` (60 tests: Perl
  passes, gate8 fails 24). The first gate run failed `class_lvalue_method.t`
  because unqualified names in a package declared as `main::Foo` were stored
  under `main::Foo::`; `normalizeVariableName` now canonicalizes them, and the
  test covers it (the previous build fails 1, the fix passes both backends). A
  90-file perl5 comparison and a 16-file recheck matched gate8. The next
  commit, `49f1304c9`, skips repeated stash setup in `bless`: in a CPU
  profile of object_construct_release, `bless` fell from 7.9% to 5.2% of
  samples (throughput runs are too noisy on this host to resolve it). Both
  need `make` and bundled gates, then cherry-picking onto the PR branch. Run
  the gate from a checkout outside `/tmp`: `unit/cwd.t` fails under the
  `/tmp` -> `/private/tmp` symlink on system Perl as well, so it is not a
  regression.
- Stash names for root-qualified spellings: Perl names a stash once, with
  the spelling that created it. `package main::Foo` reports `main::Foo` for
  a new stash and `Foo` for an existing one, and a later plain `package Foo`
  or `bless {}, "Foo"` reports that first name; `ref`, `blessed`, and
  reference stringification follow the same rule. In progress, uncommitted
  in `/tmp/poj-wt-dom` on top of `49f1304c9` (backup patch
  `/tmp/r/stash-names-wip.patch` if it was saved):
  `NameNormalizer.stashName` and `getBlessDisplayStr` (registry
  `State.stashNames`, consulted only after a root-qualified spelling is
  seen); `bless` records the spelling; `ref`, `Scalar::Util::blessed`, and
  `RuntimeScalar` stringification use `getBlessDisplayStr`;
  `StatementParser.parsePackageDeclaration` maps the name through
  `stashName`. Blessed ids stay canonical because 105 `getBlessStr` callers
  use them for lookups. The reproducer `/tmp/r/pk.pl` matches Perl on both
  backends with JAR `/tmp/r/cand-bl3.jar`. Next: add the stash-name block
  to `package_name_root_qualifiers.t` (a draft is in the transcript: fresh,
  second, and plain declarations; existing stash via sub and via variable
  reference; `ref`, stringification, `blessed`, plain bless, method and
  `isa` on a fresh stash), validate with `perl`, show it fails on
  `/tmp/r/cand-bl2.jar`, pass on both backends, then commit as a separate
  fix.
- Uninitialized-value warnings (delegated to a background agent on local
  branch `fix/uninit-warning-gaps` from `740f82d20`; check whether it exists
  and is complete before redoing): missing variable names for
  `<< >> & | ^ x .` and for elements (`$a[0]`, `$h{"k"}`); wrong op text for
  `x` ("repeat (x)"), unary minus ("negation (-)"), `.` ("concatenation (.)
  or string") and `use integer` ops ("integer addition (+)"); no warning for
  `~`, `<`, `eq`, `abs`, `int`, `+=` with an undefined right-hand side, and
  `use integer` `/`, `%` and negation. Both backends.

Fixed and covered: closure and `local` cleanup order
(`refcount/closure_local_statement_lifetime.t` fails on v5.44.1 and passes
on the PR head on both backends).

## Investigations carried over

- **#2366 frame computation.** `dev/bench/three_engine/worker.pl` falls back
  to the interpreter because its main program needs 200-300 million ASM frame
  operations against the 100 million limit. Liveness-based slot reuse landed
  in this PR; verify whether the worker now compiles before choosing between
  post-emission slot coalescing (needs `asm-tree` and `asm-analysis`, a
  maintainer decision) and a typed slot pool.
- **#2369 call linkage.** The experimental `invokedynamic` branch
  `perf/2369-linkage-next` (`99a88c3fc`) did not establish a speedup because
  HotSpot declined to inline the generated callee. Pursue only if a workload
  still misses the goal at the call boundary.
- **#2370 release guard.** The CI release comparison on the old PR head failed
  most workloads against a 0.800 minimum. Re-run it on the current head and
  keep the guard intact.
- Older local branches (`perf/2366-*`, `perf/2367-*`, `perf/2368-*`,
  `perf/2369-*`, `perf/2370-*`) predate this state. Review each before reuse;
  `perf/2366-lifetime-resume` (`b8759a3ff`) holds an intentionally failing
  closure/`local` lifetime test without a fix.

## Questions to resolve

- When `DESTROY` or an inherited destructor appears after untracked objects
  already exist, should activation be conservative or one-time, and how does it
  cover existing package, lexical, aggregate, and weak owners?
- Should the previous-release comparison run on every relevant PR or on a
  schedule with a lighter PR check?
- What host load and run length are acceptable for acceptance measurements,
  and should unstable pairs be retried automatically?
