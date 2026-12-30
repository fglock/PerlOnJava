# Performance, JIT Optimization, `eval STRING`, and Startup Overhead

## How much do `local`, symbol tables, and `eval` fallback hurt JIT optimization?

> **Question:** *"Perl relies heavily on dynamic scoping (`local`), runtime
> symbol table manipulation, and `eval STRING`—how much does maintaining a
> save-and-restore stack and falling back to an interpreter hurt JIT
> optimization?"*

### Short answer

Today, warm PerlOnJava **is** slower than standard C `perl` on tight synthetic
microbenchmarks — roughly **4× to 10× slower** (`0.08×–0.27×` of C `perl` across
six workloads in [dev/bench/three_engine_comparison.md](../../dev/bench/three_engine_comparison.md),
and well behind JRuby's `1.26×–4.50×`).

However, profiling shows that **the `local` save stack by itself is not the
primary bottleneck**. What defeats HotSpot C2 today is a concrete set of
missing JVM compiler specializations — boxed heap scalars, escaping per-call
argument/return containers, megamorphic dispatch without `invokedynamic` inline
caches, and oversized generated `apply()` methods — plus the fact that
HotSpot cannot JIT-specialize individual Perl functions that land in the
register interpreter.

### Measured baseline (warmed JVM, startup excluded)

From the paired multi-engine benchmark suite
([dev/bench/three_engine_comparison.md](../../dev/bench/three_engine_comparison.md),
Perl 5.42.2, JRuby 10.1.3.x, Groovy 4.0.33, Temurin OpenJDK 24.0.2 on macOS
arm64; startup excluded, checksum-verified):

| Workload | Earlier Run: PerlOnJava / Perl | 2026-12-23 Run: PerlOnJava / Perl | JRuby / Perl (Earlier) |
|---|---:|---:|---:|
| Numeric accumulation | `0.237×` | `0.217×` | `1.644×` |
| Captured closure call | `0.135×` | `0.096×` | `3.089×` |
| Method dispatch & object state | `0.287×` | `0.118×` | `4.523×` |
| String transforms | `0.265×` | `0.251×` | `1.873×` |
| Regex capture | `0.266×` | `0.235×` | `1.692×` |
| `eval STRING` compilation | `0.396×` (`1.397×` JRuby) | `0.27×` (`68.6×` Groovy, 2026-12-24) | `0.283×` |

*(Note: the 2026-12-23 and 2026-12-24 runs were conducted on a heavily loaded
host and are directional rather than unloaded lab figures.)*

By contrast, when PerlOnJava *does* emit a guarded native `long` fast path and
HotSpot C2 compiles the loop — as in the bit-packed Conway's Game of Life kernel
(`examples/life_bitpacked.pl`, [dev/design/performance-improvements-handoff.md](../../dev/design/performance-improvements-handoff.md))
— steady-state throughput reaches **~71 Mcells/s vs. ~46 Mcells/s for C `perl`
(~1.5× faster than C `perl`)**. That confirms the gap on other workloads is
compiler/runtime specialization overhead, not an inherent JVM ceiling.

### Effect of each Perl mechanism on HotSpot C2

1. **Dynamic scoping (`local`):**
   - `DynamicVariableManager` uses a per-`PerlRuntime` unsynchronized
     `ArrayDeque` (no lock overhead), and `FindDeclarationVisitor` scans each
     block at compile time so blocks that do not use `local` or `defer` skip
     save-stack setup and teardown.
   - Where it still costs: general subroutine boundaries still carry save-stack,
     regex-state, and `MortalList` cleanup bookkeeping, adding bytecode size
     and call-entry work.
2. **Runtime symbol table manipulation:**
   - Because any package subroutine can be redefined at runtime
     (`*Pkg::foo = sub { ... }`), calls currently dispatch through runtime glob
     slots and the uniform `PerlSubroutine.apply(RuntimeArray, int)` interface
     without `invokedynamic` polymorphic inline caches or `SwitchPoint`
     invalidation guards.
   - **Impact on C2:** Dynamic, closure, and method call sites turn megamorphic,
     preventing HotSpot C2 from inlining across Perl-to-Perl calls. That is why
     closure calls (`0.096×–0.135×`) and method calls (`0.118×–0.287×`) are the
     weakest benchmarks today.
3. **`eval STRING` and interpreter fallback:**
   - **For compiling one-shot `eval` strings, the interpreter is a large net
     win:** compiling to compact register opcodes avoids ASM class generation,
     bytecode verification, Metaspace churn, and cold tier-0 execution (~46×
     faster than generating a JVM class per eval, matching JRuby and beating
     Groovy's class-generating `eval` by `68.6×`).
   - **For hot code that remains in the interpreter, it does prevent C2
     specialization:** Unlike Graal/Truffle, standard HotSpot compiles the Java
     `BytecodeInterpreter` `tableswitch` loop itself rather than partially
     evaluating individual Perl subs. Subs larger than the JVM's 65,535-byte
     classfile limit and anonymous closures returned by `eval STRING` currently
     stay on `InterpretedCode` (~2.7× slower than JVM-compiled PerlOnJava in
     [OPTIMIZATION_RESULTS.md](../../dev/architecture/custom_bytecode/OPTIMIZATION_RESULTS.md)).
4. **The other dominant C2 blockers found by profiling:**
   - **Always-boxed `RuntimeScalar` cells:** Because Perl allows `\$x` aliasing
     and mutable closure capture, `my $x` is a heap object rather than a
     primitive JVM `long`/`double`, and `RuntimeScalar.type`/`value` are
     currently `volatile`, inhibiting C2 load/store hoisting in loops.
   - **Escaping per-call containers:** Even `sub add { my ($a, $b) = @_; return
     $a + $b }` allocates `RuntimeList`/`RuntimeArray` wrappers for `@_`
     aliasing and multi-value returns, defeating escape analysis.
   - **HotSpot method-size heuristics:** Per-statement bookkeeping can push
     generated `apply()` methods past `FreqInlineSize` (325 bytes),
     `DontCompileHugeMethods` (8,000 bytes), or C1's register-allocation budget.
     In `examples/life_bitpacked.pl`, an 8,302-byte kernel skipped C1 ("out of
     virtual registers") and ran interpreted for ~3 seconds before C2 compiled
     it ([dev/design/performance-improvements-handoff.md](../../dev/design/performance-improvements-handoff.md)).

### Planned optimizations

Active performance priorities ([docs/about/roadmap.md](../about/roadmap.md#objective-4-performance--optimization),
[slides-java.md](../../dev/presentations/FOSDEM_2027/slides-java.md)):

- `invokedynamic` inline caches with `SwitchPoint` invalidation for symbol-table
  mutations.
- Relaxing `volatile` on thread-confined scalars (only `threads::shared` proxies
  cross threads).
- Skipping unused per-call bookkeeping and shrinking generated bytecode to stay
  within C1/C2 inlining budgets.
- Compiling hot `eval`-created closures to JVM bytecode (issue #2591).

---

## Moose cold-start penalty and warm `eval STRING` performance

> **Question:** *"What is the cold-start penalty for a heavy Moose application
> on PerlOnJava compared to standard C Perl, and how does dynamic `eval`
> perform once the JIT warms up?"*

### Short answer

1. **Cold-start penalty is large — roughly 50× to 80× slower than C `perl`
   (several seconds vs. <0.1s).** Short-lived Moose CLI scripts belong on
   standard `perl`, not PerlOnJava; PerlOnJava is aimed at long-running
   services, embedded JSR-223 engines, or batch jobs where JVM startup is
   amortized.
2. **Warm `eval STRING` performance has two distinct regimes:**
   - **Compiling unique `eval` strings** is fast for a JVM language:
     **`0.27×–0.396×` of C `perl`**, roughly tied with or ahead of JRuby, and
     **`68.6×` faster than Groovy**.
   - **Repeatedly calling code generated inside `eval STRING`**: named subs
     (`eval 'sub foo { ... }'`) compile lazily to JVM classes and get HotSpot C2
     JIT optimization; **anonymous closures** (`eval 'sub { ... }'`, used by
     `Eval::Closure` and Moose `make_immutable`) currently remain on the
     register interpreter until issue #2591 is implemented.

### 1. Measured Moose cold-start timings

Local wall-clock measurements taken on commit `759574a11`, Temurin OpenJDK
`24.0.2+12`, Perl `v5.42.2`, macOS arm64 (3 runs per command, median reported):

| Command | Standard `perl` (median) | `./jperl` (median) | Ratio |
|---|---:|---:|---:|
| `-e 1` (bare startup) | `0.016s` | `0.704s` | `44×` |
| `-MMoose -e 1` (load Moose) | `0.073s` | `5.913s` | `81×` |
| `Moose` class (`Point`, 2 `Int` attrs) + `make_immutable` + `new` | `0.084s` | `6.747s` | `80×` |

**Measurement caveat:** The host was under heavy background load during this
measurement (load averages `17.85, 47.59, 135.71`), so absolute seconds on an
idle host will be somewhat lower. The order of magnitude (~0.5–0.7s bare JVM
boot and several seconds for Moose cold-start) is representative.

**Why Moose cold-start takes several seconds:**
Internal profiling shows that **ASM JVM class generation is only a minor
fraction (~1s) of Moose's startup cost**. Most of the latency comes from:

1. Booting the JVM and initializing the fat JAR (~0.6–0.7s).
2. Parsing and compiling Moose's large pure-Perl dependency tree (over 100 `.pm`
   files, including `Class::MOP::PurePerl` and `Package::Stash::PP`).
3. Running Moose's heavy compile-time metaprogramming (`BEGIN`, attribute/type
   registration, `make_immutable`) while HotSpot is still completely cold
   (tier-0/C1).

AppCDS / Project Leyden AOT caching is on the roadmap to reduce JVM startup
overhead, but PerlOnJava does not yet ship pre-warmed archives.

### 2. Warm `eval STRING` behavior

By default, `eval STRING` compiles directly to `InterpretedCode` using
per-callsite pooled symbol tables and caches
(`RuntimeCode.evalStringWithInterpreter`).

- **Eval-compilation throughput (warmed JVM, distinct source string on every
  iteration):**
  - Earlier low-load run ([three_engine_comparison.md](../../dev/bench/three_engine_comparison.md#results)):
    PerlOnJava achieved **201,193 ops/s** vs. Perl's **506,993 ops/s**
    (**`0.396×` perl**) and JRuby's **143,559 ops/s** (**`1.397×` JRuby**).
  - 2026-12-24 loaded-host run: PerlOnJava (`0.27×` perl) was essentially tied
    with JRuby (`0.28×` perl) and **`68.6×` faster** than Groovy 4.0.33
    (`0.004×` perl), which generates a JVM class per eval.
- **Execution speed of code *created* by `eval STRING` (such as Moose's
  `make_immutable`):**
  - **Named subs** declared inside `eval STRING` (`eval 'sub foo { ... }'`) are
    parsed eagerly and lazily compiled to JVM classes on first invocation in
    default JVM mode, so HotSpot C2 optimizes them normally once warm.
  - **Anonymous closures** returned by `eval STRING` (`eval 'sub { ... }'`),
    which is what `Eval::Closure`, `Sub::Quote`, and Moose's `make_immutable`
    generate, currently stay as `InterpretedCode`. HotSpot compiles the
    `BytecodeInterpreter` dispatch loop itself (dense opcodes `0..74` compiled
    to a `tableswitch`), giving predictable steady-state speed — roughly
    2.5–3× slower than JVM-compiled PerlOnJava — rather than per-closure C2
    native code. Compiling hot `eval`-generated closures to JVM classes is
    tracked under issue #2591.

## References

- [Three-Engine / Groovy Benchmark Report](../../dev/bench/three_engine_comparison.md)
- [Performance Improvements Handoff (Life Warmup & C1/C2 Analysis)](../../dev/design/performance-improvements-handoff.md)
- [Dynamic Scoping Architecture](../../dev/architecture/dynamic-scope.md)
- [Interpreter Optimization Results](../../dev/architecture/custom_bytecode/OPTIMIZATION_RESULTS.md)
- [Roadmap — Objective 4: Performance & Optimization](../about/roadmap.md#objective-4-performance--optimization)
