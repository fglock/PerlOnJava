# Performance over Perl benchmark authority

## Goal

Measure the default JVM backend against the maintained system Perl on a single
reference host. The acceptance contract and portfolio are tracked in
[issue #1196](https://github.com/fglock/PerlOnJava/issues/1196). A speed claim
must come from repeatable, correctness-checked samples, not one wall-clock run.

The benchmark process excludes compilation and JVM startup from scored windows.
Each engine stays alive for its warmup and measurement windows. Inputs are
deterministic, operation counts and checksums are emitted for every window, and
the runner retains all raw samples in JSON.

Issue [#1863](https://github.com/fglock/PerlOnJava/issues/1863) adds a separate
acceptance portfolio for measured 1:1 throughput: the original 20,000-call
method loop, the captured-closure loop, and bit-packed Life. Run it with
`--workloads method_anchor closure_anchor life`. The original method and
closure benchmark files are hashed into the report. Each worker loads the
original benchmark definitions in a load-only mode so unrelated diagnostic
branches do not force an acceptance workload through interpreter fallback.
The method receiver resets only between timed windows, outside the scored
duration; each timed batch otherwise keeps the original loop and sink behavior.
A fixed 20,000-call checksum is checked on each worker, and the result checksum
for each measured window is verified against its operation count.

## Workload portfolio

Each group has equal weight in the portfolio score.

| Group | Worker mode | Work unit |
| --- | --- | --- |
| Closure invocation | `closure` | One call to a captured closure |
| Method dispatch and blessed-hash access | `dispatch` | One method call and hash lookup |
| Lexical/global numeric loops | `numeric` | One fixed loop updating lexical and global values |
| String operations | `string` | One deterministic concat, case conversion, reverse, and substring sequence |
| Regex matching | `regex` | One fixed capture match |
| Bit-packed Life | `life` | 50 generations of the 128x100 flat64 glider workload |
| JSON encode/decode | `json` | One canonical JSON encode/decode pair |

The Life worker loads the algorithm from `examples/life_bitpacked.pl` and calls
its benchmark entry point. The normal command-line path remains unchanged.

## Measurement protocol

`dev/bench/performance_over_perl.py` uses persistent Perl and `jperl` workers.
For each workload and fresh-process pair it alternates which engine starts
first, then:

1. Runs ten one-second warmup windows.
2. Checks the last five windows for absolute throughput slope below 2% and
   coefficient of variation below 3%.
3. Continues warmup until stable or 60 windows have run. An unstable run is
   marked inconclusive and is excluded from the score.
4. Records fifteen one-second measurement windows after warmup stabilizes.
5. Compares checksums and retains window duration, process CPU time, operations,
   work units, and throughput.

The default is seven fresh-process pairs. The report calculates paired
PerlOnJava-over-Perl speedups, equal-weight geometric means, and deterministic
bootstrap 95% intervals. It also records the git commit, source/JAR hashes,
engine versions and flags, host details, load average, launch order, stderr
paths, worker commands, requested and observed process priority, reference Perl
source revision, and the full raw windows. A pair whose requested niceness
cannot be verified is retained in the raw report but excluded from summaries.
The observed niceness must be at least the requested value; a higher value
means lower scheduling priority and is acceptable (macOS can report 20 when
asked for 19).
Reports also label a run `diagnostic_only` unless it requested the exact three
#1863 workloads, at least seven pairs, the full warmup and measurement windows,
niceness 19, and a pinned Perl source revision.
Pass `--perl-source-revision` with a release tag for the stable Perl reference
or the exact source commit for optimized blead. Keep the stable-release run and
blead run as separate reports.

Run from the repository root after building the current JAR:

```sh
python3 dev/bench/performance_over_perl.py \
  --output /tmp/performance-over-perl.json
```

For the #1863 acceptance anchors, pin the Perl source used by the executable.
The primary comparison uses an optimized build of blead at an exact commit;
stable Perl 5.42.2 is a separate context report:

```sh
python3 dev/bench/performance_over_perl.py \
  --workloads method_anchor closure_anchor life \
  --perl /path/to/blead/bin/perl5.45.5 \
  --perl-source-revision <blead-commit> \
  --output /tmp/performance-over-perl-anchors.json
```

For a bounded smoke run, select one workload and fewer windows. Such a run is
for validating the runner only and must not be used for performance claims:

```sh
python3 dev/bench/performance_over_perl.py \
  --workloads life --pairs 1 --initial-warmup-windows 5 \
  --max-warmup-windows 5 --measurement-windows 3 \
  --window-seconds 0.1 --output /tmp/performance-over-perl-smoke.json
```

Every worker process is wrapped in `timeout` and runs at niceness 19 by default.
The output file is replaced atomically after each pair so interrupted runs keep
their completed raw samples.

## Analysis and profiler data

The runner establishes throughput and correctness evidence. JFR CPU,
allocation, GC, lock, thread, and code-cache profiles, async-profiler flame
graphs, compilation/inlining logs, and generated code are diagnostic data and
must be collected separately from scored windows so profiler overhead does not
change the comparison. Record commands and raw artifacts with the report.

On macOS, Instruments Processor Trace can report retired instruction totals,
but it requires Developer Tools tracing access to be enabled. The CPU Counters
template reports sampled bottleneck data and is not an instruction count.

## Acceptance

Issue #1863's 1:1 throughput criterion is met only when the method anchor's
paired speedup against optimized blead is at least 1.00x and the lower bound of
its 95% interval is at least 1.00x. Closure and Life must meet that same
criterion before claiming parity for the full #1863 portfolio. Stable Perl
5.42.2 is reported separately and does not substitute for blead. The broader
#1196 contract remains a distinct goal: its seven-group portfolio geometric
mean must be at least 1.05x with a 95% interval entirely above 1.00x, closure
and Life must meet that rule individually, and no scored workload may be below
0.90x. Behavior, JVM/interpreter parity, memory safety, and lifecycle semantics
remain separate correctness gates. See issue #1196 for its diagnostic matrix.

The call anchors do not stand in for general call performance. The default
portfolio also measures named calls with lexical arguments and literal
returns, constant-body closures, getter and argument-taking methods, methods
that return their receiver, and construction and release of a small blessed
hash. A semantically equivalent perturbation of an anchor (a literal replaced
by a lexical holding the same value, an implicit return replacing an explicit
`return`, or one additional unused argument) is representative only when its
per-operation cost is within 1.5 times the anchor. The report compares matching
process pairs with identical checksums; it requires at least seven eligible
pairs and the upper bound of the bootstrapped 95% interval for the cost ratio
to be at most 1.5. Missing measurements leave the verdict undetermined. The
anchor and general-call groups are also reported separately. General-call
workers record the backend of the main program, timing loop, batch and callee
outside each timed window. The anchor and other portfolio workers likewise
report the measured program, loop and callee units. Missing, interpreted,
unknown or inconsistent candidate units make a pair ineligible. Fallback
diagnostics disqualify only a candidate without per-unit probes; otherwise they
are recorded as internal notes. A released reference JAR is measured as
shipped: its diagnostics are recorded, its main program may run on the
interpreter, and any other reported unit must be JVM. Older reference JARs
without the per-unit probe report those units as unavailable and cannot provide
direct per-unit backend verification. An explicit
diagnostic option allows unavailable candidate probes for historical JARs,
but the release guard rejects such reports. The release regression guard compares each general
call workload with the previous release JAR on the same runner and fails when
the lower bound of the paired 95% interval falls below 0.8.

## Progress tracking

### Current status: method and Life remain below the blead criterion

PR #2267 is based on `master` at `9b743d6f9` through merge commit
`cf251cb68`. An acceptance-protocol seven-pair run of `9b0e1b42c` against
optimized blead `83a6c8b26a8823eb966652414864eb07a3d2c6d4` measured method
0.559x (95% interval 0.549–0.569), closure 1.191x (1.102–1.268), and Life
0.913x (0.909–0.917). All seven pairs per workload were eligible. Only closure
met the #1863 per-workload criterion. The candidate JAR SHA-256 was
`6fe6bd709750f798450d6a9cd7f44221a3497654b6a674fd2b6b61cc9ddae668`;
raw windows and metadata are in `/tmp/poj-shared-owner-blead.json` on the
measurement host. Load averages declined from 9.20/80.70/124.30 to
6.22/9.02/38.82 during the run.

A diagnostic candidate replaced the deferred-release completion flag object
with an atomic field updater while preserving the compare-and-set transition.
Five fixed-work method pairs showed 2.30–2.31% less main-thread allocation,
but seven eligible method-throughput pairs measured 0.972x the exact parent
(95% interval 0.956–0.989). The candidate was discarded. Its parent and
candidate JAR SHA-256 values were
`accda7e3f3afb9348dcf572f4922f2f2008832b43a2d29824bee0d827cad16ce` and
`e7f91f15f634fd99ec1b808e861a595575ac085d321b68ef5340e8f3f0c135ed`.
Raw measurements are in `/tmp/poj-pending-flag-parent-full.json` and
`/tmp/poj-pending-flag-allocation-{parent,candidate}[1-5].log` on the
measurement host.

The 50-second JFR profile of Life on `cf251cb68` sampled scalar assignment and
argument-alias owner refresh frequently, along with allocations for integer
and unsigned bitwise results. A diagnostic four-pair Life comparison of a
direct multiplication-assignment experiment against the exact `cf251cb68`
parent measured 0.963x (95% interval 0.904–1.025); host load averages were
13.9–18.0. The experiment was discarded because it did not demonstrate an
improvement. The parent and experimental JAR SHA-256 values were
`55d729a9842ae1c95164389f046a030b5a843afe7aa1b850aa9177db68d5cae8` and
`55ed9a4d7e576828b523eeba114e250fe9cac1001d31f3865a6c5ded9089c2c7`.
Raw diagnostic data is `/tmp/poj-multiply-life-smoke.json` on the measurement
host; it is not acceptance evidence.

A later experiment bypassed the argument-alias owner-refresh monitor for
scalars that are not thread-shared and hold no owner slots. Against its exact
parent (`cf037a56defc5b23bbac8983c5dbcf10172c293122ee390bdf534759be9419d3`),
five eligible Life pairs measured 1.058x (95% interval 1.009-1.093); the
change was retained. A direct-store helper for warned multiplication into
`my`/`state` lexicals, measured against that retained candidate, gave 1.028x
(0.974-1.099, five eligible pairs); the interval includes 1.0, so the helper
was discarded. The retained and compared JAR SHA-256 values were
`e7807c082036d82e6ec84dfdfa135b5abdd83e96fcaa60c2dc21b6f4d685cf4c` and
`467468251c9a11091276d997e92732180eecd8e175bb5a3e450200a367f0c263`. Raw data
is `/tmp/poj-life-fastpath-parent-candidate.json` and
`/tmp/poj-life-multiply-vs-fastpath.json` on the measurement host.

The profile of the method benchmark (async-profiler, CPU, 1 ms) showed the
per-referent owner count kept in `LifecycleRuntimeState.positiveOwnerReferents`
costing a synchronized identity-map update on every retained call edge, in
`PerlRuntime.releaseOwnerSlotReferent` and its retain-side counterpart. Only
tests read that count. It is now maintained only when Java assertions are
enabled, as in the Gradle and Maven test JVMs. Seven eligible pairs against the
exact parent measured method 1.100x (95% interval 1.087-1.115) and Life 0.989x
(0.983-0.994). The Life slowdown was consistent across the seven pairs and has
not been attributed. Parent and candidate JAR SHA-256 values were
`3f03347cf95bcf6505dd2798ba086f58568de13afa95b15142efb35e8312e781` and
`1ebc28b1bce1286069abd82abf620df3efd4782bb3dd766a18648c0cb75875f0`. Raw data is
`/tmp/poj-ownerref-vs-parent.json` on the measurement host.

In the same profile, releasing a method invocant's call edge built a
`PendingRelease` for every call although three of the four release paths
completed it at once. The release now reserves its sequence number, retires the
edge, and builds the object only when the final count is carried to a later
boundary. Seven pairs against the previous candidate gave eligible method
results from six pairs: method 1.062x (95% interval 1.025-1.107) and Life 1.002x
(0.995-1.011, seven pairs). Parent and candidate JAR SHA-256 values were
`1ebc28b1bce1286069abd82abf620df3efd4782bb3dd766a18648c0cb75875f0` and
`77669a95491978d1ca17f40dd43bfa4fc84739aed94a372cf50ffc14e6e964d9`. Raw data is
`/tmp/poj-lazyrelease-vs-ownerref.json` on the measurement host.

An acceptance-protocol seven-pair run of the resulting JAR (SHA-256
`77669a95491978d1ca17f40dd43bfa4fc84739aed94a372cf50ffc14e6e964d9`) against optimized blead
`83a6c8b26a8823eb966652414864eb07a3d2c6d4` measured method 0.646x (95% interval
0.636-0.657), closure 1.330x (1.265-1.396), and Life 0.961x (0.936-0.984), with
a portfolio of 0.939x (0.917-0.958). All seven pairs per workload were eligible.
Method improved from 0.574x; the Life interval overlaps the previous
0.947-1.014 and shows no improvement. Only closure meets the #1863 per-workload
criterion. Raw data is `/tmp/poj-final-blead-7pair.json` on the measurement
host. The remaining method-call profile is led by `pushJvmFrame`, `MortalList`
flush and release work, and `PerlRuntime.currentOrNull`.

Profile of the method benchmark on the head before the last two changes
(async-profiler, CPU, 1 ms; 6,876 samples, 2,806 of them JIT compilation, so
4,070 steady-state samples) attributes inclusive steady-state CPU as follows:
statement-boundary flush (`MortalList.flushAboveMark`) 21.7%, release of the
method-invocant hold about 15%, `pushJvmFrame` 9.2%, and `PerlRuntime.current`
plus `currentOrNull` about 13%. The run is short and mostly warmup, so a long
warmed profile should confirm these shares before work starts.

A candidate that replaced the per-call `JvmFrameSnapshot` allocation with an
array-backed stack of primitives measured method 0.965x (95% interval
0.942-0.983) and Life 1.000x (0.989-1.014) against the exact parent over seven
pairs, and was discarded; the JIT may already remove that short-lived record.
The candidate JAR SHA-256 was `38f6f9f02300baed3877c2a0eb74ca9ddd9546b3673b53144493b1c5e3e9016a`. Raw data is
`/tmp/poj-framestack-vs-lazyrelease.json` on the measurement host.

Two structural follow-ups remain; both change more than constant factors:

- Pass the runtime or execution state down the call path instead of repeating
  ThreadLocal lookups several times per call, as `pushJvmFrame(state, ...)`
  already does for its callers.
- Skip the invocant hold for methods whose `$self` is never stored, captured,
  or returned, using a static escape analysis. This is the largest candidate
  and changes lifetime machinery, so it needs its own design and tests.

A long warmed profile of the final JAR (async-profiler, CPU, 1 ms; 30 repeats of
`dev/bench/benchmark_method.pl`; 115,255 samples, 8.7% JIT compilation)
attributes inclusive steady-state CPU as follows: `MortalList.flushAboveMark`
25.2% (9.0% self), `pushJvmFrame` 8.0% (7.6% self), `PerlRuntime.current` plus
`currentOrNull` 11.5%, and release of the method-invocant lease 8.0%. The
invocant release was about 15% before the two retained changes above, and
`PerlOwnerSlot` release no longer appears in the profile. A third candidate
follows from the flush share: `flushStatementBoundary` runs after every
statement, including statements such as `$i++` that cannot create a mortal.
Emitting the call only after statements that can create one would remove it
from pure arithmetic and comparison statements. It is a code-generation change
with a narrower blast radius than the two items above, and it needs a proof
that no omitted statement can leave pending releases for a later boundary.

The direct integer-addition assignment path now accepts plain integer operands;
the previous blessing check could never pass for those operands. Against its
exact `fc6ea6c07` parent, a seven-pair repeat measured method 1.013x (95%
interval 1.002–1.023) and Life 1.012x (0.972–1.057). The prior seven-pair
run measured method 1.065x (1.016–1.129; six eligible pairs), closure 0.998x
(0.966–1.025), and Life 1.019x (0.967–1.077). The Life effect is inconclusive.
Against optimized blead at `83a6c8b26a8823eb966652414864eb07a3d2c6d4`, an
acceptance-eligible seven-pair run measured method 0.487x (0.479–0.494),
closure 1.196x (1.172–1.217), and Life 0.878x (0.850–0.895). Method and Life
remain below parity. Raw data on the measurement host is in
`/tmp/poj-add-into-parent-full.json`, `/tmp/poj-add-into-parent-repeat.json`,
and `/tmp/poj-add-into-blead.json`.

The integer-assignment candidate skips empty detached-glob ownership refreshes
while retaining both refreshes when an owner exists. Against its exact
`c53a9c917` parent, seven paired runs measured method 1.027x (95% interval
1.005–1.047), closure 1.049x (1.038–1.062), and Life 1.043x (0.977–1.132).
A separate seven-pair Life repeat measured 1.021x (0.985–1.050), so a Life
improvement is not established. Against optimized blead at
`83a6c8b26a8823eb966652414864eb07a3d2c6d4`, an acceptance-eligible seven-pair
run measured method 0.486x (0.475–0.498), closure 1.238x (1.175–1.331), and
Life 0.867x (0.863–0.870). Method and Life remain below the parity criterion.
The raw reports are `/tmp/poj-detached-integer-parent-full.json`,
`/tmp/poj-detached-integer-life-repeat.json`, and
`/tmp/poj-detached-integer-blead.json` on the measurement host.

### Completed in this increment

- Share immutable one-owner per-kind count arrays, copying to the existing
  mutable representation before a second owner is added. Releasing the sole
  owner clears the shared reference; owner identities, count checks, and
  acquisition and release paths remain unchanged. The shared arrays contain
  only integer counts and are bounded by the owner-kind enum. The structural
  test fails on parent `690e11e46` and passes with the candidate; existing
  owner-ledger tests exercise reclassification and release.

  Three alternating fresh-process pairs ran the full Syntax::Kamelon 0.26
  `t/01-Kamelon.t` on the JVM through `dev/bench/PerlAllocationProbe.java`;
  all runs passed all 291 assertions. Main-thread allocated bytes, including
  startup, were:

  | Pair | Parent | Candidate | Reduction |
  | --- | ---: | ---: | ---: |
  | 1 | 65,411,975,304 | 63,273,785,408 | 3.27% |
  | 2 | 65,412,829,448 | 63,218,940,304 | 3.35% |
  | 3 | 65,430,459,904 | 63,207,828,112 | 3.40% |

  Parent/candidate elapsed seconds were 94.30/93.62, 107.30/105.09, and
  105.81/88.81. Host load varied and these pairs do not establish a throughput
  gain. Parent/candidate peak RSS bytes were 2,390,392,832/2,047,131,648,
  2,017,001,472/2,369,323,008, and 2,326,200,320/2,319,728,640; this does
  not establish a peak RSS difference. A Java instrumentation agent measured
  identical shallow sizes on both builds: scalar 344, array 232, hash 168
  bytes. Parent and candidate JAR SHA-256 values were
  `9baa251632833be67ee4ff5fc72bb8fedbfcbbd1e279b187f1c20e87708d9539`
  and `3b79de9a3c367f24cc850141b0d1c4d7d0d9fe38c9c74be0625340dccc3c156e`.
  The host used Apple M4 Max and Temurin 24.0.2 with `-Xss16m`,
  `--enable-native-access=ALL-UNNAMED`, `-XX:-DontCompileHugeMethods`, and
  `--sun-misc-unsafe-memory-access=allow`. Allocation figures exclude other
  threads; live heap was not measured. The candidate passed all 291 assertions
  on the interpreter. Raw local logs are
  `/tmp/poj-shared-owner-{parent,candidate}[1-3].log`.

- Reuse an immutable empty container-owner snapshot when the private owner
  list exists but is empty. The snapshot is read only by every caller; the
  nonempty snapshot and synchronization are unchanged. Three alternating
  fresh-process pairs ran the full Syntax::Kamelon 0.26 `t/01-Kamelon.t` on
  the JVM through `dev/bench/PerlAllocationProbe.java` with identical inputs;
  every process passed all 291 assertions. Main-thread allocated bytes,
  including startup, were:

  | Pair | Parent | Candidate | Reduction |
  | --- | ---: | ---: | ---: |
  | 1 | 66,527,435,056 | 65,426,836,408 | 1.65% |
  | 2 | 66,467,763,264 | 65,428,989,536 | 1.56% |
  | 3 | 66,454,829,184 | 65,416,926,016 | 1.56% |

  Parent/candidate elapsed seconds were 43.09/36.62, 38.44/34.82, and
  40.95/41.78; these runs do not establish a throughput gain. The parent
  source was `6bb2d06cd`; parent and candidate JAR SHA-256 values were
  `7fe7f1c685b44082dc203cccea6f36ea73c1cd5d3b1265c415c109dd64e6dfb4`
  and `1a803484b17ad7f446c158bac60d3478980b345385c848a4959b8628a269662c`.
  The host used Apple M4 Max and Temurin 24.0.2 with `-Xss16m`,
  `--enable-native-access=ALL-UNNAMED`, `-XX:-DontCompileHugeMethods`, and
  `--sun-misc-unsafe-memory-access=allow`. These figures exclude other
  threads, live heap, and peak RSS. The candidate also passed all 291
  assertions on the interpreter. Raw local logs are
  `/tmp/poj-empty-snapshot-{parent,candidate}[1-3].log`.

- Replace the stream used to find the first remaining scalar container owner
  with an ordered scan of the same snapshot. The selection, lock boundaries,
  and owner lifetime operations remain unchanged. Three alternating
  fresh-process pairs ran the full Syntax::Kamelon 0.26 `t/01-Kamelon.t` on
  the JVM through `dev/bench/PerlAllocationProbe.java` with identical inputs;
  every process passed all 291 assertions. Main-thread allocated bytes,
  including startup, were:

  | Pair | Parent | Candidate | Reduction |
  | --- | ---: | ---: | ---: |
  | 1 | 70,163,283,112 | 66,468,181,208 | 5.27% |
  | 2 | 69,941,125,984 | 66,527,799,800 | 4.88% |
  | 3 | 69,979,489,384 | 66,452,056,824 | 5.04% |

  Parent/candidate elapsed seconds were 29.99/29.00, 30.62/30.11, and
  29.52/29.99; these runs do not establish a throughput gain. The parent
  source was `c5f62505d`; parent and candidate JAR SHA-256 values were
  `358043454e6eff511d22428679dac5d6abc821c0afcad568e7d78ce81397e8c6`
  and `ede89446dbd6617b7cbbe8183cce1ea152ce5a3bb971c3cae7508e9344ce34bf`.
  The host used Apple M4 Max and Temurin 24.0.2 with `-Xss16m`,
  `--enable-native-access=ALL-UNNAMED`, `-XX:-DontCompileHugeMethods`, and
  `--sun-misc-unsafe-memory-access=allow`. These figures exclude other
  threads, live heap, and peak RSS. The candidate also passed all 291
  assertions on the interpreter. Raw local logs are
  `/tmp/poj-owner-stream-{parent,candidate}[1-3].log`.

- Index the two- and three-character Unicode full-fold mappings in their
  original order so reverse-fold compilation does not scan all 1,606 mappings
  for every class sequence. The index is immutable and derived from the
  existing generated tables. Focused Perl and direct Joni tests cover table
  membership, ordering, positive and negative matches, and ASCII-strict mode.

  On Apple M4 Max with Temurin 24.0.2, seven alternating fresh-process pairs
  compiled 20,000 instances each of three regex shapes using
  `dev/bench/benchmark_multifold_compile.pl` (`POJ_FOLD_ITERATIONS=20000`).
  Every process reported `matches=60000 expected=60000`. Parent versus
  candidate user CPU seconds (including startup) were 10.45/5.39, 10.57/5.59,
  9.49/5.43, 10.31/5.37, 10.42/5.44, 9.58/5.38, and 9.63/5.38. The paired
  geometric mean parent/candidate CPU-time ratio was 1.853 (bootstrap 95%
  interval 1.799–1.906). Parent and candidate JAR SHA-256 values were
  `55d729a9842ae1c95164389f046a030b5a843afe7aa1b850aa9177db68d5cae8`
  and `8ed0f8fe06d5c94c031fc22c6be00848cf06d960674566f775ea6cf610f653bc`;
  the parent source was `ad34a84a8`. The results include startup and are not
  the #1863 acceptance portfolio.

  Seven alternating pairs of the complete Syntax::Kamelon 0.26
  `t/01-Kamelon.t` passed all 291 assertions on both JARs. Parent/candidate
  elapsed seconds were 121.90/103.02, 124.96/111.96, 116.27/109.19,
  112.82/109.22, 115.06/88.68, 103.55/30.48, and 32.52/31.19; user CPU
  seconds were 106.11/95.81, 107.90/100.98, 100.25/99.25, 102.36/99.00,
  103.79/96.82, 101.31/63.35, and 68.13/64.02. The sharp change during
  pair six makes the aggregate estimate sensitive to host conditions; all
  pairs favored the candidate but these runs do not establish parity with
  Perl. Per-run load was not recorded. The interpreter also passed all 291
  assertions with the candidate. Full local logs are under
  `/tmp/poj-multifold-kamelon-*`.

- Use a compact internal holder for cached method dispatch while retaining the
  same per-call owner slot, count, trace, eval-unwind order, and deferred final
  release. The public runtime-value hold remains available to other call paths.
  Nested and repeated-release tests cover both holder types and final weak
  observer timing. Against parent `9b503affe`, seven eligible pairs measured
  method 1.072x (95% interval 1.047–1.096), closure 0.991x (0.953–1.038), and
  Life 1.006x (0.988–1.027). The seven-pair pinned optimized blead run at
  `83a6c8b26a8823eb966652414864eb07a3d2c6d4` measured method 0.557x
  (0.547–0.569), closure 1.182x (1.155–1.212), and Life 0.896x
  (0.882–0.910). Method and Life remain below parity.

  Five alternating fresh-process pairs ran
  `dev/bench/benchmark_method_allocation.pl` through
  `dev/bench/PerlAllocationProbe.java`. Main-thread allocated bytes, including
  startup, were:

  | Pair | Parent | Candidate | Reduction |
  |---|---:|---:|---:|
  | 1 | 2,044,032,624 | 1,388,096,904 | 32.09% |
  | 2 | 2,044,088,464 | 1,388,077,976 | 32.09% |
  | 3 | 2,044,061,072 | 1,388,081,904 | 32.09% |
  | 4 | 2,044,026,224 | 1,388,098,432 | 32.09% |
  | 5 | 2,044,055,776 | 1,388,078,000 | 32.09% |

  Each process reported `result=400080000`. The parent JAR SHA-256 was
  `bab98c90d44133eba95f7734778f55e7cf9033ff8b408c386c93293b85ece4e5`;
  the candidate JAR SHA-256 was
  `7b6ecf92a5deaa38d84399c40c7e1325cc15a4631b8f3c4869df9f01ddbc7681`.
  Host: Apple M4 Max, Temurin 24.0.2. These figures exclude other threads and
  peak memory. Raw throughput reports are `/tmp/poj-compact-method-parent-full.json`
  and `/tmp/poj-compact-method-blead.json` on the measurement host.

- Skip the recursion-guard allocation when an untracked-owner recheck has no
  relevant indexes or pending referent recheck. Five alternating fixed-work
  interpreter pairs of `benchmark_datetime_recurrence.pl` measured these
  main-thread allocated bytes, including startup:

  | Pair | Parent bytes | Candidate bytes | Reduction |
  |---|---:|---:|---:|
  | 1 | 5,058,899,064 | 4,836,582,248 | 4.40% |
  | 2 | 5,076,747,984 | 4,853,678,200 | 4.39% |
  | 3 | 5,050,597,496 | 4,812,919,688 | 4.71% |
  | 4 | 5,044,589,784 | 4,819,851,088 | 4.46% |
  | 5 | 5,075,567,608 | 4,818,274,032 | 5.07% |

  Every process printed `initial=5` and `final=5`. The parent was `4750a0370`
  with JAR SHA-256
  `e118b8ddbe38448ad0be11cd9c7dc1bbe5b75c3b1112655c3034d369a25c0f61`;
  candidate JAR SHA-256 was
  `b114ee8e44263859adf2670cc37cbacfbe8407cc0ee5b2049d8661956ab1874a`.
  Host: Apple M4 Max, Temurin 24.0.2. These figures exclude other threads
  and peak memory. Two alternating full Holiday-US interpreter pairs passed
  all 224 assertions: parent 255.74 and 257.74 seconds, candidate 231.79 and
  272.05 seconds. The wall-time effect is inconclusive.

  A seven-requested-pair portfolio comparison against the parent JAR had only
  four complete portfolio pairs; the individual intervals were too wide to
  establish a throughput change. The pinned optimized blead comparison had
  four complete portfolio pairs, with six eligible method pairs at 0.486x
  (95% interval 0.431–0.531), five closure pairs at 1.188x (1.127–1.239),
  and six Life pairs at 0.890x (0.833–0.966). These incomplete results do not
  establish portfolio parity. Raw reports are
  `/tmp/poj-recheck-empty-parent-full.json` and
  `/tmp/poj-recheck-empty-blead.json` on the measurement host.

- Allocate per-kind owner-slot counts on first ownership, under the same
  referent lock used for ledger updates. In five alternating fixed-work
  interpreter pairs of `benchmark_datetime_recurrence.pl`, main-thread
  allocations including startup were:

  | Pair | Parent bytes | Candidate bytes | Reduction |
  |---|---:|---:|---:|
  | 1 | 5,659,029,688 | 5,066,881,232 | 10.46% |
  | 2 | 5,663,397,376 | 5,036,926,704 | 11.06% |
  | 3 | 5,687,861,272 | 5,074,669,424 | 10.78% |
  | 4 | 5,684,167,424 | 5,051,270,912 | 11.13% |
  | 5 | 5,698,866,704 | 5,071,431,248 | 11.01% |

  All runs printed `initial=5` and `final=5`. The parent JAR was built at
  `f46329a6c` (SHA-256
  `e772ff788fecf1fbf0b6266b56bf18f44e8b87fbbf6af85a5177a7ddec4002e2`);
  its only difference from the candidate's parent `58f65f24c` was a Markdown
  measurement update. The candidate JAR SHA-256 was
  `1523a35976bac97a418b263573dde45d9fd5c8af23963fe88112a3d950988bc0`.
  Host: Apple M4 Max, Temurin 24.0.2. These figures do not include allocations
  by other threads or peak memory.

  Two sequential alternating pairs of the full Holiday-US interpreter test
  passed all 224 assertions: parent 239.21 and 251.77 seconds, candidate
  207.99 and 297.60 seconds. The wall-time effect is inconclusive. Two
  seven-requested-pair portfolio comparisons against the parent JAR had only
  one and two complete portfolio pairs respectively because warmups failed
  stability checks; neither establishes a throughput change. The pinned blead
  run requested seven pairs but had only five eligible for method and closure
  and seven for Life: method 0.500x (95% interval 0.487–0.524), closure
  1.230x (1.203–1.258), Life 0.895x (0.868–0.921). The incomplete portfolio
  does not establish parity. Raw reports are
  `/tmp/poj-lazy-owner-count-parent-full.json`,
  `/tmp/poj-lazy-owner-count-parent-repeat.json`, and
  `/tmp/poj-lazy-owner-count-blead.json` on the measurement host.

- Skipped empty untracked container-owner synchronization when neither a new
  parent nor an old reverse index exists. On 2026-12-02, five alternating
  fresh-process pairs ran `dev/bench/benchmark_datetime_recurrence.pl` on the
  interpreter using `dev/bench/PerlAllocationProbe.java`, with 100 recurrence
  calls per process. Main-thread allocated bytes, including startup, were:

  | Pair | Parent | Candidate | Reduction |
  |---|---:|---:|---:|
  | 1 | 5,894,955,416 | 5,682,076,288 | 3.61% |
  | 2 | 5,857,573,712 | 5,670,768,512 | 3.19% |
  | 3 | 5,943,610,144 | 5,691,191,480 | 4.25% |
  | 4 | 5,858,400,080 | 5,652,676,576 | 3.51% |
  | 5 | 5,899,821,144 | 5,643,952,496 | 4.34% |

  Every process printed `initial=5` and `final=5` for the locale reference
  count. The parent was `ed17cd30e`, JAR SHA-256
  `8114f813341d75c6712507e25ef96d4f8b5b3f2a3a4c87fa08a1e14439ffac58`;
  the candidate JAR SHA-256 was
  `8a8702634390b24a90f548163edeb2b0739288e4b9296f3464fd50e9466d9d67`.
  The host used Temurin 24.0.2 on Apple M4 Max and was heavily loaded; these
  are allocation measurements, not throughput evidence. A separate fixed-work
  Java probe measured 328 bytes per empty synchronization before the change
  and zero after it. The full holiday test remains to be measured under
  suitable host load.

  A later seven-pair comparison of committed `f46329a6c` (JAR SHA-256
  `e772ff788fecf1fbf0b6266b56bf18f44e8b87fbbf6af85a5177a7ddec4002e2`)
  against the same parent measured method 1.010x (95% interval 0.982–1.040),
  closure 1.052x (0.973–1.137), and Life 1.000x (0.991–1.009; six eligible
  pairs). These intervals do not establish a throughput change. The
  acceptance-eligible comparison against optimized blead
  `83a6c8b26a8823eb966652414864eb07a3d2c6d4` measured method 0.490x
  (0.468–0.515), closure 1.162x (1.106–1.204), and Life 0.873x
  (0.852–0.901), with seven eligible pairs each. Method and Life remain below
  parity. Raw results are `/tmp/poj-owner-empty-parent-full.json` and
  `/tmp/poj-owner-empty-blead.json` on the measurement host.

- Added a deterministic interpreter alias-scan counter test: 1,000 aliases of
  unregistered cells examine zero caller lexical cells with the guard in place;
  removing the guard makes the same test examine 200,000 cells.
- Added a persistent worker protocol for seven deterministic workload groups.
- Added warmup stabilization, balanced randomized process-pair order, checksum checks,
  paired ratios, confidence intervals, metadata, and atomic JSON output.
- Added a load-only Life entry point that reuses the existing flat64 algorithm.
- Added the #1863 method and captured-closure acceptance anchors by reusing the
  original benchmark definitions in load-only mode, and added unit coverage for anchor
  checksums, warmup stability, protocol eligibility, priority verification,
  and paired statistics.
- Found that the earlier worker put all workloads in one closure and triggered
  method-size fallback to the bytecode interpreter. The corrected worker
  matches the Perl checksums under system Perl and both PerlOnJava backends.
  Initial short-window ratios are not retained as performance evidence because
  they can stop before later JVM optimization.
- A JFR profile of the corrected method anchor samples
  `RuntimeCode.applyCachedMethod`, `ExecutionRuntimeState.callDepth`, generated
  code invocation, and scalar result coercion among dominant runtime costs.
  This points to per-call boundary work for the next optimization; it does not
  quantify inclusive costs or allocation per operation.
- Earlier full-window runs were excluded when they did not reach the declared
  stability limits. The current exact-origin run completed seven stable pairs
  per workload, but macOS denied `setpriority`, so the harness marked every pair
  ineligible rather than treating the requested nice level as verified.
- Captured the directional `origin/master` baseline at
  `eaf1bfdb697c81999cf8bcc65b75e611fd6ead3b`, using JAR SHA-256
  `e38b5feeda9aaa0fe26b829631f9f900618eda52cade59f757cf9a7d5e2a5bad`, against
  optimized blead `83a6c8b26a8823eb966652414864eb07a3d2c6d4`. Recomputing paired
  ratios from the stable, checksum-matched windows while excluding only the
  unavailable priority check gives method 0.672x (95% bootstrap interval
  0.646–0.702), closure 1.309x (1.263–1.363), Life 1.051x (0.989–1.098), and
  portfolio 0.974x (0.957–0.996). These are diagnostic comparisons, not
  acceptance results; shared-host load rose during the run and priority could
  not be verified. Raw windows are retained in
  `dev/bench/reports/issue-1863-origin-master-eaf1bfdb-blead-83a6c8b.json`.
- The experimental method-fast-path candidate JAR (SHA-256
  `515d3056fee9835ed192199faeadf8881663b58a3d65f6696c43cbb4a22e4734`) measured
  0.644x on the method anchor (0.641–0.647) against blead. A same-run
  candidate-versus-origin artifact comparison measured 0.986x (0.965–1.005),
  showing no demonstrated improvement from the new method fast path. These runs
  have the same priority-verification limitation. Raw windows are retained in
  `dev/bench/reports/issue-1863-candidate-fastpath-blead-83a6c8b.json` and
  `dev/bench/reports/issue-1863-candidate-fastpath-vs-origin-method.json`.
- A 30-second profile of that experimental JAR produced 8,256 method batches
  (165,120,000 calls) with the expected checksum. Its sampled stacks still
  included `RuntimeCode.applyCachedMethod`; no experimental fast-path body frame
  appeared. That first fast-path attempt was removed because it showed no
  measurable gain. This profile does not distinguish whether the guard was not reached or
  whether its cost offset any saved work. The JFR is retained at
  `dev/bench/reports/issue-1863-method-fastpath.jfr` for follow-up diagnosis.
- Reworked the method fast path so compiler-proven hash keys propagate from the
  lazily compiled backend object to the stable named-sub placeholder. A scalar
  diagnostic call confirms that the guarded path activates. The candidate JAR
  (`4aaed76f272844d53dc6db293ccc8278d8bedee849a3eb54ae8b4ada8248784b`) measured
  0.683x against blead over three short stable pairs, versus the exact origin
  artifact at 1.007x in a same-run three-pair comparison. Since the baseline
  was 0.672x and all these runs could not verify requested process priority,
  this is only a small directional improvement, not accepted performance
  evidence. Raw samples are retained in
  `dev/bench/reports/issue-1863-candidate-registered-fastpath-blead-method.json`
  and `dev/bench/reports/issue-1863-candidate-registered-fastpath-method.json`.
  The full `nice -n 19 make` gate passed after the handoff and diagnostic-code
  cleanup.
- A 30-second JFR run of the corrected candidate completed 8,625 method
  batches (172,500,000 calls) with the expected checksum. Execution samples
  include the active `applyStableHashMutationMethodBody` path and no
  `applyCachedMethod` frames, confirming that the boundary fast path is used.
  Remaining samples include `MathOperators.addAssignIntegerInPlace`,
  `RuntimeScalar.setArithmeticIntegerResult`, `RuntimeCode.invokeCachedMethodHit`,
  and `RuntimeCode.prepareStableHashMutationMethodArguments`; these point to
  integer update/boxing and per-call method/argument guards as the next
  investigation targets. The JFR is retained at
  `dev/bench/reports/issue-1863-method-fastpath-active.jfr`.
- Cached the validated receiver's hash-dereference overload decision per runtime,
  invalidating it alongside inline method caches and bless-ID state. This
  removes repeated `NameNormalizer.getEffectiveBlessId` work from the guarded
  method path. The following full method-only comparison used seven requested
  pairs and 15 one-second windows; six checksum-matched pairs were complete.
  Recomputing those pairs while excluding only the unavailable priority check
  gives 1.047x over the exact origin JAR (95% interval 0.992–1.088). This was a
  useful check on the guard but its interval still includes parity.
- Recycled the small `RuntimeArray` and inline argument storage only after a
  compiler-proven stable-hash method completed, whose argument array cannot
  escape. A regression checks that a later ordinary method can return an
  escaped `@_` array without subsequent calls changing it. The next full
  method-only comparison had six complete stable pairs; recomputation gives
  1.113x over exact origin (1.032–1.215) and 0.720x blead (0.677–0.762).
  Requested priority remained unverifiable, the host load was high, and one
  candidate/oracle pair did not stabilize, so these are directional results,
  not acceptance evidence. The candidate was JAR SHA-256
  `1aaba79da113588d0bdd907d0a4603ca8e30529fca64ea711e078aeccd060a89`.
  Raw reports are retained in
  `dev/bench/reports/issue-1863-candidate-pooled-method-args-vs-origin-full-method.json`
  and `dev/bench/reports/issue-1863-candidate-pooled-method-args-vs-blead-full-method.json`.
- A 30-second JFR run of the pooled-argument candidate completed 7,347 batches
  (146,940,000 method calls) with the expected checksum. Its allocation samples
  had no `RuntimeArray` or `InlineMethodArgumentList` events, unlike the prior
  profile, which sampled both types repeatedly. The profile is retained at
  `dev/bench/reports/issue-1863-method-pooled-args-active.jfr`.
- Ran all three #1863 workloads with seven randomized pairs and 15 one-second
  measurement windows. Every pair was stable and checksum-matched, but macOS
  again could not verify the requested priority. Recomputing the paired
  results while excluding only that priority check gives method 0.745x blead
  (95% interval 0.721–0.776), closure 1.545x (1.498–1.603), Life 1.071x
  (1.007–1.149), and portfolio 1.072x (1.048–1.101). This is directional
  evidence only; method performance remains about 25% below blead and prevents
  a 1:1 result. Raw windows are in
  `dev/bench/reports/issue-1863-current-candidate-pooled-full-portfolio-blead.json`.
- The method JFR also sampled repeated checks of call-local hash cells in the
  guarded generated body. The candidate now reads a cell directly after the
  call boundary has validated and cached it; ordinary calls retain the checked
  lookup. `nice -n 19 make` passed. Seven stable, checksum-matched method pairs
  measured 1.137x the exact origin JAR (95% interval 1.064–1.191), but only
  0.743x blead (0.712–0.773). The JAR SHA-256 is
  `4bf3bbd3432211d853319466924699b2fc12188d804d7bef77804f47e6a58e16`. The
  requested priority remained unverifiable and host load was high, so these
  results are diagnostic. They do not close the method gap. Raw reports are
  `dev/bench/reports/issue-1863-candidate-active-verified-cells-method.json`
  and `dev/bench/reports/issue-1863-candidate-active-verified-cells-blead-method.json`.
- The generated method entry guard was still repeating the generic argument
  and field checks after the call boundary had established the same proof. It
  now checks that the active proof matches the exact indices and keys, then
  loads the cached cells directly. `nice -n 19 make` passed. A seven-pair
  method-only run measured 1.225x the exact origin JAR (95% interval
  1.180–1.286) and 0.790x blead (0.771–0.814). The full 21-pair portfolio on
  this JAR measured method 0.773x blead (0.759–0.786), closure 1.638x
  (1.609–1.671), Life 1.154x (1.059–1.334), and portfolio 1.134x
  (1.095–1.200). All pairs were stable and checksum-matched, but priority was
  unverifiable and shared-host load rose substantially. Treat these as
  diagnostic only; method performance remains about 23% below blead. The JAR
  SHA-256 is `af0dd535614a9afa91da9aa36ccfa81c3e351ed1a03941d431dc92d74b111131`.
  Raw reports are `dev/bench/reports/issue-1863-candidate-active-entry-guard-origin-method.json`,
  `dev/bench/reports/issue-1863-candidate-active-entry-guard-blead-method.json`,
  and `dev/bench/reports/issue-1863-candidate-active-entry-guard-full-portfolio-blead.json`.
  The post-change profile is `dev/bench/reports/issue-1863-method-active-entry-guard.jfr`;
  its execution samples no longer show `canBorrowReadOnlyArguments` or the
  repeated verified-cell getter.
- The remaining method profile sampled full-root-snapshot reachability checks
  when adding the blessed invocant to, and clearing, the temporary two-slot
  argument array. For compiler-proven stable methods, that array now suppresses
  root-mutation tracking during the guarded non-escaping call; a failed runtime
  guard resumes tracking before the generic fallback, and exceptional exits
  also restore it. `nice -n 19 make` passed. The new JFR contains no
  `MortalList.invalidateFullRootSnapshotIfReachable` samples from this path.
  Seven stable, checksum-matched method pairs measured 1.376x the exact origin
  JAR (95% interval 1.273–1.493) and 0.866x blead (0.847–0.887). In a separate
  full portfolio run, method measured 0.845x blead (0.829–0.862), closure
  1.598x (1.509–1.693), Life 1.073x (1.055–1.089), and portfolio 1.132x
  (1.105–1.160). All 28 pairs were stable and checksum-matched; priority was
  unverifiable, with high host load during the origin comparison. These remain
  diagnostic, and method is about 15% below blead. Candidate JAR SHA-256:
  `3a98fe0aa492f7a5fda7b1ab8d31e8c21e868959448278952e51208f2ac2d0ec`. Reports:
  `dev/bench/reports/issue-1863-candidate-arg-root-track-origin-method.json`,
  `dev/bench/reports/issue-1863-candidate-arg-root-track-full-portfolio-blead.json`,
  and `dev/bench/reports/issue-1863-method-args-root-tracking.jfr`.
- Consolidated stable-method argument preparation so it performs the existing
  receiver, overload, hash-cell, and integer checks directly with the current
  runtime, then skipped no-op `@ISA` validation calls for inline argument-list
  mutations. `nice -n 19 make` passed. The post-change profile has no
  `RuntimeArray.validateIsaMutation` leaf samples. This JAR
  (`f46459af66fa1400314cff03f46790f0e07900ece0315dc044bbddd0fe2c8bc7`) measured
  0.881x blead (95% interval 0.872–0.890) in a standalone method run and 1.343x
  the exact origin JAR (1.275–1.417) in a separate seven-pair comparison. A
  full portfolio run measured method 0.866x (0.836–0.891), closure 1.464x
  (1.311–1.561), Life 1.103x (1.005–1.187), and portfolio 1.133x
  (1.085–1.171). One closure pair was unstable, leaving six complete portfolio
  pairs; host load rose sharply during the run. Priority was unverifiable, so
  these are diagnostics only. Raw files are
  `dev/bench/reports/issue-1863-candidate-inline-isa-check-origin-method.json`,
  `dev/bench/reports/issue-1863-candidate-inline-isa-check-full-portfolio-blead.json`,
  and `dev/bench/reports/issue-1863-method-inline-isa-check.jfr`.
- For compiler-proven non-escaping stable methods, recycled inline argument
  arrays now clear their two slots directly when root tracking was suppressed;
  all other arrays retain the ordinary mutation-aware clear path, and package
  roots cannot enter this optimization. The regression now performs repeated
  calls with changing values to exercise argument-array reuse. The 24 checks
  pass on system Perl, JVM, and interpreter, and the exact committed source
  passed `nice -n 19 make`. Candidate JAR SHA-256 is
  `2b527ef3cb3eff880c196f61941aba8091da60e3f6adcdddb7903aa45251649e`.
  Seven stable, checksum-matched method pairs measured 0.9028x blead (95%
  interval 0.8892–0.9180), while a paired comparison to the exact origin JAR
  measured 1.3491x (1.3249–1.3753). The full portfolio measured method 0.9028x
  (0.8892–0.9180), closure 1.5522x (1.5354–1.5725), Life 1.0642x
  (1.0462–1.0802), and portfolio 1.1425x (1.1322–1.1531), with seven complete
  pairs per workload. These runs omitted requested priority because macOS
  reports a different niceness value for a `nice -n 19` child; the full
  portfolio therefore remains diagnostic rather than acceptance evidence.
  The method anchor remains about 9.7% below blead. Raw reports are
  `dev/bench/reports/issue-1863-cc2d6155-blead-full-portfolio.json` and
  `dev/bench/reports/issue-1863-cc2d6155-vs-origin-method.json`.
- The closure JFR profile found that the guarded captured-integer addition path
  performs repeated name lookups in `closedOverVariables`; `HashMap.getNode`,
  `LinkedHashMap.get`, and `RuntimeCode.tryDirectLeafIntegerAddition` were
  among its most frequent samples. A candidate caches the captured scalar cell
  array against the map identity and revision, invalidating it whenever capture
  bindings change. The new Perl-level regression covers in-place mutation and
  `PadWalker::set_closed_over` rebinding.
- The exact parent (`eaf1bfdb697c81999cf8bcc65b75e611fd6ead3b`) and candidate
  JARs were built successfully. Their SHA-256 hashes are respectively
  `e38b5feeda9aaa0fe26b829631f9f900618eda52cade59f757cf9a7d5e2a5bad` and
  `f3fe24e7f05ca4ac3147e0e244c0701cfa3198cc6bf8068d8c1c6be4e48dd13a`.
  Separate 20-second closure-anchor JFR recordings sampled 288,640,000 parent
  units and 323,760,000 candidate units (12.17% more in these sequential,
  profiler-instrumented runs). The candidate JFR used the pre-commit JAR hash
  `5bc349231238e4bcbbbd2b097f441d68a2b080c783ef3f0ad6e8f97e1f572e71`; it
  contains the same runtime source but a different injected Git build identity.
  Parent samples included 484 `HashMap.getNode` and 626 `LinkedHashMap.get`
  frame appearances; the candidate had none. JFR allocation samples included
  154 `RuntimeScalar[]` events for the parent and none for the candidate. These
  profiles support the cache's mechanism but are diagnostic only and do not
  establish a throughput ratio.
- The new cache regression passed system Perl, the JVM backend, and the
  interpreter; the full `nice -n 19 make` gate passed on the candidate. A full
  one-second-window comparison remains unscored because shared-host load
  prevented warmup stabilization. No 1:1 throughput acceptance result exists.
- The runner now randomizes launch order from a recorded seed while balancing
  which engine starts first. It can also run candidate and reference PerlOnJava
  JARs in the same paired protocol, recording both paths and hashes. Artifact
  comparisons remain attribution evidence and are explicitly ineligible for a
  Perl parity claim.
- Added a hosted issue #1863 workflow that builds the candidate, exact PR parent,
  exact `origin/master` base, optimized blead, and stable Perl 5.42.2; it runs
  seven paired measurements for the fixed portfolio with verified nice 19 and
  retains raw reports as a 90-day artifact. The clean candidate
  `85487069bf773710f2a385632b7bb5e3e342f4ad` passed `nice -n 19 make` and the
  hosted run. It measured method 0.684x blead (95% interval 0.669–0.697),
  closure 1.272x (1.245–1.313), Life 0.828x (0.812–0.852), and portfolio
  0.896x (0.881–0.913). Against exact `origin/master`, method was 1.393x
  (1.371–1.413) and portfolio 1.181x (1.154–1.207). The method remains about
  31.6% below blead, so parity is not met.
- The fresh-scalar result fast path measured 0.996x the exact preceding
  candidate on the method anchor (95% interval 0.965–1.036), with no
  demonstrated gain; it was removed. The clean-candidate rerun measured 0.993x
  against that experiment (0.977–1.010), consistent with no attributable
  change. The first completed hosted report is in GitHub Actions run
  `39955805968`; the cleaned report is in run `39973954089`.
- Reused the existing `ThreadLocalMap.Entry` for stable-method argument-array
  recycling by leaving its value null while the array is borrowed. The JFR
  allocation samples had attributed repeated `ThreadLocalMap.Entry` allocation
  to `RuntimeArray.recycleMethodCallArguments`. The full `nice -n 19 make` gate
  passed. In the seven-pair hosted comparison against the exact preceding
  candidate, method measured 1.094x (95% interval 1.020–1.223) and portfolio
  1.044x (1.001–1.098), supporting retention. Against pinned blead, method is
  0.719x (0.707–0.731), closure 1.315x (1.273–1.365), Life 0.812x
  (0.806–0.818), and portfolio 0.915x (0.904–0.929). The method anchor
  remains about 28% below parity. Raw results are in Actions run
  `39993853491`; the reported JAR SHA-256 is
  `188ff8d1992966f49990c85cca739cf3a53fadbc1b1e70729165981232a5a284`.
- Updated PR #1870 through commit `a5f95a42d`, adding a guarded integer hash-cell
  update, avoiding redundant stable-method argument cleanup, and covering
  writable large integer results. The full `make` gate passed on the source
  represented by the PR head; `direct_plain_hash_integer_method.t` also passed
  on system Perl, and `make check-links` passed. These changes are a focused
  method-anchor experiment and do not cover the ordinary call shapes required
  by issue #1863.
- Archived a seven-pair local method-anchor attempt for source commit
  `71b5a6fa2` in
  `dev/bench/reports/issue-1863-int-constructor-blead-83a6c8b.json`, with its
  worker logs. Six pairs have both engines' 15 measurement windows; pair 5 has
  no Perl measurements. The six complete pairs' diagnostic geometric mean is
  0.989x, but niceness was not verified and host load rose from
  `4.96/8.00/12.12` to `24.64/18.88/15.37`. The runner correctly excludes all
  pairs; this is not a parity result and does not measure the later
  argument-cleanup commit.
- The above diagnostic used `--nice 0`; sandboxed process inspection returned
  no observed priority. A separate check with extended access confirmed that
  `nice -n 19` can be observed as priority 19. The next method acceptance run
  must run under that access so the harness can verify the worker process.
  This run is retained only as an ineligible diagnostic; the later verified
  method attempt is recorded below.
- A subsequent extended-access method-anchor run used the exact current JAR
  SHA-256 `baaf94e293dedb0f4683956144fe0da0a0a3a17048930f505736982c7e6356f0`
  and pinned blead `83a6c8b26a8823eb966652414864eb07a3d2c6d4`. All seven pairs
  completed 15 stable windows with matching checksums and observed nice 19.
  The method ratio was 0.981x (95% pair-bootstrap interval 0.955–1.014); its
  lower bound misses 1.00x. Load rose from `9.06/11.12/14.67` to
  `21.31/19.53/17.73`, and the report is method-only rather than full-portfolio
  acceptance. Raw windows and worker logs are in
  `dev/bench/reports/issue-1863-a5-method-blead-83a6c8b.json` and its `-logs`
  directory.
- Ported the revisioned stable-hash field-cell cache and its mutation/view
  invalidation onto the current PR source, then added the compact method
  invocant prepend and execution-state argument-array pool. Pool checkout now
  reuses the array after recycle has cleared it, avoiding a second reset. The
  benchmark runner now accepts observed niceness at or above the requested
  value, which records macOS's observed nice 20 for a requested 19 as lower
  scheduling priority. Java and runner regression tests were added. The full
  `nice -n 19 timeout 3600 make` gate passed in 8m17.
- The exact PR candidate JAR SHA-256
  `24e93fd8e555725c7291ac306d86fe10c155604e5f85d9a8e8ac859c6023e490` passed
  the 14-pair pinned blead portfolio: method 1.059x (95% interval
  1.040–1.088; 14 eligible pairs), Closure 1.547x (1.524–1.564; 14 pairs),
  and Life 1.100x (1.058–1.167; 14 pairs). All 42 engine runs had verified
  priority and checksums; portfolio geometric mean was 1.217x
  (1.197–1.243). Load averages changed from 6.25/8.10/11.75 to
  7.18/7.87/7.64. Report and raw worker logs are
  `dev/bench/reports/issue-1863-pr-port-full-14pair-blead.json` and its
  `-logs` directory.

### Re-measurement on perf/runtime-hangs-cluster (PR #2267, 2026-12-02)

Pinned optimized blead 5.45.5 (`83a6c8b26a8823eb966652414864eb07a3d2c6d4`, built per
[perl-reference-builds.md](../bench/perl-reference-builds.md)), candidate JAR from
`312fa7820`, seven pairs, acceptance-protocol eligible, host load about 9:

| Workload | jperl / blead | 95% interval |
|---|---:|---|
| closure_anchor | 1.146 | 1.119-1.175 |
| life | 0.838 | 0.831-0.845 |
| method_anchor | 0.482 | 0.470-0.493 |

The method anchor was 1.059x when PR #1870 merged. Against the exact `b95425df2`
master JAR the same candidate measures 1.91x on the method anchor, so master was
about 0.25x blead and the branch recovers about half of the regression.

Call-path profile (async-profiler, main thread, self time) for 10M calls of
`f($i)`, `$c->($i)` and `$o->m($i)`: the dominant entries in all three are
ownership bookkeeping, not dispatch. `MyVarCleanupStack.unregister` (8-13%),
`RuntimeBase.identityToken` and `IdentityTokenMap.findNode` (7-13% together),
first-use `pthread_jit_write_protect_np` (5-7%), `ArrayList.<init>` (4-5%) and
`RuntimeScalar.refreshArgumentAliasOwnerSlots` (3-5%). For the method call,
`acquireMethodInvocantHold` plus its release is about 35% inclusive. Every
blessed object is refcount-tracked (`ReferenceOperators.bless`), so the hold is
taken for every method call; removing it changes DESTROY timing and needs a
lifetime-semantics decision. A scan-avoiding early exit in
`MyVarCleanupStack.unregister` produced no measurable change and was not kept.

Memory, `-Xmx512m -Xms512m -XX:+UseG1GC`, master `b95425df2` versus the
candidate: the method workload (6M calls) needed 170 instead of 247 collections
and 318 instead of 619 ms of pause with equal peak RSS (502 and 499 MB); the
closure workload 111 instead of 142 collections; the reference-building workload
169 instead of 272 collections and 501 instead of 1200 ms of pause. The method
workload's largest post-collection heap was 43 MB instead of 33 MB.

Argument-array retention: 500,000 and 2,000,000 calls passing fresh arrays, strings and
hashes under `-Xmx256m` kept the post-collection heap at 13-14 MB. The
`argument_array_pool_retention.t` unit test checks release through weak
references for plain, shifting, nested, `&sub`, and eval-wrapped calls, and that a
kept `@_` or `\$_[0]` alias is not overwritten by later calls. Two differences from
Perl remain on master and the branch and are not covered by the test: a value
reachable only through a lexical that a callee kept via `\@_`, or only through a
temporary that a kept `@_` holds, is freed instead of retained.

### Next steps

1. Re-profile the merged PR source and measure candidates against its exact
   parent, then against pinned optimized blead and stable Perl when host load
   permits the full protocol.
2. Reduce Life and ordinary-call overhead while preserving Perl lifetime,
   aliasing, warnings, and destruction timing; retain the method invocant
   owner through its existing release boundary.
3. Reassess Holiday-US and Syntax::Kamelon against their issue reproductions on
   both backends. The existing bounded-work tests cover unregistered alias
   scans and returned-closure identity matching and traversal; they do not
   establish the remaining end-to-end throughput targets.
4. Quantify allocation, live heap, GC, and peak RSS on the final candidate and
   publish the raw acceptance reports as durable review artifacts.

### Open questions

- Can the reference host enable Processor Trace for the profiling account?
- Which non-macOS counter tool should the runner support for retired
  instructions when Instruments is unavailable?
