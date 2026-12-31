<!-- .slide: class="title" -->

# PerlOnJava

<div class="subtitle">Perl 5 on the JVM — with Moose, DBI, and threads</div>

<div class="byline">
Flavio S. Glock<br>
FOSDEM 2027 · Perl and Raku devroom<br>
github.com/fglock/PerlOnJava
</div>

Note:
25-minute slot: 20 minutes of talk, 5 for questions. 21 slides. The dark statement slides take about 30 seconds each (the closing slide stays up for Q&A).
Audience: FOSDEM Perl and Raku devroom — experienced Perl 5 developers, CPAN and toolchain authors, Perl core contributors, Raku and VM enthusiasts, and polyglot FOSDEM attendees.
Pacing for a tired room: every slide states one message in its title, gives a one-line context sentence underneath, and ends with a question/answer or takeaway at the bottom. Pause two seconds on the amber question boxes before revealing the answer.

---

<!-- .slide: class="statement" data-background-color="#0b2f5c" -->

<div class="kicker">PerlOnJava · Perl 5 on the JVM</div>

## Can your Perl library run where only Java is allowed?

<div class="lead">PerlOnJava compiles Perl 5 to run on a Java virtual machine — no C compiler, no <code>perl</code> binary, no rewrite.</div>

<div class="cards">
<div><div class="n">1 · Does my code run?</div>core Perl, CPAN modules, DBI, Java embedding</div>
<div><div class="n">2 · How do you know?</div><code>perl</code>'s tests, random CPAN tests, honest limits</div>
<div><div class="n">3 · How do I try it?</div>one <code>t/</code> test under <code>prove</code> and <code>jprove</code></div>
</div>

Three questions. We will answer them in order.

Note:
Ask who maintains a Perl module or CPAN distribution whose t/ suite defines every edge case, or who has been told "this service only deploys on the JVM".
Say the three questions aloud. They return on the checkpoint slide and the closing slide.

---

<!-- .slide: data-section="Overview" -->

<div class="kicker">Overview · What PerlOnJava is</div>

## An independent Perl 5 runtime inside one Java JAR

<div class="define">PerlOnJava compiles Perl source directly for the Java Virtual Machine (JVM) — it does not wrap the <code>perl</code> binary.</div>

```bash
./jperl -E 'say "Hello from the JVM"'
./jprove -r t/
```

- **Same tools, `j` prefix:** `jperl`, `jcpan`, `jprove`, `jperldoc`, and `jperl -d`.
- **Targets Perl 5.44 / *blead* (reports 5.44.2):** `signatures`, `try`/`catch`, `defer`, `class`; 150+ modules bundled.
- **One JAR on Java 24+:** runs unchanged on Linux, macOS, and Windows; same license as Perl.

<div class="takeaway">JRuby runs Ruby on the JVM; PerlOnJava does the same for Perl 5.</div>

Note:
No C code from the Perl interpreter is involved. BEGIN, use, source filters, and eval work without a separate build step.
Point out modern Perl syntax explicitly so nobody assumes this is a Perl 5.8 subset. Raku attendees will recognize the JVM-backend trade-offs from Rakudo on JVM.

---

<div class="kicker">Overview · When to use PerlOnJava</div>

## Another place Perl can run — not a replacement for `perl`

<div class="define">PerlOnJava targets environments where Java is required or useful, not replacing standard <code>perl</code> everywhere.</div>

- **JVM-only deployment:** one file, no `perl` build, no C compiler, no external shared libraries to install.
- **Java ecosystem:** any Java database driver works behind `DBI`; existing Perl embeds into Java apps.
- **Healthier Perl:** a second implementation shows what the test suite actually specifies.

<div class="ask">Should you switch your existing Perl servers to PerlOnJava?</div>

<div class="answer fragment">Only if you need JVM deployment or Java libraries. Standard <code>perl</code> is more mature, faster on most workloads, and supports native C/XS.</div>

Note:
Say the "no" out loud early. It makes every result after it more credible.
For Perl core and Raku attendees: Raku built Roast so multiple implementations share a spec; Perl 5 has no written spec, so running perl's own t/ suite on a second runtime exposes implicit C assumptions.

---

<div class="kicker">Overview · Java terms translated for Perl developers</div>

## You write Perl — here are the five Java words you will hear

<div class="define">No Java background is needed for this talk; this table maps Java terms used on later slides to Perl equivalents.</div>

| In the Perl world | In the Java world |
|---|---|
| `perl` runtime | **`java`** (the Java Virtual Machine / JVM) |
| perl's internal op tree | **bytecode** (compact instructions the JVM runs and JIT-compiles) |
| a module tarball or fatpacked script | a **JAR** (one zip file holding everything) |
| XS (calling C from Perl) | **JNI or FFM** (calling C from Java) |
| reference counting (frees at once) | a **garbage collector** (frees memory later, in the background) |

<div class="takeaway">You stay on the left: Perl source, CPAN, <code>jperl</code>. You only need <code>java</code> installed.</div>

Note:
Do not rush this slide; it keeps everyone oriented when bytecode, JIT, JAR, or garbage collector come up later.
The garbage collector row sets up DESTROY on slide 7.
PerlOnJava's own POSIX layer uses Java 24's Foreign Function and Memory API (FFM, JEP 454) instead of JNR-POSIX; the jperl launcher still passes --sun-misc-unsafe-memory-access=allow for transitive Java libraries (such as ASM and ICU4J).

---

<!-- .slide: data-section="Core Perl" -->

<div class="kicker">1 · Does my code run? · Progress since GPW 2026</div>

## Two "JVM-incompatible" Perl features now work

<div class="define">At the German Perl/Raku Workshop in 2026, three Perl features were listed as incompatible with the JVM: <code>DESTROY</code>, threads, and <code>fork</code>.</div>

| Feature | GPW 2026 | Today |
|---|---|---|
| `DESTROY` & `weaken` | "JVM-incompatible" | Fires at scope exit, like `perl` |
| Threads | Not implemented | `threads`, `threads::shared`, `Thread::Queue` |
| Regex | Java's regex engine | Perl-compatible Joni fork, with recursion |
| CPAN | Copy pure-Perl by hand | `jcpan install`; Moose bundled |
| Core `t/` tests | ~200,000 checks | 680,762 checks in 575 files |
| `fork` | No | Still no |

<div class="ask">Out of <code>fork</code>, <code>DESTROY</code>, and threads, how many work today?</div>

<div class="answer fragment"><strong>Two of three:</strong> <code>DESTROY</code> and threads. Only <code>fork</code> is still missing.</div>

Note:
The "GPW 2026" column comes from dev/presentations/German_Perl_Raku_Workshop_2026, framed so attendees who were not there follow immediately.
Taint mode (-T) was also completed since then. Do not skip the last row.

---

<div class="kicker">1 · Does my code run? · Core Perl: deterministic cleanup</div>

## `DESTROY` fires at scope exit, on a garbage-collected VM

<div class="define">Java's garbage collector frees unused objects later in the background — too late for Perl locks, handles, and transactions.</div>

```perl
use v5.36;
package Lock { sub new     { say "acquire"; bless {}, shift }
               sub DESTROY { say "release" } }
{
    my $lock = Lock->new;
    say "working";
}
say "after the block";
```

Selective reference counting tracks only `DESTROY` classes and `weaken` targets; plain data stays on the JVM GC, so plain cycles do not leak.

<div class="ask">When is "release" printed?</div>

<div class="answer fragment">At the closing brace, <strong>before</strong> "after the block" — identical to <code>perl</code>.</div>

Note:
Output is identical under perl, jperl, and jperl --interpreter; checked for this deck.
Perl relies on deterministic scope-exit destruction far more heavily than languages designed around tracing GCs (like Java or Raku), which is why selective reference counting over the JVM GC was essential.
Known difference: Internals::SvREFCNT returns an approximate value.

---

<div class="kicker">1 · Does my code run? · Core Perl: concurrency</div>

## Perl ithreads run unchanged on Java virtual threads

<div class="define">Perl threads clone interpreter state per worker and share only <code>:shared</code> data; PerlOnJava maps each worker to a JVM thread.</div>

```perl
use v5.36;
use threads;
use Thread::Queue;
my $q = Thread::Queue->new(1 .. 20);  $q->end;
my @workers = map {
    threads->create(sub {
        my $sum = 0;
        while (defined(my $n = $q->dequeue)) { $sum += $n * $n }
        return $sum;
    })
} 1 .. 4;
my $total = 0;  $total += $_->join for @workers;
say $total;                                   # 2870
```

<div class="ask">What has to change in this script to use all CPU cores on the JVM?</div>

<div class="answer fragment"><strong>Nothing.</strong> Perl's own four thread-module test suites pass unmodified: 1,891 checks.</div>

Note:
$Config{useithreads} is defined. CLONE, CLONE_SKIP, lock, and cond_* are supported.
Workers run on Java 24 virtual threads by default (platform threads are selectable via JPERL_THREAD_MODE=platform).
DBI connections are runtime-owned and cannot cross a thread boundary: open a connection inside each worker and return plain Perl data through join.

---

<div class="kicker">1 · Does my code run? · Core Perl: regular expressions</div>

## A Perl-extended regex engine replaced Java's

<div class="define">Java's built-in <code>java.util.regex</code> rejects many Perl patterns, so PerlOnJava switched to a maintained fork of Joni extended for Perl.</div>

```perl
use v5.36;
my $balanced = qr/ \( (?: [^()]++ | (?R) )* \) /x;         # recursion
say "ok" if "f(a(b)c)" =~ $balanced;

say "ok" if "price: 1200 EUR" =~ /(?<=price:\s{1,5})\d+/;  # variable lookbehind
```

<div class="ask">Both patterns failed under Java's regex engine. What happens now?</div>

<div class="answer fragment">Both print <strong>ok</strong> — along with Unicode properties, grapheme clusters, <code>(*SKIP)</code>/<code>(*FAIL)</code>, and <code>(?{ code })</code>.</div>

Note:
Both examples print "ok" under perl, jperl, and jperl --interpreter; checked for this deck.
Also supported: /xx, re 'strict', lexical re pragmas, and Unicode 17/18 properties and case folding.
Remaining regex gaps are tracked in the feature matrix; this is not a claim of complete parity.

---

<!-- .slide: class="statement" data-background-color="#0b2f5c" -->

<div class="kicker">Checkpoint · Halfway through Question 1</div>

## Core Perl 5 runs.

<div class="cards">
<div><div class="n">DESTROY</div>scope-exit cleanup, with <code>weaken</code></div>
<div><div class="n">Threads</div>ithreads on JVM threads; 1,891 checks pass</div>
<div><div class="n">Regex</div>recursion, lookbehind, control verbs</div>
</div>

<div class="lead">Next: real Perl code is mostly <strong>CPAN modules, databases, and integration</strong>. Do those work?</div>

Note:
Pause here. This slide resets anyone who zoned out: core Perl runs, now we move to CPAN modules, databases, and embedding in Java.

---

<!-- .slide: data-section="CPAN & Java" -->

<div class="kicker">1 · Does my code run? · CPAN: C/XS extensions</div>

## C/XS modules cannot load — Java ports replace them

<div class="define">XS modules contain C code compiled against <code>perl</code>'s internals, which a JVM cannot load; no C compiler is needed on any platform.</div>

When a module calls `XSLoader::load`:

1. **A Java implementation is bundled:** it loads transparently (`DBI`, `JSON`, `DateTime`, `Digest::*`, `List::Util`, `Compress::Zlib`, `XML::LibXML`, ...).
2. **A pure-Perl fallback exists:** the fallback runs automatically.
3. **Neither exists:** loading fails with a clear error.

<div class="ask">A CPAN module fails to load on PerlOnJava — what do you check first?</div>

<div class="answer fragment">Whether it depends on a C/XS module that has no Java port or pure-Perl fallback yet.</div>

Note:
This is the largest practical limit for adoption, so state it plainly.
For CPAN authors: shipping a pure-Perl fallback makes your distribution work on PerlOnJava automatically via jcpan.
Porting an XS-only module reuses the upstream .pm unchanged and implements only the C part in Java (docs/guides/module-porting.md).

---

<div class="kicker">1 · Does my code run? · CPAN: installing modules</div>

## Install and test CPAN modules directly with `jcpan`

<div class="define">PerlOnJava includes a CPAN client plus <code>ExtUtils::MakeMaker</code> and <code>Module::Build</code> support — no native build tools needed.</div>

```bash
jcpan install Try::Tiny       # fetch, build, test, install
jcpan -t Mojolicious          # run upstream tests without installing
```

Bundled or installable with `jcpan` today, among others:

<div class="chips">
<span>Moo</span><span>Moose</span><span>DBIx::Class</span><span>Catalyst</span><span>Mojolicious</span><span>Dancer2</span><span>Template Toolkit</span><span>WWW::Mechanize</span><span>Type::Tiny</span><span>Future::AsyncAwait</span>
</div>

<div class="takeaway">Check any pure-Perl module with the test suite you already trust: <code>jcpan -t Module::Name</code>.</div>

Note:
Moose (~99% of upstream tests pass) and Future::AsyncAwait (all 52 upstream test files, 221 assertions pass) ship bundled inside the JAR. The others install from CPAN via jcpan (DBIx::Class 0.082843 passes its full test suite; Dancer2 2.3.0 has a runnable example in examples/dancer2).
If asked about Object::Pad: a bundled partial implementation runs on PerlOnJava's native class compiler with an Object::Pad::MOP::Class subset (see docs/reference/feature-matrix.md); do not run jcpan -t Object::Pad because upstream CPAN Object::Pad uses C/XS.
Web apps run on the bundled Plack::Handler::Netty PSGI server (opt-in JPERL_RUNTIME_POOL_SIZE=N); no prefork because there is no fork.

---

<div class="kicker">1 · Does my code run? · CPAN: Moose and runtime code generation</div>

## Moose works — including `make_immutable`

<div class="define">Moose stresses a Perl runtime hard: it combines a meta-object protocol, typeglobs, signatures, and runtime <code>eval</code>.</div>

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

<div class="ask">Which line is the hardest test for a new Perl implementation?</div>

<div class="answer fragment"><code>make_immutable</code> — it generates constructor source at runtime and compiles it with <code>eval</code>.</div>

Note:
Upstream Moose and Class::MOP ship in the JAR; their XS parts are implemented in Java.
Verbal nod for modern Perl users: Moo + Type::Tiny and core `use feature 'class'` (Corinna) work too — Moose is shown here because `make_immutable` is a tough stress test for MOP, typeglobs, and string eval.
Identical output under perl, jperl, and jperl --interpreter; checked for this deck.

---

<div class="kicker">1 · Does my code run? · Databases: DBI</div>

## `DBI` runs on Java database drivers — no C client libraries

<div class="define">Java's standard database API (JDBC) replaces C <code>DBD::*</code> drivers; SQLite is already bundled inside the JAR.</div>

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

<div class="ask">How do you connect to PostgreSQL, MySQL, or Oracle without compiling a C library?</div>

<div class="answer fragment">Put the vendor's JDBC driver JAR on the classpath: <code>CLASSPATH=postgresql.jar ./jperl report.pl</code></div>

Note:
CLASSPATH is Java's equivalent of PERL5LIB. Every database vendor ships a JDBC driver as a JAR.
DSNs in dbi:Pg and dbi:mysql forms map to JDBC drivers. ./Configure.pl --search postgresql can look up Maven Central drivers too.

---

<div class="kicker">1 · Does my code run? · Java interoperability</div>

## Call existing Perl modules from inside a Java service

<div class="define">Java's standard Scripting API (JSR-223) lets Java code load your Perl files directly — your Java colleagues write these four lines.</div>

```java
ScriptEngine perl = new ScriptEngineManager().getEngineByName("perl");

perl.eval("use lib 'perl/lib'; use Log::Parser;");
Object summary = perl.eval("Log::Parser::summarize('access.log')");
```

- **Isolated runtimes:** each `ScriptEngine` owns its own `PerlRuntime` (no shared globals); `Compilable` caches compiled scripts.
- **Current limit:** `ScriptEngine.put()` bindings are not bridged yet; inputs pass through Perl source text.

<div class="takeaway">Your Perl modules stay ordinary files in <code>perl/lib</code>, tested by <code>t/</code> — not rewritten in Java.</div>

Note:
Log::Parser is an illustrative name, not a real module.
Runtime isolation answers a common Perl question: two ScriptEngines do not collide on @INC, $@, or package globals.
eval() returns a Java Object (a stringified scalar value for simple expressions).
If embedding the JAR directly without the jperl launcher script, pass --enable-native-access=ALL-UNNAMED (for JDK 24 FFM) and consider -Xss16m for deep Perl call stacks.

---

<!-- .slide: data-section="Evidence & limits" -->

<div class="kicker">2 · How do you know? · Core Perl and CPAN test suites</div>

## Unmodified upstream tests are our specification

<div class="define">Perl 5 has no written spec, so we never edit a test to pass — we run <code>perl</code>'s own <code>t/</code> suite and a rolling 10,000-module CPAN sample.</div>

<div class="figure">
<div><div class="n">575 / 575</div><div class="l">selected <code>perl</code> core <code>t/</code> files complete with 0 unexpected failures</div></div>
<div><div class="n">680,762</div><div class="l">planned core checks (0 unexpected failures; 10,335 skipped)</div></div>
<div><div class="n">1,891</div><div class="l">unmodified checks across <code>perl</code>'s four thread modules</div></div>
</div>

<div class="ask">Sample CPAN modules at random (among those passing on <code>perl</code>). What share pass every test?</div>

<div class="answer fragment">

**73.4%** on 2026-12-25 (**5,606 of 7,634** tested modules; one failing assertion counts as a fail):

<div class="bars" style="--max: 115">
<div class="w">2026-10-02</div><div class="pair"><div class="bar other" style="--v:62.8"><span>62.8%</span></div></div>
<div class="w">2026-12-07</div><div class="pair"><div class="bar other" style="--v:70.9"><span>70.9%</span></div></div>
<div class="w">2026-12-25</div><div class="pair"><div class="bar" style="--v:73.4"><span>73.4%</span></div></div>
</div>

</div>

Note:
575 files were selected from 589 imported (exclusions in docs/reference/testing.md); the 575 count includes files whose checks all skip (0/0), and skipped (10,335) / TODO (322) checks prove nothing — say so before someone asks. Core snapshot dated 2026-10-03, macOS, default mode (refresh before the talk if a newer run exists).
Sampling methodology: modules are picked at random from the CPAN index and tested with jcpan -t, and every dependency encountered during testing is also recorded. On 2026-12-25 (10,000 recorded): 5,606 pass, 2,028 fail (1,385 test failures, 414 timeouts, 72 unsupported XS, 10 dependency fails, 147 other); 2,298 skipped because standard perl failed, 47 perl timeouts, 21 skipped.
Refresh from dev/cpan-reports/cpan-compatibility.md before the talk.

---

<div class="kicker">2 · How do you know? · Limits and performance</div>

## Honest limits — and why it is slower than `perl` today

<div class="define">Three gaps matter in practice: no <code>fork</code>, ~27% of sampled CPAN modules still failing tests (plus missing XS ports), and slower warm execution than <code>perl</code>.</div>

**Warm throughput relative to `perl` = 1.0** (dashed line; 2026-12-24, heavily loaded host):

<div class="bars baseline" style="--max: 1.25">
<div class="w">Call a closure</div><div class="pair"><div class="bar" style="--v:0.08"><span>0.08</span></div></div>
<div class="w">Numeric loop</div><div class="pair"><div class="bar" style="--v:0.21"><span>0.21</span></div></div>
<div class="w">String operations</div><div class="pair"><div class="bar" style="--v:0.23"><span>0.23</span></div></div>
</div>

**No `fork`** (returns `undef`; prefork servers fail). **Priority:** compatibility · CPAN · speed · `fork`.

<div class="ask">The JVM has a fast JIT compiler — why is warm PerlOnJava still 4–12× slower than <code>perl</code>?</div>

<div class="answer fragment"><strong>Concrete compiler overhead:</strong> per-call heap allocations for <code>@_</code> and return lists, boxed scalars instead of primitive integers, uncached dynamic dispatch blocking JIT inlining, and large generated methods.</div>

Note:
Do not blame age or Perl semantics alone: C perl implements the exact same semantics and runs 4-12x faster on these loops.
Measured technical causes (see issue #2509, docs/faq/performance-and-startup.md, and dev/design/performance-improvements-handoff.md):
1. Per-call boundary overhead: general calls allocate RuntimeArray/RuntimeList containers plus save-stack, regex-state, and mortal-cleanup bookkeeping, letting boxes escape.
2. Always-boxed scalars: my $x is a heap RuntimeScalar (with volatile type/value fields inhibiting C2 hoisting) rather than a primitive JVM long/double.
3. Megamorphic dispatch: closure and method calls share PerlSubroutine.apply without invokedynamic inline caches, blocking HotSpot C2 inlining.
4. Generated bytecode bloat: extra per-variable and per-statement bookkeeping can trip HotSpot C1 register limits or C2 compile-size limits (seen on examples/life_bitpacked.pl, which reaches ~1.5x C perl once C2 finishes compiling).
5. Hot code in the interpreter: subs over 64 KB and anonymous closures from string eval (issue #2591) are not JIT-compiled by HotSpot.
Chart details: dashed line perl = 1.0; 2026-12-24 paired run matching slides-java.md (method dispatch 0.11, regex 0.26, string eval 0.27 vs JRuby 0.28 and 68.6x Groovy 4.0.33). Source: dev/bench/three_engine_comparison.md, Perl 5.42.2, Temurin 24.0.2, macOS arm64, startup excluded.
Of the 2,028 failing CPAN modules (26.6% of 7,634), only 72 are unsupported XS; 1,385 have test failures and 414 timed out.
Startup is not measured in this benchmark, so do not quote a startup figure. fork will be pseudo-processes on threads, as perl does on Windows.

---

<div class="kicker">2 · How do you know? · Execution model and workload fit</div>

## Two engines under the hood, and where PerlOnJava fits

<div class="define">A JVM takes time to start, then JIT-compiles hot code — so short scripts and long-running services behave very differently.</div>

| Workload | What dominates |
|---|---|
| **Short-lived CLI or one-liner** | Fresh JVM startup and module loading every run — **`perl` wins here**. |
| **Long-running service, embedded Perl, or I/O batch** | JVM starts once; HotSpot JIT compiles hot bytecode; DB or I/O often dominates. |

<div class="ask">If Perl compiles to JVM classes, why does string <code>eval</code> not stall on class loading?</div>

<div class="answer fragment">A <strong>second engine</strong> — PerlOnJava's own bytecode interpreter — runs one-shot <code>eval</code> strings, subs over the JVM's 64 KB limit, and <code>jperl -d</code>.</div>

Note:
Pacing: keep this slide under 40 seconds — the Perl room cares about workload fit and why eval works, not HotSpot internals. Keep energy for Slide 20 and Q&A.
Both engines share one runtime and call each other transparently; Perl code cannot tell which engine ran a sub.
Precision on eval: the eval body and anonymous closures (sub { ... }, including Moose's Eval::Closure / make_immutable) currently compile to InterpretedCode without generating JVM classes (issue #2591 tracks compiling eval closures to JVM classes). Named subs defined inside string eval (eval 'sub foo { ... }') are parsed eagerly and compiled lazily to a JVM class on first call in default JVM mode.
Time your real workload end-to-end on both runtimes, and verify outputs match before comparing elapsed time.

---

<div class="kicker">2 · How do you know? · Security and supply chain</div>

## What you can verify yourself before running it

<div class="define">PerlOnJava is a volunteer-maintained runtime, not a sandbox — untrusted Perl still needs a container.</div>

- **Inspect the JAR:** a CycloneDX bill of materials (`META-INF/sbom/sbom.json`) lists every Java library and bundled Perl module.
- **No C build step for Perl modules:** XS replacements run in Java on a memory-safe VM.
- **Security process:** `SECURITY.md`, private advisories, and CPANSec coordination for bundled CPAN modules.
- **Transparent provenance:** AI-assisted commits are labelled in git and human-reviewed (`AI_POLICY.md`); behaviour is verified by upstream tests.

<div class="ask">How do you decide whether to trust a new Perl runtime with your code?</div>

<div class="answer fragment">Run your own tests against <code>perl</code>, and audit <code>META-INF/sbom/sbom.json</code> — the same way you vet any dependency.</div>

Note:
The CycloneDX SBOM is generated on every build and works with standard vulnerability scanners. Only the latest release gets fixes.
Precision on native code: Perl modules never build or load XS/JNI libraries, and PerlOnJava's own POSIX layer uses JDK 24 FFM (the jperl launcher still passes --sun-misc-unsafe-memory-access=allow for transitive Java libraries such as ASM and ICU4J). Three bundled Java libraries (sqlite-jdbc, snappy-java, zstd-jni) ship prebuilt JNI inside the JAR and are listed in sbom.json.
Taint mode (-T) is implemented, but SECURITY.md says not to rely on it as the primary control.
AI policy details (if asked): commits carry Generated-with and Co-Authored-By trailers; a human committer reviews and takes responsibility for correctness and licensing.

---

<!-- .slide: data-section="Try it" -->

<div class="kicker">3 · How do I try it? · Compare one test file</div>

## Test your own Perl module in five commands

<div class="define">Requires JDK 24+; <code>make</code> builds the JAR and runs the full unit-test suite (or grab a GitHub release); <code>jcpan</code> never touches system <code>perl</code>.</div>

```bash
git clone https://github.com/fglock/PerlOnJava.git
cd PerlOnJava && make
poj=$PWD && cd ~/src/my-module
prove -l t/parser.t
"$poj/jprove" -l t/parser.t
```

- Existing `local::lib` / Carton pure-Perl tree? Point `jprove` at it via `-Ilocal/lib/perl5` or `PERL5LIB`, or install with `"$poj/jcpan" install`.
- Found a difference? Reduce it to a small reproducer and open an issue with both outputs.

<div class="takeaway">Once one test matches <code>perl</code>, compare the full suite with <code>prove -lr t/</code> and <code>jprove -lr t/</code>.</div>

Note:
A JDK is the standard Java package that includes javac; available on every Linux distribution, Homebrew, and Windows package managers. Prebuilt GitHub Releases, a Dockerfile, and a make deb target are also available.
Warn attendees that the first `make` downloads the Gradle wrapper and runs the full unit test suite (several minutes).

---

<!-- .slide: class="statement" data-background-color="#0b2f5c" -->

<div class="kicker">Summary · PerlOnJava</div>

## Three questions, three answers

<div class="cards">
<div><div class="n">1 · Does my code run?</div><code>DESTROY</code>, threads, regex, Moose, DBI, Dancer2: yes. <code>fork</code>: no.</div>
<div><div class="n">2 · How do you know?</div>575/575 core files; 73.4% (5,606/7,634) random CPAN pass; slower than <code>perl</code> today.</div>
<div><div class="n">3 · How do I try it?</div><code>git clone</code>, <code>make</code>, <code>jprove -lr t/</code></div>
</div>

<div class="lead"><strong>github.com/fglock/PerlOnJava</strong><br>Thanks to everyone who wrote <code>perl</code>'s tests and CPAN's test suites. This project depends on their work.</div>

Note:
Leave this slide up during questions.
Security: point back to slide 19 — verify behaviour with tests and contents with META-INF/sbom/sbom.json; not a sandbox.
Likely Perl & Raku devroom questions:
- Raku: separate language (Rakudo/MoarVM/JVM); PerlOnJava targets Perl 5 blead and CPAN.
- Modern Perl: signatures, try/catch, defer, use feature 'class', and Future::AsyncAwait are implemented; Object::Pad uses the native class compiler + MOP subset.
- CPAN authors: pure-Perl fallbacks work automatically; XS-only modules need a Java bridge reusing the upstream .pm.
- Core perl / p5p: a second implementation highlights underspecified tests and C-internal assumptions in t/.
- Why Java 24+: FFM API (JEP 454) without Unsafe warnings, plus Java 24 virtual threads.
- Eval closures: issue #2591 tracks compiling anonymous closures inside string eval to JVM classes.
- Startup time: not measured in the warm benchmark shown, so do not quote a number.
- Windows: tested in GitHub Actions CI alongside Ubuntu; same JAR runs on all three OSes.
