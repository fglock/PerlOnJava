# PerlOnJava Technical FAQ

In-depth, evidence-backed answers to skeptical technical questions about
PerlOnJava — covering JVM architecture trade-offs, compatibility boundaries,
performance measurements, and adoption criteria.

## Purpose

This directory complements the rest of the [documentation](../README.md) and the
internal subsystem references in
[dev/architecture/](../../dev/architecture/README.md). Each answer states
current, verified behavior plainly — including measured limitations and cases
where standard C `perl` remains the better choice — and links directly to the
underlying source files, design documents, benchmarks, and test reports.

## Topics and Questions

| File | Questions Covered |
|---|---|
| [fork-and-threads.md](fork-and-threads.md) | • [How do you plan to handle copy-on-write state and file descriptors without OS-level `fork()`, and does missing `fork()` break real-world CPAN tooling?](fork-and-threads.md#how-will-fork-emulation-handle-state-file-descriptors-and-cpan-tooling)<br>• [If Perl `threads` already work on the JVM, why is `fork()` still an unsolved gap — and does threading actually clone interpreter state like ithreads?](fork-and-threads.md#why-is-fork-still-unsolved-when-ithreads-already-work) |
| [xs-and-c-extensions.md](xs-and-c-extensions.md) | • [Are you rewriting popular XS modules in Java by hand, falling back to pure-Perl implementations, or using Java's Foreign Function & Memory API?](xs-and-c-extensions.md#java-rewrites-pure-perl-fallbacks-or-ffm-panama)<br>• [What happens when an enterprise codebase relies on dozens of niche XS modules that have no Java equivalents?](xs-and-c-extensions.md#what-happens-with-dozens-of-niche-enterprise-xs-modules) |
| [destroy-and-memory.md](destroy-and-memory.md) | • [How do you handle deterministic `DESTROY` semantics on top of the JVM's tracing garbage collector without breaking CPAN RAII modules?](destroy-and-memory.md#deterministic-destroy-on-a-tracing-garbage-collector) |
| [performance-and-startup.md](performance-and-startup.md) | • [How much do dynamic scoping (`local`), runtime symbol table manipulation, and `eval STRING` interpreter fallback hurt JVM JIT optimization?](performance-and-startup.md#how-much-do-local-symbol-tables-and-eval-fallback-hurt-jit-optimization)<br>• [What is the cold-start penalty for a heavy Moose application compared to standard C `perl`, and how does dynamic `eval` perform once the JIT warms up?](performance-and-startup.md#moose-cold-start-penalty-and-warm-eval-string-performance) |
| [testing-and-cpan-sampling.md](testing-and-cpan-sampling.md) | • [What was the selection criteria for the 575 core test files, what major Perl test subsystems are excluded, and what is the biggest root cause among the failing CPAN modules?](testing-and-cpan-sampling.md#core-test-selection-and-cpan-failure-causes) |
| [adoption-and-java-version.md](adoption-and-java-version.md) | • [Who is the target user for running Perl 5 on Java 24+ instead of calling standard `perl` via a subprocess or rewriting in a native JVM language?](adoption-and-java-version.md#target-users-subprocesses-rewrites-and-java-24) |
| [compile-once-run-many.md](compile-once-run-many.md) | • [How do I compile a Perl script once and execute it multiple times with different `@ARGV` from Java?](compile-once-run-many.md) |

## Maintenance Guidelines

1. **Date every measurement.** Compatibility counts, CPAN pass rates, and
   benchmarks change as the compiler evolves. Record the measurement date,
   source commit or artifact identity, and measurement caveats.
2. **Verify against the current tree.** Link to authoritative documents such as
   the [Feature Matrix](../reference/feature-matrix.md),
   [Testing Guide](../reference/testing.md),
   [CPAN Compatibility Report](../../dev/cpan-reports/cpan-compatibility.md), and
   [Benchmarks](../../dev/bench/three_engine_comparison.md) rather than repeating
   unsourced claims.
3. **Keep limitations explicit.** If a feature is partial, slow, or intentionally
   out of scope, state that boundary directly.
4. **Add new entries to this index.** Keep one focused topic per Markdown file
   and link each new question from the table above.
