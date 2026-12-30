<!-- .slide: class="title" -->

# PerlOnJava

<div class="subtitle">Compiling Perl 5 to JVM bytecode:<br>dynamic scoping, eval, and closures</div>

<div class="byline">
Flavio S. Glock<br>
FOSDEM 2027 · Free Java devroom<br>
github.com/fglock/PerlOnJava
</div>

Note:
25-minute slot: 20 minutes of talk, 5 for questions. 21 slides. The dark statement slides take about 30 seconds each (the closing slide stays up for Q&A).
Audience: FOSDEM Free Java devroom — OpenJDK/JVM engineers, library/tooling authors, and senior Java developers. Knows the JVM deeply, may never have seen Perl, does not know this project.
Pacing for a tired room: each slide makes one point. On slides with an amber Question box at the bottom, ask the room, pause two seconds, then click to reveal the answer.

---

<!-- .slide: class="statement" data-background-color="#0b2f5c" -->

## Running Perl 5 on the JVM

<div class="lead">Perl has mutable closures, runtime <code>eval</code>, and no declared types. Compiling it to JVM bytecode comes down to three ideas.</div>

<div class="cards">
<div><div class="n">1 · Boxes</div>every Perl variable is a heap object</div>
<div><div class="n">2 · One call shape</div>every Perl function has the same Java signature</div>
<div><div class="n">3 · Two engines</div>JVM classes for hot code; an interpreter for <code>eval</code></div>
</div>

Note:
Give the room the whole map up front so nobody gets lost.
These three ideas come back at the mid-talk checkpoint and on the closing slide.

---

<!-- .slide: data-section="Perl" -->

## Perl in 60 seconds

For Java developers who have never written Perl:

```perl
my $name  = "FOSDEM";                  # $  one value (scalar)
my @rooms = ("Java", "Perl");          # @  a list (array)
my %talks = (Java => 1, Perl => 1);    # %  a map (hash)
sub greet { my ($who) = @_; return "Hello, $who!" }
print greet($name), "\n" if $name =~ /^FOS/;     # regex built into syntax
```

- **No declared types:** a value acts as a number or string depending on the operator.
- **Arguments arrive in one array** called `@_`.
- **CPAN** is Perl's Maven Central: >53,000 distributions, online since 1995.

<div class="takeaway">A dynamically typed language from 1987 with lists, maps, and regex in the syntax — and decades of production code.</div>

Note:
Do not rush this slide; it ensures everyone can read the code snippets that follow.
"my" declares a local variable. "print ... if ..." is a trailing condition.
CPAN figures from www.cpan.org on 2026-12-11: 53,503 distributions, 14,770 authors, online since October 1995.

---

## What PerlOnJava is

A **Perl 5 compiler and runtime written in Java** — it does not call or wrap the C `perl` binary.

```bash
./jperl -E 'say "Hello from the JVM"'
```

- **One JAR** on Linux, macOS, and Windows. Requires **Java 24+** (FFM API + virtual threads).
- Tracks *blead* (Perl 5's development branch); same CLI tools with a `j` prefix (`jperl`, `jcpan`, `jprove`).
- Independent free software, same license as Perl.

<div class="takeaway">JRuby runs Ruby on the JVM. PerlOnJava does the same for Perl 5.</div>

Note:
A clean-room second implementation of Perl 5 in Java.
Precision if asked about native code: Perl modules never build or load XS/JNI libraries and neither JNA nor JNR-POSIX is used; PerlOnJava's own OS calls use Java's Foreign Function & Memory API (JEP 454). Three bundled third-party Java libraries (sqlite-jdbc, snappy-java, zstd-jni) ship their own multi-platform JNI libraries inside the JAR (listed in META-INF/sbom/sbom.json).

---

<!-- .slide: data-section="Pipeline" -->

## How Perl source runs on the JVM

Perl has no separate build step: code runs during compilation (`BEGIN`) and can change how the rest of the file parses.

```text
Perl source ─► Lexer ─► Parser ─► AST
                                   ├──► ASM ─► JVM class ─► HotSpot JIT   (engine 1, default)
                                   └──► register bytecode ─► Java loop    (engine 2, eval & huge subs)
```

- **Direct bytecode via ASM** — no Java source is generated or passed to `javac`.
- **Both engines share one runtime** (scalars, arrays, hashes, I/O, regex) and call each other transparently.

<div class="takeaway">Every script compiles at startup, directly from AST to JVM bytecode or register opcodes.</div>

Note:
The predecessor, Perlito5, generated Java source and invoked javac, making startup and eval slow.
If asked why ASM instead of JDK 24's Class-File API (JEP 484): code generation started before JEP 484 finalized, and ASM's Tree API is also used for local slot coalescing.

---

<!-- .slide: data-section="Mechanisms" -->

<div class="kicker">Idea 1 · Boxes</div>

## Every Perl variable is a heap object

In Perl, you can take a reference to a local variable and mutate it through that reference:

```perl
my $x = "10";      # string
my $y = $x + 5;    # used as a number: 15
my $r = \$x;       # reference to the variable itself
$$r = "ten";       # $x is now "ten"
```

```java
class RuntimeScalar { int type; Object value; ... }   // one heap box per variable
```

<div class="ask">Why can’t <code>$x</code> live in a plain JVM local variable slot?</div>

<div class="answer fragment">A JVM local slot has no address. Because <code>$x</code> can be referenced, aliased, and captured, it needs <strong>object identity</strong> on the heap.</div>

Note:
"Scalar" is Perl's term for a single-value variable.
In RuntimeScalar.java, type and value are currently volatile fields; integer fast paths are small methods HotSpot can inline, but volatile constrains C2 load/store hoisting in loops.
Escape analysis removes some boxes, but not those stored in argument arrays or closures.

---

<div class="kicker">Idea 1 · Boxes</div>

## Closures share the box, not a copied value

In Java, a lambda captures a value, so the variable must be effectively final. In Perl, closures capture the mutable variable itself:

```perl
sub make_counter {
    my $count = 0;                               # allocates one RuntimeScalar box
    return (sub { ++$count }, sub { $count });   # two closures pointing to that box
}
my ($inc,  $get)  = make_counter();
my ($inc2, $get2) = make_counter();              # a second call allocates a second box
$inc->() for 1 .. 3;
say $get->(), " ", $get2->();
```

<div class="ask"><code>make_counter</code> has already returned. What does the last line print?</div>

<div class="answer fragment"><strong>3 0</strong>. Each <code>my</code> allocates a new box; each closure is a generated object holding a field reference to that box.</div>

Note:
Java developers emulate mutable capture with a one-element array (Object[1]) or AtomicReference.
Subtlety for C2 engineers if asked: unlike a plain local Object[1], RuntimeScalar's type and value fields are currently volatile, which blocks C2 from hoisting repeated reads/writes out of loops. Because ordinary Perl lexicals are confined to one PerlRuntime thread (only threads::shared proxies cross threads), relaxing volatile on thread-confined scalars is a concrete optimization target.
Each anonymous sub becomes a generated class implementing CloneablePerlSubroutine, receiving captured RuntimeScalar boxes in its constructor. This also works across compilation units when string eval captures enclosing variables.

---

<div class="kicker">Idea 2 · One call shape</div>

## Every Perl function has the same Java signature

```perl
sub add { my ($a, $b) = @_; return $a + $b }
```

```java
public class anon4 implements PerlSubroutine {   // generated at run time
    public RuntimeList apply(RuntimeArray args, int context) { ... }
}
```

| Perl rule | Java signature |
|---|---|
| Arguments are *aliases* to the caller's variables (`@_`) | `RuntimeArray args` |
| Callers can ask for void, one value, or a list (`wantarray`) | `int context` |
| Any sub can return zero, one, or many values | returns `RuntimeList` |

<div class="ask">Why not compile <code>add</code> to <code>long add(long a, long b)</code>?</div>

<div class="answer fragment">Because assigning to <code>$_[0]</code> mutates the caller’s variable, and any sub can return a list. One uniform signature is always correct — and it is our main call-speed bottleneck.</div>

Note:
Generated classes implement CloneablePerlSubroutine (extending PerlSubroutine), so calls use direct invokeinterface rather than reflection.
Remember this signature: the performance slides come back to it.

---

<div class="kicker">Idea 3 · Two engines</div>

## `eval` compiles new Perl strings at run time

Perl libraries (ORMs, templates, object systems) build code as strings and compile them while the program is running:

```perl
my $factor = 3;
my $triple = eval 'sub { $_[0] * $factor }';   # compiled now; captures $factor
say $triple->(14);                             # 42
```

Notice the string sees the enclosing local variable `$factor` — so the compiler must stay live with the symbol table of outer scopes.

<div class="ask">What happens if every one-shot <code>eval</code> string becomes a new JVM class?</div>

<div class="answer fragment">You pay class generation, loading, bytecode verification, Metaspace, and cold tier-0 execution — for code that usually runs <strong>once</strong>.</div>

Note:
If asked about Lookup.defineHiddenClass: hidden classes help class unloading, but still pay class generation, verification, and cold startup on every one-shot eval. Skipping JVM class creation avoids all of it.

---

<div class="kicker">Idea 3 · Two engines</div>

## A second engine skips JVM class loading

Alongside ASM, PerlOnJava compiles the same AST to a **register-based bytecode interpreter** written in Java:

| Where JVM classes hurt | What engine 2 (interpreter) does |
|---|---|
| One-shot `eval` strings | Compiles to a compact opcode array — no class loading |
| Subs over the JVM's **64 KB** method limit | Runs without JVM class-file size limits |
| Computed jumps (`goto EXPR`) | Register-based: no operand stack to clean up on unwind |

<div class="takeaway">HotSpot pairs an interpreter with JIT compilers. PerlOnJava does the same, one layer above HotSpot.</div>

Note:
Both engines share the full runtime and call each other transparently.
On eval-string compilation (2026-12-24 run), the interpreter reaches 0.27x perl — matching JRuby (0.28x) and 68.6x Groovy (0.004x), which generates JVM classes for eval. The chart is four slides ahead.

---

<div class="kicker">Supporting rule 1</div>

## Dynamic scoping: `local`

<div class="define"><strong>Dynamic scoping:</strong> temporarily replace a global variable for the current block and everything it calls; restore the old value on exit.</div>

```perl
our $level = 0;
sub report { say "level is $level" }
sub nested { local $level = $level + 1; report() }   # temporary value
nested();
report();
```

Implemented with a **save stack** — like `try`-with-resources or Java's `ScopedValue`, but mutable and usable on any global, array slot, or map entry.

<div class="ask">What do the two calls print?</div>

<div class="answer fragment"><strong>level is 1</strong>, then <strong>level is 0</strong>. <code>report</code> never mentions <code>nested</code>, yet it sees the temporary value until the block unwinds.</div>

Note:
"our" declares a package global. Perl's built-in globals rely on local: input separator $/, signal handlers %SIG, regex captures.
Cost: every scope exit checks whether the save stack grew, even when local was not used.

---

<div class="kicker">Supporting rule 2</div>

## Deterministic destructors on a tracing GC

<div class="define"><strong>DESTROY:</strong> a Perl destructor that must run the exact moment the last reference to an object disappears.</div>

```perl
{
    my $lock = Lock->new;     # prints "acquire"
    say "working";
}                             # last reference to $lock ends here
say "after the block";
```

**Solution: selective reference counting over the JVM GC.** Only objects whose class defines `DESTROY` (plus weak-ref targets) are counted; ordinary objects and their cycles stay on the JVM's tracing GC.

<div class="ask">Java has no deterministic finalizers. When must <code>"release"</code> print?</div>

<div class="answer fragment">At the closing brace — <strong>before</strong> <code>"after the block"</code>. Neither deprecated finalizers nor <code>Cleaner</code> give this timing.</div>

Note:
Follows hybrid-collector ideas (Bacon et al. 2004; Blackburn & McKinley 2003), partitioned per class.
Cost: reference assignments and scope exits include a fast check that short-circuits for untracked objects.

---

<!-- .slide: class="statement" data-background-color="#0b2f5c" -->

<div class="kicker">Checkpoint</div>

## How Perl maps onto the JVM

<div class="cards">
<div><div class="n">1 · Boxes</div>Every variable is a heap object so it can be referenced and captured.</div>
<div><div class="n">2 · One call shape</div>Every sub implements <code>apply(RuntimeArray, int)</code> returning <code>RuntimeList</code>.</div>
<div><div class="n">3 · Two engines</div>JVM classes for hot code; a register interpreter for <code>eval</code> and huge subs.</div>
</div>

Plus two runtime mechanisms: a **save stack** for `local`, and **selective reference counting** for `DESTROY`.

<div class="lead">That gives correct Perl semantics. Next: how fast is it?</div>

Note:
Pause here so anyone who drifted off can rejoin cleanly.
Ask for a quick show of hands before clicking: faster or slower than C perl?

---

<!-- .slide: data-section="Performance" -->

## Performance, measured

Throughput relative to C `perl` (`1.0`). Longer bar = faster.

<div class="bars baseline">
<div class="w">Numeric loop</div><div class="pair"><div class="bar" style="--v:0.21"><span>0.21</span></div><div class="bar other" style="--v:1.49"><span>1.49</span></div></div>
<div class="w">Call a closure</div><div class="pair"><div class="bar" style="--v:0.08"><span>0.08</span></div><div class="bar other" style="--v:2.87"><span>2.87</span></div></div>
<div class="w">Method call, object state</div><div class="pair"><div class="bar" style="--v:0.11"><span>0.11</span></div><div class="bar other" style="--v:4.50"><span>4.50</span></div></div>
<div class="w">String operations</div><div class="pair"><div class="bar" style="--v:0.23"><span>0.23</span></div><div class="bar other" style="--v:1.81"><span>1.81</span></div></div>
<div class="w">Regex capture</div><div class="pair"><div class="bar" style="--v:0.26"><span>0.26</span></div><div class="bar other" style="--v:1.26"><span>1.26</span></div></div>
<div class="w hl">Compile an <code>eval</code> string</div><div class="pair hl"><div class="bar" style="--v:0.27"><span>0.27</span></div><div class="bar other" style="--v:0.28"><span>0.28</span></div></div>
</div>

<div class="legend"><i></i>PerlOnJava <i class="other"></i>JRuby <i class="line"></i> perl = 1.0</div>

<p class="small muted">Warm JVM, startup excluded, checksum-verified. Perl 5.42.2, JRuby 10.1.3.1, Temurin 24.0.2, macOS arm64 (2026-12-24; loaded host). Source: dev/bench/three_engine_comparison.md.</p>

<div class="takeaway">JRuby leads the five compiled workloads. On string <code>eval</code>, our interpreter matches JRuby (0.27× vs 0.28×) — and beats Groovy’s class-generating <code>eval</code> by 69×.</div>

Note:
Say the numbers plainly. The audience respects honest numbers more than excuses.
Point at the bottom row: string eval runs on engine 2 (the interpreter), which is its expected backend — avoiding JVM class loading puts PerlOnJava essentially tied with JRuby (0.98x, 95% CI 0.95–1.01) and 68.6x faster than Groovy 4.0.33 (0.004x perl) in the same 2026-12-24 paired run.
The host was heavily loaded. Usual cross-language microbenchmark caveats apply.

---

## Why PerlOnJava is slower today

Two technical causes — not the JVM itself:

<div class="cols">
<div>

### 1 · Perl semantics per call

- **Boxed scalars:** heap `RuntimeScalar` objects (no primitive `long` locals)
- **Aliased calls:** `@_` aliases, calling context, `RuntimeList` return
- **Scope hooks:** `local` unwind and deterministic `DESTROY` checks
- **Hash objects:** `$self->{x}` is a map lookup, not an indexed slot

</div>
<div>

### 2 · Missing JVM specializations

- **No `invokedynamic` caches:** megamorphic `apply()` blocks C2 inlining
- **Escaping allocations:** per-call `RuntimeArray` / `RuntimeList` containers
- **Unconditional bookkeeping:** call setup runs even when unused
- **Large methods:** generated `apply()` hits C1/C2 size budgets

</div>
</div>

<div class="takeaway">Next: profile with JFR, add <code>invokedynamic</code> caches, skip unused call hooks, and keep methods C2-friendly.</div>

Note:
Pacing: 30-second scan — do not read all 8 bullets aloud. Highlight just two: boxed scalars and megamorphic apply(). Save time for the next slide (actual bytecode + HotSpot C2) and the fork() continuation slide.
Look back at the chart: closure (0.08x) and method (0.11x) are slowest because they pay full per-call setup, megamorphic dispatch, and hash lookup on every iteration.
Project rule: speed claims require repeatable, checksum-verified paired measurements; benchmark-only hacks are rejected. Issues 1196 and 1846.

---

## What HotSpot sees when Perl runs

Excerpt from `jperl --disassemble` for `sub add { my ($a, $b) = @_; return $a + $b }`:

```text
NEW          RuntimeList                            // build @_ list
INVOKESTATIC RuntimeCode.materializeJvmArguments    // alias caller args
INVOKESTATIC MortalList.flushStatementBoundary      // statement DESTROY check
INVOKESTATIC MathOperators.add                      // boxed $a + $b (not LADD)
INVOKESTATIC MortalList.deferDecrementIfNotCaptured // scope-exit DESTROY check
```

| Where Perl runs | What HotSpot C2 can (and cannot) do |
|---|---|
| **Direct JVM call** | Normal `apply()` method — C2 can JIT-compile and inline it. |
| **Dynamic / closure call** | Shared `PerlSubroutine.apply` turns megamorphic without `invokedynamic`. |
| **Huge subs & engine 2** | >8 KB hits HotSpot’s default huge-method cap (`jperl` sets `-XX:-DontCompileHugeMethods`); >64 KB → engine 2, where C2 sees only the Java loop. |

<div class="takeaway">Valid bytecode is only step one; speed requires small, monomorphic, escape-friendly generated methods.</div>

Note:
Real disassembly excerpt from jperl --disassemble on sub add { my ($a, $b) = @_; return $a + $b }. Even a two-line function allocates RuntimeList containers, checks MortalList twice for DESTROY, and dispatches addition through a boxed helper.
Keep the distinction clear between JVM class-file hard limits (64 KB per method, handled by block extraction + interpreter fallback) and HotSpot C1/C2 heuristics (DontCompileHugeMethods = 8,000 bytes, FreqInlineSize = 325 bytes, MaxInlineLevel = 15). Because generated subs and frontend methods can exceed 8 KB, the jperl launcher explicitly sets -XX:-DontCompileHugeMethods and -XX:C1MaxInlineSize=20 (embedded JSR-223 callers get stock JVM defaults unless they pass those flags).
Concrete example from profiling: an 8.3 KB bit-packed Game of Life kernel (examples/life_bitpacked.pl) bailed out of C1 with "out of virtual registers" under default C1MaxInlineSize=35, staying interpreted for ~3 seconds — once compiled (or with C1MaxInlineSize=20), C2 steady-state throughput beats C perl (~71 vs ~46 Mcells/s).
Unlike Graal/Truffle, standard HotSpot does not partially evaluate the Java interpreter loop per Perl closure.

---

<!-- .slide: data-section="Bridges" -->

## Replacing Perl’s C extensions with Java

<div class="define"><strong>XS:</strong> Perl’s C-extension API (like JNI in Java). Many popular CPAN modules rely on it.</div>

A JVM cannot load Perl's C shared libraries. When a Perl module asks for its C part, PerlOnJava loads a **Java class** behind the same Perl API:

```perl
use DBI;    # Perl's standard database API — backed by JDBC in PerlOnJava
my $dbh = DBI->connect("dbi:SQLite:dbname=:memory:", "", "", { RaiseError => 1 });
$dbh->do("CREATE TABLE talks (title TEXT, minutes INT)");
$dbh->do("INSERT INTO talks VALUES (?, ?)", undef, "PerlOnJava", 25);
```

- PerlOnJava’s own OS/POSIX calls (`stat`, `fcntl`, `ioctl`, PTYs) use Java’s **FFM API (JEP 454)** — no JNI or `sun.misc.Unsafe` in our runtime.

<div class="takeaway">Unmodified Perl code talks to any JDBC driver on the classpath, and to the OS via standard JDK FFM.</div>

Note:
SQLite is bundled; PostgreSQL, MySQL, Oracle, and others work by adding the JDBC driver JAR.
Same pattern for JSON, DateTime, digests, compression, XML: Java libraries behind the Perl API.
Migrating PerlOnJava's POSIX layer from JNR-POSIX to FFM (JEP 454) removed our own sun.misc.Unsafe usage; the jperl launcher still passes --sun-misc-unsafe-memory-access=allow for transitive third-party libraries and --enable-native-access=ALL-UNNAMED for FFM.

---

## Calling Perl from a Java application

Standard Java Scripting API (**JSR-223**) — add the JAR with `--enable-native-access=ALL-UNNAMED`:

```java
import javax.script.*;

ScriptEngine perl = new ScriptEngineManager().getEngineByName("perl");

Object result = perl.eval("2 + 2");                  // "4"
perl.eval("print join(', ', sort qw(pear apple fig)), qq{\\n}");
```

- **Isolated & compilable:** each `ScriptEngine` owns its own `PerlRuntime`; `Compilable.compile()` lets callers reuse compiled scripts.
- **Virtual threads:** `jperl` defaults to virtual threads; embedded callers opt in via `-Djperl.thread.mode=virtual`.
- **Not bridged yet:** `ScriptEngine.put()` bindings and custom `ScriptContext` I/O streams.

<div class="takeaway">Legacy Perl scripts that nobody wants to rewrite can run as an embedded library inside a Java service.</div>

Note:
State the missing put() binding and ScriptContext I/O bridges openly, and mention --enable-native-access=ALL-UNNAMED so nobody hits a surprise JEP 472 warning when trying it live.
This is the "Revivify" theme from the abstract: giving existing Perl software a new place to run on the JVM.

---

<!-- .slide: data-section="Status" -->

## How we verify compatibility

Perl has no formal specification — **Perl's own tests and CPAN are the specification**:

<div class="figure">
<div><div class="n">575 / 575</div><div class="l">selected Perl core test files with 0 unexpected failures (2026-10-03)</div></div>
<div><div class="n">680,762</div><div class="l">planned checks in those files (10,335 skipped)</div></div>
<div><div class="n">73.4%</div><div class="l">of a random 10,000-module CPAN sample pass their own tests (5,606 of 7,634; 2026-12-25)</div></div>
</div>

- Continuously tested; both passes and failures are published in the repository.
- Ships a **CycloneDX SBOM** inside the JAR (`META-INF/sbom/sbom.json`). **Not a sandbox** — isolate untrusted Perl in a container.
- **AI-assisted development:** commits are labeled and human-reviewed (`AI_POLICY.md`); correctness is gated by the test suites above.

<div class="takeaway">Every compatibility number is a dated, reproducible measurement — not a claim of 100% parity.</div>

Note:
Core snapshot dated 2026-10-03 (575 of 589 imported files; exclusions and skipped/TODO counts documented in docs/reference/testing.md); CPAN report dated 2026-12-25. Refresh both before the talk.
Real-world CPAN stacks that run: Moose, DBIx::Class, Catalyst, Mojolicious, Dancer2.
Thread modules are a separate suite: 64 files, 1,891 assertions, passing unmodified on both engines.

---

## The open problem: Unix `fork()` on the JVM

<div class="define"><strong>Unix fork():</strong> duplicates a running process mid-function. Parent and child both continue from the line right after <code>fork()</code>, with separate copies of memory.</div>

On the JVM, we cannot fork the OS process — so we must emulate `fork()` on a **new Java thread** (just as Perl does on Windows):

- **Cloning memory already works:** Perl's `threads` support already snapshots `PerlRuntime`.
- **What is missing:** the new Java thread starts with an empty Java stack — it cannot resume inside the middle of the parent's active call stack.
- **Planned design (not yet built):** store Perl call frames on the heap and split compiled JVM methods into resumable segments at call/`fork` points.

<div class="ask">Why can’t we just copy the parent thread’s JVM stack?</div>

<div class="answer fragment">Standard Java provides no API to duplicate live JVM frames — so resumable Perl frames must live on the heap. If you have built continuations on the JVM, please talk to me after this session.</div>

Note:
Issue 1144 and dev/design/fork_continuation.md. This is our largest remaining compatibility gap; say so plainly.
Explicitly avoids hacking internal Loom Continuation APIs.
Async/await (Future::AsyncAwait) already uses suspension/resumption in the bytecode interpreter, which is related experience, though fork needs full-call-chain cloning across both engines.

---

<!-- .slide: class="statement" data-background-color="#0b2f5c" -->

## Perl on the JVM: three ideas

<div class="cards">
<div><div class="n">1 · Boxes</div>Every variable is a heap object that can be referenced and captured.</div>
<div><div class="n">2 · One call shape</div>Every sub is <code>apply(args, context)</code> returning a list.</div>
<div><div class="n">3 · Two engines</div>JVM classes for hot code; an interpreter for <code>eval</code> and huge subs.</div>
</div>

Open JVM problem: emulating Unix `fork()` — how to clone a running Perl call stack onto a new Java thread and resume mid-function.

<div class="lead"><strong>github.com/fglock/PerlOnJava</strong><br><code>git clone</code>, <code>make</code>, <code>./jperl -E 'say "hello"'</code></div>

Note:
Leave this slide up during questions.
Security: behaviour is verified by upstream Perl and CPAN tests; contents by META-INF/sbom/sbom.json; reports go through SECURITY.md. Not a sandbox; taint mode is not a primary security control; only the latest release gets fixes. AI-assisted commits are labelled and human-reviewed (AI_POLICY.md).
Likely Free Java questions:
- Why not Truffle/GraalVM: runs as one JAR on any standard OpenJDK.
- Why Java 24+: FFM API (JEP 454) without Unsafe warnings + Java 24 virtual threads.
- Why ASM vs JDK Class-File API (JEP 484): started before JEP 484 finalized + ASM Tree API for local slot coalescing.
- Why not Lookup.defineHiddenClass for eval: still pays class generation/verification on one-shot eval.
- Groovy benchmark: 2026-12-24 paired run in dev/bench/three_engine_comparison.md (Groovy leads the 5 JIT workloads; PerlOnJava's interpreted eval-string ran at 68.6x Groovy's throughput).
- Startup time / Leyden / GraalVM native image: startup is not measured in the warm benchmark shown, so do not quote a figure for it.
