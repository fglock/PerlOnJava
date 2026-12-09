<!-- .slide: class="title" -->

# PerlOnJava

<div class="subtitle">Compiling Perl 5 to JVM bytecode:<br>dynamic scoping, eval, and closures</div>

<div class="byline">
Flavio S. Glock<br>
FOSDEM 2027 · Free Java devroom<br>
github.com/fglock/PerlOnJava
</div>

Note:
25-minute slot: 20 minutes of talk, 5 for questions. 19 slides, about one minute each.
Audience: knows the JVM well, does not know Perl or this project. Every Perl term gets a one-line definition before it is used. No prior Perl knowledge is assumed.

---

## What PerlOnJava is

A **Perl 5 compiler and runtime written in Java**. Perl source goes in, JVM classes come out.

- One JAR, no native code to install. Linux, macOS, Windows.
- Requires Java 24 or later.
- Follows *blead*, the development branch of Perl 5.
- Command-line tools mirror Perl's: `jperl`, `jcpan`, `jprove`, `jperldoc`.
- Independent free software, same license as Perl.

```bash
./jperl -E 'say "Hello from the JVM"'
```

<div class="takeaway">It is not a wrapper around the C implementation of Perl. There is no <code>perl</code> binary involved.</div>

Note:
Say it plainly: this is a second implementation of the language, the way JRuby is a second implementation of Ruby.
CPAN is Perl's module repository, the equivalent of Maven Central. jcpan is the client for it.

---

## The plan for the next 20 minutes

<div class="cols">
<div>

### How it works

1. The pipeline: source to bytecode
2. What a Perl subroutine becomes
3. What a Perl variable becomes
4. Closures
5. Dynamic scoping
6. `eval` of a string
7. Destructors on a tracing GC

</div>
<div>

### What it costs, what it gives

8. Measured performance, against Perl and JRuby
9. Why JRuby is faster
10. Replacing C extensions with Java
11. Embedding Perl in a Java program
12. Evidence, and the open problem

</div>
</div>

<div class="takeaway">For each design choice: what Perl requires, what the JVM offers, and why we chose what we chose.</div>

Note:
Set the expectation that this is an engineering talk with trade-offs, including the unflattering numbers.

---

## The pipeline

```text
Perl source
    │  Lexer            tokens
    │  Parser           abstract syntax tree (AST)
    ▼
   AST ──► ASM ──► JVM class ──► class loader ──► HotSpot JIT      (default)
    │
    └────► register bytecode ──► interpreter loop                  (second engine)

Both engines call the same runtime library: scalars, arrays, hashes, I/O, regex.
```

- **No Java source is generated.** Bytecode is written directly with the ASM library.
- **Compilation happens at run time**, every time a script starts. There is no build step.
- Perl cannot be parsed ahead of time in general: code can run *during* compilation and change how the rest of the file parses.

<div class="takeaway">Think of it as <code>javac</code> and the class loader fused into the program's startup.</div>

Note:
The predecessor project, Perlito5, generated Java source and called the Java compiler. That made eval and startup slow, which is why this project writes bytecode directly.
The second engine is explained on its own slide.

---

## A Perl subroutine becomes a class with one method

```perl
sub add { my ($a, $b) = @_; return $a + $b }
```

```java
public class anon4 {                       // generated at run time
    public RuntimeList apply(RuntimeArray args, int context) { ... }
}
```

Why not `long add(long a, long b)`?

| Perl rule | Consequence for the signature |
|---|---|
| Arguments arrive as one array, `@_`, whose elements *alias* the caller's variables | One `RuntimeArray` parameter |
| A sub can return zero, one, or many values | Returns a `RuntimeList` |
| A sub can ask whether its caller wants one value or a list | `int context` parameter |
| No declared types; arity is not fixed | Nothing to specialise on at compile time |

<div class="takeaway">Every Perl call has the same shape. That is simple and always correct, and it is also the main cost we pay later.</div>

Note:
Aliasing: assigning to $_[0] inside the sub changes the caller's variable. So arguments cannot be passed by value.
Context: "return wantarray ? @list : $count" is ordinary Perl.
The signature shown is the real one from jperl --disassemble.

---

## A Perl variable is a box, not a value

<div class="define"><strong>Scalar:</strong> Perl's single-value variable, written <code>$x</code>. It holds a number, a string, or a reference, and can change kind at any time.</div>

```perl
my $x = "10";      # a string
my $y = $x + 5;    # used as a number: 15
my $r = \$x;       # a reference to the variable itself
$$r = "ten";       # $x is now "ten"
```

```java
class RuntimeScalar { int type; Object value; ... }   // one heap object per variable
```

- A variable can be referenced, aliased, and captured, so it needs **identity**. A JVM local slot has none.
- The type tag is checked on each operation; the common integer case is a short inlinable method, the rest is a slow path.

<div class="takeaway">A Perl <code>my $x</code> is closer to <code>AtomicReference&lt;Object&gt;</code> than to a Java local variable.</div>

Note:
This is the first half of the performance story. HotSpot's escape analysis removes some of these boxes, but not when they are stored in an argument array.

---

## Closures: capturing variables, not values

<div class="define"><strong>Closure:</strong> a function that keeps using variables from the place where it was created.</div>

```perl
sub make_counter {
    my $count = 0;
    return (sub { ++$count }, sub { $count });   # two closures, one variable
}
my ($inc,  $get)  = make_counter();
my ($inc2, $get2) = make_counter();              # a second call: a new, separate $count
$inc->() for 1 .. 3;
say $get->();                                    # 3
say $get2->();                                   # 0
```

- A Java lambda captures **values**, so they must be effectively final. A Perl closure captures the **variable**: `$inc` and `$get` share one `$count`.
- That variable is **closed over**: it outlives the call that created it, and each call gets its own. Private state without a class.
- In the implementation: `my` allocates a new box each time it runs, and the closure holds a reference to that box.

<div class="takeaway">The box that costs us in arithmetic is what makes closures cheap and correct.</div>

Note:
Each anonymous sub is its own generated class; creating a closure instantiates it with references to the captured boxes.
Java programmers get the same effect by hand with a one-element array or an AtomicInteger.
The closed-over variable is the point to land: after make_counter returns, $count has no name anywhere in the program, yet it is still alive and still mutable. Two calls give two independent counters.
This also works across compilation units: code compiled later by eval captures variables of code compiled earlier. The eval slide shows it.

---

## Dynamic scoping: `local`

<div class="define"><strong>Dynamic scoping:</strong> a temporary value for a global variable, visible to everything called until the current block exits. Then the old value comes back.</div>

```perl
our $level = 0;
sub report { say "level is $level" }
sub nested { local $level = $level + 1; report() }
nested();     # level is 1
report();     # level is 0
```

Implementation: a **save stack**.

1. On scope entry, remember the stack height.
2. `local` pushes the old value and installs the new one.
3. On every exit, normal or by exception, pop back to the remembered height and restore.

<div class="takeaway">The same shape as <code>try</code>-with-resources. The idea is the one behind Java's <code>ScopedValue</code>, but for any global, array element, or hash entry.</div>

Note:
Perl's built-in variables depend on this: the input record separator, signal handlers, the regex capture groups are all dynamically scoped.
Cost: scope entry and exit do bookkeeping even when no local is used in that sub, because a callee might use it.

---

## `eval` of a string: a compiler call at run time

<div class="define"><strong>eval STRING:</strong> compile and run Perl source held in a string, with access to the surrounding variables.</div>

```perl
my $factor = 3;
my $triple = eval 'sub { $_[0] * $factor }';   # compiled now, captures $factor
say $triple->(14);                             # 42
```

Perl programs use this routinely: accessor generators, template engines, object systems.

Compiling each string to a JVM class is expensive:

- define a class, load it, verify it, hold it in metaspace
- it starts cold in the JVM's interpreter, and most `eval` code runs once

<div class="takeaway">For code that runs once, generating a JVM class costs more than it returns. This is why there is a second engine.</div>

Note:
The compiler has to stay available for the whole life of the program, with the symbol table of every enclosing scope.

---

## Why a second engine

A **register-based bytecode interpreter**, written in Java, fed from the same AST.

| Problem with JVM classes | What the interpreter does |
|---|---|
| `eval` of a string pays class definition and loading | Compiles to a compact array of opcodes, no class |
| A JVM method is limited to 64 KB of bytecode; generated Perl subs exceed it | No size limit, used as automatic fallback |
| Cold code is slow to start | Starts executing immediately |

- Both engines share 100% of the runtime and can call each other; a program does not know which one ran a given sub.
- Register-based rather than stack-based: Perl's non-local jumps do not have to repair an operand stack.

<div class="takeaway">On eval-string compilation PerlOnJava measured 1.4× JRuby's throughput, the one workload where it leads.</div>

Note:
The same idea as tiered execution inside HotSpot or V8, applied one level up.
Source for the number: dev/bench/three_engine_comparison.md, eval-string row, 1.397x with 95% interval 1.305 to 1.504.

---

## Destructors on a tracing garbage collector

<div class="define"><strong>DESTROY:</strong> a method Perl calls at the exact moment the last reference to an object goes away. Programs rely on the timing.</div>

```perl
{
    my $lock = Lock->new;     # prints "acquire"
    say "working";
}                             # prints "release" here, not at some later GC
say "after the block";
```

The JVM has no equivalent: finalizers are deprecated, `Cleaner` runs whenever the GC gets to it.

**Our choice: selective reference counting, layered over the JVM's GC.**

- Only objects that need it are counted: those whose class defines `DESTROY`, and targets of weak references.
- Everything else is an ordinary Java object. Cycles are collected by the JVM as usual.

<div class="takeaway">Like <code>try</code>-with-resources, except the language inserts the <code>close()</code> for you, wherever the object ends up.</div>

Note:
This follows the hybrid collector literature: Bacon, Cheng, Rajan 2004; Blackburn and McKinley 2003. Our partition is per class rather than per generation.
Cost: every reference assignment and every scope exit has a check, even when it turns out to be a no-op.

---

## Performance, measured

Throughput relative to the C implementation of Perl (**perl = 1.0**). Higher is faster.

| Workload | PerlOnJava | JRuby |
|---|---:|---:|
| Numeric accumulation | 0.24 | 1.64 |
| Call a closure | 0.14 | 3.09 |
| Method call and object state | 0.29 | 4.52 |
| String operations | 0.27 | 1.87 |
| Regex capture | 0.27 | 1.69 |
| Compile an `eval` string | 0.40 | 0.28 |

<p class="small muted">Warm JVM, startup excluded, checksum-verified. Perl 5.42.2, JRuby 10.1.3.0, both JVM engines on Temurin 24.0.2, macOS arm64. Six synthetic microbenchmarks, not application predictions. Method and raw data: dev/bench/three_engine_comparison.md.</p>

<div class="takeaway">Today PerlOnJava runs these loops 2.5 to 7 times slower than perl. JRuby runs them faster than perl. The next slide is why.</div>

Note:
Do not soften this. The audience will respect the number more than an excuse.
The Perl and Ruby workers express the same operations in their own language, so this is a cross-language comparison with the usual caveats.

---

## Why JRuby is faster

<div class="cols">
<div>

### The language asks for more per call

- Arguments are **aliases** packed in an array; Ruby passes object references
- Every call carries a **context** and can return a list
- Scope exit must unwind **`local`** and run **destructors** at a defined moment
- Regex capture variables are saved and restored per call
- Objects are **hashes with string keys**; Ruby instance variables live in indexed slots

</div>
<div>

### The implementation is younger

- JRuby: about 20 years of work, including the years in which `invokedynamic` was shaped around its needs
- PerlOnJava: under three years, with correctness placed first
- Calls go through a shared runtime entry point, not an `invokedynamic` call site the JIT can inline through
- Method lookup uses one global cache, not a cache per call site

</div>
</div>

<div class="takeaway">The left column is the price of Perl semantics, and part of it can be optimised away case by case. The right column is engineering not yet done.</div>

Note:
Evidence for the left column: jperl --disassemble on a two-line sub shows, per call, a frame push, the save-stack height read, a regex-state save, the argument array, the result list, and a deferred-release flush at each statement.
Ruby is also a very dynamic language. The difference is not "dynamic versus static", it is these specific rules.

---

## The performance work ahead

What the measurements point at, in the order we expect to take it:

1. **Make the common call cheap.** Skip frame setup, regex-state save and scope unwinding when the compiler can prove the callee does not need them.
2. **Stop allocating per call.** Argument array and result list for small fixed-arity calls.
3. **Cache at the call site.** Per-site inline caches for sub and method lookup, then `invokedynamic` so HotSpot can inline across Perl calls.
4. **Faster object access.** Hash lookups with constant string keys are the hot path of Perl object code.

Rule we hold ourselves to: a speed claim needs a repeatable, checksum-verified, paired measurement. A specialisation that only fits the benchmark is rejected.

<div class="takeaway">The correctness work came first on purpose: you cannot optimise a call convention you are still discovering.</div>

Note:
Tracked in issues 1196 (benchmark authority) and 1846 (method call cost). These are directions, not committed dates.
If asked about Truffle/GraalVM: it is on the exploratory list; nothing to announce.

---

## Replacing C extensions with Java

<div class="define"><strong>XS:</strong> Perl's mechanism for modules written partly in C, like JNI for Java. Many popular modules depend on it.</div>

A JVM cannot load those shared libraries. When a module asks to load its C part, PerlOnJava loads a **Java class** with the same Perl-visible functions.

Example: `DBI`, Perl's database interface, is backed by **JDBC**.

```perl
use DBI;
my $dbh = DBI->connect("dbi:SQLite:dbname=:memory:", "", "", { RaiseError => 1 });
$dbh->do("CREATE TABLE talks (title TEXT, minutes INT)");
$dbh->do("INSERT INTO talks VALUES (?, ?)", undef, "PerlOnJava", 25);
my $sth = $dbh->prepare("SELECT title, minutes FROM talks WHERE minutes > ?");
$sth->execute(10);
```

<div class="takeaway">Unmodified Perl database code, running on any JDBC driver you put on the classpath.</div>

Note:
SQLite is bundled. PostgreSQL, MySQL, Oracle and others work by adding the driver JAR.
The same approach covers JSON, date and time, digests, compression, XML and more: Java libraries behind the Perl API.

---

## Embedding Perl in a Java program

The standard Java Scripting API (JSR-223). The engine is discovered from the JAR on the classpath.

```java
import javax.script.*;

ScriptEngine perl = new ScriptEngineManager().getEngineByName("perl");

Object result = perl.eval("2 + 2");                  // 4
perl.eval("print join(', ', sort qw(pear apple fig)), qq{\\n}");
```

- `Compilable` is implemented: compile once, run many times.
- Perl threads are implemented as isolated interpreter instances, on virtual threads by default.
- Not done yet: `ScriptEngine.put()` bindings are not bridged to Perl variables.

<div class="takeaway">Existing Perl code becomes a library inside a Java application, instead of a separate process to deploy and monitor.</div>

Note:
State the missing binding bridge yourself; someone in this room will try it during the talk.

---

## Evidence

<div class="figure">
<div><div class="n">575 / 575</div><div class="l">selected test files from Perl's own core suite complete without unexpected failures (680,762 planned checks)</div></div>
<div><div class="n">70.9%</div><div class="l">of sampled CPAN modules pass their own test suite, among those that pass under perl (5,447 of 7,686)</div></div>
<div><div class="n">1,891</div><div class="l">assertions in the unchanged upstream thread module tests pass, on both engines</div></div>
</div>

- Perl has no formal specification. **The test suites are the specification**, so we run them.
- The CPAN figure is a rolling random sample of 10,000 modules from the whole index, tested continuously and published in the repository with the failures.
- The core figure excludes some files and large-memory cases, and includes skipped checks. It is a dated measurement, not a claim of full compatibility.

<div class="takeaway">The numbers are reproducible and the limits are written next to them.</div>

Note:
Core snapshot dated 2026-10-03; CPAN report dated 2026-12-07. Refresh both before the talk.
Real applications that install from CPAN and run: Moose, DBIx::Class, Catalyst, Mojolicious, Template Toolkit.

---

## The open problem: `fork`

<div class="define"><strong>fork:</strong> duplicate the running process. Parent and child continue from the same point with separate copies of all memory.</div>

A JVM cannot be duplicated from inside. Perl code uses `fork` for parallel workers, daemons, and test harnesses.

The plan, the same approach Perl itself uses on Windows:

- The child is a **cloned interpreter on a Java thread**, a pseudo-process. The cloning machinery already exists: it is what Perl threads use.
- The hard part is the second half: the child must **resume at the same point in the same call stack** as the parent. That is a continuation, and Perl call frames are JVM frames.

Status: design complete, implementation not started.

<div class="takeaway">If you have built resumable execution on the JVM, we would like to talk to you after this session.</div>

Note:
Tracked as issue 1144. Honest status: this is the largest remaining compatibility gap.
Async/await was implemented with suspension and resumption, which is related experience but not the same problem.

---

## Summary

- Perl 5 compiled to JVM bytecode at run time, with a register interpreter beside it for `eval` and oversized code.
- Perl's rules decide the design: variables are **boxes**, calls have **one shape**, `local` is a **save stack**, destructors use **selective reference counting**.
- It is **correct first**: Perl's own tests and a large CPAN sample pass. It is **not yet fast**: 2.5 to 7 times slower than perl on microbenchmarks.
- The remaining gaps are named: `fork`, and call performance.

<div class="cols">
<div>

### Try it

```bash
git clone https://github.com/fglock/PerlOnJava
cd PerlOnJava && make
./jperl -E 'say "hello"'
```

</div>
<div>

### Talk to us

github.com/fglock/PerlOnJava

Issues, benchmarks and JVM expertise are all welcome.

</div>
</div>

Note:
Leave this slide up during questions.
Likely questions: why not Truffle; why Java 24; startup time; GraalVM native image; how eval sees lexicals. Startup time is not measured in the benchmark shown, so do not quote a figure for it.
