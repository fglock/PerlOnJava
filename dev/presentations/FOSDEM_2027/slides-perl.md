<!-- .slide: class="title" -->

# PerlOnJava

<div class="subtitle">Perl 5 on the JVM, with Moose, DBI, and threads</div>

<div class="byline">
Flavio S. Glock<br>
FOSDEM 2027 · Perl and Raku devroom<br>
github.com/fglock/PerlOnJava
</div>

Note:
25-minute slot: 20 minutes of talk, 5 for questions. 20 slides. The two dark slides take about 30 seconds each.
Audience: knows Perl well, may never have compiled a Java program, has mostly not tried this project.
Pacing for a tired room: ask the question on the amber boxes, wait two seconds, then click to reveal the answer.

---

<!-- .slide: class="statement" data-background-color="#0b2f5c" -->

## "We are a Java shop now."

<div class="lead">And the Perl that runs the business? Rewrite it, or keep it on a server nobody is allowed to touch.</div>

<div class="cards">
<div><div class="n">1 · Does my code run?</div>Moose, DBI, threads, your CPAN dependencies</div>
<div><div class="n">2 · How do you know?</div>perl's own tests, and a random sample of CPAN</div>
<div><div class="n">3 · What does it cost to check?</div>ten minutes, and no Java knowledge</div>
</div>

Three questions. This talk answers them in this order.

Note:
Open with hands: who has heard that sentence at work? Who has a Perl system that is not allowed to change?
Say the three questions aloud. They come back on the checkpoint slide and on the last slide.

---

<!-- .slide: data-section="What it is" -->

## What PerlOnJava is

A **second implementation of Perl 5**. Your Perl source is compiled and run by a Java virtual machine instead of by `perl`.

```bash
./jperl -E 'say "Hello from the JVM"'
./jprove -r t/
```

- The toolchain you know, with a `j` in front: `jperl`, `jcpan`, `jprove`, `jperldoc`.
- Follows *blead*; reports itself as Perl 5.44. More than 150 modules bundled.
- Linux, macOS, Windows. Same license as Perl.

<div class="takeaway">It does not wrap or embed <code>perl</code>. It is to Perl what JRuby is to Ruby.</div>

Note:
No C code from the Perl interpreter is involved. The scripts are unchanged; what executes them is different.

---

## Why you might want it, and when you do not

- **Deployment where only Java is allowed.** One file, no perl build, no C compiler, no shared libraries.
- **Java libraries from Perl.** Any Java database driver works behind `DBI`.
- **Perl inside a Java application.** Existing Perl becomes a library, not a rewrite.
- **A second implementation is good for the language.** It shows which behaviours are pinned down by tests and which are accidents.

<div class="ask">Should you switch to it?</div>

<div class="answer fragment">If you do not need the JVM: <strong>no</strong>. perl is faster, more mature, and runs every XS module.</div>

<div class="takeaway">This is one more place Perl can run. It is not a replacement for perl.</div>

Note:
Say the "no" out loud. It makes everything after it more credible.

---

## The JVM in 60 seconds, for people who never compiled Java

| You know | On the Java side |
|---|---|
| `perl`, the program that runs your code | `java`, the Java virtual machine (JVM) |
| perl's internal op tree | **bytecode**: compact instructions the JVM executes |
| a tarball of modules, or a fatpacked script | a **JAR**: one zip file holding everything |
| XS | JNI (we use neither) |
| reference counting frees memory at once | a **garbage collector** frees it later, in the background |
| CPAN | Maven Central |

- The JVM starts by interpreting bytecode, then turns the busy parts into machine code while the program runs. That is the **JIT**.
- It is on servers, laptops, and phones, and operations teams already know how to run it.

<div class="takeaway">You will not write Java and you will not run a Java compiler. You need <code>java</code> installed, the way you need <code>perl</code> installed.</div>

Note:
This slide exists so that nobody is lost when the words JAR, bytecode, JIT or garbage collector come up. Do not rush it.
The garbage collector row matters later: it is why DESTROY was hard.

---

## What happens to your script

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
- `BEGIN` blocks, `use`, source filters, and `eval` work: the compiler stays available while the program runs.
- Two engines, one runtime. You do not choose, and a program cannot tell which one ran a given sub.

<div class="takeaway">You change nothing in the script. What changes is what executes it.</div>

Note:
The second engine exists because creating a JVM class for every eval string is expensive, and because a JVM method cannot exceed 64 KB of bytecode, which large generated Perl subs do.

---

<!-- .slide: data-section="Since the workshop" -->

## Since the German Perl/Raku Workshop 2026

| | At the workshop | Today |
|---|---|---|
| `DESTROY` | "Incompatible with the JVM" | Runs at the same moment as in perl, with `weaken` |
| Threads | Not implemented | `threads`, `threads::shared`, `Thread::Queue`, `Thread::Semaphore` |
| Regex | Java's engine plus a translation layer | A Perl-compatible engine: recursion, variable-length lookbehind |
| CPAN | Copy pure-Perl modules by hand | `jcpan install`; Moose bundled |
| Core tests | About 200,000 | 680,762 planned checks, 575 of 575 selected files |
| `fork` | No | Still no |

<div class="takeaway">Two of the three things that deck called incompatible with the JVM are now implemented. The next three slides show them.</div>

Note:
The "at the workshop" column is taken from that deck (dev/presentations/German_Perl_Raku_Workshop_2026), which listed fork, DESTROY and threading as JVM-incompatible.
Do not skip the last row.

---

## `DESTROY` and `weaken`, on a garbage-collected VM

```perl
package Lock { sub new     { say "acquire"; bless {}, shift }
               sub DESTROY { say "release" } }
{
    my $lock = Lock->new;
    say "working";
}
say "after the block";
```

<div class="ask">The JVM frees memory "later, in the background". So when is "release" printed?</div>

<div class="answer fragment">At the closing brace, <strong>before</strong> "after the block". The same as under perl.</div>

**How:** references are counted only for objects that need it: those blessed into a class with `DESTROY`, and anything you `weaken`. All other data is left to the JVM, so cycles in plain data do not leak.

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

- The ithreads model, as in perl: each thread gets **its own copy** of the interpreter; only `:shared` data is common.
- The unchanged upstream tests of all four modules pass: 64 files, 1,891 assertions.

<div class="takeaway"><code>$Config{useithreads}</code> is defined. Thread code written for perl runs unchanged.</div>

Note:
Each Perl thread runs on a JVM thread, so workers use all cores. By default these are Java "virtual threads", which are cheap to create.
The usual ithreads advice still applies: share small coordination data, keep bulk data thread-local.

---

## Regular expressions

At the workshop the regex engine was Java's, behind a translation layer. Today all matching uses a maintained fork of the Joni engine, extended for Perl semantics.

```perl
my $balanced = qr/ \( (?: [^()]++ | (?R) )* \) /x;         # recursion
say "ok" if "f(a(b)c)" =~ $balanced;

say "ok" if "price: 1200 EUR" =~ /(?<=price:\s{1,5})\d+/;  # variable-length lookbehind
```

<div class="ask">Both of these failed to compile at the workshop. Today?</div>

<div class="answer fragment">Both print <strong>ok</strong>. Also: grapheme clusters, Unicode properties, <code>(*SKIP)</code> and <code>(*FAIL)</code>, <code>(?{ code })</code> and <code>(??{ code })</code>.</div>

<div class="takeaway">A pattern that perl accepts is no longer rejected because the host platform's regex engine lacks the feature.</div>

Note:
Both examples print "ok" under perl, jperl and jperl --interpreter; checked for this deck.
Remaining regex gaps are tracked in the feature matrix; this is not a claim of complete parity.

---

<!-- .slide: class="statement" data-background-color="#0b2f5c" -->

<div class="kicker">Checkpoint</div>

## The language runs.

<div class="cards">
<div><div class="n">DESTROY</div>on time, with <code>weaken</code></div>
<div><div class="n">Threads</div>ithreads, unchanged upstream tests pass</div>
<div><div class="n">Regex</div>recursion, lookbehind, control verbs</div>
</div>

That was the first half of question 1, "does my code run?".

<div class="lead">The second half: your code is mostly <strong>other people's modules</strong>. Do those run?</div>

Note:
Pause here. This is the slide for anyone who drifted off: they can rejoin the talk from this point.

---

<!-- .slide: data-section="Your modules" -->

## What about XS modules

An XS module contains C code compiled against perl's internals. A JVM cannot load it.

<div class="ask">So what happens when a module calls <code>XSLoader::load</code>?</div>

<div class="answer fragment">

1. **A Java implementation exists:** it is loaded, and the module works. `DBI`, `JSON`, `DateTime`, `Digest::*`, `List::Util`, `Compress::Zlib`, `XML::LibXML`, and many more.
2. **The module has a pure-Perl fallback:** the fallback is used.
3. **Neither:** the module fails to load, and says so.

</div>

No C compiler is needed, on any platform.

<div class="takeaway">XS is replaced module by module. An XS dependency we have not ported is the first thing to look for.</div>

Note:
This is the largest practical limit for adoption, so name it clearly.
Porting an XS module means writing its C part in Java against the PerlOnJava runtime; the Perl part is reused unchanged.

---

## Installing from CPAN: `jcpan`

```bash
jcpan install Try::Tiny       # fetch, build, test, install
jcpan -t Mojolicious          # run a distribution's tests without installing
```

A CPAN client and an `ExtUtils::MakeMaker` that need no native build tools. `Module::Build` works too.

Installable and running today, among others:

<div class="chips">
<span>Moo</span><span>Moose</span><span>DBIx::Class</span><span>Catalyst</span><span>Mojolicious</span><span class="new">Dancer2 · newest</span><span>Template Toolkit</span><span>WWW::Mechanize</span><span>Type::Tiny</span><span>Object::Pad</span><span>Future::AsyncAwait</span>
</div>

<div class="takeaway">The test is the one you already trust: the distribution's own test suite, run by <code>jcpan -t</code>.</div>

Note:
Dancer2 2.3.0 joined the CPAN acceptance gate on 2026-12-07 (PR 2347), with a runnable example in examples/dancer2.
DBIx::Class 0.082843 passes its full test suite. Upstream Moose's own tests pass at about 99 percent. Moose ships inside the JAR.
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

## DBI, on Java's database drivers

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
- SQLite is bundled. For PostgreSQL, MySQL, Oracle and others, add the driver's JAR file:

```bash
CLASSPATH=postgresql.jar ./jperl report.pl
```

<div class="takeaway">No database client libraries to compile. If Java can reach the database, so can your Perl.</div>

Note:
JDBC is Java's standard database API; every database vendor ships a driver for it as a JAR file. CLASSPATH is Java's equivalent of PERL5LIB.
DSNs in the dbi:Pg and dbi:mysql forms are mapped to the JDBC drivers.

---

## Perl inside a Java application

This part is written by your Java colleagues, not by you:

```java
ScriptEngine perl = new ScriptEngineManager().getEngineByName("perl");

perl.eval("use lib 'legacy/lib'; use Billing::Rules;");
Object total = perl.eval("Billing::Rules::total_for('2027-01')");
```

- It is Java's standard way to host a scripting language. They add one JAR; you hand them a `lib/` directory.
- The business rules stay in Perl, tested with their existing Perl tests.
- Not done yet: passing Java objects in as Perl variables. Today, values go in through the source text.

<div class="takeaway">The answer to "we are a Java shop now" no longer has to be "rewrite it".</div>

Note:
Billing::Rules is an illustrative name, not a real module.
This slide is what the audience takes back to their employer; spend the time on the second bullet.

---

<!-- .slide: data-section="How we know" -->

## How do you know? The evidence

<div class="figure">
<div><div class="n">575 / 575</div><div class="l">selected files from perl's own <code>t/</code> directory complete without unexpected failures</div></div>
<div><div class="n">680,762</div><div class="l">planned checks in those files; 0 unexpected failures; 10,335 skipped</div></div>
<div><div class="n">70.9%</div><div class="l">of a random CPAN sample pass all their tests (5,447 of 7,686 that pass under perl)</div></div>
</div>

CPAN sample pass rate, modules drawn at random from the whole index:

<div class="bars" style="--max: 115">
<div class="w">2026-10-02</div><div class="pair"><div class="bar other" style="--v:62.8"><span>62.8%</span></div></div>
<div class="w">2026-12-07</div><div class="pair"><div class="bar" style="--v:70.9"><span>70.9%</span></div></div>
</div>

- "Pass" means the module's whole test suite passes. One failing assertion is a fail.
- **Tests are never edited to pass.** When a test fails, the implementation is wrong.

<div class="takeaway">Perl has no written specification. The tests are the specification, and perl is the oracle.</div>

Note:
575 files were selected from 589 imported; exclusions are listed in the repository. Skipped checks prove nothing; say so before someone asks. Core snapshot dated 2026-10-03, one platform, default mode.
Random selection matters: it measures CPAN as it is, not the modules we chose to fix. The lists of passing and failing modules are published.
Refresh from dev/cpan-reports/cpan-compatibility.md before the talk.

---

## What does not work, or not well

- **`fork` is not implemented.** It returns `undef`. Prefork servers, `Parallel::ForkManager`, and tests that fork will fail. The design is written; the implementation is not started.
- **It is slower than perl.** On six warm microbenchmarks it reaches **0.14× to 0.40×** of perl's speed, and every start pays for launching a JVM.
- **XS modules without a Java port** do not load.
- About **three in ten** sampled CPAN modules still fail at least one of their tests.

**What comes next, in order:** compatibility · CPAN coverage · speed · `fork`.

<p class="small muted">Performance source: dev/bench/three_engine_comparison.md. Perl 5.42.2, Temurin 24.0.2, macOS arm64, startup excluded.</p>

<div class="takeaway">The workshop showed one loop running faster than perl. The runtime has since gained destructors, threads, and exact scope cleanup, and these are the numbers measured now.</div>

Note:
Be direct: the workshop showed a tight integer loop at 2.2 times perl's speed. That no longer holds; the numeric loop in the current benchmark is at 0.24.
The benchmark does not measure startup, so do not quote a startup figure.
fork will be pseudo-processes on threads, the approach perl uses on Windows.

---

<!-- .slide: data-section="Try it" -->

## Check your own code in ten minutes

```bash
java -version                          # 24 or later? If not, install a JDK (for example Eclipse Temurin)

git clone https://github.com/fglock/PerlOnJava
cd PerlOnJava && make                  # one command; builds the JAR and runs its tests

cd ~/src/my-project
~/PerlOnJava/jcpan install Some::Dependency     # only what is not bundled
~/PerlOnJava/jprove -r t/                       # your own test suite
```

1. Run your tests under `jprove`. Compare with `prove`.
2. If a dependency fails, look it up in the published CPAN report; it may already be known.
3. Report what differs. A short script that prints different output under `perl` and `jperl` is the best bug report there is.

<div class="takeaway">The only Java step is installing it. It sits beside perl and touches nothing of perl's.</div>

Note:
A JDK is the Java package that includes the tools the build needs; it is a normal package on every distribution.
The first make downloads the build tool and takes a while because it runs the unit tests.
Modules installed by jcpan go to a PerlOnJava-specific directory, not into perl's site_perl.

---

<!-- .slide: class="statement" data-background-color="#0b2f5c" -->

## Three questions, three answers

<div class="cards">
<div><div class="n">1 · Does my code run?</div>DESTROY, threads, regex, Moose, DBI, Dancer2: yes. <code>fork</code>: no.</div>
<div><div class="n">2 · How do you know?</div>575 of 575 core test files. 70.9% of a random CPAN sample.</div>
<div><div class="n">3 · What does it cost?</div><code>git clone</code>, <code>make</code>, <code>jprove -r t/</code></div>
</div>

Slower than perl today, and honest about it.

<div class="lead"><strong>github.com/fglock/PerlOnJava</strong><br>Thanks to everyone who wrote perl's tests and CPAN's test suites. This project stands on them.</div>

Note:
Leave this slide up during questions.
Likely questions: Raku; an XS compatibility layer; Windows; startup time; whether core perl could use the test findings; why Java 24.
