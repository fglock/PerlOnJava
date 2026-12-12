# Performance improvements handoff

Status: Active (updated 2026-12-12)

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

Draft PR #2375 is open at
[`41336653a`](https://github.com/fglock/PerlOnJava/pull/2375), branch
`perf/issues-2368-2370`. The branch was pushed after the full `make` gate
passed. CI is queued or in progress. The PR remains draft until the full
acceptance protocol and CI are reviewed.

`nice -n 19 make` passed on this code head. `make test-bundled-modules` passed
after the runtime changes; the later code change only restored the example's
quiet behavior for `--resolution none`. `make check-links` passed after this
handoff update. Every change since `2a93af7eb` has a changelog entry under
`## Work in progress` in `docs/about/changelog.md`; that list is the authoritative
summary of the PR.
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
  nested block in a JVM `foreach` body, `warnings::enabled` ignoring a
  block-level `no warnings` on the JVM backend, root-qualified package names,
  first-spelling stash display names, and uninitialized-value warning names
  and operator descriptions.

## Measured state

### Latest paired run (diagnostic)

The 19-workload paired run on `d599bb358ad179bbaf6a646c7ee33edab7c2fd35`
completed with exit 0. Artifacts: `/tmp/r/accept-d599bb358.json` and
`/tmp/r/accept-d599bb358.log` (not durable). Every reported workload interval
has a lower bound of at least 1.30. This remains diagnostic evidence: only two
complete portfolio pairs were available, several workloads have fewer than
seven complete pairs, and the harness reports that the #1863 acceptance
portfolio is incomplete and the reference Perl source revision is unpinned.
The host load was 9.52 before and 14.40 after the run. Repeat after completing
the #1863 protocol on the final head.

| Workload | Ratio | 95% interval | Complete pairs |
|---|---:|---|---:|
| call_lexical_explicit | 2.064 | 1.993-2.117 | 7 |
| call_lexical_implicit | 2.027 | 1.952-2.107 | 7 |
| call_literal | 1.761 | 1.705-1.816 | 6 |
| closure | 1.830 | 1.755-1.912 | 7 |
| closure_constant | 1.955 | 1.846-2.141 | 6 |
| dispatch | 1.617 | 1.531-1.712 | 6 |
| json | 2.108 | 1.977-2.259 | 6 |
| life | 1.410 | 1.361-1.487 | 7 |
| method_add_lexical | 2.129 | 2.106-2.148 | 7 |
| method_add_literal | 1.579 | 1.536-1.619 | 7 |
| method_add_unused_arg | 2.011 | 1.834-2.189 | 7 |
| method_get_implicit | 1.992 | 1.894-2.065 | 7 |
| method_get_self | 1.474 | 1.430-1.515 | 7 |
| method_return_self | 1.433 | 1.334-1.533 | 7 |
| numeric | 1.865 | 1.698-2.004 | 4 |
| object_construct_release | 1.421 | 1.378-1.456 | 7 |
| regex | 1.448 | 1.400-1.499 | 7 |
| small_array_construct_push | 1.560 | 1.504-1.613 | 6 |
| string | 1.548 | 1.420-1.664 | 7 |

The `small_array_construct_push` direct plain-value path improved the paired
ratio from 1.313 (1.242-1.377) on `621c2e579` to 1.560 (1.504-1.613) on
`d599bb358`. A direct seven-pair attribution run against the saved prior JAR
measured 1.116 (1.083-1.151). CPU and allocation profiles are recorded in
`/tmp/r/small-array-profile.collapsed` and
`/tmp/r/small-array-alloc.collapsed`.

To repeat after the protocol is complete, build and save the candidate JAR,
then run without another JAR writer on the host:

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

### Current-head Life and CLI measurements

On committed head `41336653a7d4e49156098d0c101ecde12ddc04f7`, the seven-pair
Life-only run measured 1.514x Perl (95% interval 1.500-1.527). The report is
`/tmp/r/life-accept-41336653.json`. It is diagnostic because it requested only
`life`, not the complete #1863 portfolio. It uses the documented warmed,
rendering-disabled 128x100 kernel and does not represent the normal CLI's
Braille output path.

For the normal 100x100, 5,000-generation Braille CLI run redirected to the same
file sink, three JVM runs took 5.31-5.53 seconds and three Perl runs took
2.83-2.92 seconds (about 0.53x). Normalized output hashes matched. At 50,000
generations with output redirected to `/dev/null`, the JVM took 20.19 seconds
and Perl 18.56 seconds (0.92x); rendering-disabled runs at that length measured
10.94 and 13.62 seconds respectively. These CLI probes are not acceptance
evidence. The short rendered CLI remains slower than Perl and should stay
visible as a separate limitation.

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

1. **Complete acceptance.** The latest 19-workload diagnostic run on
   `d599bb358` clears the 1.30 lower-bound target for all reported workloads,
   but the #1863 portfolio is incomplete and several workloads have fewer
   than seven complete pairs. It must be repeated on the current head.
   The current seven-pair `life`-only result is also diagnostic. Pin the Perl
   source revision, complete the full portfolio, and repeat on the final head.
   Review the queued CI checks before marking the PR ready. Do not post issue
   comments without maintainer authorization.
2. **Finish the deliverables.** Regenerate
   `dev/bench/three_engine_comparison.md`; update this document with the final
   protocol results; refresh the claims and a short checkpoint on #2366-#2370
   (ask the maintainer before posting outside existing claims); move this plan
   to `dev/archive/design/` and current behavior to `dev/architecture/` when
   the goal is met.
3. **Cleanup.** Remove the worktree `/tmp/poj-wt-dom`, local branches
   `perf/classcache`, `perf/classcache-backup`, `perf/classcache2`,
   `perf/next`, and `perf/lexical-dominance` (all merged into the PR), and
   agent worktrees under `.claude/worktrees/` with their branches, only after
   confirming they contain no unmerged work. Kill only JVMs started for this
   task.

## Bugs found during this work

All bugs listed during this work now have fixes and focused regression tests
on the PR branch. New unit tests were validated with standard Perl first and
pass on both the JVM and interpreter backends. This includes package root
qualifiers and first-spelling stash display (`package_name_root_qualifiers.t`,
60 tests; `package_stash_first_name.t`, 13 tests), uninitialized warning names
and operator descriptions (`uninitialized_warning_operator_names.t`, 59
tests), and the earlier closure/local cleanup case
(`refcount/closure_local_statement_lifetime.t`). The package qualifier tests
also cover the `main::Foo` declaration spelling bug that was exposed during
integration. `unit/cwd.t` was not a regression: system Perl fails the same
assertion when run from `/tmp`, which resolves through `/private/tmp`; the
required gates ran from the main checkout.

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
