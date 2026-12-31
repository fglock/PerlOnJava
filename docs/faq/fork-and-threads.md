# Fork Emulation, Process Model, and Perl Threads

## How will `fork()` emulation handle state, file descriptors, and CPAN tooling?

> **Question:** *"You mentioned fork emulation is the main remaining challenge—how
> do you plan to handle copy-on-write state and file descriptors without OS-level
> `fork()`, and does that break a massive chunk of real-world CPAN tooling?"*

### Short answer

There is no OS-level `fork()` on the JVM, and PerlOnJava does not try to fake
one: `$Config{d_fork}` is undefined and will stay undefined. The planned
implementation ([issue #1144](https://github.com/fglock/PerlOnJava/issues/1144),
[fork emulation plan](../../dev/design/fork_open_emulation.md)) follows Perl's Windows
[`perlfork`](https://perldoc.perl.org/perlfork) pseudo-process model: cloning
mutable Perl state onto a Java thread with typed handle-inheritance policies
and a heap-resident resumable call stack.

Missing `fork()` does break a specific class of CPAN tooling — notably prefork
servers and explicit fork-worker managers — while leaving the majority of CPAN
libraries, web frameworks, ORMs, and test harnesses working today.

### 1. State isolation without OS copy-on-write

Standard Java provides no page-table copy-on-write across threads. PerlOnJava's
design separates immutable code from mutable Perl state:

- **Shared read-only across parent and child:** compiled JVM classes, register
  bytecode, method metadata, source maps, and immutable constant metadata.
- **Eagerly cloned into the child's isolated `PerlRuntime`:** package stashes
  and globals, lexicals, closure captures, active heap-resident call frames,
  `%ENV`, virtual current working directory, dynamic scoping state, regex state,
  and the reachable Perl object graph. The clone runs as a single
  identity-preserving graph pass (building on `RuntimeGraphCloner` with a
  dedicated `ForkSnapshotPolicy`), preserving reference identity, aliases,
  cycles, weak references, blessings, and ties.

**Trade-off (honest boundary):** Unlike OS virtual-memory copy-on-write,
cloning mutable Perl state costs time and heap proportional to the live mutable
Perl object graph at the moment `fork()` is called. Furthermore, pseudo-processes
share one JVM heap, OS PID, credentials, resource limits, and failure domain:
there is no OS-level crash, privilege, or memory isolation, and `SIGKILL` cannot
hard-terminate an arbitrary Java thread (cancellation is cooperative).

### 2. File descriptors and handle inheritance

External Java and native handles are never shallow-copied generically. The fork
plan ([dev/design/fork_open_emulation.md](../../dev/design/fork_open_emulation.md))
defines explicit typed inheritance policies integrated with `RuntimeIO` and
handle leases:

| Resource | Planned Inheritance Policy |
|---|---|
| Pipes and sockets | Duplicate Perl wrappers over reference-counted endpoints so closing in one pseudo-process does not prematurely close the other's handle, preserving EOF and close-order semantics. |
| Regular files | Duplicate logical wrappers; underlying seek position may be shared where documented by Perl. |
| Listening sockets | Support defined accept patterns only, tested explicitly for shared-accept and shutdown behavior. |
| Event loops, selectors, timers | Rebuild in the child against inherited handles; never share mutable reactor state. |
| DBI/JDBC handles, native/Java handles, locks, unknown resources | Explicitly adapt, detach, or reject with a clear error rather than silently sharing mutable state. |

**What already works today without `fork()`:**

- Command pipes (`open $fh, '-|', @cmd` and `open $fh, '|-', @cmd`), `system`,
  backticks/`readpipe`, `IPC::Open2`, and `IPC::Open3` run through Java's
  `ProcessBuilder`.
- Commandless fork-open idioms (`open $fh, '-|'` and `open $fh, '|-'`) already
  have partial support via `exec` interception or child-JVM replay (with the
  documented caveat that replay can repeat work done before the `open`; see
  [Feature Matrix — I/O Operations](../reference/feature-matrix.md#basic-io-operators)).

### 3. Does missing `fork()` break a massive chunk of CPAN tooling?

It breaks a **clearly bounded, operationally important subset**, not most of
CPAN:

- **What breaks today:**
  - Prefork HTTP servers (`Starman`, `Starlet`, `Hypnotoad`).
  - Explicit fork-parallelism libraries (`Parallel::ForkManager`,
    `AnyEvent::Fork*`, `AnyEvent::Subprocess`, `MCE` in process mode).
  - `Mojolicious::Subprocess`, `IO::Async` process/fork loops, and individual
    test files that call `fork()` directly (such as Catalyst's `t/live_fork.t`).
- **What works today without `fork()`:**
  - Most CPAN distributions are pure libraries, parsers, clients, ORMs, or
    application frameworks that do not call `fork()` in normal operation. In the
    2026-12-25 random sample of 10,000 CPAN modules
    ([cpan-compatibility.md](../../dev/cpan-reports/cpan-compatibility.md)), **5,606
    of 7,634** Perl-passing modules (**73.4%**) pass their complete test suites
    without `fork()`.
  - Test harnesses work: `jprove`, `App::Prove`, `TAP::Harness`, `Test::Harness`,
    and `Test2::Suite` are bundled (`TAP::Parser::Iterator::Process` is adapted
    to spawn test processes via `ProcessBuilder` rather than `fork()`).
  - Major stacks run and pass their suites: `DBIx::Class` 0.082843 (314/314
    files, 13,858/13,858 assertions), `Moo` (841/841), `Moose` 2.4000 (~99%),
    `Template-Toolkit` (2,935/2,935), `DateTime`, `Dancer2`, and
    `Plack::Handler::Netty` (an async Netty PSGI server with opt-in isolated
    runtime pooling via `JPERL_RUNTIME_POOL_SIZE=N`, replacing prefork workers).
- **Important post-pseudofork caveat:** Even after pseudofork ships and
  `$Config{d_pseudofork}` is advertised, some upstream distributions (for
  example `Mojolicious` 9.49 subprocesses and `IO::Async`'s `HAVE_POSIX_FORK`
  check) deliberately reject pseudo-fork just as they do on Windows Perl.
  PerlOnJava will keep `$Config{d_fork}` undefined and report capabilities
  truthfully rather than bypassing library safety checks.

---

## Why is `fork()` still unsolved when `ithreads` already work?

> **Question:** *"If you already support Perl threads on the JVM, why is fork
> emulation still an unsolved gap—and does your threading model actually clone
> interpreter state like ithreads, or does it expose shared-memory Java threads
> that break Perl's thread-isolation guarantees?"*

### Short answer

1. **PerlOnJava's threading model genuinely clones interpreter state like Perl 5
   ithreads.** It does **not** expose shared-memory Java threads to Perl code.
2. **`fork()` is still unsolved because of the live call stack, not the heap.**
   `threads->create(\&sub, @args)` starts a new thread at the entry point of a
   subroutine with an empty JVM stack. `fork()` must return twice from the
   *middle* of an arbitrarily deep call chain, and Java provides no API to copy
   live JVM stack frames.

### 1. How PerlOnJava implements `ithreads` (and preserves isolation)

Each Perl thread owns an isolated `PerlRuntime` instance created by
`PerlRuntime.snapshotClone()` and `RuntimeGraphCloner` (see
[docs/reference/threads.md](../reference/threads.md)):

- **Default isolation:** `threads->create` snapshots the entry subroutine,
  arguments, globals/stashes, closures, `@_`, `$_`, regex state, dynamic
  scoping stack, and reachable Perl data graph. Aliases, cycles, weak
  references, blessings, ties, and closure captures are preserved inside the
  child graph, while parent and child state evolve independently. Results and
  uncaught errors are cloned back across the boundary on `join`.
- **Explicit sharing only:** Only values passed through `threads::shared`
  (`share()`, `shared_clone()`, `:shared`) back onto common storage. Storing a
  private reference into a shared container throws Perl's `Invalid value for
  shared scalar` error before modifying the destination. `lock`, `cond_wait`,
  `cond_timedwait`, `cond_signal`, and `cond_broadcast` provide recursive
  lexical locking and condition coordination.
- **Lifecycle and hooks:** `CLONE`, `CLONE_SKIP`, nested threads, `detach`,
  child `exit`, stack options, and attached-thread signals are implemented.
- **Typed resource ownership:** External handles follow explicit thread
  inheritance rules. For example, DBI/JDBC connections are runtime-owned and
  cannot be used across a thread boundary; each worker opens its own connection
  and returns ordinary Perl data through `join`.
- **Carriers:** Java 24 virtual threads are the default carrier
  (`JPERL_THREAD_MODE=platform` or a nonzero Perl stack-size request selects
  platform threads). Carrier choice does not change Perl isolation semantics.
- **Verification:** All four unchanged upstream Perl distributions (`threads`
  2.43, `threads::shared` 1.74, `Thread::Queue` 3.14, `Thread::Semaphore` 2.13
  — **64 test files, 1,891 assertions**) plus all five non-regex Perl core
  thread files (**849/849 assertions**) pass on both the JVM compiler and
  bytecode interpreter backends across virtual and platform carriers
  ([docs/reference/threads.md](../reference/threads.md)).

### 2. Why `ithreads` state cloning does not automatically give you `fork()`

In C Perl (including Windows pseudofork), Perl's interpreter call stack
(`cxstack`, value stack, save stack, and current `PL_op` pointer) lives in
C heap data structures owned by the interpreter. When `perl_clone()` duplicates
the interpreter for Windows `fork()`, it clones the Perl call stack and resumes
the child thread at the next op after `OP_FORK`.

In PerlOnJava, Perl calls currently execute on the **JVM's own call stack**:

- Compiled Perl subs are JVM methods invoking each other directly or through
  `RuntimeCode.apply()`.
- Even in the bytecode interpreter, `CALL_SUB` and `CALL_METHOD` synchronously
  recurse through `RuntimeCode.apply()` onto the Java stack.
- Java has **no public API to duplicate a live JVM stack** onto a new thread
  (and PerlOnJava explicitly avoids relying on internal Project Loom
  `Continuation` APIs).

Because any loaded module, callback, or `eval` can reach `fork()`, the planned
solution ([dev/design/fork_continuation.md](../../dev/design/fork_continuation.md))
requires three major architectural pieces that `ithreads` did not need:

1. **A full-call-chain heap-resident Perl call stack across both backends:**
   - The bytecode interpreter must dispatch `CALL_SUB`/`CALL_METHOD`
     iteratively via an explicit heap frame chain instead of recursing on the
     Java stack. (PerlOnJava already uses a single-frame
     `SuspendedInterpreterFrame` for bundled `Future::AsyncAwait`, which passes
     all 52 upstream files / 221 assertions, but `fork()` needs multi-frame
     cloning across the full call chain.)
   - The JVM compiler must generate resumable methods that keep locals in JVM
     slots within a segment, spill Perl locals and a continuation label to a
     heap frame at call/callback/`fork` safepoints, and return a dispatcher
     action so no live Java caller frame holds Perl state across a `fork`
     boundary — while staying below the JVM's 65,535-byte method limit.
2. **Resumable Java-to-Perl callback bridges:** Every Java runtime helper that
   synchronously calls back into Perl (`overload`, `tie`, `sort`, regex code
   blocks, signal handlers, `DESTROY`, DBI hooks) must save its post-callback
   Java continuation in a bridge frame (or deterministically reject `fork` at
   unconverted boundaries).
3. **A pseudo-process lifecycle and identity layer (`PseudoProcessManager`):**
   Separate from `threads`, routing `$$`, `getpid`, `getppid`, `wait`,
   `waitpid` (`WNOHANG`), `$?`, `SIGCHLD`, `kill`, pseudo-child `exit` vs.
   `POSIX::_exit`, pseudo-child `exec`, and virtualized `%ENV`/`chdir` through
   runtime-local process records validated against Windows Perl CI.

That stack-continuation and callback-bridge requirement — and keeping its
steady-state overhead acceptable for programs that never call `fork()` — is why
`fork()` remains an active design challenge even after `ithreads` shipped.

## References

- [Perl Threads Reference](../reference/threads.md)
- [Perl `fork` Emulation Plan (issue #1144)](../../dev/design/fork_open_emulation.md)
- [Full-Call-Chain Continuations for Pseudofork](../../dev/design/fork_continuation.md)
- [Feature Matrix](../reference/feature-matrix.md)
- [CPAN Compatibility Report](../../dev/cpan-reports/cpan-compatibility.md)
