# Method Call Performance Optimization Plan

Status: Active (2026-12-31)

Issue: #1846 (open). Base work: PR #2621 (`perf/method-dispatch`, open).
Working branch: `perf/method-dispatch-2`, to be published as a PR stacked on
#2621.

This document replaces the earlier inline-cache and blessed-hash plan. The
call-site method cache from that plan is implemented; its other phases were
never built, and its estimates no longer describe the runtime. The earlier
text is in git history.

## Goal

Reach 2.0x the throughput of `master` on the cached method-call workload, with
no regression in the Perl test gates.

- Workload: `dev/bench/three_engine/worker.pl method`. Each operation is
  `$sink += $object->tick()`, where `tick` performs two void-context `++` on
  hash elements reached through `$_[0]` and returns their sum.
- Acceptance: the 95% confidence interval of the paired ratio against
  `master` has a lower bound of at least 2.0.
- Constraint: no test file in any gate listed under
  [Regression protocol](#regression-protocol) passes fewer tests than on the
  baseline.

## Current state

| Build | Paired ratio | 95% CI | Pairs |
|---|---|---|---|
| PR #2621 head (`32035c00f`) vs `master` | 1.305 | [1.260, 1.352] | 6 |
| `bccaecb10` vs `master` | 1.611 | [1.545, 1.679] | 6 |

`make` passes on `bccaecb10` (all unit tests, exit 0). The other gates have
not been run on that commit.

Reaching 2.0x from 1.611x requires removing 19.5% of the current per-call
time. The steps below target 25 to 30% so that the lower bound of the
interval, not only the mean, clears 2.0.

### Delivered on the working branch

| Change | Paired gain over previous step |
|---|---|
| Reuse of call-argument staging frames, int stack for JVM frame snapshots, no capturing lambda in `applyCachedMethod` | 1.035 [0.987, 1.084] |
| Void-context postfix `++`/`--` compiled as prefix, as Perl's peephole optimizer does; no invocant hold when a counted persistent cell already owns the invocant | 1.142 [1.122, 1.162] |
| `SmallIdentitySet` for owner-slot sets; cached lookup of disabled warnings per scope; cached warning-bits misses | part of 1.053 [1.044, 1.061] |

The first row is not individually significant and is kept because later steps
depend on staging-frame reuse.

### Rejected

| Idea | Reason |
|---|---|
| Skip ARGUMENT_ALIAS identities for staged counted cells | Measured 1.126 but breaks `ArgumentAliasOwnerSlotTest` and `ForwardedArgumentAliasCurrentOwnerTest`, which require those identities. |
| Skip warning-scope entry when the caller's disabled set is empty | A registered scope with an empty set is meaningful: `use warnings` in the caller overrides `no warnings` in the callee. Broke `definition_pragma_sub_scope.t` and `issue_1700_eval_warning_scope.t`. |
| One shared ACTIVE_CODE identity per CV with a depth counter | `ActiveCodeOwnerTest` requires a distinct identity per recursive frame. |
| Raising JIT inlining limits | 0.972 [0.941, 1.004]. All hot methods already reach C2; work volume is the cost, not missed inlining. |
| Non-volatile `type`/`value` on `RuntimeScalar` | 1.032, not significant, and unsafe for shared scalars. |

## Where the time goes

Profile of `bccaecb10` (async-profiler, CPU, after warmup), as a share of
main-thread samples:

| Bucket | Share |
|---|---|
| Method body: hash lookups, `++`, `+` | 20.7% |
| Argument staging and `@_` access | 19.5% |
| Ownership ledger: alias and active-code slots | 18.7% |
| Dispatch chain self time | 15.4% |
| Allocation and zeroing | 8.3% |
| Warning scope save and restore | 6.1% |
| Active-code frame bookkeeping | 4.1% |
| Return value copy | 3.9% |
| `local` teardown | 3.2% |

The method body is the floor. Everything else is per-call overhead.

## Steps

Costs are shares of all samples; the main thread is 85% of them. Steps are
ordered by expected gain per unit of risk.

| # | Change | Current cost | Target saving | Risk |
|---|---|---|---|---|
| 1 | `getArgumentElement` calls `hasPlainScalarArguments`, which rescans every staged argument on every `$_[N]`. Check only the element being read, or cache the answer and invalidate it on mutation. | 6.5% | 5–6% | Low |
| 2 | `restoreCallerWarningScope` writes through the general `RuntimeScalar.set`. Write the integer directly when the scope scalar is a plain untied integer. | 5% with entry and lookups | 2–3% | Low |
| 3 | `prependMethodInvocant` shifts the staged array. Reserve slot 0 when staging a method call. | 2.6% | 2% | Low |
| 4 | `DynamicVariableManager.teardownFrameToLocalLevel`: return before the pop loop when the dynamic level is unchanged. | 2.5% | 2% | Low |
| 5 | `copyToMortalReturnSlot`: skip the copy when the returned scalar is a fresh temporary that nothing else can alias, such as the result of `+`. | 4.3% | 3% | Medium |
| 6 | Allocation: remove per-call `ArrayList.grow` and snapshot objects identified by an allocation profile. | 8% | 2–3% | Low |
| 7 | Active-code frame: `ActiveLexicalFrame.clearForReuse` and `acquireActiveCodeIdentity`. Keep one identity per frame and reactivate the frame's slot instead of releasing and re-acquiring it. | 8.0% | 4–5% | Medium |
| 8 | Argument-alias slots: retain 3.1%, release 4.7%, container owners 2.7%, cleanup 1.5%. Reuse the slots held by a pooled staging frame, guarded against `PerlOwnerSlot.PendingRelease` references in `MortalList` queues. | 12% | 5–6% | High |
| 9 | Lock elision for thread-confined objects (optional). | not established | not established | High |

Steps 1 to 8 target 25 to 30% against the 19.5% required, so about two thirds
of the targeted saving has to land.

Step 9 is a reserve. An upper-bound build with `synchronized` removed from ten
per-call methods measured 1.055 [0.958, 1.162], which does not establish a
gain, and the real change needs an audit of how objects become visible to
other ithreads. Do it only if steps 1 to 8 fall short.

Stop when the acceptance criterion is met. Do not land further steps for
their own sake.

### Constraints on every step

- The ledger tests are the specification. 18 JUnit tests assert alias and
  active-code ledger state; a step that needs one of them changed is rejected.
- Each fast path has a guard and falls back to the existing general path.
  Fast paths apply only when the proof is local: untied, unblessed-or-plain,
  not escaped, not materialized, not shared.
- Keep each new hot method under 325 bytecodes (C2 `FreqInlineSize`) and move
  slow paths into separate methods. Add no capturing lambdas and no new
  megamorphic call sites on the dispatch chain.
- After each step, confirm with `-XX:+PrintInlining` that the dispatch chain
  has no new inlining failures, and with `-XX:+PrintCompilation` that
  deoptimization stops after warmup.

## Regression protocol

### Baseline

Before step 1, record the result of every gate on the PR #2621 head so that
pre-existing failures are not attributed to this work:

- `make`
- `make test-interpreter`
- `make test-bundled-modules`
- `make test-perl5-acceptance`
- `make test-threads`

### Per step

1. Write a focused unit test for the behavior the fast path must preserve.
   Validate it with standard `perl`, then run it on both backends. Add a JUnit
   test when the step changes ledger behavior. Existing coverage for this
   branch is in `src/test/resources/unit/method_call_frame_reuse.t`.
2. Commit the step alone. Run `make` on that commit in a separate worktree.
3. Run the paired benchmark against the previous step. Keep the step only if
   its interval excludes 1.0; otherwise revert it.

### Per phase and at the end

Phases end after steps 1–4, after steps 5–6, after step 7, and after step 8.

- Run all baseline gates. No file may pass fewer tests than on the baseline.
- Run the other worker kinds (`numeric`, `closure`, `string`, `regex`,
  `eval-string`) paired against the PR #2621 head. No kind may have an
  interval entirely below 1.0.

### Measurement

- Base and candidate JVMs run concurrently in pairs with checksum
  verification. Each run reports its best window from the second half; the
  result is the geometric mean of per-pair ratios with a 95% interval.
- The shared host runs at a load average near 190. Six pairs do not resolve a
  5% effect, so steps with an expected gain under 5% use at least 12 pairs.
- Record allocated bytes per call as a second, deterministic metric.
- Report only measured ratios. An estimate from a profile is not a result.

## Finish

1. Rewrite the working commits as one conventional commit per step.
2. Add a changelog entry under `## Work in progress`.
3. Run all baseline gates on the final commit.
4. Measure the final commit against `master` with at least 12 pairs.
5. Open the PR stacked on #2621 with the measurements and gate results.
