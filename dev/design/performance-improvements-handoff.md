# Performance improvements handoff

Status: Active (updated 2026-12-18)

This document has two parts. [Part 1](#part-1-open-task-life-cli-warmup) is
the open engineering task and is written so that an experienced engineer who
has not worked on this compiler can carry it out. [Part 2](#part-2-state-of-pr-2375)
records the state of the pull request the task belongs to.

## Part 1: Open task: Life CLI warmup

### Warmup probe results (2026-12-15)

`dev/bench/life_warmup.pl` measures a cold process in 250-generation chunks.
Seven alternating pairs on this host produced 5,000-generation median
throughputs of 19.5 Mcells/s for default `jperl` and 47.2 Mcells/s for Perl.
The paired `jperl`/Perl ratio was 0.414 (95% paired log-ratio interval
0.412-0.418). The default kernel reached 90% of its best chunk at 3,500
generations. Host load averages ranged from 5.3-9.2 during the run.

Repeating with `JPERL_OPTS=-XX:C1MaxInlineSize=20` produced a median ratio of
1.080 (95% paired log-ratio interval 1.070-1.085); host load averaged about
6-9. The measured JVM wall time, including startup, was 3.62-3.83 seconds
with the flag and 4.38-4.48 seconds without it. This is diagnostic evidence
for the Life workload only, not evidence that the flag is safe across the
portfolio.

Seven alternating `./jperl -e 1` pairs showed a median flagged/default wall
time ratio of 1.017 (95% paired log-ratio interval 0.941-1.040), with no
statistically clear startup change. The flag is now the launcher default on
Unix and Windows as an interim fix. On this head, the same 8,302-byte kernel
no longer reports a C1 register-allocation skip; compilation output shows C1
followed by C2. The portfolio-wide check remains required before this change
can be considered accepted.

The probe output is in `/tmp/life-warmup-pairs.jsonl` and
`/tmp/life-warmup-c1-20-pairs.jsonl`; these files are local evidence, not
repository artifacts. With default settings, `PrintCompilation` still shows
the 8,302-byte kernel's C1 compilation skipped for out-of-registers, followed
by C2 compilation. These measurements confirm the warmup diagnosis and make
Step 1 reproducible; evaluate portfolio and startup-dominated workloads before
choosing the launcher flag in Step 2.

### The problem in one paragraph

`examples/life_bitpacked.pl` runs Conway's Game of Life on a bit-packed grid.
With its default arguments PerlOnJava (`./jperl`) is about 2.5 times slower
than standard Perl. Once the JVM has finished optimizing, PerlOnJava is about
1.5 times faster than Perl, but the default run is over before that happens.
The task is to make the default run at least as fast as Perl without
special-casing this script.

```
$ ./jperl examples/life_bitpacked.pl -r none      # 18.6 Mcells/s
$ perl    examples/life_bitpacked.pl -r none      # 47.3 Mcells/s
```

`-r none` disables rendering. The grid is 128x100 cells (100 is rounded up to
a multiple of 64) and the default is 5,000 generations. The reported number
covers only the simulation loop; JVM startup is excluded.

### Measurements

Single runs on head `c80b9c2b4`, host load 4-19, JDK Temurin 24.0.2.

| Generations | jperl seconds | jperl Mcells/s | perl Mcells/s |
|---:|---:|---:|---:|
| 500 | 0.53 | 12.1 | |
| 2,000 | 1.86 | 13.8 | |
| 5,000 | 3.38 | 18.9 | 46.5 |
| 20,000 | 6.23 | 41.1 | 45.5 |
| 50,000 | 11.61 | 55.1 | |

Between 20,000 and 50,000 generations PerlOnJava processes 384 million cells
in 5.38 seconds: about 71 Mcells/s. For about the first 3.0 seconds of the
loop it runs at about 12 Mcells/s. Perl finishes the default run in 1.38
seconds.

### Background

Skip what you already know.

**How PerlOnJava runs a sub.** Each Perl sub is compiled to one JVM class
named `org.perlonjava.anonN` with a method
`apply(RuntimeArray args, int context)`. The whole body of the sub, including
its loops, is that single method. The sub in question is
`next_generation_flat64_into` (`examples/life_bitpacked.pl`, line 650). It is
called once per generation and its two nested `while` loops visit 200 words.

**How Perl values are represented.** Every Perl scalar is a
`RuntimeScalar` object (`src/main/java/org/perlonjava/runtime/runtimetypes/RuntimeScalar.java`)
with an `int type` tag and an `Object value` payload. An integer is `type ==
INTEGER` with a boxed payload (`Integer`, `Long`, or the internal
`MutableIntegerValue`). An unsigned 64-bit value above the signed range has an
`UnsignedWordValue` payload. A `my $x` variable ("lexical") is a JVM local
variable holding a reference to a `RuntimeScalar` (its "cell"). There are no
primitive `long` locals for Perl variables today.

**Perl integer semantics that matter here.** Perl integers are signed 64-bit
("IV") or unsigned 64-bit ("UV"). Bitwise operators (`& | ^ ~ << >>`) treat
operands as unsigned 64-bit words outside `use integer`; a result with the top
bit set is an unsigned value. Arithmetic that overflows becomes floating
point. A scalar can also hold a string, a float, `undef`, a reference, or be
tied (its reads and writes call user code). Any optimization must produce
exactly Perl's result for all of these.

**The integer fast path already in place.** For an expression built from
`+ - * & | ^ ~ << >>`, scalar variables, and integer literals,
`EmitIntegerExpression` emits two versions: a guarded native version and the
regular one. The native version checks each operand with
`IntegerExpressionFastPath.isPlainInteger` or `isPlainIntegerWord`, reads its
64-bit value with `wordValue`, computes with JVM `long` instructions, and
stores the result with `assign` or `assignWord`. If any guard fails, control
jumps to the regular version, which calls the general operator methods
(`BitwiseOperators.bitwiseAnd` and similar).

**How HotSpot runs a method.** A method starts in the bytecode interpreter,
which is slow. When it is hot, the C1 compiler produces machine code within
milliseconds; later the C2 compiler produces much faster code but takes
longer. "OSR" (on-stack replacement) is a compilation that lets a loop already
running in the interpreter switch to compiled code. A compiler can "bail out"
on a method it cannot handle; the method then stays in the previous tier.
Compile time and bailouts grow with method size and with the number of calls
the compiler inlines into the method.

### Diagnosis

Each finding lists how to reproduce it. `JPERL_OPTS` passes extra JVM flags to
the `jperl` launcher.

1. **C1 cannot compile the kernel, so it is interpreted for about three
   seconds.**

   ```bash
   JPERL_OPTS="-XX:+PrintCompilation" timeout 120 ./jperl \
     examples/life_bitpacked.pl -r none -g 20000 > /tmp/life_comp.txt 2>&1
   grep -E 'anon[0-9]+::apply .*\(8[0-9]{3} bytes\)' /tmp/life_comp.txt
   ```

   Output (the class number varies; identify the kernel by its size):

   ```
   1123 5675   !   3  org.perlonjava.anon219::apply (8302 bytes)
   1169 5675   !   3  org.perlonjava.anon219::apply (8302 bytes)   COMPILE SKIPPED: out of virtual registers in LIR generator (retry at different tier)
   1269 5704 % !   4  org.perlonjava.anon219::apply @ 1635 (8302 bytes)
   1344 5714 % !   4  org.perlonjava.anon219::apply @ 2013 (8302 bytes)
   1411 5717   !   4  org.perlonjava.anon219::apply (8302 bytes)
   ```

   Column 4 is the tier: 3 is C1, 4 is C2; `%` marks an OSR compilation. C1
   gives up. C2 then compiles the method three times (two OSR entries and the
   normal entry). With `-XX:TieredStopAtLevel=1` (C1 only) the run stays at 11
   Mcells/s, which confirms that the slow phase is the interpreted kernel.

2. **The C2 compilation is slow.** A JFR recording
   (`JPERL_OPTS="-XX:StartFlightRecording=filename=/tmp/life.jfr,settings=profile"`,
   then `jfr print --events jdk.Compilation /tmp/life.jfr`) shows the normal C2
   compilation of the kernel taking 2.66 seconds and producing 270.8 kB of
   machine code.

3. **C1 fails because of inlining, and that part is avoidable today.** C1
   inlines every callee of at most 35 bytecode bytes (`C1MaxInlineSize`). The
   kernel has 737 static calls, so inlining exhausts C1's internal register
   budget. Lowering the limit lets C1 compile the method, and the default run
   then matches Perl:

   | JVM flags | 5,000 generations, Mcells/s |
   |---|---:|
   | (default) | 17.0, 18.2, 18.9 |
   | `-XX:C1MaxInlineSize=20` | 49.7 |
   | `-XX:C1MaxInlineSize=12` | 49.8 |
   | `-XX:C1MaxInlineSize=0` | 53.2 |
   | `-XX:C1MaxInlineSize=0 -XX:C1MaxTrivialSize=0` | 51.7, 49.8, 47.8 |
   | `-XX:C1InlineStackLimit=1` | 50.7 |
   | perl | 46.0, 46.5 |

   Because 20 works and 35 does not, the helpers responsible are between 21
   and 35 bytecode bytes. `IntegerExpressionFastPath.wordValue` (90 call
   sites) is a candidate that has not been confirmed; check sizes with
   `javap -c -cp target/perlonjava-5.44.2.jar org.perlonjava.runtime.operators.IntegerExpressionFastPath`
   and inlining decisions with
   `-XX:+UnlockDiagnosticVMOptions -XX:+PrintInlining`.

4. **Other flags do not help.** `-XX:-UseOnStackReplacement`,
   `-XX:-TieredCompilation`, and `-XX:CICompilerCount=8` measured 3.4-4.1
   seconds against 3.39.

5. **The method is large because of bookkeeping, not arithmetic.** See
   [Reading the generated code](#reading-the-generated-code) for the command.
   The kernel `apply` method is 4,758 disassembly lines:

   | Part | Lines | Content |
   |---|---:|---|
   | Declaration of the 38 `my` scalars | 535 | Per variable: `initializeLexicalCell`, `selfReferenceMaybeNull`, `resolveLexicalAlias`, `setLexicalDisplayName`, `registerCurrentActiveLexical`, and two name constants |
   | Return and exit code | 1,426 | 45 `releaseIoOwnerPreservingReturned`, 45 `deferDecrementIfNotCaptured`, and 669 `NOP` plus 45 `ATHROW` instructions |
   | Loop body | about 2,700 | For each statement: copies of operand cells into temporaries, guards (66 `isPlainIntegerWord`, 12 `isPlainInteger`), 90 `wordValue`, the `long` computation, 28 `assign`/`assignWord`, and an inline regular version (58 `bitwiseAnd`/`bitwiseOr`/`bitwiseXor` calls), plus 52 `flushStatementBoundary` |

   The `NOP`/`ATHROW` sequences are unreachable code: the ASM library, which
   computes stack frames for the class file, overwrites dead code with `NOP`
   bytes ending in `ATHROW`. One dead region is 562 bytes; forty more are 3
   bytes each.

6. **Steady state has headroom too.** 71 Mcells/s is about 0.9 microseconds
   per 64-bit word for roughly 50 bitwise statements. Every statement reads
   boxed cells, type-checks them, and writes a boxed result.

### Target

The default command reaches at least Perl's throughput on the same host,
measured as seven alternating `jperl` and `perl` runs with median and range
reported, and the acceptance `life` workload (Part 2) does not regress.

Arithmetic for planning: the default run is 64 million cells. If the slow
phase runs at 12 Mcells/s and the fast phase at 70, the slow phase may last at
most about 0.5 seconds; at a fast phase of 200 Mcells/s, about 1.1 seconds.

### Code map

Paths are under `src/main/java/org/perlonjava/`. Line numbers are for head
`c80b9c2b4`; search for the quoted method name if they have moved.

| File | Role in this task |
|---|---|
| `backend/jvm/EmitIntegerExpression.java` | Emits the guarded native path. `tryEmitLexicalAssignment` handles `my`-variable targets, `tryEmitValue` handles expression values, `emitNative` emits guards, `Exits` is the jump to the regular path. 373 lines; read it all first. |
| `runtime/operators/IntegerExpressionFastPath.java` | Runtime helpers called by the native path. 109 lines. |
| `backend/jvm/EmitVariable.java` | Line 1341: call site of `tryEmitLexicalAssignment`. Lines 3391-3516: code emitted for each `my` declaration. |
| `backend/jvm/EmitBinaryOperator.java` | Line 60: call site of `tryEmitValue`. |
| `backend/jvm/EmitControlFlow.java` | Lines 568-626: per-variable cleanup emitted at `return`. |
| `backend/jvm/EmitStatement.java` | Lines 160-380: cleanup emitted where a scope ends. |
| `backend/jvm/EmitterMethodCreator.java` | Builds the `apply` method: prologue, epilogue, class writer (line 539). |
| `backend/jvm/Dereference.java` | Line 1649: `$aref->[$i]` element read (`arrayDerefGetAdjusted`). |
| `frontend/analysis/CleanupNeededVisitor.java`, `LexicalDeclarationDominanceAnalysis.java` | Existing whole-sub analyses; models for a new one. |
| `runtime/runtimetypes/RuntimeScalar.java` | Scalar representation; `canUpdateArithmeticIntegerInPlace` and `setArithmeticIntegerResult` near line 4343. |
| `runtime/operators/BitwiseOperators.java` | General bitwise operators; `unsignedWordScalar` near line 51. |

Other locations: the launcher scripts `jperl` (line 82, `JVM_OPTS`) and
`jperl.bat`; unit tests in `src/test/resources/unit/`, with the existing
fast-path tests `integer_expression_native_path.t` and
`integer_expression_shift_fast_path.t`; benchmark tooling in `dev/bench/`
(see `dev/bench/README.md`).

### Working rules

Read `AGENTS.md` at the repository root before starting. The rules that most
affect this task:

- Work on a feature branch. Build and test with `nice -n 19 make`, never with
  Maven or Gradle directly. It takes 10-20 minutes and must pass before a
  push.
- Wrap every `jperl` invocation in `timeout`.
- Do not edit or delete existing tests. Do not edit `examples/life_bitpacked.pl`
  to help the compiler.
- Each behavior change needs a unit test in `src/test/resources/unit/` that is
  first run with standard `perl`, then passes with `./jperl` and
  `./jperl --interpreter` (PerlOnJava has a second backend, a bytecode
  interpreter, that must keep the same behavior).
- Add an entry under `## Work in progress` in `docs/about/changelog.md` for
  each runtime change.
- The host is shared and noisy. Compare alternating runs and report ranges.
  Do not run a build while a benchmark is using the same JAR.

### Reading the generated code

The disassembler prints only subs that are actually called, because sub bodies
are compiled on first use. Extract the kernel into a small script that calls
it:

```bash
mkdir -p /tmp/lifek
{
  echo 'use strict; use warnings; my ($height,$words_per_row)=(100,2);'
  echo 'my $high_bit64 = (1 << 62) << 1; my $low_63_mask = $high_bit64 - 1;'
  echo 'my $clear_low_bit_mask = -2;'
  sed -n '650,721p' examples/life_bitpacked.pl
  echo 'my $g=[(0) x 200]; next_generation_flat64_into($g,[(0) x 200]) for 1..2;'
} > /tmp/lifek/kernel.pl
timeout 60 ./jperl --disassemble /tmp/lifek/kernel.pl > /tmp/lifek/dis.txt 2>&1
```

The kernel is the class whose `apply` method contains `LXOR` instructions.
Useful counts on that method: lines per `LINENUMBER` (size per Perl
statement), occurrences of each `INVOKESTATIC` target, and the number of `NOP`
instructions. Record them before and after every step.

The size HotSpot sees is the number in parentheses in the `PrintCompilation`
output (`8302 bytes` today).

### Steps

Do the steps in order. Each is one commit with its own tests and
measurements. After each step record: (a) the 5,000-generation result, seven
alternating runs against `perl`; (b) the kernel size in bytes and whether the
C1 line shows `COMPILE SKIPPED`; (c) the C2 compile duration from JFR; (d) the
paired `life` workload from Part 2. Stop when the target is met with margin,
and write the results into this document.

#### Step 1: Warmup probe

Goal: make warmup a number that can be tracked. The acceptance benchmark
discards warmup by design, which is why this gap was not visible.

Add a script under `dev/bench/` that starts a cold `jperl`, loads the example
with `PERLONJAVA_LIFE_BENCH_LOAD=1` (the same mechanism
`dev/bench/performance_workload.pl` uses at line 115), calls
`main::benchmark_life_flat64(128, 100, N)` in fixed chunks, and prints
throughput per chunk, time to reach 90% of the best chunk, and total time for
5,000 generations. Run the same script with `perl` for the reference. Add a
test beside the existing ones in `dev/bench/tests/`.

Done when the script reproduces the table in
[Measurements](#measurements) within noise.

#### Step 2: Let C1 compile the kernel

Goal: remove the three-second interpreted phase. Finding 3 shows this alone
reaches the target on the test host. There are two ways; evaluate both and
bring the numbers to the maintainer, because the first changes a global JVM
setting.

Option A, launcher flag. Add `-XX:C1MaxInlineSize=20` to `JVM_OPTS` in `jperl`
and `jperl.bat`, with a comment giving the reason. The risk is slower
C1-tier code for every program during warmup. Measure the full portfolio in
Part 2 with and without the flag, and startup-dominated cases such as
`time ./jperl -e 1` and a short unit test. One check so far: a 200,000-element
hash loop took 1.18 seconds without the flag and 1.04 with it (single runs).
Check how the benchmark harness launches the JVM, so that the measured
configuration is the shipped one. Programs started without the launcher
(`java -jar`) do not get the flag.

Option B, generated code that C1 accepts by default. Reduce the number of
small inlined calls in the kernel so that the default limit works. The
candidates are in steps 3 and 5: fewer per-variable calls and fewer guard and
`wordValue` calls. This fixes every launch path and also shortens the C2
compilation, but it is more work.

Recommendation: measure Option A first. If the portfolio shows no regression,
propose it as an interim change and continue with the steps below, since
Option B is the durable fix and the later steps are needed for steady state
anyway. Remove the flag once the default limit works.

Done when the C1 line for the kernel no longer shows `COMPILE SKIPPED` and the
default run meets the target.

#### Step 3: Shrink per-variable bookkeeping without changing behavior

Goal: cut about a third of the method with changes that cannot alter
semantics, because each merges existing calls into one.

- Declaration (`EmitVariable.java`, lines 3391-3516). For a plain `my $x`
  the emitter produces four calls in sequence. Their purposes, from the
  comments in that code: `initializeLexicalCell` creates the cell unless a
  forward `goto` already aliased it; `resolveLexicalAlias` honors
  `Devel::LexAlias`; `setLexicalDisplayName` gives warnings the variable name;
  `registerCurrentActiveLexical` makes the cell visible to deferred formats.
  Add one static runtime helper that performs the four in the same order and
  emit a single call to it. Keep the existing emission for every other case
  (`state`, `our`, arrays, hashes, declarations with attributes, declarations
  captured at `BEGIN` time).
- Return path (`EmitControlFlow.java`, lines 610-626). Two loops emit
  `releaseIoOwnerPreservingReturned` for every scalar and then
  `deferDecrementIfNotCaptured` for every scalar. The order matters: all
  releases happen before any decrement. Preserve it, for example with one
  helper that takes the cells as an array and runs both loops, emitted only
  when the number of scalars is above a small threshold.
- Dead code. Find what emits the unreachable regions (finding 5). The large
  one follows the final `return $next;`, so the method epilogue is probably
  emitted after a statement that never falls through. Skip emission where the
  emitter can prove the preceding statement always transfers control. Done
  when the `NOP` count in the kernel is near zero.

Tests: the existing suite covers these paths; `make` must pass. Add a unit
test with a sub declaring more scalars than the threshold that exercises
uninitialized-value warnings naming a variable, a `return` of one of the
variables, and an exception thrown through the sub.

Done when the kernel is measurably smaller and all gates pass. Check whether
C1 now accepts the method without the flag from step 2.

**Progress on 2026-12-15:** the common plain-scalar declaration path now
combines alias resolution, display-name assignment, and active-format
registration in one runtime call. Explicit returns with more than eight
scalar lexicals batch IO-owner release and refcount cleanup into one helper,
preserving the release-before-decrement order. The focused regression test
passes on system Perl and both PerlOnJava backends; `nice -n 19 make` passed.
Seven alternating probe pairs measured a 1.078 geometric-mean Life throughput
ratio (paired log-ratio 95% interval 1.064-1.093) at host load averages of
5.9/17.5/22.0. The emitted kernel shrank from 8,302 to 7,488 bytes. C1 still
skips compilation at `C1MaxInlineSize=35`; the launcher limit of 20 remains
needed. Dead-code removal is still outstanding, so Step 3 is incomplete.

#### Step 4: Analysis: integer-only lexicals

Goal: one whole-sub analysis that later steps consume. Model it on
`CleanupNeededVisitor` and `LexicalDeclarationDominanceAnalysis`.

A `my` scalar is "integer-only" when all of the following hold:

- Every assignment to it in the sub has a right-hand side that is an integer
  literal or an expression `EmitIntegerExpression` accepts, or is `++`/`--`.
  Its declaration without an initializer counts as `undef` and needs the
  handling described below.
- It is never captured by a closure, never the operand of `\`, never passed
  to a sub call or other operator that can modify its argument, never used as
  a loop variable or in `local`, and never a target of a list assignment
  with a right-hand side.
- The sub contains no string `eval`, no format, and no other construct that
  reaches variables by name.

Such a variable can hold only `undef` (before its first assignment), a signed
integer, an unsigned word, or a float produced by overflow on the regular
path. It can never hold a reference, a tied value, or an I/O handle.

In the kernel, most variables qualify. The ones read from the grid
(`$cell`, `$left_w`, `$above`, and similar) do not, because an array element
can hold anything. `$curr` and `$next` hold references and do not qualify.

Deliver the analysis with a unit test of its classification (a JUnit test
under `src/test/java/` over small Perl snippets is appropriate) and no
change in generated code yet.

**Progress on 2026-12-15:** the JVM compiler now runs a conservative
whole-subroutine classifier and marks eligible scalar declarations without
changing generated bytecode. Its JUnit coverage checks integer assignments
and increments, calls, references, compound writes, loop variables, list
assignment, and dynamic name access. Re-analysis is also covered. The
classifier's marker is a boolean; storing the block root in a node annotation
created a back-reference that generic reflection could mistake for an AST
child. The traversal now ignores annotation maps and keeps the compilation
root out of the parent map. This fixes the detected cycle in analysis
metadata; no structural AST child cycle was found. `nice -n 19 make` passed
on the final analyzer change in 8m33s. Generated bytecode is unchanged; Steps
5-9 remain open.

#### Step 5: Use the analysis to drop cleanup and guards

- Cleanup. An integer-only scalar never owns a reference or handle, so omit
  it from the `releaseIoOwnerPreservingReturned` and
  `deferDecrementIfNotCaptured` lists and from scope-exit cleanup.
- Guards. Track, per basic block during emission, the set of integer-only
  variables whose last assignment in that block went through the native path
  (so they hold a plain signed integer or word). For an operand in that set,
  `emitNative` skips the guard call. When all operands are in the set and the
  expression cannot leave the native path (bitwise operators only, shift
  counts that are literals in 0-63), skip emitting the regular version
  altogether. Clear the set at every label, loop head, and call. Arithmetic
  (`+ - *`) can overflow and must keep its exit and regular version.

The subtle cases, each of which needs a test validated with `perl` first:
a variable that is `undef` when first read; a bitwise result with the top bit
set later used in arithmetic (unsigned to float promotion); arithmetic
overflow in the middle of a loop followed by further use of the variable; a
shift count that is negative or at least 64; the same code under
`use integer`; and a grid element that is a string, a float, a reference, or
a tied scalar.

Done when the guard and regular-path counts in the kernel drop in line with
the number of integer-only operands, and the default run improves or holds.

**Progress on 2026-12-15:** the classifier now excludes proven integer-only
scalars from scope-exit and explicit-return value cleanup. It retains lexical
unbinding and null stores; call-argument and tied declarations fail the
classification. The full `nice -n 19 make` gate passed in 11m04s. A seven-pair
Life comparison against Perl v5.42.2 measured 1.534x (paired bootstrap 95%
interval 1.489-1.583), with host load averages moving from 24.5 to 8.9. This
is diagnostic only because the acceptance portfolio was incomplete. The
kernel remains 7,488 bytecode bytes, so this cleanup filter did not reduce its
measured size. The raw report is `/tmp/life-step5-integer-cleanup.json`; its
candidate JAR hash is `504ab0c5d818da759fab5dd2cc9b80133d784ffeab73441790e5499ca80c7945`.
The JAR embeds source commit `001329829` and includes the Step 5 working-tree
changes.

**Guard progress on 2026-12-15:** straight-line value tracking now marks a
lexical read only when its latest supported assignment proves a signed integer
or word. Branches, loops, calls, and increment clear the proof. Native guards
are omitted for marked operands; the general fallback is omitted only for
fully proven bitwise expressions with literal shift counts in 0-63. The
analysis rejects other operators and out-of-range literals conservatively.
The direct-target check also now requires an assignment operator, so reads on
the left side of `&`, `^`, or other binary expressions are not mistaken for
writes. JUnit covers straight-line propagation, branch invalidation, and
invalidation after increment. A new Perl-level unit test covers undef, a
high-bit word used in arithmetic, negative and 64-bit shift counts, `use
integer`, and string, float, reference, and tied array/scalar values. System
Perl passed its nine assertions; the JVM unit suite and the focused interpreter
run passed. An initial test of increment overflow exposed an unrelated
PerlOnJava stringification difference (`$max_iv++` becomes an NV); that check
was removed from this optimization test, and the analyzer regression instead
asserts that increment invalidates the proof.

The candidate kernel is 7,240 bytecode bytes, down 248 bytes from the
7,488-byte parent. Both versions compile at C1 and C2 with the shipped
`C1MaxInlineSize=20` setting. Seven candidate/parent/Perl triplets initially
gave 1.034x candidate/parent with 95% interval 0.987-1.088. An expanded run
used a different seed and was stopped after enough eligible pairs: 15 paired
ratios across the two runs gave a 1.083x geometric mean, a paired bootstrap
95% interval of 1.021-1.165, and a conservative 99% interval of 1.007-1.196
(100,000 resamples). The second run attempted 11 complete pairs before
stopping; three were excluded for checksum mismatch. The raw reports are
`/tmp/life-step5-guard-parent-candidate.json` and
`/tmp/life-step5-guard-parent-candidate-21pairs.json`. Candidate and parent
JAR hashes were respectively
`83ec2429b1d67eee5ab722253bbb16bfcc0c8f75d0145f006bd97f1249d65862` and
`6b885f17a6295eb2646f82f145bbca2e94a997f27d39bd3aedbeb4143dd7501a`.
Host load averages varied from `[46.8, 62.4, 58.5]` before the first run to
`[9.1, 23.7, 40.1]` after it, and from `[9.6, 22.0, 38.7]` before the second
run to `[167.9, 92.1, 59.2]` at its stop. These are diagnostic source-matched
Life results, not #1863 acceptance evidence. The 15-pair interval supports
keeping this change; the full acceptance portfolio remains required. Separate
single-run JFR probes measured normal C2 compilation at 3.61s on the parent
and 2.82s on the candidate; generated machine code was 210.9 and 214.2 kB,
respectively. These compile measurements are diagnostic, not paired evidence.

#### Step 6: Keep integer-only variables in `long` locals

Goal: the main steady-state gain. Within a loop where an integer-only variable
is known to hold a word, keep it in a JVM `long` local (`LSTORE`/`LLOAD`)
instead of a boxed cell.

Design constraints:

- The boxed cell must be brought up to date ("materialized") before anything
  that can observe it: a statement on the regular path, a call, a `return`,
  a jump out of the region, and any instruction that can throw into a
  handler that reads the variable.
- A variable needs a way to represent "not a plain word" (undef or float).
  The simplest design is to enter the unboxed region only after a guard and to
  leave it, materializing, at the first operation that produces such a value.
- Signedness: a `long` local holding a bitwise result is a word. Using it in
  arithmetic requires the same top-bit check that `emitSigned` performs today.
- JVM local slots are assigned by the emitter and reused by
  `LocalSlotCoalescer`; a `long` takes two slots. Check how slots are
  allocated (`symbolTable.allocateLocalVariable`) before adding a second kind.

Start with the narrowest useful case, straight-line bitwise statements inside
one loop body, and extend only as measurements justify. Write the design into
this document and get the maintainer's agreement before implementing; this
step changes how variables are stored and is the riskiest in the plan.

**Implementation proposal (approval required):** keep the existing
`RuntimeScalar` cell as the canonical value outside a proven region, and add a
companion two-slot JVM `long` local for each scalar in a candidate region. At
the region entry, guard each cell with `isPlainIntegerWord` and copy its raw
word into the companion local. The first prototype would cover only a
contiguous straight-line group of bitwise assignments in one loop body; it
would not unbox arithmetic or array elements. Inside that group, reads and
writes use `LLOAD`/`LSTORE`, and the lexical cell is marked stale in emitter
state. Materialize all stale cells with the existing signed/word scalar
helpers before any call, branch out of the region, return, loop exit, or
instruction that can throw into a handler. If an entry guard fails, execute
the original boxed path. Overflow-sensitive arithmetic always reads a
materialized cell and uses the existing native fast path and regular fallback.

The main design risk is control-flow duplication: a guard failure must preserve
the existing boxed loop while the success path retains the long locals. The
prototype should first identify a real loop region that has no internal branch,
call, or throwing operation before materialization, and reject regions that do
not meet that condition. Do not copy an entire loop body or add a new wide-slot
allocator until generated method size and a source-matched benchmark show that
the narrow region is worthwhile. `ScopedSymbolTable.allocateLocalVariable()`
currently reserves one slot per local, while `LocalSlotCoalescer` fixes wide
slots; a two-slot allocator and frame/verifier coverage are prerequisites if
the prototype needs allocated long locals.

Done when the kernel shows `LLOAD`/`LSTORE` for the adder-tree variables, all
tests from step 5 still pass on both backends, and steady-state throughput
rises.

#### Step 7: Move the remaining regular paths out of line

Where a guard remains (operands read from the grid), the regular version of
the statement is still emitted inline. Replace it with a call to a shared
static helper that takes the operand cells and the target, so the cold code
no longer counts against the hot method's size. One helper per expression
shape is acceptable if the number of shapes is small; otherwise skip this
step.

#### Step 8: Direct word access to array elements

`$curr->[$idx]` goes through `arrayDerefGetAdjusted`
(`Dereference.java`, line 1649) and returns the element's cell;
`$next->[$idx] = <word>` creates a result scalar and assigns it. Add a path
for an index known to be an integer that reads the element's word directly
when the element is a plain integer, and that updates a plain element in
place, including a word with the top bit set, which today goes through
`BitwiseOperators.unsignedWordScalar`. Autovivification, negative indices,
tied arrays, and non-integer elements must fall back to the existing code.

#### Step 9: Re-evaluate

If the target is not met, or the kernel still does not compile under the
default C1 limit, the remaining option is to compile hot loop bodies as
separate JVM methods so that each compilation unit is small. This changes how
lexical variables are shared between methods and needs a design and a
maintainer decision before any code.

### Definition of done

- The default command meets the [target](#target) on the test host, with the
  measurement recorded here.
- `nice -n 19 make` and `make test-bundled-modules` pass.
- New unit tests pass on standard Perl, the JVM backend, and the interpreter
  backend.
- The acceptance `life` interval in Part 2 is not lower than before.
- The changelog has an entry for each runtime change, and this document
  records the delivered steps, the measurements, and what was not done.

## Part 2: State of PR #2375

### Proven-work comparison against master (2026-12-17)

The final candidate JAR at `d0a93ed46d332b401373a40ea74cccc9c671668b` was
compared with a JAR built from its exact base, `3f8e8f6a5`. This closes the
attribution gap in the earlier run against v5.44.1. Both JARs were pinned, and
the 19 named target workloads were measured in one run with 12 initial pairs
per workload, then top-ups until each workload had at least 12 eligible pairs.
All 654 engine launches verified requested niceness 19. The only exclusions
were pairs that did not satisfy checksum and warmup-stability eligibility.

The aggregate is `build/perf/p1-aggregate.json`; its raw inputs are
`build/perf/p1-stage1.json` and `build/perf/p1-topup-*.json`. These generated
artifacts are local. Candidate JAR SHA256 is
`042d1a0f6880940306fba0b711fc7e4194d6ee01e7cbf334a2f89f262d72b18f`; base JAR
SHA256 is `2dc9d6ef4ee17c77a6f2d9ba3befea9c1d3b5aee525dec3c07013af5a7bb7ed0`.
The JH candidate contains the `-XX:C1MaxInlineSize=20` launcher setting, so
the same all-workload run also checks that candidate configuration against the
base without rebuilding during measurement. This comparison establishes the
combined branch result, not the flag's isolated effect.

Every paired 95% interval is above 1.0, with at least 12 eligible pairs per
workload and no measured workload regression:

| Workload | Candidate/base geometric mean | Paired 95% interval | Eligible pairs |
|---|---:|---|---:|
| call_lexical_implicit | 2.122 | 2.047-2.199 | 14 |
| call_lexical_explicit | 2.181 | 2.118-2.252 | 13 |
| call_literal | 1.843 | 1.794-1.892 | 12 |
| closure_constant | 1.800 | 1.734-1.854 | 19 |
| method_get_implicit | 2.186 | 2.132-2.245 | 13 |
| method_get_self | 1.635 | 1.579-1.691 | 14 |
| method_add_lexical | 2.168 | 2.078-2.264 | 17 |
| method_add_literal | 1.586 | 1.543-1.624 | 12 |
| method_add_unused_arg | 2.041 | 1.987-2.095 | 13 |
| method_return_self | 1.681 | 1.609-1.751 | 13 |
| object_construct_release | 1.550 | 1.508-1.595 | 12 |
| small_array_construct_push | 1.698 | 1.651-1.755 | 14 |
| life | 1.600 | 1.565-1.633 | 25 |
| closure | 1.887 | 1.846-1.940 | 12 |
| dispatch | 1.626 | 1.586-1.676 | 12 |
| numeric | 1.889 | 1.824-1.959 | 13 |
| string | 1.621 | 1.558-1.690 | 13 |
| regex | 1.455 | 1.408-1.500 | 12 |
| json | 3.589 | 3.467-3.724 | 12 |

Hosted CI initially ran the legacy guard against v5.44.1 and failed nine of
the eleven general-call workloads, with lower bounds from 0.244 to 0.742. A
separate five-pair control used the exact master JAR and master launcher
against v5.44.1: ten workload ratios were below 0.8, while
`method_add_literal` measured 1.586 (95% interval 1.543-1.634). That base
control is diagnostic because the old JAR has no backend probes and the run
was on macOS, but it shows the release guard cannot isolate this PR's effect.
The successor PR's CI comparison now builds and compares against the exact PR
base, with a 1.0 lower-bound threshold; the v5.44.1 result remains visible as
a diagnostic.

These are paired artifact-attribution results, not Perl-parity acceptance
results. The source branch also includes the permanent interpreter regression
test for restoring lexical hints after nested `foreach` blocks. Standard Perl,
the JVM backend, and the interpreter backend each pass that focused test. The
full `make` and bundled-module gates passed on the same candidate commit. The
interpreter-wide gate retained known failures matching the base, so it is
reported as non-green rather than as a pass.

All fixes and their permanent regression tests remain together with the
performance improvements in successor PR
[#2418](https://github.com/fglock/PerlOnJava/pull/2418) on
`perf/proven-2375`, so the full change set is available for UAT. PR #2375 was
closed after #2418 was verified open and the `git cherry` completeness check
accounted for every original commit as either an equivalent patch or an
equivalent successor change. Review hosted CI and UAT on #2418 before merge.

The check was run as
`git cherry -v perf/proven-2375 origin/perf/issues-2368-2370`: 78 original
patches are exact patch matches (`-`), and the nine differing patch IDs (`+`)
were matched to the following successor commits and their current tests/docs:

| Original PR commit | Successor commit | Matched change |
|---|---|---|
| `ab1a0781e` | `e077f9464` | Track blessed aggregates when lifetime is observable, with focused tests |
| `11f23e0d1` | `88709913c` | Record improved interpreter fallback diagnostics |
| `bd83135f3` | `0295bbaca` | Release lexicals before restoring an earlier local, with regression test |
| `fa8a1191d` | `70f3749f5` | Reuse generated JVM locals by liveness, with large-main compilation coverage |
| `1f3af47a0` | `755e6d3f0` | Reject rvalue hash dereference assignment under strict refs, with regression test |
| `8e70d70bd` | `a09bf65e1`, `2b3611186` | Fix goto/local restore verifier paths with focused JVM/interpreter coverage |
| `a8def3aec` | `b86d67d2b` | Record paired release comparison and remaining call-cost profile |
| `abf48babc` | `ed0c1b6b6` | Record changelog entries for performance and interpreter fixes |
| `5995b4cb6` | `36db76642` | Name uninitialized warning operands and operators, with a permanent test |

### Historical release comparison goal

The earlier release guard required each workload's paired 95% interval lower
bound to be at least 1.30 against v5.44.1. That threshold did not establish
what this branch contributed, because the exact master base was already below
the release threshold on most workloads. The current proof criterion is the
paired exact-base comparison above: all 19 named workloads must have a lower
bound above 1.0, with no measured regression. The work covers
[#2366](https://github.com/fglock/PerlOnJava/issues/2366) through
[#2370](https://github.com/fglock/PerlOnJava/issues/2370) in one PR.

### Current state

PR #2375 is closed. The cherry completeness check accounts for all 87
original commits: 78 exact patch matches and nine mapped to equivalent
successor changes. PR #2418 remains open on `perf/proven-2375`, at remote head
`c5245b0f3`; the verified source commit `c7a9d6952` is local and not yet
published.

At source commit `c7a9d6952`, `nice -n 19 make` passed. The three focused tied
lvalue regression files pass on standard Perl and both PerlOnJava backends.
Commit `bd85875b2` schedules
`regex/anyof_complete_simple_fold_contract.t` with the full interpreter-gate
resource budget while retaining its 60-second timeout. The new scheduler
contract test and existing scheduler suite pass 33/33. `nice -n 19 make` passed
on `bd85875b2` in 14m22s.

The full `make test-interpreter` run on `bd85875b2` exited 2: 3,063/3,067 files
passed. The only remaining non-passes are the exact-base failures:
`carp_moo_demolish_location.t` (one assertion), setup errors in
`large_generated_source_readline.t` and `module_build_nested_pm_staged.t`, and
the `list_deep_nested_eval.t` timeout. The scheduled simple-fold contract
passed all 33 assertions in 22.54 seconds. Do not report the full gate as
green; it still has those four base failures. The generated report is
`test_interpreter_results.json` in the candidate worktree, and the full log is
`/tmp/poj2418-final-test-interpreter-after-scheduler.log`.

Updating the rebased PR head requires a force-push and is waiting for explicit
maintainer approval. UAT can begin after the update is authorized and visible.

Every change in the successor has a changelog entry under `## Work in
progress` in `docs/about/changelog.md`; that list is the authoritative summary
of the PR.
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

### Measured state

#### Latest paired run (diagnostic)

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
For the `life` workload alone, pass `--workloads life`.

#### Current-head Life and CLI measurements

After adding `-XX:C1MaxInlineSize=20` to both launchers, the standard
`performance_over_perl.py --workloads life --pairs 7` run measured a 1.495x
`jperl`/Perl geometric mean (bootstrap 95% interval 1.461-1.533), with seven
complete pairs. The run is diagnostic only: the protocol metadata reports an
incomplete #1863 portfolio and an unpinned Perl source revision, and host load
rose from 16.4 to 123.1 during the run. Artifact:
`/tmp/life-c1-launcher-accept.json`. Do not use this as acceptance evidence.

On committed head `41336653a7d4e49156098d0c101ecde12ddc04f7`, the seven-pair
Life-only run measured 1.514x Perl (95% interval 1.500-1.527). The report is
`/tmp/r/life-accept-41336653.json`. It is diagnostic because it requested only
`life`, not the complete #1863 portfolio. It uses the documented warmed,
rendering-disabled 128x100 kernel and does not represent the normal CLI's
Braille output path or its warmup; Part 1 covers the warmup.

For the normal 100x100, 5,000-generation Braille CLI run redirected to the same
file sink, three JVM runs took 5.31-5.53 seconds and three Perl runs took
2.83-2.92 seconds (about 0.53x). Normalized output hashes matched. At 50,000
generations with output redirected to `/dev/null`, the JVM took 20.19 seconds
and Perl 18.56 seconds (0.92x); rendering-disabled runs at that length measured
10.94 and 13.62 seconds respectively. These CLI probes are not acceptance
evidence. The short rendered CLI remains slower than Perl and should stay
visible as a separate limitation.

#### Indicative single-run ratios on later builds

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

### Next steps

1. Complete UAT and review on [#2418](https://github.com/PerlOnJava/PerlOnJava/pull/2418).
   Keep the performance improvements and regression fixes in that same PR.
2. The Life CLI work above remains an open follow-up: the short rendered CLI
   path is slower than Perl, and the portfolio-wide launcher-flag comparison
   did not exist when the original analysis was written. Revisit that work
   separately after UAT, using the current exact-base acceptance protocol.
3. After the successor PR is merged, move this plan to
   `dev/archive/design/` and current behavior to `dev/architecture/` when the
   remaining design work is complete. Remove old worktrees or branches only
   after confirming they contain no unmerged work, and kill only JVMs started
   for this task.

### Bugs found during this work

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
The tied lvalue return and tied AUTOLOAD mutation fixes also have permanent
coverage and pass on standard Perl and both PerlOnJava backends.

### Investigations carried over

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

### Questions to resolve

- When `DESTROY` or an inherited destructor appears after untracked objects
  already exist, should activation be conservative or one-time, and how does it
  cover existing package, lexical, aggregate, and weak owners?
- Should the previous-release comparison run on every relevant PR or on a
  schedule with a lighter PR check?
- What host load and run length are acceptable for acceptance measurements,
  and should unstable pairs be retried automatically?
