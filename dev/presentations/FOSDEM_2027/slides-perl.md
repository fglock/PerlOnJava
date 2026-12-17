<!-- .slide: class="title" -->

# PerlOnJava

<div class="subtitle">Perl 5 on the JVM, with Moose, DBI, and threads</div>

<div class="byline">
Flavio S. Glock<br>
FOSDEM 2027 · Perl and Raku devroom<br>
github.com/fglock/PerlOnJava
</div>

Note:
25-minute slot: 20 minutes of talk, 5 for questions. 21 slides. The two dark slides take about 30 seconds each.
Audience: knows Perl well, may never have compiled a Java program, has mostly not tried this project.
Pacing for a tired room: ask the question on the amber boxes, wait two seconds, then click to reveal the answer.

---

<!-- .slide: class="statement" data-background-color="#0b2f5c" -->

## "From now on, we only use Java."

<div class="lead">What happens to the Perl code that the business depends on? Usually: rewrite it, or keep it on an old server that nobody may change.</div>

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

- The tools you know, with a `j` in front: `jperl`, `jcpan`, `jprove`, `jperldoc`.
- Follows *blead*; reports itself as Perl 5.44. More than 150 modules bundled.
- One JAR file; the same file runs on Linux, macOS, and Windows. Same license as Perl.
- No separate build step: `BEGIN`, `use`, source filters, and `eval` work as in perl.

<div class="takeaway">It does not use the <code>perl</code> binary. JRuby runs Ruby on the JVM; PerlOnJava does the same for Perl.</div>

Note:
No C code from the Perl interpreter is involved. The scripts are unchanged; what executes them is different.

---

## Why you might want it, and when you do not

- **Deployment where only Java is allowed.** One file, no perl build, no C compiler, no shared libraries.
- **Java libraries from Perl.** Any Java database driver works behind `DBI`.
- **Perl inside a Java application.** Existing Perl becomes a library, not a rewrite.
- **A second implementation is good for the language.** It shows which behaviours are defined by tests, and which exist only by accident.

<div class="ask">Should you switch to it?</div>

<div class="answer fragment">If you do not need the JVM: <strong>no</strong>. perl is faster, more mature, and runs every XS module.</div>

<div class="takeaway">This is one more place Perl can run. It is not a replacement for perl.</div>

Note:
Say the "no" out loud. It makes everything after it more credible.

---

## The JVM in 60 seconds, for people who have never compiled Java

This slide is about Java in general. It is not about PerlOnJava.

| In the Perl world | In the Java world |
|---|---|
| `perl`, the program that runs your code | `java`, the Java virtual machine (JVM) |
| perl's internal op tree | **bytecode**: compact instructions the JVM executes |
| a tarball of modules, or a fatpacked script | a **JAR**: one zip file holding everything |
| XS: calling C code from Perl | JNI or JNA: calling C code from Java |
| reference counting frees memory at once | a **garbage collector** frees it later, in the background |
| CPAN | Maven Central |

- The JVM starts by interpreting bytecode, then turns the most-used parts into machine code while the program runs. That is the **JIT**.
- It is on servers, laptops, and phones, and operations teams already know how to run it.

<div class="takeaway">With PerlOnJava you stay in the left column: Perl source, CPAN, <code>jperl</code>. You write no Java. You only need <code>java</code> installed.</div>

Note:
This slide exists so that nobody is lost when the words JAR, bytecode, JIT or garbage collector come up. Do not rush it.
The garbage collector row matters later: it is why DESTROY was hard.
The table compares the two ecosystems only. What PerlOnJava does with XS and CPAN comes later: XS modules get a Java implementation, and CPAN is used through jcpan.
JNI is the original interface, JNA is a library that makes it easier, and recent Java versions add the Foreign Function and Memory API.

---

<!-- .slide: data-section="Since the workshop" -->

## Since the German Perl/Raku Workshop 2026

<div class="ask">That deck listed three things as incompatible with the JVM: <code>fork</code>, <code>DESTROY</code>, threads. How many are done?</div>

| | At the workshop | Today |
|---|---|---|
| `DESTROY` | "Incompatible with the JVM" | Runs at the same moment as in perl, with `weaken` |
| Threads | Not implemented | `threads`, `threads::shared`, `Thread::Queue` |
| Regex | Java's engine plus a translation layer | A Perl-compatible engine, with recursion |
| CPAN | Copy pure-Perl modules by hand | `jcpan install`; Moose bundled |
| Taint mode (`-T`) | Partial | Implemented |
| Core tests | About 200,000 | 680,762 checks in 575 files |
| `fork` | No | Still no |

<div class="takeaway fragment">Two of the three: <code>DESTROY</code> and threads. The next slides show them.</div>

Note:
The "at the workshop" column is taken from that deck (dev/presentations/German_Perl_Raku_Workshop_2026), which listed fork, DESTROY and threading as JVM-incompatible.
Do not skip the last row.

---

<div class="kicker">Question 1 · Does my code run?</div>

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

<div class="takeaway">An object that releases a lock, a file, or a transaction when it goes out of scope works as it does under perl.</div>

Note:
Output is identical under perl, jperl, and jperl --interpreter; checked for this deck.
Known difference: Internals::SvREFCNT returns an approximate value. Code that inspects raw refcounts may differ.

---

<div class="kicker">Question 1 · Does my code run?</div>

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

<div class="ask">What has to change in this script to run it on the JVM?</div>

<div class="answer fragment"><strong>Nothing.</strong> Same ithreads model as perl. The tests that ship with perl's thread modules pass without changes: 1,891 checks.</div>

Note:
$Config{useithreads} is defined. Each thread gets its own copy of the interpreter; only :shared data is common.
Each Perl thread runs on a JVM thread, so workers use all cores. By default these are Java "virtual threads", which are cheap to create.
The usual ithreads advice still applies: share small coordination data, keep bulk data thread-local.

---

<div class="kicker">Question 1 · Does my code run?</div>

## Regular expressions

At the workshop the regex engine was Java's, behind a translation layer. Today all matching uses a maintained fork of the Joni engine, extended for Perl semantics.

```perl
my $balanced = qr/ \( (?: [^()]++ | (?R) )* \) /x;         # recursion
say "ok" if "f(a(b)c)" =~ $balanced;

say "ok" if "price: 1200 EUR" =~ /(?<=price:\s{1,5})\d+/;  # variable-length lookbehind
```

<div class="ask">Both of these failed to compile at the workshop. Today?</div>

<div class="answer fragment">Both print <strong>ok</strong>. Also: grapheme clusters, Unicode properties, <code>(*SKIP)</code> and <code>(*FAIL)</code>, <code>(?{ code })</code> and <code>(??{ code })</code>.</div>

<div class="takeaway">Patterns that perl accepts are no longer rejected because Java's regex engine lacks a feature.</div>

Note:
Both examples print "ok" under perl, jperl and jperl --interpreter; checked for this deck.
Remaining regex gaps are tracked in the feature matrix; this is not a claim of complete parity.

---

<!-- .slide: class="statement" data-background-color="#0b2f5c" -->

<div class="kicker">Checkpoint</div>

## The language runs.

<div class="cards">
<div><div class="n">DESTROY</div>at the right moment, with <code>weaken</code></div>
<div><div class="n">Threads</div>ithreads; perl's own thread tests pass</div>
<div><div class="n">Regex</div>recursion, lookbehind, control verbs</div>
</div>

That was the first half of question 1, "does my code run?".

<div class="lead">The second half: your code is mostly <strong>other people's modules</strong>. Do those run?</div>

Note:
Pause here. This slide is for anyone who stopped listening: they can follow the talk again from this point.

---

<!-- .slide: data-section="Your modules" -->

<div class="kicker">Question 1 · Does my code run?</div>

## What about XS modules

An XS module contains C code compiled against perl's internals. A JVM cannot load it.

<div class="ask">So what happens when a module calls <code>XSLoader::load</code>?</div>

<div class="answer fragment">

1. **A Java implementation exists:** it is loaded, and the module works. `DBI`, `JSON`, `DateTime`, `Digest::*`, `List::Util`, `Compress::Zlib`, `XML::LibXML`, and many more.
2. **The module has a pure-Perl fallback:** the fallback is used.
3. **Neither exists:** the module fails to load, with an error.

</div>

No C compiler is needed, on any platform.

<div class="takeaway">Each XS module needs its own Java implementation, written by hand. If a module fails to load, first check if it depends on an XS module that has none yet.</div>

Note:
This is the largest practical limit for adoption, so name it clearly.
Porting an XS module means writing its C part in Java against the PerlOnJava runtime; the Perl part is reused unchanged.

---

<div class="kicker">Question 1 · Does my code run?</div>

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

<div class="kicker">Question 1 · Does my code run?</div>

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

<div class="ask">Which line is the hardest for a new Perl implementation?</div>

<div class="answer fragment"><code>make_immutable</code>: it writes constructor source and compiles it with <code>eval</code>. It works.</div>

<div class="takeaway">Moose uses the meta-object protocol, typeglobs, and string eval. If Moose works, many other modules work.</div>

Note:
Upstream Moose and Class::MOP ship in the JAR; their XS parts are implemented in Java.
Identical output under perl, jperl and jperl --interpreter; checked for this deck.

---

<div class="kicker">Question 1 · Does my code run?</div>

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

<div class="ask">Which C library did you have to install for this?</div>

<div class="answer fragment"><strong>None.</strong> Java database drivers (JDBC) replace the <code>DBD::*</code> XS code. SQLite is bundled; for others:</div>

```bash
CLASSPATH=postgresql.jar ./jperl report.pl
```

<div class="takeaway">No database client libraries to compile. If Java can connect to the database, your Perl code can too.</div>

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

- It is Java's standard way to run a scripting language. They add the PerlOnJava JAR to their application.
- Your Perl modules stay as ordinary files in a directory (here `legacy/lib`).
- The business rules stay in Perl, tested with their existing Perl tests.
- Not done yet: passing Java objects in as Perl variables. Today, values go in through the source text.

<div class="takeaway">The answer to "we only use Java" does not have to be "rewrite it".</div>

Note:
Billing::Rules is an illustrative name, not a real module.
This slide is what the audience takes back to their employer; spend the time on the second bullet.

---

<!-- .slide: data-section="How we know" -->

<div class="kicker">Question 2 · How do you know?</div>

## The evidence

<div class="figure">
<div><div class="n">575 / 575</div><div class="l">selected files from perl's own <code>t/</code> directory complete without unexpected failures</div></div>
<div><div class="n">680,762</div><div class="l">planned checks in those files; 0 unexpected failures; 10,335 skipped</div></div>
<div><div class="n">1,891</div><div class="l">more checks, in a separate set: the tests that ship with perl's four thread modules, not modified</div></div>
</div>

<div class="ask">Take modules at random from all of CPAN. What share pass every one of their tests here?</div>

<div class="bars fragment" style="--max: 115">
<div class="w">2026-10-02</div><div class="pair"><div class="bar other" style="--v:62.8"><span>62.8%</span></div></div>
<div class="w">2026-12-07</div><div class="pair"><div class="bar" style="--v:70.9"><span>70.9%</span></div></div>
</div>

- 5,447 of the 7,686 sampled modules that pass under perl. One failing assertion counts as a fail.
- **Tests are never edited to pass.** When a test fails, the implementation is wrong.

<div class="takeaway">Perl has no written specification. The tests are the specification, and perl is the reference.</div>

Note:
575 files were selected from 589 imported; exclusions are listed in the repository. Skipped checks prove nothing; say so before someone asks. Core snapshot dated 2026-10-03, one platform, default mode.
Random selection matters: it measures CPAN as it is, not the modules we chose to fix. The lists of passing and failing modules are published.
Refresh from dev/cpan-reports/cpan-compatibility.md before the talk.

---

<div class="kicker">Question 2 · How do you know?</div>

## Why would you trust it?

<div class="ask">It is new, it is not perl, and you are asked to run your code on it. What can you verify yourself?</div>

- **Its behaviour.** The tests are perl's and CPAN's, not ours. Run them, or run yours, and compare with perl.
- **Its contents.** One JAR. A bill of materials inside it (`META-INF/sbom/sbom.json`) lists every Java library and bundled Perl module with its version.
- **No C to compile.** XS is replaced by Java on a memory-safe VM, so there is no native build step to audit.
- **A way to report problems.** `SECURITY.md`, private advisories; bundled CPAN modules go through CPANSec.

**What it is not:** a sandbox. Untrusted Perl still needs a container. Only the latest release gets fixes. It is maintained by volunteers.

<div class="takeaway">Treat it like any new dependency: run the tests yourself, and read the list of its contents.</div>

Note:
The bill of materials is in CycloneDX format, generated on every build, and usable with the usual vulnerability scanners. Java dependencies are watched weekly for updates.
Taint mode (-T) is implemented, but the project's own security policy says not to rely on it as the primary control.
If asked about AI: AI-assisted commits are labelled in the commit message, reviewed by a human who takes responsibility, and go through the same tests. The policy is AI_POLICY.md in the repository. The argument is the same either way: the tests are the judge, and they were written by other people.

---

## What does not work, or does not work well

- **`fork` is not implemented.** It returns `undef`. Prefork servers, `Parallel::ForkManager`, and tests that fork will fail. The design is written; the implementation is not started.
- **It is slower than perl**, and every start includes the time to launch a JVM. Warm speed relative to perl (dashed line = 1.0):

<div class="bars baseline" style="--max: 1.25">
<div class="w">Call a closure</div><div class="pair"><div class="bar" style="--v:0.14"><span>0.14</span></div></div>
<div class="w">Numeric loop</div><div class="pair"><div class="bar" style="--v:0.24"><span>0.24</span></div></div>
<div class="w">Compile an <code>eval</code> string</div><div class="pair"><div class="bar" style="--v:0.40"><span>0.40</span></div></div>
</div>

- **XS modules without a Java port** do not load.
- About **30%** of the sampled CPAN modules still fail at least one of their tests.

**What comes next, in order:** compatibility · CPAN coverage · speed · `fork`.

<div class="takeaway">The workshop showed one loop faster than perl. Since then the runtime gained destructors, threads, and exact scope cleanup. These are today's numbers.</div>

Note:
Dashed line: perl = 1.0. Three of six workloads shown; the other three are between 0.27 and 0.29. Source: dev/bench/three_engine_comparison.md, Perl 5.42.2, Temurin 24.0.2, macOS arm64, startup excluded.
Be direct: the workshop showed a tight integer loop at 2.2 times perl's speed. That no longer holds; the numeric loop in the current benchmark is at 0.24.
The benchmark does not measure startup, so do not quote a startup figure.
fork will be pseudo-processes on threads, the approach perl uses on Windows.

---

## Why speed is hard to predict on the JVM

<div class="define"><strong>JIT</strong>: the JVM compiles code to machine code while it runs, most-used code first. <strong>Warm-up</strong>: the time before that has happened. <strong>Inlining</strong>: copying a small sub into its caller.</div>

<div class="tiers">
<div class="t own">Our interpreter<small>the fallback</small></div>
<div class="r">Very large subs, over <strong>64 KB</strong> once compiled · <code>goto $label</code> and <code>last $label</code> with a computed label</div>
<div class="t l0">JVM interpreter<small>slow, starts at once</small></div>
<div class="r">Every sub starts here · a sub over <strong>8,000 bytes</strong> once compiled stays here permanently</div>
<div class="t l1">Compiler "C1"<small>quick; faster code</small></div>
<div class="r">After about <strong>200</strong> calls, or a loop that has run a few thousand times</div>
<div class="t l2">Compiler "C2"<small>slow; much faster code</small></div>
<div class="r">After about <strong>5,000</strong> calls, or a loop that has run tens of thousands of times</div>
<div class="t l3">C2, with inlining<small>fastest</small></div>
<div class="r">Up to <strong>35 bytes</strong>: always · up to <strong>325 bytes</strong>: only if called often · never more than <strong>15</strong> calls nested inside one another</div>
</div>

<p class="small muted">Bytes are the size of the compiled sub, not of your Perl source. The counts rise while the JVM is busy compiling, and when the JVM's assumption about the code is wrong, the sub goes back to the JVM interpreter.</p>

<div class="takeaway">The same sub can run in five ways, and a small edit can move it between them. Measure your own code, and run it long enough.</div>

Note:
Do not read the rules. The point is how many there are. One sentence: perl runs your sub the same way on the first call and the millionth; the JVM does not.
This is why a short benchmark misleads in both directions: too short and nothing was compiled yet; a tight loop and everything was inlined.
C1 and C2 are the names of the JVM's two compilers. C1 compiles quickly and optimises little; C2 compiles slowly and optimises a lot.
JPERL_SHOW_FALLBACK=1 jperl script.pl prints a note when a sub went to PerlOnJava's own interpreter.
Static goto LABEL is compiled normally; only the computed form falls back.
Numbers are the defaults of the Java 24 JVM, read with java -XX:+PrintFlagsFinal.

---

<!-- .slide: data-section="Try it" -->

<div class="kicker">Question 3 · What does it cost to check?</div>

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
3. Report what differs. A short script that prints different output under `perl` and `jperl` is the most useful bug report.

<div class="takeaway">The only Java step is installing it. It is installed next to perl and does not change your perl installation.</div>

Note:
A JDK is the Java package that includes the tools the build needs; it is a normal package on every distribution.
The first make downloads the build tool and takes a while because it runs the unit tests.
Modules installed by jcpan go to a PerlOnJava-specific directory, not into perl's site_perl.

---

<!-- .slide: class="statement" data-background-color="#0b2f5c" -->

## Three questions, three answers

<div class="cards">
<div><div class="n">1 · Does my code run?</div>DESTROY, threads, regex, Moose, DBI, Dancer2: yes. <code>fork</code>: no.</div>
<div><div class="n">2 · How do you know?</div>575 of 575 selected core test files. 70.9% of a random CPAN sample.</div>
<div><div class="n">3 · What does it cost?</div><code>git clone</code>, <code>make</code>, <code>jprove -r t/</code></div>
</div>

It is slower than perl today, and the numbers are published.

<div class="lead"><strong>github.com/fglock/PerlOnJava</strong><br>Thanks to everyone who wrote perl's tests and CPAN's test suites. This project depends on their work.</div>

Note:
Leave this slide up during questions.
Security: point back to the trust slide. Verify behaviour with the tests and contents with the bill of materials; it is not a sandbox.
Likely questions: Raku; an XS compatibility layer; Windows; startup time; whether core perl could use the test findings; why Java 24.
