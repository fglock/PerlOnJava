# Benchmarks

Performance benchmark scripts for PerlOnJava.

## DateTime recurrence allocation probe

`benchmark_datetime_recurrence.pl` runs 100 fixed recurrence lookups and reports
the locale reference count before and after. It requires `DateTime` and
`DateTime::Event::Recurrence` on `PERL5LIB`. `PerlAllocationProbe.java` reports
the Java main thread's allocated bytes for the complete invocation, including
startup; it does not measure other threads or peak memory. For example, after
building the development JAR and setting `PERL5LIB` to the dependencies:

```sh
mkdir -p /tmp/perlonjava-allocation-probe
javac -cp target/perlonjava-5.44.2.jar -d /tmp/perlonjava-allocation-probe dev/bench/PerlAllocationProbe.java
nice -n 19 timeout 600 java -Xss16m --enable-native-access=ALL-UNNAMED -XX:-DontCompileHugeMethods -cp /tmp/perlonjava-allocation-probe:target/perlonjava-5.44.2.jar PerlAllocationProbe --interpreter dev/bench/benchmark_datetime_recurrence.pl
```

For comparisons, pin the JARs, alternate process order, and retain each run's
allocation and reference-count output. This probe does not replace the paired
throughput protocol below. Programs that terminate the JVM with `exit` cannot
return an allocation result to the wrapper.

`benchmark_method_allocation.pl` uses the same allocation wrapper for 100
fixed batches of the method anchor. Run it from the repository root and retain
the printed `result` alongside the allocation count.

## Purpose

These scripts measure the runtime performance of specific Perl operations
under PerlOnJava (and optionally system Perl for comparison). Use them to:

- Establish a baseline before making performance-sensitive changes
- Verify that an optimization actually improves throughput
- Detect regressions after refactoring

## Contents

| Script | What it measures |
|--------|-----------------|
| `benchmark_closure.pl` | Closure creation and invocation |
| `benchmark_eval_string.pl` | `eval STRING` compilation overhead |
| `benchmark_global.pl` | Package (global) variable access |
| `benchmark_lexical.pl` | Lexical variable access |
| `benchmark_memory.pl` | Memory usage for common data structures |
| `benchmark_memory_delta.pl` | Memory growth / leak detection |
| `benchmark_method.pl` | Method dispatch (class, inheritance) |
| `benchmark_regex.pl` | Regex compilation and matching |
| `benchmark_refcount_store.pl` | Tracked reference stores after `weaken()` activates lifecycle bookkeeping |
| `benchmark_string.pl` | String operations (concat, substr, etc.) |
| `benchmark_threads.pl` | Ithread snapshot, creation, scheduling, and join overhead |
| `benchmark_three_engine_*.pl` | The three-engine worker loops timed with `Benchmark::timethis` |
| `performance_over_perl.py` | Paired, warmup-aware Perl versus PerlOnJava workload measurements |
| `three_engine/compare.py` | Paired PerlOnJava, Perl, JRuby, and Groovy microbenchmarks |
| `three_engine/worker.pl`, `three_engine/worker.rb`, `three_engine/worker.groovy` | Matching workload workers for the comparison |
| `tests/test_performance_over_perl.py` | Unit tests for stability, checksums, eligibility, and paired statistics |

## Running

```bash
# Single benchmark
./jperl dev/bench/benchmark_closure.pl

# Compare with system Perl
perl  dev/bench/benchmark_closure.pl
./jperl dev/bench/benchmark_closure.pl
```

## Compare PerlOnJava, Perl, JRuby, and Groovy

The comparison measures numeric accumulation, captured-closure
calls, method dispatch, string operations, regex matching, and eval-string
compilation. Each eval operation compiles a distinct source string. Each worker
checks a workload-specific checksum. Fresh processes run each
workload; engine order is randomized, and the engines run sequentially so they
do not compete with one another for CPU. PerlOnJava, JRuby, and Groovy use the
same explicit JDK.

```sh
python3 dev/bench/three_engine/compare.py \
  --java-home "$(/usr/libexec/java_home -v 24)" \
  --output /tmp/three-engine-comparison.json
```

The runner requires `groovy` on `PATH` or a path passed with `--groovy`. Use a
Groovy version supported by the selected JDK.
PerlOnJava's eval-string workload uses its interpreter backend by design. The
runner retains those samples when the main benchmark program is on the JVM.
Pass `--workloads eval-string` to rerun only that workload.

The default run uses seven fresh-process groups, five one-second warmup
windows, and seven one-second measurement windows per engine. The JSON output
contains raw samples and must stay outside the repository. The published
summary and methodology are in
[`three_engine_comparison.md`](three_engine_comparison.md).
Each PerlOnJava window records the backend of its main program and, for the
closure and method workloads, the called subroutine. A run with a non-JVM,
missing, or inconsistent measured-unit backend is excluded from comparisons.

The `benchmark_three_engine_<workload>.pl` scripts run the same hot loops as
`three_engine/worker.pl` under `Benchmark::timethis`, so results from the two
harnesses can be compared on identical code. One `timethis` iteration is one
1000-operation batch. Each script verifies the batch checksum and prints
operations per CPU second and per wall second. `BENCH_CPU_SECONDS` sets the
minimum CPU time (default 5). The scripts have no separate warmup phase, and
the numeric workload resets its counter for each batch instead of each window.

```sh
perl  dev/bench/benchmark_three_engine_method.pl
timeout 120 ./jperl dev/bench/benchmark_three_engine_method.pl
```
For the eval-string workload, the runner enables a runtime observation before
timing and reads the backends actually executed after each window. An eval
running through the interpreter makes the PerlOnJava result ineligible; string
eval uses the interpreter by default.

For the #1863 acceptance anchors, compare the original method-call loop, the
original captured-closure loop, and bit-packed Life. Pin the standard Perl
source revision (a Perl release tag or a blead commit) in the report:

The method and closure workers load their original benchmark definitions in
load-only mode. The method receiver resets between measurement windows, outside
the timed window; the inner loop and sink behavior match the original source.
Each worker verifies a fixed 20,000-call checksum and the measured-window
method result against its operation count.

```bash
python3 dev/bench/performance_over_perl.py \
  --workloads method_anchor closure_anchor life \
  --perl /path/to/blead-prefix/bin/perl5.45.5 \
  --perl-source-revision <blead-commit> \
  --output /tmp/performance-over-perl.json
```

For the primary method acceptance comparison, set `--perl` to the separately
built optimized blead executable and `--perl-source-revision` to its exact
commit. Run the stable Perl release separately and report it as a second
reference. The runner records the complete Perl `-V` configuration, executable,
source revision, JVM flags, JAR hash, workload source hashes, commands, process
priority, warmup windows, measurements, checksums, and paired confidence
intervals. Launch order is randomized with a recorded seed and balanced across
both engines for each workload. A requested priority that cannot be verified
makes the pair ineligible for its summary.
Each PerlOnJava window reports the backend of the main program and the hot
worker, loop, and callee units applicable to its workload. Missing, interpreted,
unknown, or inconsistent candidate units make the pair ineligible. Fallback
diagnostics on stderr are recorded as `internal_fallback_notes` and do not
disqualify a run whose per-unit probes are available, because they may name a
unit outside the timed code. A released reference JAR is measured as shipped:
its fallback diagnostics are recorded but not disqualifying, its main program
may report the interpreter, and its other reported units must be JVM. To compare two historical JARs that both predate the probes, use
`--allow-unavailable-candidate-backends`; that result is diagnostic only and
cannot pass the release regression guard.

The exact `origin/master` directional baseline, initial inactive fast-path
experiment, corrected fast-path comparisons, and pooled-argument measurements
are retained under `reports/` (generated, not tracked).
The macOS runs are diagnostic because this host denied the requested process
priority; see `dev/design/performance-over-perl.md` for the measured values and
limitations.

To attribute a change to exact PerlOnJava artifacts, pin both JARs. The
candidate and reference JARs run in balanced randomized order in each
independent pair, and both artifact paths and hashes are recorded. This is
diagnostic attribution evidence, not Perl parity evidence:

```bash
python3 dev/bench/performance_over_perl.py \
  --workloads method_anchor closure_anchor life \
  --jperl-jar target/perlonjava-5.44.2.jar \
  --reference-jperl-jar /path/to/parent/perlonjava-5.44.2.jar \
  --output /tmp/performance-over-perl-parent-candidate.json
```

The six other diagnostic groups from #1196 remain available alongside the
method and closure anchors; Life is shared by both sets. The default run covers
all nine unique groups with seven balanced randomized fresh-process pairs, stabilized
warmup, and raw JSON samples. Use smaller window and pair counts only to
smoke-check the runner; smoke runs are not performance evidence.

## Performance investigation workflow

Use this sequence when a benchmark points to a runtime bottleneck:

1. **Set the comparison first.** Keep the optimization question, workload, and
   acceptance rule explicit. Record a source/JAR-matched baseline against the
   exact parent for attribution, and compare the candidate against pinned
   optimized blead for Perl parity. A comparison against `origin/master` shows
   branch progress; it does not establish Perl parity.
2. **Check that the workload does the same work.** Use identical inputs and
   operation counts, verify checksums, and keep startup, compilation, and JVM
   warmup outside the scored window. Use the persistent paired runner for
   claims; retain the full report, attempted pairs, exclusions, environment,
   and worker logs.
3. **Profile outside scored runs.** Use JFR CPU, allocation, and GC events, and
   HotSpot compilation/inlining evidence to identify a specific cost. A
   sampled hotspot is a hypothesis, not proof that removing it will improve
   end-to-end throughput. Keep profiler output separate from benchmark timing.
4. **Make a guarded, attributable change.** State the preconditions for the
   fast path and preserve the general fallback. Add focused regression tests
   for those preconditions and fallback transitions. Validate Perl-level
   behavior with standard Perl and runtime parity on the required backends.
   Keep independent optimization hypotheses separate so each can be measured
   against the exact parent.
5. **Keep only demonstrated improvements.** Repeat paired measurements with
   the same pinned reference and protocol. Require the workload's confidence
   interval to meet its stated acceptance rule; do not infer a gain from a
   point estimate, a single run, or a portfolio average that hides a slow
   workload. Record the candidate artifact hash and link the durable report.
6. **Batch the expensive gates.** On a shared host, finish related edits and
   focused checks before running one full `nice -n 19 timeout 3600 make` gate
   on the immutable candidate. Do not benchmark alongside a build or profile
   inside scored windows. Push and check hosted CI after the local candidate
   passes rather than after each small edit.

### Measure terminal output separately

The `life` workload above disables rendering and measures computation. Running
`examples/life_bitpacked.pl` with its default arguments also writes substantial
terminal output; that is a separate end-to-end I/O workload. A reported result
near 0.5x Perl for this mode is a signal to investigate, not part of the
rendering-disabled Life score.

For an output comparison, run both engines with identical arguments and the
same output destination. Measure real terminal/PTY output separately from
redirected output, since those measure different sink costs. Confirm output
byte counts and hashes after the timed run so result validation does not add
work to the measured interval. Report elapsed time and bytes per second along
with the sink type, and keep the output workload distinct from compute-only
throughput claims.

## See Also

- `dev/bench/perl-reference-builds.md` — pinned blead and stable Perl builds
- `dev/design/optimization.md` — optimization design decisions
- `dev/design/interpreter_benchmarks.md` — interpreter-mode benchmarks
- `dev/tools/jvm_profiler/` — JFR / async-profiler skill for deeper analysis
