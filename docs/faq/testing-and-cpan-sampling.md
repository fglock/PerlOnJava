# Core Test Selection and CPAN Compatibility Sampling

## Core test selection and CPAN failure causes

> **Question:** *"What was the selection criteria for those 575 core test
> files—what major subsystems of Perl's test suite are currently excluded—and
> among the one-third of CPAN modules that fail, what is the single biggest
> root cause?"*

### Short answer

1. **The 575 files are Perl's core language/runtime `t/` suite, not all ~3,070
   `.t` files in the upstream Perl repository.** Specifically, PerlOnJava
   imports all of upstream `perl5/t/` except `t/porting/` (39 C-source-tree
   lint tests), then excludes 14 non-portable files (`t/win32/`, two native
   `XS::APItest` big-memory stack tests, one host-relative microbenchmark, and
   two C-optree `B::walkoptree` tests). Excluded from that 575-file count are
   upstream `ext/` (282 files), `cpan/` (1,602 files), `dist/` (459 files), and
   `lib/` (84 files), some of which are validated in separate gates.
2. **In the 2026-12-25 random CPAN sample (73.4% pass, 26.6% fail), the raw
   tester summary shows test-suite failures (68.3% of failures) and timeouts
   (20.4%) ahead of explicitly tagged `XS unsupported` (3.6%) — but the raw
   summary undercounts XS/native failures.** Closer inspection of
   `cpan-compatibility-fail.dat` shows that missing C/XS, `Alien::*`,
   `mod_perl`/`Apache`, and `fork` dependencies also hide inside test-program
   failures, `Configure`/`Make` failures, and timeouts alongside long-tail
   Perl/CPAN compatibility gaps.

---

### 1. What the 575 core test files include — and what is excluded

A full upstream Perl 5 *blead* repository contains **3,070 `.t` files**
(counted on the local `perl5` checkout):

| Upstream Directory | `.t` Files | What It Tests | Included in the 575-File Figure? |
|---|---:|---|---|
| `perl5/t/` | 626 | Core language, compiler, operators, regex, I/O, Unicode, MRO, `class`, signals | **Yes — 575 of 589 imported files** (minus `t/porting/` and 14 runner exclusions) |
| `perl5/cpan/` | 1,602 | Dual-life CPAN distributions bundled with Perl (`Encode`, `CPAN`, `Math::BigInt`, `Test::Simple`, `DB_File`, etc.) | **No** (selected modules tested via `make test-bundled-modules` or `jcpan`) |
| `perl5/dist/` | 459 | Core-maintained dual-life distributions (`Storable`, `IO`, `PathTools`, `threads`, `threads::shared`, `Data::Dumper`, `Carp`, etc.) | **No** (`threads`/`threads::shared` tested in `make test-threads`; `Storable` subset in `make test-bundled-modules`) |
| `perl5/ext/` | 282 | Core XS and non-CPAN extensions (`XS::APItest`, `Opcode`, `B` C-optree tests, `POSIX`, `DynaLoader`, `GDBM_File`/`NDBM_File`/`SDBM_File`, `PerlIO::*`, OS extensions) | **No** |
| `perl5/lib/` | 84 | Core pure-Perl library tests | **No** (individual files imported separately into `perl5_t/`) |

#### Exact selection criteria for the 575 files

From [dev/import-perl5/config.yaml](../../dev/import-perl5/config.yaml),
[dev/tools/perl_test_runner.pl](../../dev/tools/perl_test_runner.pl), and
[docs/reference/testing.md](../reference/testing.md#core-suite-snapshot-2026-10-03):

1. **Import step (`config.yaml`):** Copies all of `perl5/t/` into `perl5_t/t/`,
   excluding only `t/porting/` (39 files that validate a complete upstream C
   source build: generated C headers, `miniperl`, `MANIFEST`, and C-macro/POD
   checks). At the 2026-10-03 snapshot this yielded **589 `.t` files** covering
   `base/`, `class/`, `cmd/`, `comp/`, `io/`, `japh/`, `lib/`, `mro/`, `op/`,
   `opbasic/`, `re/`, `run/`, `uni/`, `bigmem/`, `benchmark/`, `perf/`, and
   `win32/`.
2. **Runner exclusions (`is_excluded_test_file` in `perl_test_runner.pl`, 14
   files excluded from 589 → 575):**
   - `t/win32/` (9 files): native Win32 C port tests (NTFS junctions,
     `cmd.exe`, Win32 APIs, Windows pseudo-fork).
   - `t/bigmem/stack.t` and `t/bigmem/stack_over.t` (2 files): native
     `XS::APItest` C value-stack/`MARK` offsets and multi-gigabyte allocations
     (portable list/argument semantics are covered separately in
     `src/test/resources/unit/portable_bigmem_stack_semantics.t`).
   - `t/benchmark/gh7094-speed-up-keys-on-empty-hash.t` (1 file): host-relative
     throughput microbenchmark.
   - `t/perf/opcount.t` and `t/perf/optree.t` (2 files): native Perl C optree
     introspection via `B::walkoptree` and C opcode flag constants.

#### Important caveats on the 575-file snapshot (2026-10-03)

PerlOnJava's [Testing Guide](../reference/testing.md#core-suite-snapshot-2026-10-03)
explicitly warns against reading "575/575" as "100% of Perl 5":

- **Skips and TODOs:** The 575 files planned **680,762** TAP checks with **0**
  unexpected `Not OK` failures, but included **10,335 skipped checks** and
  **322 TODO checks** (including `PERL_SKIP_BIG_MEM_TESTS=1`, `d_fork`-gated
  skips, and optional XS/locale/platform skips). Files that skip every check
  (`0/0`) count as passing file outcomes.
- **Backend and platform scope:** The 2026-10-03 snapshot ran in the default
  execution mode on macOS (JVM bytecode compilation with automatic interpreter
  fallback for `eval` and oversized subs). It was not a full interpreter-only
  run (two focused interpreter-backend diagnostics in `op/hash.t` and
  `op/caller.t` each reported one failing assertion during PR #1606), nor a
  full 575-file run on Windows CI.
- **Separate suites not counted in the 575:** The unchanged upstream thread
  distributions (`threads`, `threads::shared`, `Thread::Queue`,
  `Thread::Semaphore` — 64 files, 1,891 assertions) and bundled module gates
  (`Math::BigInt`, `bignum`, `Unicode::Collate`, `Storable` subset,
  `Math::Complex`, `File::DosGlob`) are validated by dedicated `make` targets.

---

### 2. CPAN sample bias and root causes of the failing ~27%

#### Current verified snapshot (2026-12-25)

From [dev/cpan-reports/cpan-compatibility.md](../../dev/cpan-reports/cpan-compatibility.md):

| Metric | Count | Share |
|---|---:|---:|
| Total modules randomly sampled from CPAN index | 10,000 | — |
| Excluded (standard `perl` failed: 2,298; `perl` timed out: 47; skipped: 21) | 2,366 | — |
| **Eligible modules tested on PerlOnJava** | **7,634** | **100.0%** |
| **Pass (all tests in distribution passed)** | **5,606** | **73.4%** |
| **Fail (any test, build, XS, or timeout failure)** | **2,028** | **26.6%** |

Pass rate progression on this rolling sample: **62.8%** (2026-10-02) →
**70.9%** (2026-12-07) → **73.4%** (2026-12-25).

#### Addressing sample bias directly

The skepticism about trivial CPAN test suites is valid: a uniform random sample
of the full CPAN index naturally includes many small or legacy modules with
only a few tests (`00-load.t` and basic unit checks), so a module-count pass
rate is higher than a popularity-weighted or complexity-weighted pass rate.

Random sampling is still useful because it prevents cherry-picking and catches
obscure language edge cases across 30 years of CPAN code. To balance it against
non-trivial real-world applications, PerlOnJava also runs a fixed **heavy
release acceptance gate** (`make test-cpan-release-acceptance` in
[docs/reference/testing.md](../reference/testing.md)): `PPR`,
`Catalyst`, `Mojolicious`, `Image::ExifTool`, `DateTime`, `Template`, and
`DBIx::Class` (314 files, 13,858 assertions), alongside bundled `Moose` (~99%)
and `Moo` (841/841).

#### Breakdown of the 2,028 failing CPAN modules

Raw categories reported by `dev/tools/cpan_random_tester.pl` on 2026-12-25:

| Tester Category | Count | Share of 2,028 Failures |
|---|---:|---:|
| Some tests fail | 1,385 | 68.3% |
| Time out (240s no-output soft limit or 600s hard limit) | 414 | 20.4% |
| Other failures (`Make failed`: 31, `Configure failed`: 31, `No parseable output`: 34, `Unknown test outcome`: 13, empty/misc: 38) | 147 | 7.2% |
| XS unsupported (explicitly matched) | 72 | 3.6% |
| Dependency fail (explicitly matched) | 10 | 0.5% |

#### Why the raw table must be interpreted carefully

It would be misleading to cite `XS unsupported = 72 (3.6%)` as the true XS
failure share. `cpan_random_tester.pl` only assigns `XS unsupported` when exact
error strings (`XS MODULE:`, `XS module not supported on PerlOnJava`, `Can't
load loadable object`) surface in its top-level parser. Inspecting
[dev/cpan-reports/cpan-compatibility-fail.dat](../../dev/cpan-reports/cpan-compatibility-fail.dat)
shows that many XS, native-build, and environment failures land in the other
buckets:

- **XS / C / `Alien::*` / `mod_perl` dependencies hiding in other buckets:**
  Modules such as `Algorithm::Diff::XS::LCS`, `Algorithm::Heapify::XS`,
  `Alt::Acme::Math::XS::CPP`, and `AnyEvent::XSPromises` appear under
  *Some tests fail* (`0/0 subtests failed`, all test programs failing at load);
  `Alien::GMP`, `Alien::FFI`, `Alien::LZ4`, `Alien::Sodium`, and `Alien::libsdl2`
  appear under `Make failed`, `Configure failed`, `No parseable output`, or
  `TIMEOUT`; and `Apache::*` / `Apache2::*` distributions frequently hit
  `TIMEOUT` or test failures expecting `mod_perl` or interactive configuration.
- **Timeouts (414 modules, 20.4%):** A mix of genuinely slow multi-file test
  suites (where repeated JVM cold-starts per `.t` file exceed the 240s/600s
  bounds), interactive prompts or network/daemon waits (`Apache::*`), and tests
  stalling around missing `fork()`.
- **Long-tail Perl/CPAN compatibility gaps (the bulk of the remaining *Some
  tests fail*):** Missing `fork()` (`AnyEvent::ForkManager`,
  `AnyEvent::Subprocess`, `AnyEvent::ProcessPool::Pipe`), unported optional
  CPAN/core modules, partial `B`/introspection APIs, warning or error message
  wording differences, and narrow I/O or encoding edge cases.

**Bottom line:** There is no single compiler bug causing the failing 26.6%. By
raw harness outcome, partial test-suite failures (68.3%) and timeouts (20.4%)
dominate; by underlying root cause, the failures divide across three main
factors — **unsupported C/XS, `Alien::*`, and native-toolchain dependencies
(substantially larger than the 72 explicitly tagged rows)**, **timeouts (often
aggravated by per-test JVM startup)**, and **the long tail of `fork()` and
narrow Perl/CPAN semantic differences**.

## References

- [Testing Guide — Core Suite Snapshot (2026-10-03)](../reference/testing.md#core-suite-snapshot-2026-10-03)
- [Perl Test Runner Exclusion Policy](../../dev/tools/perl_test_runner.pl)
- [Perl 5 Import Manifest](../../dev/import-perl5/config.yaml)
- [CPAN Compatibility Report (2026-12-25)](../../dev/cpan-reports/cpan-compatibility.md)
- [CPAN Failure Data](../../dev/cpan-reports/cpan-compatibility-fail.dat)
