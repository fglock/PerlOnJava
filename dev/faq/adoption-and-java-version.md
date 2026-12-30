# Practical Value, Target Users, and the Java 24+ Requirement

## Target users, subprocesses, rewrites, and Java 24+

> **Question:** *"Who is the target user for running Perl 5 on Java 24+ instead
> of just calling standard Perl via a subprocess, or rewriting critical paths
> in a native JVM language?"*

### Short answer

PerlOnJava is **not** trying to replace standard C `perl` where C `perl` already
fits well, and **sometimes calling `perl` via a subprocess or staying on C
`perl` is the right engineering choice**. PerlOnJava targets teams that have
valuable, tested Perl 5 code or CPAN workflows and face a JVM deployment,
database-driver, packaging, or incremental-modernization constraint — where
upgrading the JDK runtime (to Java 24 or Java 25 LTS) is far cheaper and lower
risk than rewriting decades of Perl business logic.

### 1. When a subprocess (`ProcessBuilder` → `perl`) is better — and when it is not

**Use a subprocess (or standard `perl`) when:**

- You control the Linux/Unix host, `perl` and its C/XS modules are already
  installed, the call is coarse-grained (batch jobs, CLI tools), or the Perl
  code depends on `fork()` or niche C/XS extensions.
- You need fast cold-start latency for short-lived commands (standard `perl`
  starts in ~15 ms vs. ~0.6–0.7 s for a fresh JVM).

**Where a subprocess hurts and PerlOnJava adds concrete value:**

- **JVM-only or locked-down environments:** Regulated enterprises, cross-platform
  Windows/macOS/Linux deployments, or standardized JVM container platforms where
  shipping a separate native `perl` build, C compiler, CPAN XS toolchain, and
  native database client libraries (`libpq`, `libmysqlclient`, Oracle Instant
  Client) is operationally expensive or prohibited. PerlOnJava ships as **one
  self-contained JAR** with an embedded CycloneDX SBOM
  (`META-INF/sbom/sbom.json`) that works with standard Java vulnerability
  scanners.
- **In-process request latency and lifecycle:** Forking/spawning a fresh `perl`
  OS process per request — especially one loading large modules or business
  rules — incurs process-launch, module-reload, IPC serialization, and
  orphan-process management costs. Embedding via **JSR-223** (`ScriptEngine` +
  `Compilable`) keeps isolated `PerlRuntime` instances warm in-process inside a
  Java service.
- **Database connectivity via JDBC:** Unmodified Perl `DBI` scripts can connect
  to any database with a JDBC driver (PostgreSQL, MySQL, Oracle, SQL Server,
  SQLite, Snowflake, BigQuery) by placing a single vendor JAR on the classpath —
  no C `DBD::*` compilation and no platform-specific native DB client installs.
- **Memory safety for pure-Perl / Java-XS workloads:** Perl code and Java XS
  bridges execute on a memory-safe VM rather than a C interpreter + compiled XS
  binaries.

### 2. Why not rewrite critical paths in Java or Kotlin?

For hot inner loops or greenfield services, writing native Java/Kotlin **is**
the right choice (and faster). The problem PerlOnJava addresses is **legacy
business logic that nobody wants to rewrite blindly**:

- Decades-old Perl parsers, regex-heavy ETL pipelines, financial/telecom/
  bioinformatics rules, and CPAN-driven document/template/date workflows often
  have no formal specification other than the Perl code and its `t/` tests.
- Big-bang rewrites are slow, expensive, and prone to subtle behavioral
  regressions.
- PerlOnJava enables **incremental ("strangler fig") modernization**: move the
  existing Perl modules unchanged onto the JVM platform first (retaining their
  `t/` test suites under `jprove`), surround them with new Java/Kotlin services,
  and rewrite only the modules where performance or architecture actually
  justifies the cost.

Beyond enterprise migration, a second independent Perl 5 runtime also benefits
the Perl ecosystem itself: Perl 5 has no written specification, so running
Perl's own `t/` suite on an independent JVM implementation surfaces implicit C
assumptions in tests and modules.

### 3. Addressing the Java 24+ requirement honestly

Requiring Java 24+ is a real constraint for teams pinned to Java 11 or 17 LTS,
and it should be evaluated plainly:

- **Why Java 24+ is required:**
  1. **Foreign Function & Memory API (FFM, JEP 454):** PerlOnJava migrated its
     POSIX system calls (`stat`, `chmod`, `kill`, `fcntl`, `ioctl`, `waitpid`,
     PTYs) from JNR-POSIX to FFM specifically to eliminate `sun.misc.Unsafe`
     deprecation warnings introduced on Java 24+
     ([dev/design/ffm_migration.md](../design/ffm_migration.md)).
  2. **Java 24 Virtual Threads:** Used as the default carrier for Perl
     `threads` (`ithreads`), taking advantage of Java 24's virtual-thread
     improvements without maintaining legacy pre-FFM / pre-virtual-thread
     compatibility shims.
- **Current LTS alignment:** PerlOnJava requires **JDK 24 or later**, which
  includes **Java 25 LTS** (and subsequent JDK releases). Teams standardizing
  on Java 25 LTS do not have to run a non-LTS JDK in production.
- **Upgrading a JDK is not equivalent to rewriting Perl:** Many organizations
  are already migrating services from Java 17 to Java 25 LTS as routine
  infrastructure hygiene. Upgrading a JDK takes weeks; rewriting 100,000+ lines
  of Perl business rules into Java takes years. Conversely, for teams that are
  hard-locked to Java 11/17 and cannot run a separate Java 25 LTS service or
  container (with a bundled JRE), PerlOnJava cannot run in-process in that
  older JVM today.

### 4. Honest status of Java embedding today

Teams evaluating PerlOnJava for in-process Java embedding should note its
current boundaries ([docs/about/roadmap.md](../../docs/about/roadmap.md#objective-2-java-platform-alignment)):

- **Working today:** JSR-223 `ScriptEngine`, `ScriptEngineFactory`, and
  `Compilable`/`CompiledScript` with per-engine isolated `PerlRuntime`
  instances, standalone shadow JAR, Docker image (Temurin JDK 24), and Debian
  `.deb` packaging.
- **Not yet finished:**
  - `ScriptEngine.put()` / `Bindings` are not yet bridged to Perl globals
    (inputs currently pass through Perl source text or Perl-side APIs).
  - JSR-223 `Invocable` (`invokeFunction`/`invokeMethod`) and `ScriptContext`
    writer redirection are not yet implemented.
  - No direct Perl-to-Java FFI like `Inline::Java` (Java integration from Perl
    uses `XSLoader` / `PerlModuleBase` classes).
  - Maven Central publishing is planned ([dev/design/maven-central-publishing.md](../design/maven-central-publishing.md))
    but not yet live; today the JAR is built locally or consumed from release
    artifacts.
  - PerlOnJava is **not a security sandbox** — untrusted Perl code still
    requires OS/container isolation.

## References

- [Roadmap — Objective 2: Java Platform Alignment](../../docs/about/roadmap.md#objective-2-java-platform-alignment)
- [Java Integration Guide](../../docs/guides/java-integration.md)
- [Database Access Guide (DBI + JDBC)](../../docs/guides/database-access.md)
- [FFM Migration Design](../design/ffm_migration.md)
- [Feature Matrix](../../docs/reference/feature-matrix.md)
