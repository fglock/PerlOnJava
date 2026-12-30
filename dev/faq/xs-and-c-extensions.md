# XS Modules and C Extensions

## Java rewrites, pure-Perl fallbacks, or FFM (Panama)?

> **Question:** *"Since the JVM cannot natively execute compiled C/XS code
> without JNI/Panama overhead or rewrites, are you rewriting popular XS modules
> in Java by hand, falling back to pure-Perl implementations, or using Java's
> Foreign Function & Memory API?"*

### Short answer

PerlOnJava uses **all three**, each in a distinct architectural role — routed
transparently behind standard `XSLoader::load()` / `DynaLoader`:

1. **Java-backed XS replacements** for high-impact modules and modules backed
   by mature JVM libraries (**168 Java classes** under
   `src/main/java/org/perlonjava/runtime/perlmodule/`).
2. **Pure-Perl fallbacks and bundled pure-Perl shims** where CPAN already ships
   a pure-Perl backend or where XS is mostly an accessor/stash optimization.
3. **Java's Foreign Function & Memory API (FFM, JEP 454)** for OS/libc system
   calls — **not** for executing compiled Perl XS `.so`/`.dll` binaries.

### Why JNI or FFM cannot execute compiled Perl XS binaries directly

A Perl XS shared library is not a standalone C library with a plain C function
signature. It links directly against C `perl`'s internal binary ABI (`SV*`,
`AV*`, `HV*`, `OP*`, `PerlInterpreter*`, C stack macros `dSP`/`PUSHs`, and C
reference counts). Because PerlOnJava has no C `perl` interpreter or C `SV`
structs in memory, neither JNI nor Panama/FFM can load an unmodified `.xs`
binary.

### How each mechanism is used in practice

#### 1. Java-backed XS modules (`PerlModuleBase` + `XSLoader`)

When a Perl module calls `XSLoader::load('Module::Name')`, PerlOnJava checks
for a registered Java class extending `PerlModuleBase`. In most cases the
upstream `.pm` file is reused with minimal or no changes, and only the XS
functions are implemented in Java — often delegating to standard JDK or Maven
libraries rather than rewriting algorithms from scratch:

- **Database:** `DBI` over JDBC (`DBI.java`), with SQLite bundled and any
  vendor JDBC driver JAR (PostgreSQL, MySQL, Oracle, etc.) supported on the
  classpath.
- **XML & HTML:** `XML::LibXML` (JDK DOM + Jing RELAX NG), `XML::LibXSLT`
  (JDK JAXP), `XML::Parser::Expat` (Java SAX), `HTML::Parser`, and
  `HTML::Content::Extractor` (jsoup).
- **Crypto, TLS & Digests:** `Net::SSLeay` and `IO::Socket::SSL` (JDK JSSE —
  no OpenSSL required), `Digest::MD5`/`SHA`/`SHA3`, `Crypt::Rijndael` (JCA),
  `Crypt::Blowfish`/`Crypt::Twofish2` (BouncyCastle), `Crypt::Argon2`,
  `CryptX` (partial functional subset).
- **Serialization & Compression:** `Storable` (reads and writes Perl's native
  `pst0` binary format, interoperable with C `perl`), `Sereal::Encoder`/`Decoder`,
  `Compress::Raw::Zlib`, `Compress::Bzip2` (Apache Commons Compress),
  `Archive::Zip`, `String::CRC32`.
- **Core utilities, Dates & Introspection:** `DateTime` (`java.time`),
  `Time::HiRes`, `Time::Moment`, `Encode`, `Unicode::Normalize`,
  `Unicode::Collate`, `List::Util`, `Scalar::Util`, `Hash::Util`, `Sub::Name`,
  `Sub::Util`, `Sub::Identify`, `Devel::Caller`, `Devel::LexAlias`,
  `PadWalker` (subset), `Devel::Size` (via JOL), `Guard`, `Text::CSV`,
  `Text::QRCode` (ZXing), `Text::Levenshtein::XS`, `Text::Markdown::Hoedown`
  (commonmark-java), `Tie::Hash::Indexed`, `Proc::ProcessTable`.

#### 2. Pure-Perl fallbacks and shims (including Moose's dependencies and JSON)

If no Java XS class is registered, `XSLoader::load()` throws an error matching
`/loadable object/`, which triggers standard CPAN pure-Perl fallbacks
automatically (`DateTime::PP`, `Params::Util::PP`, `Data::Util::PurePerl`,
etc.). Specifically for the modules most often asked about:

| Module | How PerlOnJava Handles It |
|---|---|
| `Moose` / `Class::MOP` (2.4000, bundled) | `Class::MOP.pm` routes Moose's XS accessors and stash helpers through `Class::MOP::PurePerl` when `!$Config{usedl}`, backed by PerlOnJava's Java `Scalar::Util`, `Sub::Name`, `Sub::Util`, `Sub::Identify`, `mro`, and portable `B` metadata shim. |
| `Sub::Name` | Java XS implementation (`SubName.java`) setting subroutine name metadata directly on `RuntimeCode`. |
| `Package::Stash::XS` | Bundled pure-Perl shim delegating to `Package::Stash::PP` (stashes are already Java maps directly accessible from Perl). |
| `Class::XSAccessor` | Bundled pure-Perl shim (without XS entersub optimization). |
| `JSON`, `JSON::XS`, `Cpanel::JSON::XS` | Delegate to the bundled pure-Perl `JSON::PP` (same for `JSON::DWIW` and `JSON::SL` shims). There is not yet a Jackson/Gson Java JSON backend, so heavy JSON workloads pay pure-Perl parsing speed today. |
| `XML::LibXML`, `XML::LibXSLT`, `XML::Parser::Expat` | Java-backed (JDK DOM/JAXP/SAX + Jing), not pure-Perl. |

#### 3. Foreign Function & Memory API (FFM, JEP 454)

PerlOnJava uses JDK 24's FFM API exclusively for **OS/libc system calls** where
Java's standard library lacks POSIX primitives:

- `FFMPosixLinux`, `FFMPosixWindows`, and `FFMUnixDatagram`: `stat`, `lstat`,
  `chmod`, `kill`, `link`, `fcntl`, `ioctl`, `isatty`, `umask`, `waitpid`,
  `getpwnam`, Unix datagram sockets, and PTY allocation (`IO::Tty`/`IO::Pty`).
- `POSIX::strptime` (libc-backed on 64-bit Linux and macOS), `LinuxProcessTitle`,
  and SQLite FTS3 Perl tokenizer registration (`SQLitePerlTokenizer`).

Migrating POSIX calls from JNR-POSIX to FFM eliminated `sun.misc.Unsafe`
deprecation warnings on Java 24+ (see [dev/design/ffm_migration.md](../design/ffm_migration.md)).
Perl modules themselves never compile or load native XS/JNI libraries. For full
supply-chain transparency, three bundled third-party Java dependencies
(`sqlite-jdbc`, `snappy-java`, `zstd-jni`) ship their own multi-platform JNI
libraries inside the standalone JAR, all listed in `META-INF/sbom/sbom.json`.

---

## What happens with dozens of niche enterprise XS modules?

> **Question:** *"The talk mentions replacing C extensions with Java-backed
> implementations like JDBC for DBI, so what happens when an enterprise codebase
> relies on dozens of niche XS modules that don't have Java equivalents?"*

### Short answer

**Be direct about the limit:** If an enterprise codebase is tightly coupled to
dozens of proprietary or obscure XS modules — especially modules that wrap
niche C libraries with no JVM equivalent or inspect C `perl` internals
(`XS::APItest`, `Opcode`, `Coro`, `Imager`, `GD`, `Tk`, custom C `B::*` optree
walkers) — PerlOnJava is **not** a zero-effort drop-in migration, and staying
on standard C `perl` may be the more economical choice.

### Practical triage for a real enterprise dependency tree

Before assuming every XS dependency requires a rewrite, audit the actual
dependency tree with `jprove` and `jcpan -t`:

1. **Eliminate non-blockers first.** In typical Perl applications, a large
   fraction of "XS dependencies" are either:
   - Already covered by PerlOnJava's 168 bundled Java module classes (DBI/JDBC,
     SSL/TLS, XML, HTML, digests, compression, crypto, Storable, Sereal,
     DateTime, `Scalar::Util`/`List::Util`/`Sub::Name`).
   - Optional XS speedups whose distributions already fall back to pure Perl
     (`JSON::XS`, `Package::Stash::XS`, `Params::Util`, `List::MoreUtils::XS`,
     `Text::CSV_XS`, `Class::XSAccessor`).
2. **Evaluate the remaining genuinely XS-only dependencies across four paths:**
   - **Thin Java bridge over an existing JVM library:** Many enterprise C
     libraries (PDF, Excel, messaging, crypto, barcodes, parsers, database
     drivers) already have mature Maven/JDK libraries. Implementing only the
     Perl API surface as a `PerlModuleBase` class keeps the Perl application
     code untouched (see [docs/guides/module-porting.md](../../docs/guides/module-porting.md)).
     *Current packaging caveat:* today, Java XS providers are compiled into the
     PerlOnJava JAR; external ServiceLoader-based extension JARs are designed
     ([dev/modules/dynamic_loading.md](../modules/dynamic_loading.md)) but not
     yet shipped.
   - **FFM bridge to a standalone C library:** If an in-house XS module is a
     wrapper around a plain C shared library (`libcorp.so`) rather than Perl C
     internals, a Java `PerlModuleBase` wrapper can call `libcorp.so` directly
     through Java's FFM API — avoiding a rewrite of the C algorithm (the same
     pattern used by `POSIXstrptime.java`).
   - **Out-of-process CLI or service wrapper:** For heavy native tools where
     per-call latency is acceptable, wrap the CLI behind the same Perl API
     (the pattern used by PerlOnJava's bundled `Image::Magick`, which delegates
     to the `magick` CLI).
   - **Do not migrate that component:** PerlOnJava is positioned as an
     additional runtime for JVM environments, not a universal replacement for
     C `perl`. Services anchored to large custom XS stacks belong on standard
     `perl`, or can be migrated selectively module-by-module once XS hotspots
     are isolated behind service boundaries.

## References

- [XS Module Compatibility](../../docs/reference/xs-compatibility.md)
- [Bundled Modules Reference](../../docs/reference/bundled-modules.md)
- [Module Porting Guide](../../docs/guides/module-porting.md)
- [FFM Migration Design](../design/ffm_migration.md)
- [Modular Extensions Design](../modules/dynamic_loading.md)
