<!-- .slide: class="title" -->

# PerlOnJava

<div class="subtitle">Perl 5 on the JVM, with Moose, DBI, and threads</div>

<div class="byline">
Flavio S. Glock<br>
FOSDEM 2027 · Perl and Raku devroom<br>
github.com/fglock/PerlOnJava
</div>

Note:
25-minute slot: 20 minutes of talk, 5 for questions. 19 slides, about one minute each.
Audience: knows Perl well, may not know the JVM, and has mostly not tried this project. Goal: they leave knowing what works, what does not, and how to check their own code in ten minutes.

---

## What PerlOnJava is

A **second implementation of Perl 5**, written in Java. Your Perl source is compiled to JVM bytecode and run by a Java virtual machine.

- One JAR file. Linux, macOS, Windows. Requires Java 24 or later.
- Follows *blead*; reports itself as Perl 5.44.
- The toolchain you know, with a `j` in front: `jperl`, `jcpan`, `jprove`, `jperldoc`.
- More than 150 modules bundled. Same license as Perl.

```bash
./jperl -E 'say "Hello from the JVM"'
./jprove -r t/
```

<div class="takeaway">It does not wrap or embed <code>perl</code>. No C code from the Perl interpreter is involved.</div>

Note:
JVM bytecode: the instruction format that Java, Kotlin and Scala compile to. The JVM turns frequently used bytecode into machine code while the program runs.
Keep the claim precise: a second implementation, like JRuby is for Ruby.

---

## Why would a Perl programmer want this

- **Deployment where only Java is allowed.** One JAR, no perl build, no compiler toolchain, no shared libraries.
- **Java libraries from Perl.** Any JDBC database driver works behind `DBI`.
- **Perl inside a Java application.** Existing Perl code becomes a library, not a separate service to rewrite.
- **A second implementation is good for the language.** It finds out which behaviours are specified by tests and which are accidents.

And when not to:

- If you do not need the JVM, **perl is still the right default**. It is faster, more mature, and runs every XS module.

<div class="takeaway">This is an additional place Perl can run, not a replacement for perl.</div>

Note:
Say the "when not to" part out loud. It makes everything after it more credible.

---

## What "compiled to JVM bytecode" means for your script

```text
your script.pl
    │  parse                    the same language, a different parser
    ▼
 syntax tree ──► JVM bytecode ──► JIT-compiled by the JVM       (default)
      │
      └────────► compact bytecode ──► PerlOnJava's own interpreter
                                      (eval STRING, very large subs)
```

- Nothing to build ahead of time. `jperl script.pl` parses, compiles, and runs, like `perl script.pl`.
- `BEGIN` blocks, `use`, source filters, and `eval` work, because the compiler stays available while the program runs.
- Two engines, one runtime. You do not choose; a program cannot tell which one ran a given sub.

<div class="takeaway">You change nothing in the script. What changes is what executes it.</div>

Note:
The second engine exists because generating a JVM class for every eval string is expensive, and because a JVM method cannot exceed 64 KB of bytecode, which large generated Perl subs do.

---

## Since the German Perl/Raku Workshop 2026

| | At the workshop | Today |
|---|---|---|
| `DESTROY` | Listed as incompatible with the JVM | Runs at the same moment as in perl, with `weaken` |
| Threads | Not implemented | `threads`, `threads::shared`, `Thread::Queue`, `Thread::Semaphore` |
| Regex engine | Java's engine plus a translation layer; no recursion, no variable-length lookbehind | A Perl-compatible engine with both, and control verbs |
| CPAN | Copy pure-Perl modules by hand | `jcpan install`; Moose bundled |
| Core tests | About 200,000 | 680,762 planned checks, 575 of 575 selected files |
| Taint mode | Partial | `-T` on both engines |
| `fork` | No | Still no |

<div class="takeaway">Two of the three items the workshop deck listed as incompatible with the JVM are now implemented.</div>

Note:
The workshop deck listed fork, DESTROY and threading as JVM-incompatible. DESTROY and threads are implemented. The "at the workshop" column is taken from that deck (dev/presentations/German_Perl_Raku_Workshop_2026).
Do not skip the last row.

---

## `DESTROY` and `weaken`, on a garbage-collected VM

```perl
package Lock { sub new     { say "acquire"; bless {}, shift }
               sub DESTROY { say "release" } }
{
    my $lock = Lock->new;
    say "working";
}                           # "release" is printed here
say "after the block";
```

**The problem:** perl counts references, so it knows the instant an object dies. The JVM collects garbage later, at a time of its choosing.

**What we did:** count references only for objects that need it.

- Objects blessed into a class with a `DESTROY` method, and anything you `weaken`, are counted.
- All other data is left to the JVM's collector. Reference cycles in plain data do not leak.

<div class="takeaway">Guard objects, scope-based cleanup, and <code>weaken</code>-based caches behave as you expect.</div>

Note:
Output is identical under perl, jperl, and jperl --interpreter; checked for this deck.
Known difference: Internals::SvREFCNT returns an approximate value. Code that inspects raw refcounts may differ.

---

## Threads

```perl
use threads;
use Thread::Queue;
my $q = Thread::Queue->new(1 .. 20);
$q->end;
my @workers = map {
    threads->create(sub {
        my $sum = 0;
        while (defined(my $n = $q->dequeue)) { $sum += $n * $n }
        return $sum;
    })
} 1 .. 4;
my $total = 0;
$total += $_->join for @workers;
say $total;                                   # 2870
```

- The ithreads model, as in perl: each thread gets **its own copy** of the interpreter state; only `:shared` data is common.
- The unchanged upstream tests of all four modules pass: 64 files, 1,891 assertions.

<div class="takeaway"><code>$Config{useithreads}</code> is defined. Thread code written for perl runs unchanged.</div>

Note:
By default each Perl thread is carried by a Java virtual thread, which is cheap to create; platform threads can be selected.
The usual ithreads advice still applies: share small coordination data, keep bulk data thread-local.

---

## Regular expressions

At the workshop: Java's regex engine with a compatibility layer. It could not do recursion or variable-length lookbehind.

Today: a maintained fork of the Joni engine, extended for Perl semantics, used for all matching.

```perl
my $balanced = qr/ \( (?: [^()]++ | (?R) )* \) /x;       # recursion
say "ok" if "f(a(b)c)" =~ $balanced;

say "ok" if "price: 1200 EUR" =~ /(?<=price:\s{1,5})\d+/;  # variable-length lookbehind
```

- Recursion, variable-length lookbehind, grapheme clusters, Unicode properties, control verbs such as `(*SKIP)` and `(*FAIL)`.
- `(?{ code })` and `(??{ code })` blocks.

<div class="takeaway">Patterns that perl accepts are no longer rejected because the host platform's regex engine lacks the feature.</div>

Note:
Both examples print "ok" under perl, jperl and jperl --interpreter; checked for this deck.
Remaining regex gaps are tracked in the feature matrix; this is not a claim of complete parity.

---

## What about XS modules

An XS module contains C code compiled against perl's internals. A JVM cannot load it.

What happens instead, when a module calls `XSLoader::load`:

1. **A Java implementation exists:** it is loaded, and the module works. `DBI`, `JSON`, `DateTime`, `Digest::*`, `List::Util`, `Compress::Zlib`, `XML::LibXML`, and many more.
2. **The module has a pure-Perl fallback:** the fallback is used.
3. **Neither:** the module fails to load, and tells you so.

No C compiler is ever needed, on any platform.

<div class="takeaway">XS is replaced module by module. If your dependency tree has an XS module we have not ported, that is the first thing to check.</div>

Note:
This is the largest practical limit for adoption, so name it clearly.
Porting an XS module means writing its C part in Java against the PerlOnJava runtime; the Perl part is reused unchanged.

---

## Installing from CPAN: `jcpan`

```bash
jcpan install Try::Tiny       # fetch, build, test, install
jcpan -t Mojolicious          # run a distribution's tests without installing
```

- A CPAN client and an `ExtUtils::MakeMaker` that need no native build tools. `Module::Build` works too.
- Dependencies are resolved and tested the usual way.

Installable and running today, among others:

**Moo** · **Moose** (bundled) · **DBIx::Class** · **Catalyst** · **Mojolicious** · **Dancer2** · **Template Toolkit** · **WWW::Mechanize** · **Type::Tiny** · **Object::Pad** · **Future::AsyncAwait**

<div class="takeaway">The test is the one you already trust: the distribution's own test suite, run by <code>jcpan -t</code>.</div>

Note:
DBIx::Class 0.082843 passes its full test suite. Upstream Moose's own tests pass at about 99 percent.
Dancer2 2.3.0 is the most recent addition: it joined the CPAN acceptance gate on 2026-12-07 (PR 2347), with a runnable example in examples/dancer2.
Web applications run in a single process on a bundled PSGI server; there is no prefork server because there is no fork.

---

## Moose

```perl
use v5.36;
package Point {
    use Moose;
    has x => (is => 'rw', isa => 'Int', default => 0);
    has y => (is => 'rw', isa => 'Int', default => 0);
    sub to_string ($self) { sprintf "(%d, %d)", $self->x, $self->y }
    __PACKAGE__->meta->make_immutable;
}

my $p = Point->new(x => 3, y => 4);
say $p->to_string;                         # (3, 4)

eval { Point->new(x => "three") };
say "rejected: bad type" if $@;            # rejected: bad type
```

- The upstream Moose and Class::MOP source ships in the JAR. Its XS parts are implemented in Java.
- `make_immutable` works: it generates constructor source and compiles it with `eval`.

<div class="takeaway">Moose exercises the meta-object protocol, typeglobs, string eval, and destruction order. If Moose runs, a lot runs.</div>

Note:
Identical output under perl, jperl and jperl --interpreter; checked for this deck.

---

## DBI, on any JDBC driver

```perl
use v5.36;
use DBI;

my $dbh = DBI->connect("dbi:SQLite:dbname=:memory:", "", "", { RaiseError => 1 });
$dbh->do("CREATE TABLE talks (title TEXT, minutes INT)");
$dbh->do("INSERT INTO talks VALUES (?, ?)", undef, "PerlOnJava", 25);

my $sth = $dbh->prepare("SELECT title, minutes FROM talks WHERE minutes > ?");
$sth->execute(10);
while (my $row = $sth->fetchrow_hashref) {
    say "$row->{title}: $row->{minutes} min";       # PerlOnJava: 25 min
}
```

- The DBI API you know. Underneath, **JDBC** drivers do the work instead of `DBD::*` XS code.
- SQLite is bundled. For PostgreSQL, MySQL, Oracle and others, add the driver JAR:

```bash
CLASSPATH=postgresql.jar ./jperl report.pl
```

<div class="takeaway">No database client libraries to compile. If Java can reach the database, so can your Perl.</div>

Note:
JDBC is Java's standard database API; every database vendor ships a driver for it.
DSNs in the dbi:Pg and dbi:mysql forms are mapped to the JDBC drivers.

---

## Perl inside a Java application

```java
import javax.script.*;

ScriptEngine perl = new ScriptEngineManager().getEngineByName("perl");

perl.eval("use lib 'legacy/lib'; use Billing::Rules;");
Object total = perl.eval("Billing::Rules::total_for('2027-01')");
```

- This is Java's standard scripting interface. The Java side needs only the JAR on its classpath.
- The business rules stay in Perl, tested with their existing Perl tests.
- Not done yet: passing Java objects in as Perl variables. Today, values go in through the source text or a small Java-backed module.

<div class="takeaway">"Rewrite it in Java" stops being the only way to keep Perl code in a Java organisation.</div>

Note:
Billing::Rules is an illustrative name, not a real module.
For the Perl audience this slide answers "what do I say to my employer", so spend the time on the second bullet.

---

## Evidence 1: Perl's own test suite

<div class="figure">
<div><div class="n">575 / 575</div><div class="l">selected files from perl's <code>t/</code> directory complete without unexpected failures</div></div>
<div><div class="n">680,762</div><div class="l">planned checks in those files</div></div>
<div><div class="n">0</div><div class="l">unexpected failing checks</div></div>
</div>

How to read these numbers:

- 575 files were selected from the 589 imported; the excluded ones are listed in the repository.
- 10,335 checks are skipped and 322 are marked TODO. Skipped checks prove nothing.
- Measured on one platform in the default mode, on 2026-10-03.

The rule in the project: **tests are never edited to pass**. When a test fails, the implementation is wrong.

<div class="takeaway">Perl has no written specification. The tests are the specification, and perl is the oracle when they are silent.</div>

Note:
The Perl audience includes people who wrote those tests. Give the exclusions before someone asks.

---

## Evidence 2: a random sample of CPAN

Modules are drawn **at random from the whole CPAN index** and tested with `jcpan -t`. Modules that also fail under perl on the same machine are set aside.

| Report date | Decided modules | Pass all their tests | Rate |
|---|---:|---:|---:|
| 2026-10-02 | 7,729 | 4,851 | 62.8% |
| 2026-12-07 | 7,686 | 5,447 | **70.9%** |

- A rolling sample of 10,000 modules; the pass and fail lists are published in the repository.
- "Pass" means the module's own test suite passes completely. A single failing assertion is a fail.
- Random selection matters: it measures CPAN as it is, not the modules we chose to fix.

<div class="takeaway">More than two-thirds of what works under perl works here, and the trend is measured, not asserted.</div>

Note:
The December report also records 2,287 modules whose tests fail under perl itself and 27 skipped; those are outside the 7,686.
Refresh the table from dev/cpan-reports/cpan-compatibility.md before the talk.

---

## What does not work, or not well

- **`fork` is not implemented.** It returns `undef`. Prefork servers, `Parallel::ForkManager`, and tests that fork will fail. This is the largest remaining gap; the design is written, the implementation is not started.
- **It is slower than perl.** On six warm microbenchmarks it reaches **0.14× to 0.40×** of perl's throughput. Startup also costs a JVM launch.
- **XS modules without a Java port** do not load.
- About three in ten sampled CPAN modules still fail at least one of their tests.

<p class="small muted">Performance source: dev/bench/three_engine_comparison.md. Perl 5.42.2, Temurin 24.0.2, macOS arm64, startup excluded.</p>

<div class="takeaway">The workshop deck showed one loop running faster than perl. Since then the runtime gained destructors, threads, and exact scope cleanup, and the measured numbers are the ones above.</div>

Note:
Be direct: at the workshop a tight integer loop was shown at 2.2 times perl's speed. That figure no longer holds; the numeric loop in the current benchmark is at 0.24.
The benchmark does not measure startup, so do not quote a startup figure.
Speed is the stated next priority after compatibility.

---

## Check your own code in ten minutes

```bash
git clone https://github.com/fglock/PerlOnJava
cd PerlOnJava && make                  # needs JDK 24 or later

cd ~/src/my-project
jcpan install Some::Dependency         # only what is not bundled
jprove -r t/                           # your own test suite
```

1. Run your tests under `jprove`. Compare with `prove`.
2. If a dependency fails, look it up in the published CPAN report; it may already be known.
3. Report what differs from perl. A short script that prints different output under `perl` and `jperl` is the most useful bug report there is.

<div class="takeaway">It installs beside perl and touches nothing. The cost of trying it is one <code>git clone</code>.</div>

Note:
jperl, jcpan and jprove are in the checkout directory; add it to PATH or call them by path.
Modules installed by jcpan go to a PerlOnJava-specific directory, not into perl's site_perl.

---

## Where it is going

In priority order:

1. **Compatibility:** the long tail in perl's test suite, with both engines kept in agreement.
2. **CPAN:** fix the reusable causes behind the failing 29%, port more XS modules to Java.
3. **Speed:** call overhead, memory use, startup. A speed claim must come with a repeatable measurement.
4. **`fork`:** pseudo-processes on threads, the approach perl uses on Windows.

How you can help:

- Run your test suite and report differences.
- Tell us which XS module blocks you.
- If you maintain a CPAN module, look it up in the report.

<div class="takeaway">Every item here is driven by a failing test someone can point to.</div>

Note:
Releases follow Perl's version numbers: 5.44.2 is the current release.

---

## Summary

- Perl 5 on the JVM: one JAR, `jperl`, `jcpan`, `jprove`.
- Since the workshop: deterministic **`DESTROY`** with **`weaken`**, **threads**, a **Perl-compatible regex engine**, and **`jcpan`**.
- **Moose**, **DBIx::Class**, **Catalyst**, **Mojolicious**, and **Dancer2** install and run. **DBI** works over JDBC.
- Evidence: 575 of 575 selected core test files; 70.9% of a random CPAN sample.
- Not there yet: **`fork`**, and **speed**.

<div class="cols">
<div>

### Try it

github.com/fglock/PerlOnJava

</div>
<div>

### Thanks

To the authors of perl's tests and of CPAN's test suites. This project is built on them.

</div>
</div>

Note:
Leave this slide up during questions.
Likely questions: Raku; XS compatibility layer; Windows; startup time; whether core perl could use the test findings; why Java 24.
