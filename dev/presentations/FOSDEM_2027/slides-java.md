<!-- .slide: class="title" -->

# PerlOnJava

<div class="subtitle">Compiling Perl 5 to JVM bytecode:<br>dynamic scoping, eval, and closures</div>

<div class="byline">
Flavio S. Glock<br>
FOSDEM 2027 · Free Java devroom<br>
github.com/fglock/PerlOnJava
</div>

Note:
25-minute slot: 20 minutes of talk, 5 for questions. 21 slides. The two dark slides take about 30 seconds each.
Audience: knows the JVM well, may never have seen Perl, does not know this project.
Pacing for a tired room: ask the question on the amber boxes, wait two seconds, then click to reveal the answer.

---

<!-- .slide: class="statement" data-background-color="#0b2f5c" -->

## If you have built OpenSSL or the Linux kernel, you have run Perl.

<div class="lead">It is on almost every Unix machine. Nobody designed it to run on a JVM.</div>

<div class="cards">
<div><div class="n">1 · Boxes</div>what a Perl variable becomes</div>
<div><div class="n">2 · One call shape</div>what a Perl subroutine becomes</div>
<div><div class="n">3 · Two engines</div>how code that appears at run time gets executed</div>
</div>

Three ideas. If you remember only these three, you have understood the talk.

Note:
Open with hands: who has written Perl? Who has a Perl script somewhere in a build or deploy pipeline they would rather not touch?
OpenSSL's Configure script and many Linux kernel build scripts are Perl.
Say the three ideas aloud. They come back on the checkpoint slide and on the last slide.

---

<!-- .slide: data-section="Perl" -->

## Perl in 60 seconds

```perl
my $name  = "FOSDEM";                  # $  one value
my @rooms = ("Java", "Perl");          # @  a list
my %talks = (Java => 1, Perl => 1);    # %  a map
sub greet { my ($who) = @_; return "Hello, $who!" }
print greet($name), "\n" if $name =~ /^FOS/;     # regex is part of the syntax
```

- A dynamic language from 1987. **No declared types**: a value is a number or a string depending on how you use it.
- The prefix says *how many* values, not what type: `$` one, `@` a list, `%` a map.
- `sub` defines a function. Arguments arrive in one array called `@_`.
- **CPAN** is its Maven Central: more than 53,000 distributions from more than 14,000 authors, online since 1995.

<div class="takeaway">Think of a dynamically typed language with lists, maps, and regex built into the syntax, and almost forty years of production code.</div>

Note:
This slide exists so that nobody is lost for the next fifteen minutes. Do not rush it.
"my" declares a local variable. "print ... if ..." is a statement with a trailing condition.
CPAN figures from www.cpan.org on 2026-12-11: 53,503 distributions, 14,770 authors, online since October 1995. The module count shown there on that date (34,005,148) looks implausible, so it is not quoted. A distribution is a released package, like a Maven artifact.

---

## What PerlOnJava is

A **Perl 5 compiler and runtime written in Java**. Perl source goes in, JVM classes come out.

```bash
./jperl -E 'say "Hello from the JVM"'
```

- One JAR, no native code. The same file runs on Linux, macOS, and Windows. Java 24 or later.
- Follows *blead*, the development branch of Perl 5.
- The tools have the same names as Perl's, with a `j` in front: `jperl`, `jcpan`, `jprove`, `jperldoc`.
- Independent free software, same license as Perl.

<div class="takeaway">JRuby runs Ruby on the JVM. PerlOnJava does the same for Perl. The <code>perl</code> binary is not used.</div>

Note:
Not a wrapper, not JNI around the C implementation. A second implementation of the language.

---

<!-- .slide: data-section="Pipeline" -->

## The pipeline

```text
Perl source
    │  Lexer            tokens
    │  Parser           abstract syntax tree (AST)
    ▼
   AST ──► ASM ──► JVM class ──► class loader ──► HotSpot JIT      engine 1 (default)
    │
    └────► register bytecode ──► interpreter loop                  engine 2

Both engines call the same runtime library: scalars, arrays, hashes, I/O, regex.
```

- **No Java source is generated.** Bytecode is written directly with ASM.
- **Compilation happens at run time**, every time a script starts. There is no build step.
- This is required: Perl code can run *during* compilation and change how the rest of the file is parsed.

<div class="takeaway">It works as if <code>javac</code> and the class loader ran every time the program starts.</div>

Note:
The predecessor, Perlito5, generated Java source and called the Java compiler. That made startup and eval slow, which is why this project writes bytecode directly.
Engine 2 gets its own slide.

---

<!-- .slide: data-section="Mechanisms" -->

<div class="kicker">Idea 1 · Boxes</div>

## A Perl variable is a box: a heap object, not a value

```perl
my $x = "10";      # a string
my $y = $x + 5;    # used as a number: 15
my $r = \$x;       # a reference to the variable itself
$$r = "ten";       # $x is now "ten"
```

```java
class RuntimeScalar { int type; Object value; ... }   // one heap object per variable
```

<div class="ask">Why not keep <code>$x</code> in a JVM local variable slot?</div>

<div class="answer fragment">Because it can be referenced, aliased, and captured. It needs <strong>identity</strong>, and a local slot has none.</div>

<div class="takeaway">A Perl <code>my $x</code> behaves like an <code>AtomicReference&lt;Object&gt;</code>, not like a Java local variable.</div>

Note:
"Scalar" is the Perl word for the single-value variable.
The type tag is checked on each operation. The integer case is a short method HotSpot can inline; everything else takes a slow path.
Escape analysis removes some boxes, but not the ones stored in an argument array.

---

<div class="kicker">Idea 1 · Boxes</div>

## Closures capture the box, not the value

```perl
sub make_counter {
    my $count = 0;
    return (sub { ++$count }, sub { $count });   # two closures, one variable
}
my ($inc,  $get)  = make_counter();
my ($inc2, $get2) = make_counter();              # a second call
$inc->() for 1 .. 3;
say $get->(), " ", $get2->();
```

<div class="ask">What does the last line print?</div>

<div class="answer fragment"><strong>3 0</strong>. <code>$inc</code> and <code>$get</code> share one <code>$count</code>; the second call got its own.</div>

- A Java lambda captures **values**, so they must be effectively final. A Perl closure captures the **variable**.
- The variable is **closed over**: it outlives the call that created it. Private state without a class.

<div class="takeaway">Each run of <code>my</code> allocates a new box; a closure is an object holding references to boxes.</div>

Note:
After make_counter returns, $count has no name anywhere in the program, yet it is alive and mutable.
Java programmers get the same effect by hand with a one-element array or an AtomicInteger.
Each anonymous sub is its own generated class. This also works across compilation units: code compiled later by eval captures variables of code compiled earlier.

---

<div class="kicker">Idea 2 · One call shape</div>

## A Perl subroutine becomes a class with one method

```perl
sub add { my ($a, $b) = @_; return $a + $b }
```

```java
public class anon4 {                       // generated at run time
    public RuntimeList apply(RuntimeArray args, int context) { ... }
}
```

<div class="ask">Why not <code>long add(long a, long b)</code>?</div>

| Perl rule | Consequence |
|---|---|
| Arguments are *aliases* of the caller's variables, in one array | One `RuntimeArray` parameter |
| A sub returns zero, one, or many values | Returns a `RuntimeList` |
| A sub can ask whether the caller wants one value or a list | `int context` parameter |

<div class="takeaway">Every Perl call has the same shape. This is simple and always correct. It is also the main reason calls are slow, as the performance slides show.</div>

Note:
Aliasing: assigning to $_[0] inside the sub changes the caller's variable, so arguments cannot be passed by value.
Context: "return wantarray ? @list : $count" is ordinary Perl.
The signature is the real one from jperl --disassemble. Remember this slide: the performance slides come back to it.

---

## Dynamic scoping: `local`

<div class="define"><strong>Dynamic scoping:</strong> a temporary value for a global variable, seen by everything called until the current block exits. Then the old value comes back.</div>

```perl
our $level = 0;
sub report { say "level is $level" }
sub nested { local $level = $level + 1; report() }
nested();
report();
```

<div class="ask">What do the two calls print?</div>

<div class="answer fragment"><strong>level is 1</strong>, then <strong>level is 0</strong>. <code>report</code> does not mention <code>nested</code>, but it saw the value that <code>nested</code> set.</div>

Implementation: a **save stack**. `local` pushes the old value; every scope exit, normal or by exception, pops back to the height it had on entry.

<div class="takeaway">Similar to <code>try</code>-with-resources and to Java's <code>ScopedValue</code>, but it works for any global variable, array element, or map entry.</div>

Note:
"our" declares a global. Perl's built-in variables rely on this: the input separator, signal handlers, the regex capture groups.
Cost: scope entry and exit do bookkeeping even when the sub does not use local, because a callee might.

---

<div class="kicker">Idea 3 · Two engines</div>

## `eval` of a string: the compiler is called at run time

```perl
my $factor = 3;
my $triple = eval 'sub { $_[0] * $factor }';   # a string, compiled now
say $triple->(14);                             # 42
```

Perl programs do this very often: accessor generators, template engines, object systems.

<div class="ask">What does it cost to turn each of those strings into a JVM class?</div>

<div class="answer fragment">Define a class, load it, verify it, keep it in metaspace, and start it in the JVM's interpreter, not yet optimised. And most <code>eval</code> code runs <strong>once</strong>.</div>

<div class="takeaway">For code that runs once, generating a JVM class costs more time than it saves.</div>

Note:
The string sees the surrounding variables: $factor is captured by the code compiled from the string.
The compiler therefore stays available for the whole run, with the symbol table of every enclosing scope.

---

<div class="kicker">Idea 3 · Two engines</div>

## So there is a second engine

A **register-based bytecode interpreter**, written in Java, built from the same AST.

| Problem with JVM classes | What the interpreter does |
|---|---|
| `eval` of a string must define and load a class | Compiles to a compact array of opcodes, no class |
| A JVM method is limited to 64 KB of bytecode; generated Perl subs exceed it | No size limit; automatic fallback |
| New code starts slowly | Starts executing immediately |

- Both engines share the whole runtime and call each other. A program cannot detect which engine ran a sub.
- It uses registers, not an operand stack: after a non-local jump in Perl, there is no stack to clean up.

<div class="takeaway">HotSpot combines an interpreter with compilers. PerlOnJava does the same, one level above HotSpot.</div>

Note:
On eval-string compilation PerlOnJava measured 1.4 times JRuby's throughput. It is the one workload where it leads; the chart is three slides ahead.

---

## Destructors on a tracing garbage collector

<div class="define"><strong>DESTROY:</strong> a method Perl calls at the exact moment the last reference to an object is removed. Programs depend on this timing.</div>

```perl
{
    my $lock = Lock->new;     # prints "acquire"
    say "working";
}
say "after the block";
```

<div class="ask">The JVM has no deterministic finalization. When must "release" be printed?</div>

<div class="answer fragment">At the closing brace, before "after the block". Not at the next GC.</div>

**Our choice: selective reference counting over the JVM's GC.** Only objects whose class defines `DESTROY`, and targets of weak references, are counted. Everything else is an ordinary Java object.

<div class="takeaway">Like <code>try</code>-with-resources, but the language calls <code>close()</code> for you, even if the object was stored somewhere else.</div>

Note:
Finalizers are deprecated and Cleaner runs whenever the GC gets to it; neither gives the timing.
This follows the hybrid collector literature: Bacon, Cheng, Rajan 2004; Blackburn and McKinley 2003. The partition is per class, not per generation.
Cost: every reference assignment and scope exit has a check, even when it is a no-op.

---

<!-- .slide: class="statement" data-background-color="#0b2f5c" -->

<div class="kicker">Checkpoint</div>

## Three ideas so far

<div class="cards">
<div><div class="n">1 · Boxes</div>Every variable is a heap object with identity, so it can be referenced and captured.</div>
<div><div class="n">2 · One call shape</div><code>apply(RuntimeArray, int)</code> returns a <code>RuntimeList</code>. Always.</div>
<div><div class="n">3 · Two engines</div>JVM classes for code that runs many times; an interpreter for <code>eval</code> and very large subs.</div>
</div>

And two supporting mechanisms: a **save stack** for `local`, and **selective reference counting** for `DESTROY`.

<div class="lead">All of this gives correct behaviour. Next question: how fast is it?</div>

Note:
Pause here. This slide is for anyone who stopped listening: they can follow the talk again from this point.
Ask for a guess before the next slide: faster or slower than the C implementation of Perl?

---

<!-- .slide: data-section="Cost" -->

## Performance, measured

Throughput relative to the C implementation of Perl. A longer bar is faster.

<div class="bars baseline">
<div class="w">Numeric loop</div><div class="pair"><div class="bar" style="--v:0.24"><span>0.24</span></div><div class="bar other" style="--v:1.64"><span>1.64</span></div></div>
<div class="w">Call a closure</div><div class="pair"><div class="bar" style="--v:0.14"><span>0.14</span></div><div class="bar other" style="--v:3.09"><span>3.09</span></div></div>
<div class="w">Method call, object state</div><div class="pair"><div class="bar" style="--v:0.29"><span>0.29</span></div><div class="bar other" style="--v:4.52"><span>4.52</span></div></div>
<div class="w">String operations</div><div class="pair"><div class="bar" style="--v:0.27"><span>0.27</span></div><div class="bar other" style="--v:1.87"><span>1.87</span></div></div>
<div class="w">Regex capture</div><div class="pair"><div class="bar" style="--v:0.27"><span>0.27</span></div><div class="bar other" style="--v:1.69"><span>1.69</span></div></div>
<div class="w">Compile an <code>eval</code> string</div><div class="pair"><div class="bar" style="--v:0.40"><span>0.40</span></div><div class="bar other" style="--v:0.28"><span>0.28</span></div></div>
</div>

<div class="legend"><i></i>PerlOnJava <i class="other"></i>JRuby <i class="line"></i> perl = 1.0</div>

<p class="small muted">Warm JVM, startup excluded, checksum-verified. Perl 5.42.2, JRuby 10.1.3.0, Temurin 24.0.2, macOS arm64. Six synthetic microbenchmarks. They do not predict the speed of an application. Source: dev/bench/three_engine_comparison.md.</p>

<div class="takeaway">PerlOnJava is 2.5 to 7 times slower than perl. JRuby is faster than perl. Same JVM. Why?</div>

Note:
Say the number plainly. The audience will respect a clear number more than an excuse.
Point at the last row: the second engine is why eval is the one place PerlOnJava leads JRuby.
The Perl and Ruby workers express the same operations in their own language; usual cross-language caveats.

---

## Why JRuby is faster, and what we do about it

<div class="cols">
<div>

### Perl requires more work on every call

- Arguments are **aliases** in an array; Ruby passes references
- Every call carries a **context** and may return a list
- Scope exit unwinds **`local`** and runs **destructors** at the exact moment
- Objects are **maps with string keys**; Ruby instance variables are indexed slots

</div>
<div>

### The implementation is younger

- JRuby: about 20 years, and its team helped to design `invokedynamic`
- PerlOnJava: less than three years; correctness had priority
- Calls go through a runtime entry point that the JIT does not inline
- One global method cache, not one per call site

</div>
</div>

**Next:** skip per-call setup when the callee is proven not to need it · no allocation per call · per-site caches, then `invokedynamic` · constant-key map access.

<div class="takeaway">Left column: the cost of idea 2, "one call shape". Right column: work that is not done yet.</div>

Note:
Evidence for the left column: jperl --disassemble on a two-line sub shows, per call, a frame push, a save-stack height read, a regex-state save, the argument array, the result list, and a deferred-release flush at each statement.
Ruby is also very dynamic. The difference is these specific rules, not "dynamic versus static".
Project rule: a speed claim needs a repeatable, checksum-verified, paired measurement; a specialisation that fits only the benchmark is rejected. Issues 1196 and 1846. Directions, not dates.

---

## One Perl sub, five ways to run

<div class="tiers">
<div class="t own">PerlOnJava interpreter<small>never a JVM method</small></div>
<div class="r">Sub over <strong>64 KB</strong> of bytecode, the JVM method limit · <code>goto EXPR</code> and <code>last</code>/<code>next</code>/<code>redo EXPR</code> with a computed label · generated class fails verification</div>
<div class="t l0">HotSpot interpreter<small>tier 0</small></div>
<div class="r">Every method starts here · over <strong>8,000 bytes</strong> of bytecode it stays here permanently <span class="flag">DontCompileHugeMethods</span></div>
<div class="t l1">C1<small>tier 3, with profiling</small></div>
<div class="r"><strong>200</strong> calls, or 2,000 calls + loop iterations with at least 100 calls · a loop still running: 60,000 iterations, replaced on the stack <span class="flag">Tier3*Threshold</span></div>
<div class="t l2">C2<small>tier 4</small></div>
<div class="r"><strong>5,000</strong> calls, or 15,000 calls + loop iterations with at least 600 calls · a loop still running: 40,000 iterations <span class="flag">Tier4*Threshold</span></div>
<div class="t l3">C2, callee inlined<small>the fastest</small></div>
<div class="r">Callee up to <strong>35 bytes</strong>: always · up to <strong>325 bytes</strong>: only if the call site runs at least once per four runs of its caller · not if the callee is already compiled to more than 2,500 bytes of machine code · at most <strong>15</strong> calls nested inside one another <span class="flag">MaxInlineSize FreqInlineSize InlineSmallCode MaxInlineLevel</span></div>
</div>

<p class="small muted">The rules also change at run time: the call thresholds rise while many methods wait for the compiler threads · when a compiler assumption is wrong, the method goes back to tier 0. Defaults of HotSpot 24; some differ per platform.</p>

<div class="takeaway">These limits were chosen for hand-written Java. A Perl sub is one generated method, and it can exceed each of them. Its speed cannot be predicted from the source; it has to be measured.</div>

Note:
Do not read the rules. One sentence: the same Perl sub can land on any of these five rows, and a small edit to the Perl source can move it from one row to another.
Why this affects generated code: one Perl sub becomes one apply method, and each Perl call passes through several small runtime methods, each of which uses one of the 15 inlining levels.
Row 1 is the second engine from earlier. It is itself Java code, so HotSpot compiles the interpreter loop; a sub there is not necessarily slower than a JVM method that stays in tier 0.
Before falling back at 64 KB, the compiler first tries to move a large block into its own method.
Numbers read from java -XX:+PrintFlagsFinal on Temurin 24.0.2. "Runs at least once per four runs of its caller" is InlineFrequencyRatio = 0.25, taken from the C1 profile.
If asked about -Xcomp or ahead-of-time compilation: they skip tier 0, but compile without a profile, so the inlining decisions are worse, not better.

---

<!-- .slide: data-section="Bridges" -->

## Replacing C extensions with Java

<div class="define"><strong>XS:</strong> Perl's way to write part of a module in C. XS has the same role in Perl that JNI has in Java. Many popular modules use it.</div>

A JVM cannot load those shared libraries. When a module asks for its C part, PerlOnJava loads a **Java class** with the same Perl-visible functions.

`DBI`, Perl's database interface, is implemented on top of **JDBC**:

```perl
use DBI;
my $dbh = DBI->connect("dbi:SQLite:dbname=:memory:", "", "", { RaiseError => 1 });
$dbh->do("CREATE TABLE talks (title TEXT, minutes INT)");
$dbh->do("INSERT INTO talks VALUES (?, ?)", undef, "PerlOnJava", 25);
```

<div class="takeaway">Unmodified Perl database code, on any JDBC driver you put on the classpath.</div>

Note:
SQLite is bundled. PostgreSQL, MySQL, Oracle and others work by adding the driver JAR.
Same approach for JSON, dates, digests, compression, XML: Java libraries behind the Perl API.

---

## Embedding Perl in a Java program

The standard Java Scripting API (JSR-223). The engine is discovered from the JAR.

```java
import javax.script.*;

ScriptEngine perl = new ScriptEngineManager().getEngineByName("perl");

Object result = perl.eval("2 + 2");                  // 4
perl.eval("print join(', ', sort qw(pear apple fig)), qq{\\n}");
```

- `Compilable` is implemented: compile once, run many times.
- Perl threads are isolated interpreter instances, on virtual threads by default.
- Not done yet: `ScriptEngine.put()` bindings are not bridged to Perl variables.

<div class="takeaway">The old Perl script that nobody wants to change becomes a library inside a Java application.</div>

Note:
State the missing binding bridge yourself; someone in the room will try it during the talk.
This is the "Revivify" point of the abstract: existing software gets a new place to run.

---

<!-- .slide: data-section="Status" -->

## Evidence

<div class="figure">
<div><div class="n">575 / 575</div><div class="l">selected files from Perl's own core test suite complete without unexpected failures</div></div>
<div><div class="n">680,762</div><div class="l">planned checks in those files; 0 unexpected failures; 10,335 skipped</div></div>
<div><div class="n">70.9%</div><div class="l">of a random CPAN sample pass their own tests, among modules that pass under perl (5,447 of 7,686)</div></div>
</div>

- Perl has no formal specification. **The test suites are the specification**, so we run them.
- The CPAN sample is random, 10,000 modules, tested continuously; failures are published with the passes.
- The core figure excludes some files and includes skipped checks. It is a dated measurement, not a claim of full compatibility.
- To check what you run: a bill of materials (SBOM) inside the JAR lists every Java library and bundled Perl module. It is **not a sandbox**; isolate untrusted Perl in a container.

<div class="takeaway">Correctness comes first. Every number on this slide can be reproduced from the repository.</div>

Note:
Core snapshot dated 2026-10-03; CPAN report dated 2026-12-07. Refresh both before the talk.
Applications that install from CPAN and run: Moose, DBIx::Class, Catalyst, Mojolicious, Dancer2.
If asked about threads: the test suites of Perl's four thread modules are a separate set, 64 files and 1,891 checks, and pass unmodified on both engines.

---

## The open problem: `fork`

<div class="define"><strong>fork:</strong> duplicate the running process. Parent and child continue from the same point, each with its own copy of memory.</div>

<div class="ask">How do you fork a JVM from the inside?</div>

<div class="answer fragment">You cannot. So the child will be a <strong>cloned interpreter on a Java thread</strong>, as Perl itself does on Windows.</div>

- The cloning already exists: Perl threads use it.
- The difficult part: the child must **resume at the same point in the same call stack**. That is a continuation, and Perl call frames are JVM frames.
- Status: design complete, implementation not started.

<div class="takeaway">If you have built resumable execution on the JVM, please talk to me after this session.</div>

Note:
Issue 1144. This is the largest remaining compatibility gap; say so.
Async/await was implemented with suspension and resumption, which is related experience but not the same problem.

---

<!-- .slide: class="statement" data-background-color="#0b2f5c" -->

## Perl on the JVM: three ideas

<div class="cards">
<div><div class="n">1 · Boxes</div>Every variable is a heap object that can be referenced and captured.</div>
<div><div class="n">2 · One call shape</div>Every sub is <code>apply(args, context)</code> and returns a list.</div>
<div><div class="n">3 · Two engines</div>JVM classes, plus an interpreter for special cases.</div>
</div>

It passes 575 selected files of Perl's core tests, and 70.9% of a random CPAN sample. Not solved yet: `fork`, and call performance.

<div class="lead"><strong>github.com/fglock/PerlOnJava</strong><br><code>git clone</code>, <code>make</code>, <code>./jperl -E 'say "hello"'</code></div>

Note:
Leave this slide up during questions.
Security: behaviour is verified by tests written by other people; contents by the CycloneDX bill of materials at META-INF/sbom/sbom.json; no native code is built or loaded for Perl modules; reports go through SECURITY.md. It is not a sandbox, taint mode should not be the primary control, and only the latest release gets fixes. AI-assisted commits are labelled and human-reviewed (AI_POLICY.md).
If asked about Groovy: it was designed for the JVM and has no C implementation to compare with, so it does not show the cost of porting an existing language. JRuby does, and it is in the benchmark.
Likely questions: why not Truffle; why Java 24; startup time; GraalVM native image; how eval sees lexicals. Startup is not measured in the benchmark shown, so do not quote a figure for it.
