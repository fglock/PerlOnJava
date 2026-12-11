# Performance improvements handoff

Status: Active (updated 2026-12-11)

## Current state

The requested work covers [#2366](https://github.com/fglock/PerlOnJava/issues/2366), [#2367](https://github.com/fglock/PerlOnJava/issues/2367), [#2368](https://github.com/fglock/PerlOnJava/issues/2368), [#2369](https://github.com/fglock/PerlOnJava/issues/2369), and [#2370](https://github.com/fglock/PerlOnJava/issues/2370). The user requested one PR and authorized takeover of overlapping paths. Work is paused; check current issue comments, claims, master, and PR state before resuming.

[Draft PR #2375](https://github.com/fglock/PerlOnJava/pull/2375) is open on `perf/issues-2368-2370` at `2a93af7eb4a0ff898679c529ad61465059480c5e`. It contains selective tracking for some blessed aggregates, lazy argument frames and staged argument reads, a guarded zero-explicit-argument method path, general-call workloads, backend reporting, and a regression guard against v5.44.1. It does not complete the issues. Ubuntu, Windows, and CodeQL passed on that head. The [release comparison](https://github.com/fglock/PerlOnJava/actions/runs/48509214603) failed 10 of 11 workloads: lower 95% confidence bounds ranged from 0.222 to 0.681 against the 0.800 minimum. Do not describe the release regression or the absolute performance goals as fixed.

The following local commits are **not on the PR**. Their branches are local Git objects; verify availability before using them, and do not assume that `/tmp` logs or JARs survive a restart.

| Branch or commit | State and evidence |
|---|---|
| `perf/2369-regex-effect`, `11f23e0d1` | Builds on the PR with explicit-argument staged methods, conservative regex-snapshot elision, fallback diagnostics, and a changelog entry. At `08c622838`, before the diagnostics and changelog commits, `nice -n 19 make` and `make test-bundled-modules` passed. The combined head has **not** run those gates. Explicit-method tests passed standard Perl and both backends. A diagnostic direct-slot method shape measured 1.237x its exact parent, seven eligible pairs, interval 1.201–1.276. Regex snapshot elision measured 1.049x for named calls, seven eligible pairs, interval 1.019–1.080; imported `re/regexp.t` reported 2,425 passing assertions on each backend. |
| `perf/2366-fallback-diagnostics`, `a3b3cd1b5` | Included in the combined branch above. A named-subroutine fallback diagnostic test fails on the parent and passes on the candidate; all 48 benchmark-tool tests passed before a final small name-reporting change, and the focused test passed again after it. The nested-loop reproducer reported `VerifyError: Bad local variable type` at the main program's source location. The candidate has not passed its own full gate. |
| `perf/2367-empty-argument-owners`, `32b1af639` | Two lazy owner-allocation changes plus selective tracking for first-blessed lexical values. Full `nice -n 19 make` passed, including the new JUnit test. Focused argument and lifetime tests passed 49 assertions on each backend; new Perl tests passed standard Perl. Seven-pair reduced-window comparison against exact parent `640c89ce3` gave literal calls 1.077x (5 eligible, interval 1.035–1.120), lexical calls 1.032x (7, 0.995–1.073), object construction 0.944x (6, 0.889–0.996), and small arrays 1.034x (6, 0.956–1.137). Investigate the object regression before integrating. Bundled modules have not been run on this combined candidate. |
| `perf/2366-lifetime-resume`, `b8759a3ff` | New closure/local lifetime test, validated on standard Perl. On the exact published parent it fails 4 of 7 cases on the JVM and 3 of 7 on the interpreter. This test is intentionally failing; do not integrate it without the fix. |
| `perf/2369-linkage-next`, `99a88c3fc` | Experimental `invokedynamic` linkage. Focused tests passed, but HotSpot declined to inline the generated callee and a seven-pair comparison did not establish a speedup. It has not passed a full gate and is not ready for the PR. |
| `7e24c2015` and `facf04869` | Verifier experiments on local branch `perf/2366-exact-local-experiment`. Initializing the reference slots actually used in emitted bytecode compiles both nested-loop reproducers, but exposes destruction-order failures. The real three-engine worker exceeds the existing ASM computation limit; the experiment that increased that limit is not a proposed fix. |

The local ownership-only comparison revision `17bd95861` was built but **not benchmarked**. The `/tmp/poj-owner-only` worktree was created for that comparison. Earlier no-test `shadowJar installDist` on the ownership candidate built the JAR but failed `verifyJoniDistribution`: its generated Windows launcher contained an extra `goto`. Determine whether this also fails on the exact parent before treating it as a branch regression. The ordinary full `make` on `32b1af639` passed.

## Measured state at `13cf55e72` (2026-12-11)

Paired comparison against the v5.44.1 JAR (`target/perlonjava-5.44.1.jar`), nine pairs per workload, `nice -n 19`, unsandboxed, busy shared host (load 8-25). Raw report: `/tmp/r/paired-g.json` (not durable). Ratio is candidate over release throughput; the interval is the bootstrap 95% interval.

| Workload | Ratio | Interval | Lower bound at least 1.30 |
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

Portfolio groups from `performance_workload.pl` (single-run medians of `work_units_per_second`, candidate over release, not eligible pairs): life 1.01, closure 1.51, dispatch 1.44, numeric 1.02, string 1.14, regex 1.17, json 1.13. The harness marks every portfolio pair ineligible because the release JAR runs the worker's main program on the interpreter fallback (the #2366 symptom), so the acceptance summary has no portfolio group. The kernels themselves are JVM-compiled on both sides, so life and numeric show no change from the release; a 1.30 ratio there needs kernel work unrelated to call ownership.

Remaining costs, from async-profiler CPU profiles of the three workloads below 1.30:

- `closure_constant`: `popActiveCode` releases the active-code owner slot on every call, which re-evaluates `hasPerlOwnerForCaptureOtherThan` (owner-slot snapshot per call).
- `method_add_literal`: per-call method-invocant hold (`acquireMethodInvocantIdentity`/`releaseMethodInvocantLease`), because the receiver becomes ref-count tracked once it is stored in a lexical, and the foreach topic alias.
- `object_construct_release`: class-name invocants never use the per-call-site inline cache (`callCachedMethodMiss` every call), plus `my ($class, %args) = @_` and `bless {%args}`.

## Investigations to continue

1. **Verifier and lifecycle (#2366).** Trace why temporary JVM slots are not initialized on every path. Investigate reducing generated slot count or frame-computation work without raising ASM's limit. The current symbol-table scope exit propagates child slot indices to avoid unsafe type reuse; any reuse needs sound control-flow and JVM-type reasoning. Fix closure and `local` cleanup order on both backends, including statement results, lexical declaration order, exception cleanup, and existing destructor tests. Run both original reproducers and the actual three-engine worker with fallback disabled or independently verified, under Gradle and Maven builds. Triage distinct fallback causes and check for existing issues before reporting new ones.
2. **Ownership costs (#2367 and #2368).** Isolate the measured object-construction regression by comparing `17bd95861` against `32b1af639` and against `640c89ce3`, using paired eligible runs. Profile allocation and owner scans, including `CallArguments`, persistent-cell checks, active code holds, aggregate transfers, and `my (...) = @_`. Preserve aliases, `\@_`, ties, thread-shared values, `goto &sub`, `@DB::args`, weak references, and destructor timing. Finish the required workload table and Life regression check. Selective tracking still has conservative cases for package owners and reblessing; verify late `DESTROY`, changed `@ISA`, weakened objects, and tracked children before narrowing them.
3. **Call linkage and generated code (#2369).** Explain why generated `anon44.apply` remains too large for HotSpot to inline after the linkage guard. Reduce the call boundary and generated callee with semantics-preserving metadata rather than body-specific shortcuts. Implement and verify named and method `invokedynamic` invalidation, unobserved argument and scalar-result elision, and safe loop-invariant state hoisting. Use `PrintInlining` for both named and monomorphic method calls, and preserve debugger, caller, context, warnings, localization, recursion, and redefinition behavior.
4. **Measurements and guard (#2370).** Reproduce the release guard's large regressions on the reference host, using exact JAR identities and per-unit backend reports. The current reduced-window measurements are diagnostic, not acceptance. Determine why results differ by workload, check measurement stability and fallback eligibility, then run the issue's full paired protocol against both the exact parent and pinned Perl. Keep failing guards intact. The three-engine table remains incomplete until the worker and measured eval use the intended backend.
5. **Integration.** Recheck live GitHub state and reacquire claims. Reconcile local branches into the single PR only after reviewing each candidate. Run all new Perl tests with standard Perl first, focused tests on both backends, `nice -n 19 make`, bundled modules where required, and `make check-links` for Markdown. Run the Maven and Gradle checks required by #2366. Re-run gates on the final immutable source commit before pushing. Keep the PR draft until every requested acceptance criterion is met.

Local evidence, if still present, includes `/tmp/poj-combined-owners-paired-extended.json`, `/tmp/poj-combined-owners-full-make.log`, `/tmp/poj-regex-effect-full-make.log`, `/tmp/poj-regex-effect-bundled.log`, `/tmp/poj-closure-statement-parent-jvm.log`, `/tmp/poj-closure-statement-parent-interpreter.log`, and `/tmp/poj-fallback-diagnostic-final.log`. The CI run above provides the durable release-comparison artifact. Benchmarks need extended access to verify process niceness: an earlier sandboxed run marked pairs ineligible.
6. **Frame-computation cost of the worker (#2366), measured 2026-12-10 at `bd83135f3`.** Both reproducers compile on the JVM backend. `dev/bench/three_engine/worker.pl` still falls back because its main program (about 5,300 instructions, 136 local slots, 13 exception handlers) needs between 200 and 300 million ASM frame operations against the default limit of 100 million. Raising the limit to 400 million compiles it in about one second, which is the rejected option. The cost grows faster than linearly with program size: a chain of eight `elsif` branches containing `while` and `for` loops needs about 31 million operations, and four such branches need under 8 million. The chain inside the worker's read loop accounts for almost all of the cost; removing it drops the requirement to about 8 million. Each emitter allocates fresh slots that are never reused, so locals grow with the number of statements. Candidate fix: coalesce slots after emission by liveness, which preserves verifier types because only non-interfering slots share a number. It needs `asm-tree` and `asm-analysis`, which are not in the shadow JAR today, so the dependency and the Maven build change need a maintainer decision. The alternative is a typed slot pool across the roughly 160 `allocateLocalVariable()` call sites.

## Questions to resolve

- What is the preferred long-term policy when `DESTROY` or an inherited destructor appears after untracked objects already exist: conservative activation, or a one-time activation mechanism? How will it cover existing package, lexical, aggregate, and weak owners?
- Which mechanism can reduce generated local slots and ASM frame work while preserving verifier types, exception edges, and Perl cleanup order? Can statement-result ownership be modeled explicitly enough to coordinate lexical teardown with `local` restoration?
- Which remaining call-boundary operations account for the largest release-to-current slowdown after ownership changes, and can a single guarded path support both named and method calls without body-shape specialization?
- Should the expensive previous-release comparison run on every relevant PR or on a scheduled workflow, with a separate lightweight PR check? Keep the existing guard until an explicit decision is made.
- What reference-host load and run duration are acceptable for acceptance measurements, and should inconclusive or unstable pairs trigger an automatic retry rather than an engineering conclusion?
- Does the generated Windows launcher verification failure reproduce on the exact parent and supported Gradle environments, and if so who will own that separate build issue?
