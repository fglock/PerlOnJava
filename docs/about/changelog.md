# Changelog

Release history of PerlOnJava. See the
[Project Status and Roadmap](roadmap.md#current-project-status) for current
priorities and future plans.

## Work in progress

- Strip macOS CoreFoundation-injected `__CF_USER_TEXT_ENCODING` in nested `$^X`
  launches and preserve class-method dispatch for loaded package strings under
  `autobox` (#2614, #1264).
- Keep lexical filehandles alive across inner-block assignments, `*$fh` glob
  dereference copies, and bytecode-interpreter `open($dup, '<&', $fh)`, and
  retain stash-element referent ownership and `ref()` for scalar-reference
  stash entries (#2624, #2635, #2677, #2632).
- Include `in gmtime`/`in localtime` operation context in numeric warnings,
  prevent pooled eval parse symbol table corruption on nested `eval "use ..."`,
  localize `$/` before direct readline RHS in `local $/ = <$fh>`, evaluate
  multi-expression scalar array subscripts in scalar context, lazily compile
  string-eval anonymous closures to JVM classes, and avoid rvalue scalar-deref
  autovivification and `undef` symref lookup (#2602, #2605, #2615, #2643,
  #2591, #2650).
- Materialize regex capture proxies in `LIST`, `RUNTIME`, and bare-block
  `resultRegister` contexts on JVM, avoid re-declaring lexical/our/state
  variables in `for (my $v = expr)` on JVM, and report statement start lines
  for `warn`/`die` in multi-line statements in the bytecode interpreter
  (#2659, #2672, #2680).
- Preserve `eval`-compiled anonymous subroutine package in `caller()` during
  nested `eval`/`require`, honor explicit `package main;` inside `eval`
  `require`, and allow returning `pos()` from `:lvalue` subroutines (#2611,
  #2620, #2662, #2663).
- Fix `->method(...)` and `->$var(...)` argument parsing leaking
  `parsingForLoopVariable` state, and ignore prototype characters after slurpy
  `@` or `%` slots (#2660, #2661, #2681).
- Support `stat()` and file test operators (`-e`, `-r`, `-w`, `-x`, `-s`, `-z`,
  etc.) on `StandardIO` handles (`STDIN`, `STDOUT`, `STDERR`, and duplicates)
  (#2671).
- Bundle core `sigtrap` pragma and `meta_notation.pm`, implement
  `Unicode::UCD::charinfo`, support blessed coderefs in
  `Class::MOP::get_code_info` and `B::CV::_introspect`, add `flock` and
  public methods to bundled `Tie::File`, and return nested stash hash refs
  from `Package::Stash::XS::get_all_symbols('HASH')` (#2664, #2673, #2674,
  #2678, #2679).
- Emit standard `No tests defined for $(NAME) extension.` message from
  `ExtUtils::MakeMaker` when a distribution has no `t/` directory or
  `test.pl`, and document `IOSocketSSL` `SSL_VERIFY_NONE` trust-manager
  suppression (#2658, #2608).
- Fix JVM/bytecode backend handling of scalar-context comma void elements,
  bare-block subroutine return context, `eval`/subroutine loop-control target
  boundaries, `BEGIN` lexical isolation in anonymous subs, `delete`/`exists` on
  `${BLOCK}[index]`, list-assignment `split` limit scoping, and stacked file
  tests (`-d -w $path`) (#2651, #2652, #2653, #2654, #2649, #2594, #2593).
- Fix parser/lexer handling for octal/binary `p`-exponents, `//` after
  unprototyped calls, braced element interpolation trailing brackets, indirect
  calls with trailing `::`, whitespace before `->` and nested sigils in braced
  dereferences, empty-paren `last()`/`next()`/`redo()`, `print`/`say`/`printf`
  indirect handle parens, `$__DATA__`, `packageExistsCache` collisions, and
  general `Syntax::Feature::*` dispatch (#2648, #2647, #2646, #2645, #2644,
  #2625, #2617, #2606, #2596, #2590, #2613).
- Fix two-dot flip-flop (`..`) right-hand evaluation on initial match, void
  `$v++` on read-only `foreach` aliases, hash-value aliasing in `@_`,
  void-context `m/.../g` `NOTEMPTY` retry, and inner flag preservation in
  `qr{$re}<flags>` (#2641, #2642, #2640, #2601).
- Emit `pack` wrap warnings for `pack('c'/'C', ...)`, align `unpack` cursor on
  explicit zero-length slash constructs, classify `REF`/`VSTRING`/`LVALUE`/
  `REGEXP` in `UNIVERSAL::isa`, and implement Unix 25-round DES `crypt(3)`
  (#2626, #2507, #2609, #2518).
- Support `opendir()`/`readdir()` on `jar-resource:` virtual directories, allow
  `rename()` on dangling symlinks, return `"0 but true"` from `fcntl()` on zero
  results, and skip unplanned `Test::More` subtests cleanly on `fork()` (#2638,
  #2636, #2618, #2231).
- Implement `Unicode::UCD::casefold()`, `Digest::SHA` `hmac_sha224`/`384`/`512*`
  functions, and `Bit::Vector` `Interval_Empty`, `Shadow`, `Clone`, `Copy`,
  `Resize`, `new_Bin`, `from_Bin`, `to_Bin`, `Or`, `Xor`, and `equal` using
  inside-out blessed scalar references (#2657, #2634, #2639, #2631).
- Normalize leading-dot version strings in `version->new()`, honor
  `$List::Util::RAND` in `shuffle`/`sample`, preserve raw UTF-8 octets under
  `HTML::Parser` `utf8_mode(1)` and stop dispatch on `eof()`, and normalize
  `XML::LibXML` mismatched-tag errors to libxml2 format (#2637, #2603, #2604,
  #2595, #2610).
- Implement `DB_File::fd()` for file-backed databases, delegate `DBI::get_info`
  and metadata methods on non-JDBC handles, preserve `Already in a transaction`
  error semantics for repeated `begin_work` calls, and create
  `blib/lib/auto/<FULLEXT>` and `blib/arch/auto/<FULLEXT>` in
  `ExtUtils::MakeMaker` (#2633, #2612, #2598, #2629).
- Classify `ExtUtils::Constant` and in-memory/unparsed `XS unsupported`
  failures in `dev/tools/cpan_random_tester.pl` (#2630, #2599).
- Further reduce cached method-call overhead: reuse argument staging frames, skip regex state snapshots for subroutines that only read, increment and add elements, and skip the return copy for fresh arithmetic results (method-call benchmark about 1.8x `master`).
- Fix a JVM-backend bug where a recycled scalar result list could skip the return copy, so a reference to a returned package variable could modify it.
- Reduce cached method-call overhead: skip a redundant invocant alias owner, avoid per-call allocations in argument staging, and keep the warning-scope lookup cached across implicit-topic loops.
- Scope mortal flush suppression to the active mark depth so nested subroutine and method calls inside `map` blocks, list assignments, array literals, and scalar overwrites drain their own deferred releases without retaining unbounded memory.
- Isolate subroutine argument-staging protected ranges from outer block control-flow dispatchers so nested call arguments followed by comparisons compile on the JVM without `VerifyError` interpreter fallback.
- Stop rebuilding the `#line` directive index for every quote literal while parsing, removing quadratic parse time for large generated sources with `#line` directives such as Parse::RecDescent grammars (`Farly::ASA::Parser->new` drops from about 20 s to 2 s).
- Index glob aliases by target, cache negative package-existence probes, and skip stash enumeration during global destruction, so `local` on aliased globals, `UNIVERSAL::isa` on plain strings, and process exit no longer scan every symbol (Perl::Critic policy tests run about 1.6x faster).
- Make `POSIX::strptime` `%z` parsing timezone-independent on macOS.
- Report arithmetic results on strings without string flags in `B` and preserve
  `autovivification` pragma hints inside subroutines.
- Prevent `Time::HiRes::sleep` and four-argument `select` from returning before
  a fractional-millisecond deadline (#2506).
- Update `dev/regex/tools/verify-joni-distribution.pl` for Gradle 9.9.4's
  Windows launcher (`#2600`).
- Preserve escaped temporary `@_` cells, mortal return owners across non-local
  `map`/`grep` returns, `caller()[4]` alignment across interpreted fallback and
  virtual `eval` frames, and `*_{ARRAY}` state across sequential script runs.
- Fix `caller()[4]` (`hasargs`) for anonymous `__DIE__` handlers invoked from
  `eval STRING` and keep cached `RuntimeScalarReadOnly` constants intact across
  script resets.
- Fix premature invocant destruction when taking `\@_` inside a method called
  with zero explicit arguments.
- Fix Windows subprocess resolution for `jperl` and `./jperl` so `PATHEXT`
  binaries (`jperl.bat`) and direct Java argv dispatch are preferred over the
  extensionless Unix shell script, unquote wrapped `$^X` paths, escape `-M`
  arguments, and capture `GetLastError` atomically on Windows pipe polling.
- Fix malformed UTF-8 source diagnostics under `use utf8` and recognize
  multi-token numeric literal keys such as `0x01` in hash-reference literals.
- Support full 64-bit date and epoch ranges in `DateTime` XS (`DateTime` 1.70
  range diagnostics) and `gmtime`, with O(1) leap-second normalization,
  `TIME_UPPER_BOUND` overflow checks, and `no warnings 'overflow'` support.
- Clear `sort`'s temporary alias array after copying results so repeated sorts
  do not accumulate `containerOwners` entries.
- Anchor `required-file-eval` synthetic `caller()` frames at their `require`
  call site for anonymous subroutines and respect active `MortalList` scope
  marks during `MortalList.flush()`.
- Add bundled DB_File, UUID, Math::Random, Math::Random::MT, and
  List::MoreUtils::XS compatibility providers.
- Improve B introspection and deparsing, Scope::Upper cleanup, Mouse
  constructors, and XML::SAX module discovery.
- Preserve Perl argument ownership, lexical scope, glob and format slots,
  warning scopes, source encoding, and caller context in additional cases.
- Improve IO::Socket::SSL certificate handling, nonblocking handshakes, SNI,
  ALPN, and protocol options.
- Reduce singleton foreach overhead and distinguish CPAN startup timeouts from
  test execution timeouts.
- Index compiled call-site registrations to avoid repeated scans during teardown.
- Preserve lexical autobox imports, caller frames, piped input, process warnings,
  and Safe checksum data in additional cases.
- Show classifications for repeated CPAN failures and recognize path-qualified
  Build failures and Perl-version prerequisite rejections in CPAN logs.
- Preserve blessed localized filehandles when opening tied stderr relays.
- Parse generated else boundaries and postfix array references in push and unshift correctly.
- Preserve null B::CV::START metadata for abstract forward declarations.
- Materialize returned array last-index values in scalar context.
- Detect EOF on unread standard input.
- Apply SO_LINGER socket options, return the complete native structure, and report socket write errors as undef.
- Skip Mojolicious 9.57 fork-dependent tests when fork is unavailable and keep its color assertions isolated from NO_COLOR.
- Preserve anonymous filehandles owned by callers when helpers return.
- Preserve multi-hash reverse order and nested hashref slices used by PadWalker.
- Preserve skipped HTML text, validate Time::Piece months and literal runs, and expose bundled core POD files to Pod::Find.
- Define DFSEP for generated MakeMaker rules.
- Fix function-form readpipe overrides, chained array deletion through hash references,
  sysopen ENOENT and closed-pipe EPIPE reporting, IO::Socket::SSL inet4 imports,
  compiled Safe exit denial, CPAN resolver failure classification, decimal-zero
  range endpoints, and Math::BigInt fallback when XS is unavailable.
- Preserve Safe compartment sharing and erase, regex provenance through read-only
  interpolation, unmaterialized shared references, compile-time warning handlers,
  inherited `fields` metadata, and the `Net::Pcap` datalink export tag.
- Use an explicit `jar-resource:/PERL5LIB` marker for bundled module paths.
- Preserve bundled module lookup through legacy `PERL5LIB` markers on Windows.
- Match Perl operator and sort behavior for overloaded comparisons, numeric
  formatting, localized aliases, and custom comparators.
- Honor IO::Socket::SSL context defaults and system trust roots, and apply
  preset dictionaries to auto-detected zlib streams.
- Preserve UTF-16BE encoding aliases, CP1251 locale matching, and HTML::Parser
  case-sensitive tag callbacks.
- Bundle `Text::LevenshteinXS` and `dumpvar.pl`, define `Config{sig_size}`, share
  handler slots for aliased signal names, and support Perl callbacks registered
  as SQLite functions.
- Preserve lexical capture in `given`/`when` closures, dynamic indirect
  constructors, `require` caller context and source lines, and supplementary-plane identifiers.
- Preserve sparse array alias behavior for negative indices and short slice assignment.
- Preserve JSON::PP numeric values when serializing through YAML::PP.
- Preserve the active eval call-site package for nested imports and skip
  unavailable optional `Math::BigInt` providers.
- Fix YAML::PP parser delegation and preserve mode, including tied argument
  values and aliases.
- Improve CPAN script staging and MakeMaker test harness postambles.
- Preserve localized code references, package deletion behavior, and caller
  names for generated and eval-defined subroutines.
- Correct regex capture and Unicode property handling, including lexical hints
  for constant callbacks.
- Fix I/O handle state, descriptor reuse and pipe output draining, unpack EOF
  handling, and Config, Hash::Util, substr, and UTF-8 compatibility.
- Keep `Config{startperl}` on the executable native launcher line so
  CPAN-Static 0.006 passes its unchanged staged-script shebang check; this is
  separate from #2205's test-child interpreter selection.
- Compare PerlOnJava, Perl, JRuby, and Groovy with paired benchmark workloads.
- Stop subroutine and method calls from retaining `@_` against itself, and keep
  the cost of a call independent of the recursion depth.
- Iterate a range in an implicit-topic `for (1 .. $n)` loop directly instead of
  expanding it into a list at every loop entry.
- Use identity counts to check pending strong releases without scanning the full queue.
- Stop a list assignment such as `my ($x, $y) = f()` from slowing every
  statement in the calls that follow it in the same subroutine.
- Add bundled POSIX `strtol`, `fmax` and `fmin` compatibility.
- Preserve exact integers and byte-string flags in scalar operations, `pack` and decimal version numification.
- Dispatch overloaded `x=` assignments through the overloaded class method on both execution backends.
- Preserve UTF-8 data when form-encoding requests with SHA-based signatures.
- Preserve overloaded pre and post decrement dispatch for blessed objects.
- Hide substitution replacement callbacks from caller and Carp stack frames.
- Preserve list context for method calls assigned to an empty list.
- Reject invalid rvalue hash-slice sources while preserving autovivification.
- Restore bundled DBI compatibility for method discovery, SQLite handles, exports and convenience queries.
- Preserve XML::LibXML entity text, default namespace prefixes and XML Schema validation.
- Honor `CORE::GLOBAL::syswrite` and `CORE::GLOBAL::require` overrides and preserve lexical warning suppression during `use_ok`.
- Add a constrained Java SPI for external parser keyword providers.
- Add scalar `Variable::Magic` set callbacks for XS-dependent modules.
- Release exception payloads when `Syntax::Keyword::Try` catch variables leave
  scope.
- Match ordered `Syntax::Keyword::Try` typed catches with `isa` and `=~`.
- Support `Syntax::Keyword::Try` finally-only blocks and import options.
- Apply dynamic `Syntax::Keyword::Try` imports to the active parser in `BEGIN`.
- Run async `finally` and `defer` cleanup when an awaited future is cancelled.
- Unicode::Normalize implements `checkFCD`, allowing the bundled `FCD` helper to run.
- PerlIO: `get_layers(..., details => 1)` reports the UTF-8 layer flag used by Pod::Text.
- Preserve compiled `CORE::GLOBAL::close` overrides after their global slot is removed.
- Keep the `%^H` localization bit from leaking into runtime after compile-time scopes end.
- B CV introspection exposes anonymous subroutine start and end statement lines.
- Storable reports unsupported stored reference types without adding a non-Perl error prefix.
- Runtime `strict` and `warnings` imports update and restore caller-local hints.
- `require` no longer treats virtual JAR module names as Windows filesystem paths.
- Interpreter deparse source lookup skips virtual and eval `#line` labels.
- Keep evalbytes compile-time hints isolated from runtime pragma imports and preserve the caller's runtime `%^H`.
- `caller` reports the logical call-site package through wrapped calls.
- Data::Dumper preserves scalar integer context, implicit Unicode regex flags, v-string spelling, and Unicode glob escapes.
- Imported module tests run from their distribution roots and return failure status when tests fail.
- Regex: preserve zero-width retry state after failed `/gc` matches that keep `pos`.
- CPAN random tester records standard-Perl oracle timeouts separately, leaving
  no-baseline cases distinct from failures reproduced by standard Perl.
- Package all service provider entries in the standalone JAR.
- DBD::SQLite now reports the SQLite version embedded in sqlite-jdbc 3.55.0.0.
- Regex: Unicode 18 case folds (such as U+1DF95 and `ss`) now match in literals,
  classes and backreferences; Joni supplements the JCodings fold tables with the
  pinned Perl fold data.
- Encode: `find_encoding` loads `Encode::Alias` on demand, so names such as `windows 1252`
  resolve; `chown(@list)` flattens its list and `chown` honours `CORE::GLOBAL::chown`;
  `Template::Stash::XS` no longer shadows the `_assign` of Template::Stash 3.106 and later.
- Regex: under `/i`, a multi-character fold such as `ss` for U+00DF no longer lets one
  character stand for a longer run of literals or classes (`/^sss$/i` no longer
  matches a lone U+00DF).
- Threads: `threads->kill('KILL')` now reaches a detached thread that has a KILL
  handler, so the `t/test.pl` `watchdog()` can be cancelled and no longer ends
  `re/pat_advanced.t` and `re/pat_advanced_thr.t` mid-run.
- Test runner: `lib/croak.t` gets a 1200s timeout floor.
- Bundle core `Pod::Functions`, recognize bundled `Term::ReadKey`, and restore the default `Module::ScanDeps::scan_deps` export.
- `ExtUtils::MM->new` accepts hashref constructor attributes.
- Normalize overflowing `POSIX::mktime` fields and provide the bundled `POSIX::getlogin` bridge.
- Preserve Perl-compatible self-closing tag names in `HTML::Parser` callbacks.
- Upgrade bundled `HTML::Parser`/`HTML::Entities` to 3.86, including entity self-reference and mutation semantics.
- Add `Hash::Util::lock_hashref` and `unlock_hashref` support.
- Preserve DBI `AutoCommit` state across `commit` and `rollback`.
- Index pending strong releases by referent to avoid repeated scans.
- Preserve filesystem byte semantics for `readdir` results.
- Expand hashes in list-form I/O arguments and support read-write scalar handles for literal references.
- Avoid an internal `fchown` error when an open file already has the requested owner and group.
- Preserve `eof` lookahead and redirected `STDIN` behavior in diamond reads.
- Resolve short `:via(name)` layers without loading a bare `name.pm` from `@INC`.
- Parse punctuation hashes in subroutine calls, numeric-leading qualified package names, and `qr` expressions after prototyped blocks.
- Run the full simple-fold interpreter contract without competing unit-test
  load, preserving its existing strict per-test timeout.
- Tooling: added `make test-perl5-acceptance`, which runs the perl5 core suite
  and compares per-file pass counts with a committed baseline, and
  `make perl5-baseline-update` to refresh that baseline.
- Add a scalar private-data subset of `Variable::Magic` for XS-dependent modules.
- Preserve the source package across nested imports and generated evals.
- Add partial `Scope::Upper` support for `want_at` caller-context queries.
- Allow Dancer2 CPAN acceptance up to two hours when progress is ongoing.
- Preserve readline diagnostic context across both backends and keep repeated
  warning context until the handle closes, while preserving implicit ARGV line
  context after EOF.
- Preserve captured object lifetimes when the interpreter materializes
  attributed closure instances.
- Release temporary reference owners after runtime attribute handlers return.
- Apply interpreter file-test chains ending in `_` to the cached stat data.
- Preserve object lifetimes across interpreter `eval` block returns.
- Avoid repeated overload stringification during array interpolation.
- Match JVM semantics for skipped lexical declarations, localized hash slices,
  and `sprintf` format context in the bytecode interpreter.
- Preserve interpreter source locations, dynamic CODE-slot lookup, read-only
  lvalue returns, special-variable magic, and alias ownership across cleanup.
- Preserve literal method-invocant immutability through shared runtime argument preparation.
- Preserve returned values while JVM scopes release their local hash owners.
- Release autovivified relation hashes when explicit-return locals leave scope.
- Preserve DBIx::Class result-source attachment across JVM method calls in staged arguments.
- Preserve blessed glob cleanup on explicit `undef` and create a fresh
  interpreter regex wrapper for each `qr//` evaluation.
- Run `DESTROY` in owner order during single-threaded global shutdown for
  aggregate reference cycles.
- Preserve reverse blessing order when destroying file-scoped lexical cycles.
- Add partial `Scope::Upper` support for `want_at` caller-context queries.
- Add `meta::get_package`, `meta::get_this_package`, and immediate
  subpackage enumeration for the partial metaprogramming API.
- Reduce generated cleanup and declaration calls for subs with many scalar lexicals.
- Limit HotSpot C1 inlining so large generated subs compile during short runs.
- Fix "Use of uninitialized value" warnings: name array and hash elements (`$a[0]`,
  `$h{"k"}`) and the operands of bitwise, repeat and concatenation operators; add the
  missing warnings for `~`, `<`, `<=`, `>`, `>=`, `!=`, string comparisons, `abs`, `int`,
  the right operand of `+=`/`-=` and integer `/`, `%` and negation; use Perl's operator
  descriptions (`repeat (x)`, `negation (-)`, `concatenation (.) or string`, `integer ...`).
- Reduce per-call ownership bookkeeping on the JVM backend (topic aliases in `foreach`, argument-frame
  indexing, lexical-owner release, mortal flush guards, package stash name parsing, closure
  active-code owner rechecks, invocant holds for proven stable hash-field methods).
- Skip lexical-cell materialization on JVM reads that follow a dominating `my` statement.
- Compute small integer expressions (`+ - * & | ^ ~ << >>` over scalar variables and integer
  literals) with native 64-bit arithmetic on the JVM backend when the operands are plain
  integers, falling back to the regular operators otherwise; use this path for bit-packed
  Life's Braille lookup indices and cache the rendered character pairs.
- Skip integer-tag guards for proven plain lexical operands and remove the cold fallback
  from safe bitwise expressions.
- Cache class-name method calls (`Class->new`) per call site on the JVM backend.
- Fix a class name given as a string with a trailing `::` (`"Foo::"->method`, `can`,
  `isa`, `DOES`, `VERSION`) resolving to package `Foo` instead of the package `Foo::`.
- Match Perl's canonical handling of root-qualified package names and preserve the
  first spelling used to create a stash in `__PACKAGE__`, `ref`, `blessed`, and
  blessed-reference stringification.
- Stage list assignment and `push` of plain non-reference values without temporary
  container-owner bookkeeping or generic identity-set transitions.
- Fix `caller()` hint, warning and `%^H` information inside methods reached through the
  JVM method call cache, and fix statements after a nested block in a `foreach` body
  seeing the inner block's lexical pragmas on the JVM backend.
- Restore package scalar, array and hash slots after a JVM `foreach` refalias loop.
- Refresh the JVM active lexical binding after a `foreach` loop restores its topic.
- Fix `warnings::enabled` and `warnings::fatal_enabled` ignoring a block-level
  `no warnings` at the call site on the JVM backend.
- Fix interpreter temporaries sharing a register with a lexical, which let exception unwinding
  destroy a still-referenced object (for example a method invocant held in a hash).
- Skip parent-observer registration for `substr` results consumed in scalar or void
  context and for four-argument `substr`, removing quadratic refresh work when a
  string is reassigned in a `substr` loop. Cache the absence of a `DESTROY` method
  per class.
- Fix `.=`, `x=`, `+=`, `++`, `--`, `chop` and `chomp` on a `substr` lvalue modifying
  the whole parent string instead of the substring.
- Match against a `qr//` operand without per-match compile-callsite setup, and resolve
  regex capture variables once per concatenation operand.
- Fix interpreter lexicals skipped by a forward `goto` keeping a stale register value
  instead of reading as undefined.
- Preserve special scalar assignment behavior in the interpreter, including the
  rejection of defined `${^ENCODING}` assignments.
- Resolve `exists &name` against live CODE slots and keep repeated literal `qr//`
  wrappers independent on the interpreter backend.
- Preserve aggregate field lvalue proxies during interpreter reference aliasing.
- Preserve interpreter source metadata for anonymous subs and use the correct
  eval call-site lines and delayed-readline diagnostic context.
- Preserve tied hash and array lvalue proxies through interpreter subroutine
  returns, so stores complete before the local tie handler is released.
- Find blessed lexical cycles during global destruction so their `DESTROY`
  methods run after the main program returns, while preserving thread-shared
  objects that still have a live Perl owner in another thread and preserving
  reverse blessing order for cycles.
- Fix `*name = \&CORE::builtin` aliases and `defined &$coderef` for `CORE::` coderefs on the
  interpreter backend.
- Name uninitialized operands and use Perl's operator descriptions in warnings on
  both backends.
- Run `$SIG{__DIE__}` before unwinding inside `eval`, and release leaf-sub lexicals
  when a sub exits by an exception, so `DESTROY` runs for objects held only there.
- Benchmark tooling: measure the release reference JAR as shipped; interpreter-fallback
  diagnostics no longer disqualify runs whose per-unit backend reports are available.
- Fix JVM goto dispatchers offering labels of an `if` branch from the condition
  (verifier failure that made `JSON::PP::_string` fall back to the interpreter),
  and make `local(@h{...})` inside a parenthesized list restore every key on the
  interpreter backend.
- Release lexicals and restore `local` values in Perl's order on both backends,
  keeping lexicals alive past the restoration when the block's last statement
  leaves a call result pending.
- Fix JVM-backend verifier fallbacks in `Test::More`: dispatcher sharing across
  exception ranges, `++(...)` list operands, `local(LIST)` operand-stack leak and
  duplicate goto labels. `my %h = %$undef` now dies under strict refs on the JVM
  backend, as on the interpreter and in Perl.
- Reuse JVM local slots whose live ranges do not overlap in generated `apply`
  methods, so large main programs stay within ASM's frame-computation limit
  instead of falling back to the interpreter.
- Initialize every JVM local slot the emitter allocates, so nested-loop code that
  failed bytecode verification no longer falls back to the interpreter, and make
  `JPERL_DISABLE_INTERPRETER_FALLBACK` fatal for subroutine-instantiation
  `VerifyError`.
- Release lexicals declared after a `local` before restoring it at block exit on
  the JVM backend, matching Perl's save-stack order.
- Preserve byte-string semantics through source literals, `use bytes`
  operations, formatting, path construction, and raw reads.
- Run CPAN test scripts with PerlOnJava when resolving `#!/usr/bin/env perl`.
- Preserve byte-key identity in constructed hashes, indirect UTF-8 imports and
  source decoding across nested `require`, and imported-sub variable diagnostics
  in string `eval`.
- Retain lexical IO handles captured by interpreter-fallback closures.
- Keep anonymous filehandles alive when stored through methods or attributes.
- Preserve anonymous filehandles returned through nested scalar calls.
- Skip unsupported fork calls in nested no-plan Test::More subtests.
- Preserve valid fixed-plan TAP when unsupported `fork()` occurs before assertions.
- Keep compile-time pragma changes inside string `eval` scoped to that eval.
- Keep deferred owner-release metadata aligned during concurrent thread cleanup.
- Keep literal regex compile traces stable across ithreads and cache static quote
  sites.
- Release anonymous lexical filehandles at scope exit and retire returned
  references between foreach statements.
- Release callback captures at each while/for loop iteration boundary.
- Correct parser handling of scalar parentheses, prototype argument boundaries,
  imported core-name subs, indirect constructors, parenthesized loop labels,
  and fat-comma arguments after prototype block callbacks.
- Resolve interpreter direct calls through dynamically localized typeglobs.
- Match bare regex endpoints against `$_` in interpreter scalar flip-flops.
- Report native XS compiler capability as unavailable without a native probe.
- Treat hashes marked by `Internals::SvREADONLY` as restricted to their existing
  keys.
- Define ECHO in generated Makefiles so postamble recipes can run.
- Preserve overload results when string concatenation fetches a tied operand.
- Preserve strict-subs syntax errors in dynamic calls and clear stale input context after localized glob restoration.
- Clear stale filehandle context after a readline helper returns.
- Preserve filehandle diagnostics across eval blocks without leaking them past subroutine calls.
- Map invalid Windows paths to Perl open errors and match Win32's no-op `chown`
  success behavior.
- Avoid void-context warnings for constants used as statement-modifier bodies
  or regex callback bodies.
- Preserve cached stat results across JAR resources and stacked file tests,
  including explicit underscore chains, and align glob, piped open, Fcntl, and
  POSIX behavior.
- Match multi-character Unicode folds from regex character classes.
- Preserve pending gzip input when inflation uses limited output buffers.
- Preserve pure-Perl modules generated by Makefile.PL during XS fallback builds.
- Resolve the PerlOnJava launcher directory through nested launcher symlinks and
  allow longer-running CPAN acceptance tests to finish.
- Use platform-specific path separators when passing prerequisite libraries to
  CPAN test children.
- Keep imported CVs callable through cloned direct-call sites after namespace cleanup.
- Preserve `B::CV::START` for interpreter code bodies without line metadata.
- Require exact Unicode character names for strict `\N{...}` lookups through the
  ICU fallback.
- Preserve scalar-reference values through nested calls in aliased foreach
  arguments and correct parser handling of runtime `INIT`, strict vars and eval,
  user-defined `when` calls, statement modifiers, symbolic dereferences,
  heredoc and `__DATA__` boundaries, syntax error locations, and useless constants.
- Preserve package dispatch for autobox factory invocants, accept `pop our
  @ISA`, and load the Object::Pad MOP class through its module path.
- Preserve package dispatch for autobox factory invocants, accept `pop our @ISA`,
  and load the Object::Pad MOP class through its module path.
- Provide the `Const::XS` read-only variable API over PerlOnJava's readonly
  runtime behavior, including nested structures and cyclic references; reject
  missing base packages when their only symbol is `@ISA`.
- Avoid owner tracking for blessed hashes and arrays with only plain values.
- Report the source and cause when JVM compilation falls back to the interpreter.

## v5.44.2: CPAN Modules, and Interpreter Compatibility

- Synchronize Perl core and dual-life modules, including imported syntax and
  Unicode tables.
- Expand `Object::Pad` support for classes, roles, field attributes, constructor
  parameters, and MOP introspection.
- Extend `Function::Parameters` with named arguments, typed signatures, method
  modifiers, delegated imports, and `Type::Tiny` checks.
- Add parser providers for `Syntax::Keyword::Try` and method syntax.
- Add lexical `autobox` support for scalar and reference values, including
  `autobox::Core` and `Moose::Autobox`.
- Bundle `Guard` 1.023 with `scope_guard`, `guard`, and cancellation support on
  both execution backends.
- Bundle `autovivification` 0.18 with lexical controls for `fetch`, `exists`,
  `delete`, `store`, and warnings.
- Add Java-backed `Text::Levenshtein::XS` with Unicode code-point and
  maximum-distance behavior.
- Bundle `Devel::Size` and extend `Scalar::Util::Numeric` with classifiers and
  raw `looks_like_number` flags.
- Bundle `File::Path` 2.18 and `Class::MethodMaker` 2.25 with modern options and
  generated accessors.
- Add `Time::Moment` 0.46 and `Crypt::Rijndael` 1.16 providers.
- Add Java-backed `CryptX` helpers for base64url, digests, and HMAC.
- Add a `JSON::Parse` compatibility layer and expand `JSON::SL`, `YAML::Syck`,
  and `XML::LibXML` behavior.
- Improve HTML parsing and `XML::LibXML`, preserving malformed HTML trees,
  HTML5 node identity, namespaces, and fragment serialization.
- Add JDBC-backed `DBD::mysql` and `DBD::Pg` shims and portable SQLite-backed
  `dbmopen` support.
- Improve CPAN installation through MakeMaker and Module::Build, including
  generated modules, XS fallback, prerequisites, and test hooks.
- Expand `jcpan` support for applications and libraries including Mojolicious,
  Catalyst, and DBIx::Class.
- Improve Perl parser and runtime compatibility for prototypes, callable `CORE`
  functions, formats, glob aliases, and control flow.
- Match Perl's close behavior after a failed open and align `Config` version
  fields with the advertised release version.
- Preserve scalar-reference byte inputs in streaming `Compress::Zlib` methods.
- Keep relative script paths in the core test runner consistent with Perl's `$0`.
- Support Java 27 builds by requiring a compatible Gradle wrapper version.
- Preserve Perl source locations and caller metadata through nested `eval`,
  callbacks, and interpreter fallback.
- Keep string-eval lexicals bound to their defining subroutine and preserve
  `undef` lvalues in list context.
- Expose `B::GV::FILE` and `B::GV::LINE`, and improve debugger metadata for
  dynamically evaluated code.
- Expand Perl-compatible regex and Unicode behavior, including transliteration,
  character classes, case folding, and Unicode 18 identifiers.
- Improve encoding behavior across `Encode`, PerlIO layers, and HTML/XML
  parsing.
- Improve file, process, socket, and POSIX behavior, including high-resolution
  timestamps and Unix `socketpair` support.
- Extend taint tracking through `Cwd` and `File::Spec`, and require supported
  RSA key sizes from 2048 through 8192 bits.
- Improve weak-reference, closure, and `DESTROY` behavior across scope exit,
  eval cleanup, threads, and global destruction.
- Improve repeated `eval STRING`, call-heavy code, and large array workloads by
  reducing avoidable allocation and quadratic work.
- Preserve Perl-compatible lvalue and context behavior for tied aggregates,
  postfix dereferences, localized multideref lvalues, slices, and aliases.

## v5.44.1: Regex, Threads, Async/Await, and CPAN Compatibility

- Reach 686,288 of 696,597 passing assertions in the Perl standard test suite
  (98.5%), and 7,522 of 16,311 randomly selected CPAN modules passing all tests
  (46.1%).
- Bundle `Moose` and `Future::AsyncAwait`. Applications and libraries
  including `WWW::Mechanize`, `Moo`, Template Toolkit, `DBIx::Class`, and
  `Catalyst::Runtime` can be installed from CPAN through `jcpan`.
- Complete the regex implementation's Joni compatibility slice on both
  execution backends, including dynamic regex programs, bounded recursion,
  variable-length lookbehind, grapheme clusters, advanced Unicode properties,
  and Perl control verbs. The 80-file core regex gate gains 729 passing
  assertions over the PR 958 baseline with no per-file regressions.
- Add full ithread support and interpreter multiplicity across both execution
  backends. The unchanged `threads`, `threads::shared`, `Thread::Queue`, and
  `Thread::Semaphore` distributions pass with virtual and platform threads;
  the five non-regex Perl core thread files pass all 849 assertions in all four
  backend/carrier combinations.
- Add native `Future::AsyncAwait` syntax and runtime support, including
  suspension, resumption, cancellation, async signatures, `defer`, `CANCEL`,
  and the Awaitable role. All 52 upstream files and 225 assertions pass on
  both execution backends.
- Add Perl taint mode with `-T` on both execution backends.
- Add single-process Catalyst applications through `Plack::Handler::Netty`,
  and support the PAGI HTTP, WebSocket, and Server-Sent Events reference stack.
- Add or expand Java-backed compatibility for `XML::LibXSLT`,
  `Text::Markdown::Hoedown`, `PadWalker`, `Devel::Caller`,
  `Devel::LexAlias`, `Data::Util`, `YAML::Syck`, `Scalar::Type`,
  `Tie::Hash::Indexed`, `Tie::Array::Packed`, `Digest::JHash`,
  `Crypt::Blowfish`, `Crypt::Twofish2`, `Proc::ProcessTable`, and other
  modules.
- Improve `jcpan`, MakeMaker, distribution preferences, prerequisite
  resolution, generated-module handling, and test-plan compatibility,
  unblocking a broad set of CPAN distributions without source preferences.
- Make quote-heavy generated Perl sources parse linearly, load CPAN metadata
  lazily, and reduce redundant reachability work in large object graphs.
- Fix weak-reference, destruction, closure, lvalue, warning-scope, encoding,
  networking, symbol-table, and interpreter-context behavior.
- Improve IPv6 and UDP behavior, dynamic Encode aliases, PerlIO encoding
  layers, CJK display width, and `env perl5` shebang routing.
- Preserve the single-JAR distribution model with strengthened packaging,
  SBOM, license, and cross-platform validation.

## v5.44.0: Named Parameters in Signatures

- Add named parameters in method and subroutine signatures.
- Security: added `SECURITY.md` and CycloneDX SBOM generation (`make sbom`)
- Tools: added `jcpan`, `jperldoc`, and `jprove`
- Perl debugger with `-d` command line option
- Add `defer` feature
- Lexical warnings with `use warnings` and FATAL support
- Non-local control flow: `last`/`next`/`redo`/`goto LABEL`/`goto $EXPR`
- Tail call with trampoline for `goto &NAME` and `goto __SUB__`
- Add modules: `CPAN`, `Time::Piece`, `TOML`, `DirHandle`, `Dumpvalue`, `Sys::Hostname`, `IO::Socket`, `IO::Socket::INET`, `IO::Socket::UNIX`, `IO::Zlib`, `Archive::Tar`, `Archive::Zip`, `Net::FTP`, `Net::Cmd`, `IPC::Open2`, `IPC::Open3`, `ExtUtils::MakeMaker`, `XML::Parser`, `Net::SSLeay`, `IO::Socket::SSL`, `Pod::Html` (+ `Pod::Html::Util`), `Cpanel::JSON::XS` (+ `Cpanel::JSON::XS::Type`, `Cpanel::JSON::XS::Boolean`; JSON::PP-backed shim).
- **Plack::Handler::Netty**: PSGI web server using Netty async I/O. Supports HTTP/HTTPS, streaming responses, 32k+ req/sec. See [examples/http_server_plack](../../examples/http_server_plack/README.md).
- Add operators: `flock`, `syscall`, `fcntl`, `ioctl`. 
- Add `\&CORE::X` subroutine references: built-in functions can be used as first-class code refs (e.g., `\&CORE::push`, `\&CORE::length`) with correct prototypes and glob aliasing.
- Support for forking patterns with `exec`:
        my $pid = open FH, "-|"; if ($pid) {...} else { exec @cmd }
        my $pid = open FH, "-|"; unless ($pid) { exec @cmd } ...
        open FH, "-|" or exec @cmd;
- Bugfix: parser now handles `@{${...}}` nested dereference in push/unshift.
- Bugfix: regex octal escapes `\10`-`\377` now work correctly.
- Bugfix: `\K` (keep left) assertion now works in `m//` and `s///`.
- Bugfix: `^` / `$` in `/m` mode under `/g` no longer produce spurious empty matches in list context (e.g. `"ab\ncd\n" =~ /^(.*)/mg` now returns 2 matches as in Perl, not 4). Restores correct behaviour for the common line-walking idiom and unblocks `Pod::Html::Util::trim_leading_whitespace`.
- Bugfix: `$Config{perladmin}`, `$Config{cf_email}`, `$Config{cf_by}`, and `$Config{myhostname}` are now populated from the running JVM's user/host info instead of being undef.
- Bugfix: operator override in Time::Hires now works.
- Bugfix: internal temp variables are now pre-initialized.
- Optimization: faster list assignment.
- Optimization: faster type resolution in Perl scalars.
- Optimization: `make` now runs tests in parallel.
- Optimization: A workaround is implemented to Java 64k bytes segment limit.
- New `interpreter` backend.
  - New command line option: `--interpreter` to run PerlOnJava as an interpreter instead of JVM compiler.
    - `./jperl --interpreter --disassemble -e 'print "Hello, World!\n"'`
  - The interpreter mode excels at dynamic eval STRING operations (46x faster than compilation for unique strings, matching Perl 5 performance). For general code, it runs only 15% slower than Perl 5. It is also useful for implementing debugging, handling "Method too large" errors, and enabling Android and GraalVM compatibility.
- Add `attributes` pragma with `MODIFY_*_ATTRIBUTES`/`FETCH_*_ATTRIBUTES` callbacks for subroutines and variables.
- Add modules: `Filter::Simple` with `FILTER` and `FILTER_ONLY` support.
- Add `DESTROY` method support with selective reference counting on blessed objects, cascading destruction, closure capture tracking, and global destruction phase.
- Add `Scalar::Util` functions: `weaken`, `isweak`, `unweaken`.
- Add `Internals::SvREFCNT` for compatibility with reference-counting introspection (e.g. Sub::Quote, Moo, DBIx::Class internals).
- **Bundled Moose 2.4000 and Class::MOP 2.4000**: the upstream Moose source tree is shipped in `src/main/perl/lib/{Moose,Class/MOP}/`. Tested by installing `DBIx::Class` 0.082843 via `jcpan` (DBIx::Class itself uses `Moo`, fetched from CPAN) and running its test suite — it passes 100% (314 files / 13858 asserts). Upstream Moose's own test suite passes ~99% (≥396/478 files, ≥13413/13550 asserts). See [bundled modules](../reference/bundled-modules.md#moose--classmop) and [dev/modules/moose_support.md](../../dev/modules/moose_support.md) for the full status and the small set of remaining failure clusters (numeric-arg warnings, anon-class GC timing, threads/fork tests).

- Work in Progress
  - Preserve lexical values and code references in eval-generated functions, callbacks, and direct calls after namespace cleanup.
  - Fix scoped `%^H` guard destruction.
  - [Multiplicity — per-runtime isolation for concurrent Perl interpreters](https://github.com/fglock/PerlOnJava/pull/480): `PerlRuntime` with `ThreadLocal`-based isolation; all mutable state (globals, I/O, regex, caller stack, method caches) moved to per-runtime instances; 122/126 concurrent interpreter tests pass; pending closure/method dispatch optimization
  - Moose - most tests pass
  - Fix XML::LibXML XPath empty results and diagnostics, programmatic attribute
    ordering and canonicalization, CDATA serialization, and namespace access.
  - PerlIO
    - `get_layers`
  - Term::ReadLine
  - Term::ReadKey
  - FileHandle
  - File::Temp
  - File::Path
  - File::Copy
  - IO::File
  - IO::Handle
    - `ungetc`
    - Auto-bless filehandle into IO::Handle subclass
  - IO::Seekable
  - Math::BigInt
  - Text::ParseWords
  - Text::Tabs
  - Locale::Maketext::Simple
  - Params::Check
  - SelectSaver
  - locale pragma
  - utf8 pragma
  - bytes pragma
  - vmsish pragma
  - Constant folding - in ConstantFoldingVisitor.java
  - Overload operators: `++`, `--`.
  - String interpolation fixes.
  - Command line option `-C`


## v5.42.2: 250k Tests, Class Features, System V IPC, Sockets, and More

  - Add Perl 5.38+ Class Features
    - Class keyword with block syntax fully working
    - Method declarations with automatic $self injection
    - Field declarations supporting all sigils ($, @, %)
    - Constructor parameter fields with :param attribute
    - Reader method generation with :reader attribute  
    - Automatic constructor generation with named parameters
    - Default values for fields fully functional
    - ADJUST blocks with field transformation working
    - Field transformation to $self->{field} in methods
    - Lexical method calls using $self->&priv syntax
    - Class inheritance with :isa attribute working
    - Version checking in :isa(Parent version) implemented
    - Parent class field inheritance fully functional
    - Object stringification shows OBJECT not HASH
    - ClassRegistry tracks Perl 5.38+ class instances
    - Context-aware reader methods for arrays/hashes
    - Field transformation in string interpolation works
    - __CLASS__ keyword with compile-time evaluation
  - Add System V IPC operators: `msgctl`, `msgget`, `msgrcv`, `msgsnd`, `semctl`, `semget`, `semop`, `shmctl`, `shmget`, `shmread`, `shmwrite`.
  - Add network enumeration operators: `endhostent`, `endnetent`, `endprotoent`, `endservent`, `gethostent`, `getnetbyaddr`, `getnetbyname`, `getnetent`, `getprotoent`, `getservent`, `sethostent`, `setnetent`, `setprotoent`, `setservent`.
  - Add socket operators: `socket`, `bind`, `listen`, `accept`, `connect`, `send`, `recv`, `shutdown`, `setsockopt`, `getsockopt`, `getsockname`, `getpeername`, `socketpair`.
  - Add Socket.pm module with socket constants and functions.
  - Add `alarm` operator with `$SIG{ALRM}` signal handling.
  - Fix `truncate` operator.
  - Add `pipe` operator.
  - Add `do \&subroutine`.
  - Add `formline` operator and `$^A` accumulator variable
  - Add file descriptor duplication support in `open` (`<&`, `>&`, `<&=`, `>&=`).
  - Add statement: `format`, and `write` operator
  - Add special variables: `@{^CAPTURE}`, `${^LAST_SUCCESSFUL_PATTERN}`.
  - Add pack format `x`.
  - Add `do filehandle`.
  - Add module `Storable`, `experimental`, `Unicode::UCD`.
  - Add single-quote as package separator.
  - Dereferencing using `$$var{...}` and `$$var[...]` works.
  - Add declared references: `my \$x`, `my(\@arr)`, `my(\%hash)`.
  - Add subroutines declared `my`, `state`, or `our`.
  - Bugfix in regex `/r`.
  - Bugfix in transliterate with octal values.
  - Bugfix in nested heredocs.
 

## v5.42.1: 150k Tests, Extended Operators, and More Perl 5 Features

  - Add operators: `getlogin`, `getpwnam`, `getpwuid`, `getgrnam`, `getgrgid`, `getpwent`, `getgrent`, `setpwent`, `setgrent`, `endpwent`, `endgrent`, `gethostbyname`, `gethostbyaddr`, `getservbyname`, `getservbyport`, `getprotobyname`, `getprotobynumber`, `reset`.
  - Add overload operators: `<=>`, `cmp`, `<`, `<=`, `>`, `>=`, `==`, `!=`, `lt`, `le`, `gt`, `ge`, `eq`, `ne`, `qr`.
  - Add command line switches: `-s`, `-f`.
  - Add `__CLASS__` keyword.
  - Add modules: `mro`, `version`, `List::Util`.
  - Add more `sprintf` formatters.
  - Add readline modes depending on `$/` special variable.
  - Add `PERL5OPT` environment variable.
  - Add regex extended character classes `(?[...])`
  - Bugfix: fixed vstring with codepoints above 65535.


## v5.42.0: 100k Tests Passed, Tie Support, and Total Compatibility
  - Add `tie`, `tied`, `untie` operators.
  - Add all `tie` types: scalar, array, hash, and handle.
  - Add operators: `sysread`, `syswrite`, `kill`, `utime`, `chown`, `waitpid`, `umask`, `readlink`, `link`, `symlink`, `rename`.
  - Add modules: `XSLoader`, `Encode`,`Config`, `Errno`, `Tie::Scalar`, `Tie::Array`, `Tie::Hash`, `Tie::Handle`, `Perl::OSType`, `Env`, `MIME::Base64`, `MIME::QuotedPrint`, `Digest::SHA`, `Digest::MD5`, `Digest`.
  - Add key-value slices: `%c{"1", "3"}`.
  - Add special variable: `$^X`.
  - Add `W`, `H`, `F`, `h`, `c`, `u`, `C0`, `U0` formats to `pack`, `unpack`.
  - Add dualvar.
  - Add `DATA` file handle.
  - Add Indirect method call.
  - Add regex variables: `${^PREMATCH}`, `${^MATCH}`, `${^POSTMATCH}`.
  - Add regex operators: `\N` not-newline, `\b{gcb}`, `\B{gcb}` boundary assertions.
  - Add regex properties supported by Perl but missing in Java regex.
  - Add command line switches: `-w`, `-W`, `-X`.
  - Process `\L`, `\U`, `\l`, `\u` in regex.
  - `Test::More` `skip` works.
  - UTF-16 is accepted in source code.
  - Add support for `pmc` files.
  - Bugfix: methods can be called in all blessed reference types.
  - Bugfix: more robust `sprintf` formatting.
  - Bugfix: string constants can be larger than 64k.
  - Bugfix: fixed foreach loops with global variables.


## v3.1.0: Tracks Perl 5.42.0
  - Update Perl version to `5.42.0`.
  - Added features: `keyword_all`, `keyword_any`

  - Accept input program in several ways:
    1. **Piped input**: `echo 'print "Hello\n"' | ./jperl` - reads from pipe and executes immediately
    2. **Interactive input**: `./jperl` - shows a prompt and waits for you to type code, then press Ctrl+D (on Unix/Linux/Mac) or Ctrl+Z (on Windows) to signal end of input
    3. **File redirection**: `./jperl < script.pl` - reads from the file
    4. **With arguments**: `./jperl -e 'print "Hello\n"'` or `./jperl script.pl`

  - Added overload operators: `!`, `+`, `-`, `*`, `/`, `%`, `int`, `neg`, `log`, `sqrt`, `cos`, `sin`, `exp`, `abs`, `atan2`, `**`, `@{}`, `%{}`. `${}`, `&{}`, `*{}`.
  - Subroutine prototypes are fully implemented. Added or fixed: `+`, `;`, `*`, `\@`, `\%`, `\$`, `\[@%]`.
  - Added double quoted string escapes: `\U`, `\L`, `\u`, `\l`.
  - Added star count (`C*`) in `pack`, `unpack`.
  - Added operators: `read`, `tell`, `seek`, `system`, `exec`, `sysopen`, `chmod`.
  - Added operator: `select(undef,undef,undef,$time)`.
  - Added operator: `^^=`.
  - Added operator: `delete`, `exists` for array indexes.
  - Added `open` option: in-memory files.
  - Syntax: identifiers starting with `::` are in `main` package.
  - Added I/O layers support to `open`, `binmode`: `:raw`, `:bytes`, `:crlf`, `:utf8`, `:unix`, `:encoding()`.
  - Add `open` support for pipe `-|`, `|-`, `ls|`, `|sort`.
  - Added `# line` preprocessor directive.
  - `Test::More` module: added `subtest`, `use_ok`, `require_ok`.
  - `CORE::` operators have the same prototypes as in Perl.
  - Added modules: `Fcntl`, `Test`, `Text::CSV`.
  - Operator `$#` returns an lvalue.
  - Improved autovivification handling: distinguish between contexts where undefined references should automatically create data structures versus where they should throw errors.
  - Bugfix: fix a problem with Windows newlines and qw(). Also fixed `mkdir` in Windows.
  - Bugfix: `-E` switch was setting strict mode.
  - BugFix: fix calling context in operators that return list.
  - BugFix: fix rules for overriding operators.
  - Added Makefile.
  - Debian package can be created with `make deb`.


## v3.0.0: Performance Boost, New Modules, and Streamlined Configuration
  - Added `--upgrade` option to `Configure.pl` to upgrade dependencies.
  - Added `Dockerfile` configuration.
  - Added `Time::HiRes`, `Benchmark` modules.
  - Added `/ee` regex modifier.
  - Added no strict `vars`, `subs`.
  - Execute the code generation on demand, for faster module loading.
  - Use `int` instead of `enum` to reduce the memory overhead of scalar variables.


## v2.3.0: Modern Perl Features, Expanded Modules, and Developer Tools
  - Project description updated in `README.md` to "A Perl Distribution for the JVM"
  - Added module porting guide at `docs/PORTING_MODULES.md`
  - Added wrapper scripts (`jperl`/`jperl.bat`) for easier command-line usage
  - Added `YAML` and `YAML::PP` modules.
  - Added `Text::Balanced` module.
  - Added `Unicode::Normalize` module.
  - Added subroutine signatures and `signature` feature.
  - Added chained operators.
  - Added stacked file test operators.
  - Added `module_true` feature.
  - Added `<<` and `<<~` Here documents.
  - Added `/p`, `/c`, `/n` regex modifiers.
  - Added regex `(?^` clear embedded pattern-match modifier.
  - Added regex `(?'name'...)` named capture groups.
  - Added regex `\k<name>` and `\g{name}` backreferences to named groups.
  - Added regex `\p{...}` and `\P{...}` for Unicode properties.
  - Added regex `\g{-n}` for relative backreferences.
  - Added regex `*+`, `++`, `?+`, `{n,m}+` possessive quantifiers.
  - Added regex `(?>...)` for atomic groups.
  - Added overload: `""`, `0+`, `bool`, `fallback`, `nomethod`.
  - Added `class` feature and `class` keyword.
  - Library upgrades.
    Maven:  `mvn versions:use-latest-versions`.
    Gradle: `./gradlew useLatestVersions`.

## v2.2.0: Core modules
  - Perl version is now v5.40.0
  - `for` loop can iterate over multiple values at the same time.
  - `for` loop variables are aliased.
  - Added `DBI` module with JDBC support.
  - Added `URI::Escape` module.
  - Added `builtin` methods: `inf` `nan` `weaken` `unweaken` `is_weak` `blessed` `refaddr` `reftype` `created_as_string` `created_as_number` `stringify` `ceil` `floor` `indexed` `trim` `is_tainted`.
  - Added command line switches: `-S`.
  - Added low-precedence xor `^^` operator.
  - Added [Configure.pl](../../Configure.pl) to set compiler options and add JDBC drivers.
  - Added Links to Perl on JVM resources in README - https://github.com/fglock/PerlOnJava/tree/master#additional-information-and-resources
  - Added [SUPPORT.md](support.md)
 
## v2.1.0: Core modules and optimization
  - Added `Getopt::Long`, `JSON` modules.
  - Optimized `print` to `STDOUT`/`STDERR` performance by running in a separate thread.
  - Added `subs` pragma.
  - Added regex `$+` variable.
  - Added command line switches: `-v`, `-V` .
  - Added file test operators: `-R`, `-W`, `-X`, `-O`, `-t`.
  - Added feature flags: `evalbytes`.
  - Added `CORE::GLOBAL` and core function overrides.
  - Added hexadecimal floating point numbers.

## v2.0.0: Towards a Complete Perl Port on the JVM
  - Added unmodified core Perl modules `File::Basename`, `File::Find`, `Data::Dumper`, `Term::ANSIColor`, `Time::Local`, `HTTP::Date`, `HTTP::CookieJar`.
  - Added `Cwd`, `File::Spec`, `File::Spec::Functions`, `HTTP::Tiny` modules.
  - "use feature" implemented: `fc`, `say`, `current_sub`, `isa`, `state`, `try`, `bitwise`, `postderef`.
  - Stash can be accessed as a hash like `$namespace::{entry}`.
  - Added stash constants:  `$constant::{_CAN_PCS} = \$const`;
  - Added `exists &sub`, `defined &sub`.
  - Added `builtin` pragma: `true`, `false`, `is_bool`.
  - Added `re` pragma: `is_regexp`.
  - Added `vars` pragma.
  - Added `SUPER::method` method resolution.
  - Added `AUTOLOAD` default subroutine.
  - Added `stat`, `lstat` operators. Some fields are not available in JVM and return `undef`.
  - Added directory operators.
  - Added regex patterns: `[[:ascii:]]`, `[[:print:]]`, `(?#comment)`, and the `/xx` modifier.

## v1.11.0: Compile-time Features
  - Added `BEGIN`, `CHECK`, `UNITCHECK`, `INIT`, `END` blocks.
  - Added subroutine hoisting: Invoking subroutines before their actual declaration in the code.
  - Improved Exporter.pm, glob assignment.
  - Added modules: `constant`, `if`, `lib`, `Internals` (`SvREADONLY`), `Carp`.
  - Added `goto &name`; not a tail-call.
  - Added `state` variables.
  - Added `$SIG{ALRM}`, `${^GLOBAL_PHASE}`.
  - Added operators: `fileno`, `getc`, `prototype`.
  - Added `\N{U+hex}` operator in double quoted strings and regex.

## v1.10.0: Operators and Special Variables
  - Error messages mimic those in Perl for consistency.
  - Added `$.`, `$]`, `$^V`, `${^LAST_FH}`, `$SIG{__DIE__}`, `$SIG{__WARN__}` special variables.
  - Added command line switches `-E`, `-p`, `-n`, `-i`, `-0`, `-a`, `-F`, `-m`, `-M`, `-g`, `-l`, `-x`, `-?`.
  - Added `select(filehandle)` operator, `ARGVOUT` filehandle.
  - Added `~.`, `&.`, `|.`, `^.` operators.
  - Added `try catch` statement.
  - Added Scalar::Util: `blessed`, `reftype`.
  - Added UNIVERSAL: `VERSION`.
  - Added v-strings.
  - Added Infinity, -Infinity, NaN.
  - Added `\N{name}` operator for named characters in double quoted strings and in regex.
  - Added lvalue subroutines.
  - CI/CD runs in Ubuntu and Windows
 
## v1.9.0: Operators and Special Variables
  - Added bitwise string operators.
  - Added lvalue `substr`, lvalue `vec`
  - Fix `%b` specifier in `sprintf`
  - Emulate Perl behaviour with unsigned integers in bitwise operators.
  - Regex `m?pat?` match-once and the `reset()` operator are implemented.
  - Regex `\G` and the `pos` operator are implemented.
  - Regex `@-`, `@+`, `%+`, `%-` special variables are implemented.
  - Regex `` $` ``, `$&`, `$'` special variables are implemented.
  - Regex performance comparable to Perl; optimized regex variables.
  - Regex matching plain strings: `$var =~ "Test"`.
  - Added `__SUB__` keyword; `readpipe`.
  - Added `&$sub` call syntax.
  - Added `local` dynamic variables.
  - Tests in `src/test/resources` are executed automatically.

## v1.8.0: Operators
  - Added `continue` blocks and loop operators `next`, `last`, `redo`; a bare-block is a loop
  - Added bitwise operators `vec`, `pack`, `unpack`
  - Added `srand`, `crypt`, `exit`, ellipsis statement (`...`)
  - Added `readdir`, `opendir`, `closedir`, `telldir`, `seekdir`, `rewinddir`, `mkdir`, `rmdir`
  - Added file test operators like `-d`, `-f`
  - Added the variants of diamond operator `<>` and special cases of `while`
  - Completed `chomp` operator; fixed `qw//` operator, `defined-or` and `x=`
  - Added modules: `parent`, `Test::More`

## v1.7.0: Performance Improvements
  - Focus on optimizing the execution engine for better performance.
  - Improve error handling and debugging tools to make development easier. More detailed debugging symbols added to the bytecode. Added `Carp` module.
  - Moved Perl standard library modules into the jar file.
  - More tests and various bug fixes

## v1.6.0: Module System and Standard Library Enhancements
  - Module system for improved code organization and reuse
  - Core Perl module operators: `do FILE`, `require`, `caller`, `use`, `no`
  - Module special subroutines: `import`, `unimport`
  - Environment and special variables: `PERL5LIB`, `@INC`, `%INC`, `@ARGV`, `%ENV`, `$0`, `$`
  - Additional operators: `die`, `warn`, `time`, `times`, `localtime`, `gmtime`, `index`, `rindex`
  - Standard library ported modules: `Data::Dumper`, `Symbol`, `strict`
  - Expanded documentation and usage examples

## v1.5.0: Regex operators
  - Added Regular expressions and pattern matching: m//, pos, qr//, quotemeta, s///, split
  - More complete set of operations on strings, numbers, arrays, hashes, lists
  - More special variables
  - More tests and various bug fixes

## v1.4.0: I/O operators
  - File i/o operators, STDOUT, STDERR, STDIN
  - TAP (Perl standard) tests

## v1.3.0: Added Objects.
  - Objects and object operators, UNIVERSAL class
  - Array and List related operators
  - More tests and various bug fixes

## v1.2.0: Added Namespaces and named subroutines.
  - Added typeglobs
  - Added more operators

## v1.1.0: Established architecture and added key features. The system now supports benchmarks and tests.
  - JSR 223 integration
  - Support for closures
  - Eval-string functionality
  - Enhanced statements, data types, and call context

## v1.0.0: Initial proof of concept for the parser and execution engine.
