# Changelog

Release history of PerlOnJava. See the
[Project Status and Roadmap](roadmap.md#current-project-status) for current
priorities and future plans.

## Work in progress

- Evaluate `defined` operands in scalar context on both execution backends.
- Preserve tied-array list-assignment lvalues without invoking `DELETE`, and compile postfix dereferences on list and array-reference expressions.
- Give the Gradle build JVM a 2 GB heap in `gradle.properties` so `make` no longer loses the Gradle daemon on large test output.
- Bridge `XML::LibXML::Devel` node identity for HTML5 parsing, accept namespace declarations from HTML parsers, and serialize fragments without an added terminal newline (#2325).
- Support expression-based postfix dereferences and localized multideref lvalues, and avoid requiring tied-array `EXISTS` for ordinary assignments.
- Parse parenthesis-free single-argument `*` prototype calls before trailing logical operators, so `closedir PATH || carp(...)` treats `PATH` as the filehandle.
- Parse Object::Pad `:strict(params)` and `ADJUST :params`, and add MOP class name and superclass introspection for Device::Chip consumers (#2112).
- Use hash-backed instances for fieldless classes without BUILD or ADJUST blocks, so subclasses with fields can initialize them (#22169).
- Keep compact lexical initializers valid in constant closures, prevent `strict` imported through nested evals in `BEGIN` from leaking into caller compilation, and continue comment lines through bare carriage returns (#2255, #2242, #2240).
- Preserve CODE referents in `B::SV::object_2svref`, scalar context for lvalue-call assignments, tied aggregate increments, unsigned 64-bit `hex` values, undef hash-key warnings, and Perl-compatible deep-recursion warnings (#2260, #2259, #2225, #2192, #1645, #1222).
- Share immutable per-kind counts for values with a single owner (#1370, #2239).
- Reuse empty scalar container-owner snapshots to reduce allocation (#1370, #2239).
- Reduce temporary allocation when choosing a remaining scalar container owner (#1370, #2239).
- Reduce case-insensitive regex compilation work for multi-character Unicode folds (#1370).
- Reduce cached method-dispatch allocation while retaining each invocant owner until its existing release boundary (#1863, #1196).
- Avoid allocating a recursion guard for owner rechecks with no work (#2239, #1541).
- Allocate owner-kind counters only for values that acquire an owner, reducing allocation in call-heavy workloads (#2239, #1541).
- Avoid allocating an empty container-owner index when no parents need updating (#2239, #1541).
- Use the direct integer addition assignment path for plain operands (#1863, #1196).
- Resolve named CODE references against the current glob after runtime redefinition while preserving saved references after undef.
- Preserve reference counts for scalar assignments restored by eval cleanup, including Math::BigRat updates.
- Parse Object::Pad `:strict(params)` and `ADJUST :params`, and add MOP class name and superclass introspection for Device::Chip consumers (#2112).
- Use hash-backed instances for fieldless classes without BUILD or ADJUST blocks, so subclasses with fields can initialize them (#22169).
- Keep compact lexical initializers valid in constant closures, prevent `strict` imported through nested evals in `BEGIN` from leaking into caller compilation, and continue comment lines through bare carriage returns (#2255, #2242, #2240).
- Preserve CODE referents in `B::SV::object_2svref`, scalar context for lvalue-call assignments, tied aggregate increments, unsigned 64-bit `hex` values, undef hash-key warnings, and Perl-compatible deep-recursion warnings (#2260, #2259, #2225, #2192, #1645, #1222).
- Avoid retaining temporary dereference arguments when overloaded classes lack a matching dereference handler, preventing owner history from growing with repeated array, hash, or scalar dereferences (#2278).
- Reduce integer assignment overhead when a scalar has no detached-glob owner (#1863, #1196).
- Skip the synchronized argument-alias owner refresh for unshared scalars that hold no owner slots (#1863, #1196).
- Maintain the diagnostic per-referent owner count only when assertions are enabled, removing a synchronized identity-map update from every retained call edge (#1863, #1196).
- Build a pending release for a method invocant's call edge only when its final count is carried past the call, avoiding an allocation on most method calls (#1863, #1196).
- Retire stale counted scalar slots after their referent has been destroyed so repeated Math::BigRat assignment does not release or destroy it twice (#2278).
- Release overloaded objects on time when dereference or comparison falls back to another handler, avoiding accumulated references during recurrence expansion (#2239).
- Avoid quadratic identity scans when the interpreter returns closures from frames that created many closures (#2239).
- Speed up call-heavy and module-loading workloads: walk only the needed Java frames for `caller()`, avoid first-time identity hashes in ownership indexes, look up leaf stash entries directly, index overload-operator packages, retain one argument-container owner per container, cache the calling thread's runtime binding, keep the interpreter dispatch loop below HotSpot's huge-method limit, retire the staged argument frame of interpreter `&$code` calls, and register compiled call sites in constant time so loops that call closures or `Benchmark::timethis` no longer slow down quadratically (#2239, #2245, #1541, #1370, #1331, #2093).
- Pass an undefined hash dereference such as `f(%{ $args{parameters} })` as an empty list in interpreter call arguments instead of dying, which let MooseX::Role::Parameterized and Markdent load on the interpreter backend (#2245).
- Honor a `JPERL_OPTS` value that a Perl program sets before running a nested `$^X` child, so the child gets the requested JVM options such as a larger stack.
- Give every referenced runtime value a unique address token so `refaddr` and `Data::Dumper` no longer report distinct scalars as aliases in large object graphs, and make array element ownership lookups local instead of linear so building or assigning large arrays of references is no longer quadratic (#2238, #2239).
- Preserve Set::Scalar overload parsing and shared arguments, HTML comment classification and legacy extraction trees across platforms, `%~` under strict vars, falsey constant calls in `when`, and hash results from decoded Unicode evals (#2074, #2156, #2224, #2226, #2228).
- Allow up to 120 seconds for `CPAN::FindDependencies::MakeMaker` child runs when PerlOnJava starts a new JVM for `Makefile.PL`.
- Skip Mojolicious 9.54's real-fork asset subtest when neither fork capability is available.
- Release the staged argument array of each call so long-lived argument cells no longer accumulate per-call container owners, skip the caller-frame lexical scan for unregistered alias targets in the interpreter, and keep weak references to a coderef that a caller still owns when it is passed as an argument inside a cloned thread (#2232, #2215).
- Bundle Guard 1.023 with Java-backed `scope_guard`, `guard`, and cancellation support on both execution backends.
- Bundle `autovivification` 0.18 with lexical `fetch`, `exists`, `delete`, `store`, `warn`, and `strict` controls on both backends.
- Preserve Type::Tiny coderef constraints, qualified subroutine invocants, read-only coderef method dispatch and temporary invocant lifetimes, CHECK block caller packages, nested array `exists`, scalar caller assignment context, and generated Object::InsideOut exception fields (#2199, #2194, #2190, #2206, #2086).
- Reduce ownership-ledger and interpreter closure-scan overhead in CPAN startup and holiday-set construction (#1331, #1337, #1370, #1541).
- Preserve scalar operand context in `map`, return the preferred language from scalar `I18N::LangTags::Detect`, expose assignment RHS values and `lnoreturn` for lvalue subs, extend sparse array slices passed as aliases, and preserve localized slice restoration (#2189, #2179, #2186, #2200).
- Preserve template exception source lines, report Perl locations from compile-time attribute warnings, call default imports for conditional empty lists, and skip standalone `=cut` POD regions (#2195, #2092, #2197, #2193).
- Preserve filehandle descriptor reuse across PerlIO layer pops (#2067).
- Resolve interpreter method calls through forward code-glob aliases after later sub definitions (#2000).
- Preserve cloned reference-slot independence and destructor timing, retain imported CVs captured before namespace cleanup, preserve constant-glob downgrade after eval, validate closure-pad ownership during Module::Metadata loading, and close anonymous file handles when their final hash slot is released (#2159, #2130, #2208, #2067).
- Preserve merged stdout and stderr write order through Perl print buffering, initialize PerlIO::via layers with FILENO before writes, retain package DATA handles through FileHandle wrappers, honor localized imported `say` calls, and reuse archive magic tables across detector instances (#2198, #2162, #2039, #2160, #2037).
- Preserve the legacy HTML::Content::Extractor tree when jsoup foster-parents malformed table text.
- Ignore marker-like format picture text during conflict-marker checks; defer filters from synthetic `use_ok` evals and preserve their installing package during callbacks (#2182, #2181).
- Correct `POSIX::strtod` and `LONG_MAX`, enumerate macOS groups with `getgrent`, and bundle the `POSIX::strptime` 0.13 Java provider (#2071, #2091, #2009, #2163).
- Reject wide-character input passed to `Encode::decode` instead of replacing it, preserve command-line argument byte strings and `-CA` Unicode decoding across Windows batch launches, arithmetic numification and Perl-compatible floating-point rounding for scalar introspection, add `B::cstring`, and normalize multiline source-visible `B::Deparse` output (#2174, #2184, #2109, #1290).
- Preserve interpreter eval caller locations and lexical hints, runtime metadata for tracing, and deferred Unicode properties (#2042, #2135, #2118, #2083).
- Fix CODE-slot lookup through glob references, inherited import stash visibility, false file-scope lexical-sub warnings, and caller package reporting in BEGIN closures (#2173, #2170, #2165, #2138, #2136, #2102, #2078).
- Require Net::SSLeay and Crypt::OpenSSL::RSA key generation to use 2048–8192 bits; reject weaker and unbounded sizes and keep the RSA round-trip and padding tests active at the minimum supported size.
- Retire active lexical owners on explicit `exit` before dispatching `END` blocks (#2043).
- Track anonymous CODE templates in eval-created optrees on both backends and release their direct-call owners at eval completion or CV teardown (#2043).
- Stage temporary anonymous array references as call-argument owners so their elements remain alive through the call and release afterward (#2043).
- Skip redundant package-root scans when reading an already-rooted global array, while preserving mutation-time ownership of added slots (#2043).

- Preserve imported CV owners through global destruction, keep runtime-only `eval STRING` captures usable without treating them as semantic closure owners, and release DBI handles after failed `prepare` or `do` (#2043).
- Preserve reacquired counted referents when deferred zero-count lifecycle cleanup drains (#2043).
- Preserve Perl cleanup order across eval exceptions and resumed async foreach calls (#2043).
- Keep current weak-tracked aggregate value slots and raw untracked owner identities alive through their matching release boundaries (#2043).
- Report the active Perl helper argument in `B::REFCNT` for nested hash-slot values during `DESTROY` (#2043).
- Keep temporary foreach-source values alive until normal or `last` exits in the bytecode interpreter, matching JVM cleanup and preventing premature destruction of list-returned rows (#2043).
- Preserve returned objects and argument sets when interpreter foreach loops over `@_` exit with `last`.
- Remove reachability-based lifetime decisions, root-query state, and sweep-only hooks; use current Perl owner slots for cleanup (#2043).
- Index every Perl owner-slot kind count during slot changes, removing fallback ledger scans from owner-count queries (#2043).
- Index hash-held destroyable values so `undef %hash` avoids a full value scan when choosing cleanup order (#2043).
- Notify destroyed watchers only on scalar slots of the aggregate being released, leaving live nested referents to their own final-owner cleanup (#2043).
- Reuse cycle-detection worksets while releasing outgoing values from dying arrays and hashes, reducing per-element queue and visited-set initialization (#2043).
- Restore array-literal flush state on early exits, unwind generated JVM frames at eval/try boundaries, and exclude expression-only owner leases from `B::REFCNT` (#2043).
- Traverse global destruction aggregate roots directly with cycle tracking instead of pre-scanning them for cleanup targets (#2043).
- Release abandoned JVM direct-call owners when code generation falls back to the interpreter, allowing redefined CV optree constants to be reaped (#2043).
- Release DBIx::Class phantom-chain result sources after fresh anonymous hash arguments leave their call frame (#2043).
- Preserve caller lexical cleanup ownership through interpreter aliases so failed-connect DBIx::Class Storage can be released at scope exit (#2043).
- Construct DBI handles with core `bless`, matching native DBI and avoiding false leak reports for its cached driver handle (#2043).
- Retire overwritten temporary call arguments after callbacks, releasing Test2 Amnesty facets while preserving returned values (#2043).
- Load nested `do` and `require` files in the active runtime package, preserving Mojolicious Lite sandbox namespaces through eval strings (#2043).
- Remove the tokenless decrement compatibility path and its root-count repair now that releases identify their owner slots (#2043).
- Keep temporary list-assignment results from becoming owners of their scalar LHS cells (#2043).
- Release list-assignment temporary cell owners after returned values reach the caller, so weak fields no longer pin optree constants (#2043).
- Represent untracked, tracked, and weak-tracked referents separately from their nonnegative owner counts (#2043).
- Drain scoped owner releases at block exit even while statement flushing is suppressed, preserving earlier pending releases (#2043).
- Free anonymous `[...]` and `{...}` literals that no Perl slot owns at statement end, so dereferenced temporaries run `DESTROY` and orphan their `$#` proxies (#2043).
- Copy the current last index through a `\$#array` reference, and `undef` once the array is freed (#2043).
- Apply counted releases for argument-aliased referents immediately and defer only their lifecycle decision, so `my (undef, ...) = @_` no longer adds a visible reference (#2043).
- List every searched `@INC` entry in `require` errors, reject readonly values from explicit `return` in lvalue subs, keep CORE builtin identity and prototype through glob aliases, and report the called glob alias to `AUTOLOAD` on both backends (#2043).
- Release a detached thread's child runtime regardless of whether `detach` runs before or after the thread finishes.
- Run a named body installed through a glob alias into an emptied interpreted or `eval`-compiled CV, report subs compiled by `eval STRING` by name in `caller`, and treat a glob that received a CODE reference as already defined when a named sub is declared for it.
- Document that `caller` follows the Perl 5.45.4 statement line rule, and patch the DBIx::Class `t/storage/txn.t` expectation through a bundled distropref.
- Fix MakeMaker module lookup, script wrappers and v-string serialization; select the requested JSON XS-compatible backend; add Text::CSV::csv and XML::LibXML node API aliases; match version::qv stringification (#2175, #2164, #2153, #2140, #2116, #2114, #2157, #2126).
- Normalize MakeMaker prerequisite v-strings, handle semicolon Perl env shebangs, add validated CPAN release staging and apply, run Module::Build code generation during XS fallback, and record process capacity during serialized release acceptance (#2126, #2018, #1294, #2169, #1278, #1114).
- Parse lexical code attributes, MooseX role calls, legacy spaced `@_`, chained prototype calls, qualified class methods, indirect imports with slash arguments, trailing-text `__END__` markers, and the `socket` DSL term (#2172, #2168, #2161, #2154, #2158, #2139, #2137, #2127).
- Honor overloaded logical negation, warn on distinct constant-sub redefinitions with equal values, and preserve reference-valued scalar slots through localized glob aliases (#2122, #2075, #1939).
- Preserve the `Can't use a hash as a reference` diagnostic for `%$hashref->{key}` and hash slices (#2132).
- Preserve file contents on `sysopen` without `O_TRUNC`, fail `open` on undefined paths, avoid duplicate `closedir` warnings, and match Socket lookup flags and return values (#2128, #2125, #2095).
- Register pure-Perl Encode codecs, preserve Unicode input in `decode_utf8`, implement `Unicode::Normalize::getComposite`, and provide Java-backed URI::Fast support (#2124, #2121, #2104, #2079, #2117).
- Add parser compatibility providers for `Syntax::Keyword::Try` and method syntax; support Object::Pad 0.800 classes and roles, `:repr(keys)`, `:strict(params)`, `ADJUST :params`, `ADJUSTPARAMS`, positional arguments to `BUILD` and `BUILDARGS`, `:experimental(init_expr)` field blocks, `:Struct(readonly)`, MOP introspection, imported functions in methods, lexical parameters shadowing fields, and strict `ADJUST`/`BUILD` `$self` binding (#2112, #2089, #2056).
- Preserve Function::Parameters' required named-argument arity diagnostic when unknown keys are also supplied (#1361).
- Register dynamically delegated Function::Parameters imports made in `BEGIN` blocks so configured keywords are available to the parser (#1361).
- Release temporary compile-time Function::Parameters installer CVs at the `BEGIN` boundary, and warn on malformed lexical config using its warning category (#1361).
- Match Function::Parameters signature diagnostics and call-site locations, typed method invocants and slurpy element validation; treat empty positional defaults as `undef` and register its warning category (#1361).
- Bind and type-check configured Function::Parameters `shift` invocants for ordinary function aliases (#1361).
- Preserve configured Function::Parameters `install_sub` code references when installing runtime aliases (#1361).
- Preserve caller `our` array and hash aliases across package changes in eval STRING bodies (#1361).
- Parse automatic and quoted Type::Tiny parameterized/composite expressions in Function::Parameters signatures; preserve recursive block-prototype trailing arguments (#1361).
- Insert implicit invocants for multiline empty Function::Parameters method and classmethod signatures when attributes follow the closing parenthesis (#1361).
- Add lexical autobox dispatch for native scalar and reference values, including `autobox::Core` and `Moose::Autobox` delegated imports, bundled `autobox::Core`, merged class lookup, `autobox_class`, `autobox::universal::type` scalar flags, direct aggregate invocants, `$^H` scope bits that respect `no autobox`, `Want` scalar and boolean returns, and `DESTROY` dispatch for unreachable cycles during process teardown (#1264).
- Bundle a Java-backed `Text::Levenshtein::XS` 0.503 implementation with Unicode code-point and maximum-distance compatibility (#1648).
- Honor tied `*ARGV` for diamond reads, including after a previous traversal reaches EOF (#2110, #2111).
- Preserve explicit empty split fields in fixed-arity assignments, restore parsed XML attribute order and `XML::LibXML` ID indexing, decode HTML href character references, and add a JSON::PP-backed `JSON::SL` compatibility subset (#2088, #1323, #1332, #2097, #1321).
- Preserve list context for localized hash slices, overloaded readline and `pairgrep`; preserve map block versus nested-subroutine `wantarray` contexts; honor overloaded `&{}` replacements and retain overload exceptions during post-increment (#2081, #2080, #2084, #2046, #2062).
- Resolve registered warning categories from blessed objects passed to `warnings::warnif` (#2063).
- Install MakeMaker `install_share` data with portable Windows file-copy handling and module paths, expose B's unsigned-integer flag, preserve unsigned 64-bit numeric conversion in parsing and packing, keep integer precision in `List::Util::uniqnum`, and preserve local `return` behavior in List::Util callbacks (#2068, #2000).
- Resolve PadWalker caller pads through Perl wrappers, keep `CORE::GLOBAL::caller` overrides dynamic across eval callbacks, apply `set_closed_over` replacements when lazy JVM subs materialize, and preserve autodie errors when caller-stack traversal is exhausted (#2069, #2064, #2060, #2032).
- Preserve `PerlIO::via` layer reconfiguration and seek callbacks for BOM-aware decoding, report malformed UTF-8 through `:encoding` layers, resolve `Cwd::realpath` for a missing final component, and bound memory allocation for large `sysread` requests (#2058, #2055, #2047).
- Fix Perl parser handling of postfix increment in concatenated `print` arguments, commented DATA/END markers, the punctuation hash `%;`, and semicolon-disambiguated hash dereferences (#2066, #2065, #2061, #2054).
- Parse `do return` statements, preserve hash literals with quoted URL values, autoquote keyword fat-comma call arguments, recognize adjacent quotes after word operators, and bind unary minus before regex matching (#2113, #2106, #2105, #2099, #2090).
- Preserve explicit wide-scalar character-class membership when compiling repeats, including newline, and use pinned Perl Block aliases for wildcard candidates without ICU fallback (#2070, #1487).
- Enable HotSpot C2 compilation of large methods; the eval STRING benchmark improved about 1.6x in five paired runs.
- Preserve standard MakeMaker `MY::test` prerequisites so generated test data is built before CPAN tests run (#2050).
- Reduce per-eval allocation further on the `eval STRING` interpreter path (Rounds 33–36): store the two most-frequent integer AST annotations (`bytecodeLexicalRegister`, `statementStartIndex`) as direct `int` fields on `AbstractNode` instead of HashMap entries, skipping HashMap creation and resize for every `my`-declaration and statement node; replace `List<Integer> bytecode` in `BytecodeCompiler` with a raw `int[] bytecodeArr + int bytecodeSize` buffer, eliminating Integer autoboxing for every emitted opcode (482 of 610 opcodes have value ≥ 128, all bypassing the JVM Integer cache); inject a cached `physicalLineNumbers` array into each warm-eval `ErrorMessageUtil` instance (reference-equality check on the eval string object) to skip recomputing the token→line-number array per iteration; and add `LexerToken.ofKeyword(String, int, int)` — a static switch+char-comparison method covering ~35 common Perl keywords — so `consumeIdentifier` returns a pre-allocated token without calling `String.substring()` or `new LexerToken(...)` for cache hits. Net result: ~35% additional throughput gain on top of Rounds 29–32 (86 977 → ~117 000 eval/s; Perl/POJ ratio improves from 4.39× to 4.13×).
- Eliminate `String.substring()` allocations on the lexer hot path and cut bytecode-compiler overhead (eval STRING Rounds 29–32): add `LexerToken.ofOperatorChar(char)` and `ofPureSpaces(int)` factories so `consumeOperator` and `consumeWhitespace` skip `substring()` for the common single-char operator and pure-space cases (combined 6.64% of all allocation samples in a 500k-eval profile); replace the 15-condition OR chain in `BytecodeCompiler.emit(short)` / `emitWithToken` with a static boolean array lookup, short-circuiting once `usesLocalization` is set; and cache the `shouldDecodeEvalbytesUtf8Source()` scan result in `evalStringWithInterpreter` to avoid a second O(n) `indexOf("use utf8")` pass. Net result: ~30% eval/s throughput gain (66 619 → 86 977 evals/s on a 500k-iteration benchmark; Perl/POJ ratio improves from 4.70× to 4.39×).

- Preserve fatal taint-mode eval errors on the JVM, keep loaded-module pragmas out of the caller's lexical scope, and resolve shared Safe subs under strict subs (#1981, #2011, #2033).

- Continue the `eval STRING` hot-path micro-optimisation series (Rounds 26–28): replace `.equals()` with identity (`==`) comparisons for compile-time-literal annotation keys in `AbstractNode`; add a fast path in `compileAssignmentOperator` that handles the dominant `my $scalar = expr` form with five structural checks and direct opcode emission, bypassing the full `LValueVisitor.getContext` traversal and general dispatch; cache the `ThreadLocal` state reference once per `ByteCodeSourceMapper.saveSourceLocation` call instead of four separate lookups (one per AST node compiled); and intern single-char `OPERATOR_CACHE` text strings so the comment-detection and POD-detection branches in `Whitespace.skipWhitespace` can use identity comparison on every token.

- Reduce per-eval allocation and compilation overhead in the `eval STRING` hot path: make five `Parser` collection fields lazy (allocated only when first written, saving ~5 `ArrayDeque`/`HashMap` objects for simple evals); extract an inline `Set.of(9-element)` in `ParsePrimary` to a `private static final` constant; encode the `useInteger` annotation as two bit-flags in `AbstractNode.internalAnnotationFlags`, eliminating a per-AST-node `HashMap` entry and its `get` lookup for every arithmetic/bitwise operator; make `ErrorMessageUtil.literalQuoteRanges`, `JavaClassInfo.gotoLabelStack`, and `JavaClassInfo.finallyLabelScopes` lazy; and guard the five reference-alias matchers in `CompileAssignment.compileAssignmentOperator` behind a pre-check so the common `my $x = value` path skips all five calls. Net result: ~4.8% throughput gain on a 1 M-iteration `eval STRING` benchmark (62 492 → ~65 500 evals/s).

- Add `B::GV::FILE` and `LINE` source location introspection (#1284).
- Evaluate bound regex targets before pattern interpolation, recognize imported AUTOLOAD-backed placeholders, and preserve anonymous caller names and arguments through eval and method frames (#1377, #1548).
- Bundle the `indirect` pragma and restore `Sys::Syslog` `openlog`, POSIX `:float_h`, and `Want::howmany` compatibility (#2016, #2022, #2020, #2014).
- Bound RSA key generation to 1024–8192 bits, preserving explicitly requested 1024-bit legacy compatibility while documenting its security limitation (#2031).
- Forward redirected Perl stdin to child processes, load `IO::Handle` without ambiguous `close` warnings, and accept trailing semicolons in Perl shebangs (#2023, #2024, #2018).
- Prevent active overload-handler redispatch, expose subroutine arguments through English `@ARG`, keep deleted namespaces absent after scalar reads, and compare false Neo4j boolean properties consistently with JSON booleans (#2007, #2006, #1980, #2017).
- Apply declared XML encodings to byte and UTF-8 flagged scalar input in `XML::LibXML` string parsing (#1989).
- Preserve qualified indirect constructors under `strict subs`, `__DATA__` hash keys, inline terminal source markers, `our` self-references under `strict vars`, and bare unary `fc` after conditional feature imports (#2027, #2010, #2008, #1979).
- Retain eval-block direct-call targets with their parent CV across repeated execution (#1649).
- Preserve temporary-root identity across implicit return preparation so scope cleanup pops the root it pushed (#1649).
- Follow strong references held by temporary list returns during root reachability checks (#1649).
- Preserve control-flow return payloads and pending suspended-frame owners during END-boundary root checks; trim temporary roots skipped by exceptional call and eval unwinds (#1649).
- Root current package CODE slots by stash identity, including anonymous and eval-defined closures, and ignore detached glob slots after their aliases move (#1649).
- Track IO handle replacement and executable regex callback owners through their current runtime slots (#1649).
- Clear weak observers from rescued object graphs at the END boundary while preserving independently rooted objects and strong Perl edges (#1649).
- Short-circuit temporary-root reachability checks when direct strong edges prove the referent is reachable (#1649).
- Skip rescued-graph END traversal when the runtime has no registered weak observers (#1649).
- Load `Exporter::Heavy` before compile-time imports so `export_to_level` targets the importing package (#1649).
- Preserve aggregate element ownership when a foreach lexical aliases a stored scalar during scope cleanup (#1649).
- Resolve `SvREFCNT` live-scalar adjustments from current owner slots instead of scanning the lexical registry (#1649).
- Preserve hash-held anonymous IO owners when interpreter scope cleanup returns that hash (#1649).
- Ignore stale untracked scalar slots in exited argument containers when deciding whether a weak CODE ref remains live (#1649).
- Normalize out-of-range calendar fields in `Time::Piece->strptime`, matching Perl date overflow behavior (#2001).
- Reduce GC pressure in inner `eval STRING` compilation: replace `FastStack<T>`'s default lazy ArrayList initialisation (first-push allocates `Object[10]`) with an explicit `super(2)` constructor, cutting per-stack array allocation 5× for the 16 `FastStack` fields in each snapshot `ScopedSymbolTable`; replace the O(N log N) `getAllVisibleVariables()` `TreeMap`+`HashSet` build inside `getVisibleVariableRegistry()` and `getVisibleOurRegistry()` with direct O(N) iteration of `symbolTableStack` using `putIfAbsent` for shadowing, caching results until the next `clearVisibleVariablesCache()` invalidation — eliminating `TreeMap.put`, `TreeMap.successor`, and `HashSet.add` allocations from the JFR execution-sample profile for inner eval compilation.
- Release localized CODE-slot owners when restoring a glob, allowing closure captures and their Perl referents to finalize at scope exit (#1649).
- Keep a scalar referent alive through an outer lexical refalias after the source lexical exits, then release it with the final alias (#1649).
- Increment and release scalar-cell refalias counts correctly across JVM and interpreter scope exits, including eval exceptions (#1649).
- Keep hash owner lookup constant-time during large hash hydration by indexing stored scalar-cell identities (#1649).
- Index semantic Perl owner-slot membership and skip referent-owner scans for primitive scalar stores (#1649).
- Route primitive and string scalar setters through owner-slot transitions when replacing tracked values (#1649).
- Release replaced nested hash and array objects from shared aggregate slots at assignment time, without retaining an unowned fetched view (#1649).
- Reacquire anonymous IO holder identities for cloned Perl scalars in child thread runtimes (#1649).
- Acquire anonymous IO holder identities for existing scalar and aggregate aliases whenever IO is installed into an existing glob (#1649).
- Release temporary anonymous IO holder leases with list-assignment scalar owners while preserving handles carried in assignment results (#1649).
- Finalize cleared aggregates from current owner identities; root reachability no longer preserves an ownerless referent (#1649).
- Release `Storable::dclone` results when their last Perl owner is dropped, without leaving an extra counted return helper (#1649).
- Release compiler, module, and postfix reference-transfer temporaries through their exact counted slot transition, including subroutine return slots, list assignment, hash slices, refalias setup, and Storable hooks (#1649).
- Hold an array or hash container through the lifetime of an aliased element argument, including after `shift @_` (#1649).
- Keep a replacement reference's RHS temporary alive through reentrant cleanup of the overwritten scalar slot (#1649).
- Preserve tied hash and array magic through aliased element arguments, including `untie` during the callee, and release the handler at frame exit (#1649).
- Acquire replacement ownership before publishing array and hash slots, then release displaced values against the updated storage state (#1649).
- Snapshot glob arguments retained by file-test and stat caches, and retain the anonymous IO lease assigned by `sysopen` (#1649).
- Copy weakened CODE references into independent strong stash scalars so glob slots acquire and release their own `CODE_SLOT` owner (#1649).
- Use owner-slot transitions for named CODE vivification and typeglob aliases instead of direct replacement or parallel stash counts (#1649).

- Replace the O(N) `getAllVisibleVariables()` scan in `recycleTemporaryRegisters()` (called after every compiled statement) with an O(1) read of `ScopedSymbolTable.getTopScopeNextIndex()`: the innermost scope's `index` field is already the exact high-water mark for all allocated variable registers (maintained by `enterScope`/`exitScope` propagation and `addVariable`/`addVariableWithIndex`), so no full symbol-table traversal is needed. Removes `getHighestVariableRegister` from the JFR execution-sample profile entirely and reduces `recycleTemporaryRegisters` samples from ~138 to ~5, yielding ~11–13% wall-clock speedup on a 2 M-iteration `eval STRING` benchmark (10.67 s vs 12.07 s).

- Guard `BHooksEndOfScope.beginCompileScope()`/`endCompileScope()` with an `enabled` flag set only when `B::Hooks::EndOfScope` is initialised, eliminating 3× `PerlRuntime.current()` ThreadLocal lookups and 2 object allocations per parsed block in the common case; defer `SymbolTable` variable-index HashMap copies with copy-on-write (shared reference until first `addVariable` mutation, which never occurs for the base scope during `eval STRING` compilation); and lazily allocate `blockLabels` in `parseBlockBody` — defaulting `BlockNode.labels` to `Collections.emptyList()` — eliminating 2 `ArrayList` allocations per block. Together these remove `BHooksEndOfScope` from the JFR execution-sample profile and reduce `PerlRuntime.current()` samples from ~11 to ~5 per 2 M-iteration profile.
- Keep large greedy literal regex repeats on a compact backtracking stack and use amortized growth for repeated literal `.=` appends (#1174, #1298).

- Preserve right-hand object values during overloaded `+=` and `*=` by dispatching assignment overloads only on the writable left operand.

- Share empty warning-bit and parser-keyword-plugin sentinels across `ScopedSymbolTable` scopes instead of allocating fresh `BitSet` and `LinkedHashMap` instances for every scope entry: `enterScope()`, the constructor, and `snapShot()` now push a static `EMPTY_BITSET`/`EMPTY_PLUGINS` reference when the scope inherits all-default warning state, with copy-on-write in all mutation paths (`enableWarningCategory`, `disableWarningCategory`, `enableFatalWarningCategory`, `enableExperimentalFeatureWarning`, `registerParserKeywordPlugin`). Eliminates ~30 M `BitSet` and ~10 M `LinkedHashMap` allocations per 5 M eval-string iterations, removing both allocation types from the JFR execution-sample profile and halving `ScopedSymbolTable.<init>` sample count.

- Eliminate unbounded `WarningBitsRegistry` growth for interpreter-compiled evals: warning bits are now embedded directly in the `caller()` frame token rather than registered in a global `ConcurrentHashMap`, removing a memory leak and a ~22% `ConcurrentHashMap.transfer` hot spot on repeated `eval STRING`.

- Free `ByteCodeSourceMapper` source-location data after each `eval STRING` execution to prevent unbounded old-generation heap growth; reorder captured-variable guards in assignment-optimisation fast paths to skip `NameNormalizer` work early. Together these reduce eval-STRING CPU time by ~3.7% on a 1M-iteration benchmark.

- Gate per-node AST analysis passes in `BytecodeCompiler` on parse-time flags to avoid unnecessary object allocation and traversal for simple eval strings: a new `parsedLocal` flag (set at `local`, `delete local`, `lock`, and runtime warning-scope pragmas) is propagated to the AST root as `hasLocalOrDefer` alongside the existing `hasEvalOrRegex`, allowing `FindDeclarationVisitor.containsLocalOrDefer` and `RegexUsageDetector.containsRegexOperation` traversals in `visit(BlockNode)`, `visit(For1Node)`, `visit(For3Node)`, `visit(IfNode)`, and list compilation to be skipped entirely when neither construct appears in the eval string.

- Reject Java-backed regular files as terminals in `IO::Tty::ttyname`, preserve unsigned 64-bit scalar signs in Storable round-trips, and fix Perl 5.45 regex lookbehind, capture, exact-opcode, and start-class diagnostics (#1988).

- Refresh the imported Perl-core and dual-life modules from the current Perl blead snapshot.

- Preserve wide-string UTF-8 metadata through runtime read-only marking and string interpolation (#1970).

- Make an explicit `-n` run sample new and previously tested CPAN targets while maintaining a rolling window of target and dependency results.

- Preserve scalar `sort` results when the calling context is determined at subroutine return time (#1991).

- Preserve callable CODE slots and captured values when copying stash globs returned by `each`.

- Autovivify undefined hash references assigned through a hash dereference (#1958).

- Dispatch bodyless `can` stubs through their class `AUTOLOAD` when present, preserving generated class introspection (#1959).

- Preserve MakeMaker test rules when `MY::test` calls `SUPER::test` in scalar context.

- Recognize boolean values as dual-valued in `Scalar::Util::isdual` (#1954).

- Bundle Java-backed `Scalar::Util::Numeric` classifiers and raw `looks_like_number` flags (#1962, #1327).

- Recognize a bareword filehandle when `print`'s implicit `$_` list ends at a block close (#1948).

- Accept YAML-style mapping syntax in `YAML::Syck::LoadJSON`, matching Syck's JSON loader behavior (#1942).
- Acquire replacement ownership before publishing array and hash slots, then release displaced values against the updated storage state (#1649).
- Release temporary JVM reference-alias RHS owners after scalar-context assignments so the final aliased cell can clean up (#1649).
- Track first-bless mortal references with deferred owner identities while preserving weak-source behavior (#1649).
- Defer weakly tracked `undef` cleanup to current argument-alias identities, preserving the tracking sentinel (#1649).
- Release aggregate closure captures without decrementing another owner's counted edge (#1649).
- Disable corrective sweeps by default while migrating to explicit reference ownership; retain temporary scalar call and mortal return values through their caller boundaries, and balance argument, scalar-cell, closure, aggregate, package scalar/array/hash roots, tied-handler, shared-view, named CODE, persistent state, and destructor lifetimes (#1649).
- Keep queued END callbacks live through their current queue owner and active-code handoff, without a synthetic positive count (#1649).
- Publish pending return-owner identities before detaching counted scalar slots, preserving imported END callbacks through queue publication (#1649).
- Validate counted scalar-cell owners through current array and hash storage during deferred cleanup, avoiding root snapshots for migrated edges (#1649).
- Track persistent CV scalar, array, hash, and refalias state bindings with `CODE_STATE` owner identities, including replacement and cloning; remove deferred live/global CODE capture recovery traversal (#1649).
- Use live scalar-owner slots to preserve nested untracked aggregates on first weaken, avoid package-root walks, and clear weak observers at final release (#1649).
- Release detached typeglob snapshot owners after namespace rebinding so stale stash values finalize with their last Perl owner (#1649).
- Release tail-call arguments from explicit owner slots without a root-graph fallback (#1649).
- Record uncounted value ownership for tracked referents held in package scalar cells (#1649).
- Give borrowed scalar cells in live lexical aggregates owner identities for their strong values (#1649).
- Preserve non-CODE weak referents directly from surviving uncounted owner slots when a scalar releases its last counted slot (#1649).
- Release displaced localized CODE captures from active-frame and owner-slot identities, without scalar-registry or root-graph scans (#1649).
- Defer zero-count cleanup for aggregates with surviving owner slots across scalar, deferred, and tail-call releases (#1649).
- Preserve live uncounted scalar owner slots through referent promotion, and prune temporary-container slots at final release (#1649).
- Avoid duplicate scalar reachability queries when a registered container proves a live CODE owner (#1649).
- Use direct non-counted Perl owner slots to defer tail-call cleanup without a root walk; ignore temporary runtime roots (#1649).
- Repair transient unblessed referent undercounts from verified array/hash element slots during overwrite and deferred cleanup, avoiding root walks (#1649).
- Resolve scalar-overwrite liveness from current owner-slot identities, removing external-root/live-CODE queries, unverified raw-count restoration, and nested-call depth deferrals (#1649).
- Use active-code and current storage owner identities during deferred CODE cleanup, removing the nested-call depth positive-count pin (#1649).
- Repair unblessed referent undercounts from captured scalar-cell owners only while a live closure owns the cell, in overwrite and deferred cleanup (#1649).
- Release captures from a final scalar CODE owner using explicit owner identities instead of a root walk (#1649).
- Release aggregate closure captures at scope exit from CODE owner identities, ignoring stale compatibility counts (#1649).
- Pair compiled regex callback owner slots with only their acquired CODE count, and release captures after the final callback owner leaves (#1649).
- Repair unblessed referent undercounts from verified scalar and aggregate owner slots in immediate and deferred cleanup, without root snapshots (#1649).
- Remove live-scalar-registry reachability from first-weaken, tail-call, and async-Future owner decisions.
- Release weakly tracked referents from their final uncounted owner slot without a root walk.
- Detect global `DESTROY` resurrection from current owner-slot identities instead of walking Perl roots, while excluding temporary call owners (#1649).
- Detect non-global `DESTROY` resurrection from validated owner slots, avoiding repeated root walks and stale detached-cell retention (#1649, #1860).
- Give mutable scalar-reference contents stable owner-slot identities, share the contents count across aliases, and carry slot identity through localization and deferred release (#1649).
- Preserve localized package array and hash element owners across async suspension, resume, and cancellation with explicit suspended-frame identities (#1649).
- Clear nested weak observers after explicit undef from validated Perl owner identities, without treating rescued or temporary roots as owners (#1649).
- Keep async lexical values owned while interpreter frames are suspended, then finalize cleared aggregate weak observers from current slots without stale-count root walks (#1649, #1860).
- Give each awaited Future a `SUSPENDED_FRAME` owner identity and remove its separate reachability-root registry (#1649).
- Repair deferred undercounts for values nested in tied handlers from their explicit hash slots, removing the tied-root reachability snapshot from deferred cleanup (#1649).
- Resolve package aggregate liveness from active package-root owner slots instead of scanning package tables (#1649).
- Transfer scalar-cell owner identity into a single-value array replacement so deferred cleanup validates the current element slot without a root walk (#1649).
- Release displaced hash element owners when cloned values replace an existing slot (#1649).
- Release deleted middle-array element owners after transferring the result to the caller (#1649).
- Release displaced array-element owners when multi-LHS list assignment replaces an array tail (#1649).
- Carry exact array-element owner identities through pop, shift, delete, and localized unwind while preserving borrowed `@_` aliases, so removed references release despite stale array ownership summaries (#1649).
- Track visible named package IO globs with per-stash owner identities, excluding anonymous `Symbol::gensym` handles from package ownership (#1649).
- Track the Perl object retained by each `PerlIO::via` layer through `POPPED`, pairing its owner identity with the selective count when applicable (#1649).
- Track the current tied-hash iterator key by owner identity, pair its direct count when tracked, and release it on `NEXTKEY`, exhaustion, and iterator resets (#1649).
- Preserve moved scalar, array, hash, and CODE slots while deleting a whole namespace, and release them with the detached namespace glob (#1649).
- Honor void context when deleting stash entries, releasing detached glob and namespace owners immediately (#1649).
- Transfer package scalar, array, and hash owner identities while materializing stash aliases (#1649).
- Track saved namespace moves with stash owner slots and release them when consumed or when the stale stash dies (#1649).
- Acquire active lexical owner identities when aggregate registration follows the initial pad bind, and clear weak aggregate observers on normal scope exit (#1649).
- Release scalar-cell pad owners after lexical cleanup, clearing weak observers at the correct scope exit (#1649).
- Exclude weak glob aliases from strong-owner backfill; release their anonymous IO holder on weaken and restore it on unweaken (#1649).
- Release displaced hash-element owners when multi-LHS list assignment replaces a hash tail, through the normal tied and package-root-aware store path (#1649).
- Release materialized list-assignment owners and restore lexical cleanup when tied hash assignment throws from `STORE` (#1649).
- Acquire replacement counted owner slots before releasing prior referents, preserving slot identity across overwrite and deferred release (#1649).
- Recognize weak-slot resurrection from durable storage identities and rebuild the post-`DESTROY` count, so final release redispatches `DESTROY` and clears weak observers (#1649).
- Queue zero-count void-context result cleanup as explicit lifecycle work instead of raising a synthetic positive reference count (#1649).
- Track cloned thread snapshot roots with temporary owner identities and retire them at entry cleanup or runtime teardown, removing the cloned-root reachability fallback from first weaken (#1649).
- Preserve captured weak referents through semantic closure-pad owner identities; release scalar cells after the last capture and retry weak cleanup after pending owner release (#1649).
- Defer legacy semantic closure-pad cleanup to its owner-slot release, removing the final capture-path positive-count pin (#1649).
- Bind signature parameter cells that skip lexical alias resolution into active pads so slurpy aggregates release weak observers at frame exit (#1649).




- Bundle `Devel::Size` with JVM-based `size` and `total_size` estimates.

- Preserve scalar slot assignments through localized whole-glob aliases (#1939).

- Accept `experimental::for_list` as Perl 5.44's no-op warning category, align bundled warning masks including `experimental::builtin`, and expose B start-op package identity for Sub::Import compatibility (#1208, #1219, #1206).

- Preserve the input line number when a borrowed anonymous filehandle alias leaves a JVM subroutine scope (#1933).

- Preserve filehandle line-counter assignments made through localized `$.` scopes (#1965).

- Allow assignment to `$>` to update the process effective user ID through the platform POSIX layer (#1972).

- Resolve glob-backed filehandles in `POSIX::isatty` without assuming the glob value is a `RuntimeIO` (#1932).

- Add an initial CryptX Java XS bridge for binary/base64url helpers, functional digests, and HMAC using the existing JCA and Bouncy Castle providers (#1220).

- Preserve named typeglob stringification when copying package stash entries (#1927).

- Reduce eval STRING overhead with lazy goto collections, parser-set AST flags that skip unneeded BytecodeCompiler analysis passes, ScopedSymbolTable snapshot caching, per-thread eval caches without synchronization, cached compiler symbol tables and captured-variable metadata for repeated eval sites, lexer token flyweights, raw-source deparse reuse, in-place captured-variable setup, cached constructor/class-field metadata, a re-entrant fast-path in `PerlRuntime.bind()`, a lexer `sawBeginOrSub` flag that skips the O(visible_vars) outer-lexical alias loop on the common path, a fast-path in `#line` directive scanning that skips the O(n_tokens) loop when the source contains no directive, reduced `String.equals` dispatch overhead in binary operator compilation, an early fast-path for `$var = $var + N` assignments in bytecode compilation, a pure-space whitespace-token flyweight cache in the lexer, a flyweight cache for NUMBER tokens of small integers (0-99) that avoids both `substring()` and object allocation in the hot lexer path, a static `MISSING` sentinel in `SymbolTable.getVariableIndex` that eliminates a per-miss heap allocation, and a blank-constructor fast-path in `ScopedSymbolTable.snapShot` that reduces per-eval object allocations by eliminating redundant default pushes and immediate pop/push replacements (#1911, #1961).

- Preserve arbitrary bytes in SQLite text columns across DBI fetches (#1923).

- Run MakeMaker `MY::post_initialize` hooks so generated files join `pm_to_blib`, and parse Perl's `$]` version variable.

- Preserve hash-reference constant calls after typeglob undefinition, dereference glob-backed hash values during Morpheus configuration traversal, parse Error.pm's dynamic `catch $class with { ... }` form on both backends, and retain integer scalar identity through `int()` for decimal stringification; preserve regex referent types through blessed scalar references and cover Morpheus relational overload dispatch and caller filename normalization (#1342, #1376, #1427, #1428).
- Clear EOF state across file-handle wrappers when `IO::Handle::clearerr` is called, allowing reads to resume after a file grows (#1922).
- Preserve exact integer results for wide `unpack` checksums instead of zeroing sums rounded by double conversion.
- Implement `Time::HiRes::stat` with high-resolution file timestamps (#1912).

- Export `fieldhash` from `Hash::Util` for compatibility with core Perl.
- Normalize tied-hash `exists` results to Perl's boolean values.

- Preserve lvalue returns through `goto &sub` without validating the empty control-flow marker (#1915).
- Preserve reference lifetime when overloaded `++` and `--` fall back to arithmetic (#1901).
- Parse forward-declared qualified classes as indirect constructors inside `new` methods (#1899).

- Preserve literal control bytes at the edges of `qw` lists and keep original named CV references when `MODIFY_CODE_ATTRIBUTES` installs wrappers (#1481, #1448).

- Match Perl `Encode` aliases for ANSI X3.4-1968, HZ-GB-2312, and ISO-8859-8-I, and include the BOM when encoding generic UTF-32 (#1897).

- Separate organizational and project issue queues, record temporary agent claims and dependencies, and keep agent checkpoints concise (#1895).

- Preserve scalar context for short-circuit expressions passed to scalar prototypes (#1891).
- Include operating-system CA bundles and the Windows root store in verified `HTTP::Tiny` HTTPS connections while retaining JVM trust roots.
- Keep nested Rose::HTML::Objects form results alive with counted argument owners so weak parent links and qualified field names survive argument evaluation (#1851).
- Preserve caller argument identity in @DB::args so borrowed debugger slots share source-cell cleanup instead of creating detached untracked references (#1649).
- Keep weakly tracked referents alive while an explicit Perl owner slot remains; undef now retires only the released cell's identity (#1649).
- Track package-root weak compatibility pins by owner-slot identity and retire each pin with the final scalar owner (#1649).
- Finalize cleared aggregate weak references from live owner identities even when a legacy count remains; retain reachability checks only for unmigrated owner cases (#1649).
- Keep queued owner releases visible to cleared-aggregate cleanup until their deferred count transition completes (#1649).
- Keep backslash-addressed optree constants alive through saved CODE references, transfer interpreter optree owner trees to published CVs, and release each constant edge with its CV owner (#1649).
- Acquire interpreter return owners before lexical cleanup so returned closures retain captured aggregates (#1649).
- Unwind lexical owners on returns through try/finally wrappers while preserving returned reference and lvalue behavior (#1649).
- Keep recursive output cleanup on explicit owner slots as lexical result graphs grow, avoiding repeated live-root snapshots (#1860).
- Preserve multiline regex searches when positive lookaheads constrain a lazy any-character prefix, restoring Text::YAWikiFormater formatting (#1596).
- Compile executable format argument expressions at write time on both backends, scope line-local lexicals correctly, preserve literal-only pictures, and refresh deferred lexical bindings (#1234).
- Diagnose malformed and out-of-class Object::Pad `BUILD` declarations during parsing (#1808).
- Add a lexical parser keyword provider and a Function::Parameters subset with named, anonymous, and runtime-installed `fun`/`method`, `install_sub` callbacks and method modifiers, configured aliases and multiple invocants, attributes, strict/lax arity modes, eager signature introspection including named type metadata, named argument binding after positional parameters, required-name and odd-pair validation, Unicode unknown-name diagnostics, native slurpy signature compatibility, clear invocant and slurpy diagnostics, ambiguous-core warnings, optional type checks and coercions, quoted type names, delegated imports, Type::Tiny parameter checks, post-signature attributes, correct method `@_` forwarding, and method cache updates through whole-glob aliases (#1292, #1361).
- Warn for undefined right operands of `.=` while keeping an undefined left operand quiet (#1382).
- Fix bundled IO, nested launcher, locale, and core user/group database module compatibility.
- Snapshot mutable array entries while marking package roots and during reachability walks so concurrent thread teardown cannot fail with `ConcurrentModificationException`.

- Enforce restricted-hash key access and implement `Hash::Util` key, value, and hash locking (#1502, #1172).
- Report the caller's scalar context correctly when inspecting frames in overloaded exceptions (#1859).
- Avoid heap exhaustion when compiling very large generated subroutines, and preserve heredoc statement boundaries with `\&name` fallbacks (#1252).
- Cover nested require caller packages and imported `CLASS` constants, and match defer ordering and caller frames around loop `continue` blocks (#1601, #1405, #1383).
- Preserve state variables across file-reading loops and expose the JSON boolean sentinels from the bundled `JSON` dispatcher (#1475, #1392).
- Apply source filters installed through `Test::More::use_ok` to the caller's remaining source and preserve `print FILEHANDLE (LIST) x N` output (#1375, #1441).
- Cover `Test::Needs` prerequisite scanning of quoted module names and Perl version literals (#1396).
- Preserve reference-valued FETCH results from tied-hash `values()` and retain scalar-reference envelopes in Storable round trips (#1554, #1468).
- Release temporary files once an exited closure capture retaining a Catalyst request context no longer has a live Perl root.
- Ignore commented-out code when checking lexical constant closures for later mutations, preserving BEGIN-time generated constants (#1785).
- Pack the method-dispatch inline-cache guard key into one primitive value while preserving class and method invalidation checks.
- Keep watcher maps and live `substr`-lvalue observers in lazy scalar extension state, reducing the common `RuntimeScalar` footprint.
- Avoid a backing-array allocation for common zero- and one-argument JVM method calls while preserving mutable `@_` semantics.
- Avoid retaining transient arrays and hashes through shared immutable scalar literals while preserving reference ownership tracking.
- Run standard Perl's `cpan -t Module` for CPAN oracle checks and keep download failures inconclusive instead of reporting missing local modules as Perl failures.
- Keep lexical-registration membership checks constant-time, avoiding quadratic CPAN index parsing as cleanup stacks grow.
- Preserve numeric types of cached read-only scalars in ranges, rejecting unsigned endpoints outside the supported integer range.
- Improve JVM execution performance for the bit-packed Life example, ordinary scalar assignments, and common blessing lookups.
- Add method-call, captured-closure, and bit-packed Life anchors to the reproducible Perl throughput runner, with balanced randomized ordering and exact-JAR candidate comparisons; exclude measurements whose requested process priority was not applied (#1863).
- Reduce repeated guard setup and constructor work in eligible plain-hash integer methods (#1863).
- Cache capture cells for guarded integer-addition closures, invalidating on capture-map rebinding while preserving the ordinary call fallback (#1863).
- Reuse private one-scalar wrappers when materializing scalar returns, reducing result-list allocations across JVM calls.
- Cache out-of-range boxed integer literals per generated code object, avoiding repeated allocation during loop evaluation while preserving read-only literal behavior.
- Improve JVM method-call throughput with guarded argument unpacking,
  identity-checked empty inheritance checks, direct small literal-argument
  frames, cached
  negative overload metadata, guard-verified literal hash reads, and stable
  integer hash-field cells in eligible arithmetic methods; skip regex
  snapshots and return-time context scans for proven call-free arithmetic
  methods; avoid inactive taint mode lookups for untainted plain integer
  compound-assignment operands; cache generated warning metadata and reuse
  integer payloads for repeatedly updated scalar cells; reuse captured runtime
  state for generated call-frame bookkeeping, scalar-result recycling, and
  dynamic-local level reads and teardown; skip redundant runtime-binding checks
  on same-runtime cached method hits; skip generic scalar magic checks
  when updating the internal caller-package tracker; keep one reusable active
  lexical frame instead of a per-runtime deque; cache the live warning-scope
  scalar per runtime and invalidate it when global scalar bindings change.
- Cache stable integer array-field cells in eligible blessed-array arithmetic
  methods, matching the hash-backed method specialization (#1854).
- Preserve inherited method dispatch in child threads.
- Prefer exact root-module package declarations over earlier helper packages, and warn for undefined hash keys used by `exists` and `delete` (#1820, #1645).
- Add a reproducible, warmup-aware Perl versus PerlOnJava performance runner (#1196).
- Cover FormState session restoration across requests and HTTP response conversion from callback and streaming PSGI responses; refresh HTTP::Message and LWP compatibility status (#1650, #1651, #1652).
- Preserve the awaited Future value when its source scalar or aggregate slot changes during suspension, covering PAGI::Server request-body receives (#1818).
- Preserve escaped byte strings in interpreter closures and `bytes::substr`, honor requested CRLF output in `MIME::QuotedPrint`, and cover URI Basic Auth byte-string userinfo (#1275, #1313, #1341).
- Preserve `exit()` raised while compiling dynamic `eval` strings, including `Test::More`'s `skip_all` behavior; preserve lexical hints in prototype callback blocks so Test2 suppresses configured load diagnostics; and skip only Pod::HtmlEasy's two `IPC::Run` stdio assertions that require unsupported `fork()` (#1471, #1589, #1735).
- Recognize `IO` as a parent of unblessed filehandle IO references, support `PerlIO :pop` on built-in layers, and cover negotiated TLS version metadata on a local TLS connection (#1782, #1607, #1435).
- Preserve whole-glob aliases across nested localization, support dynamic glob-reference localization, and accept Perl's `@$` glob dereference under strict vars (#1630, #1305, #1302).
- Preserve `#` inside shebang `-F` patterns and retain the expected process status when `die` follows a prior child status.
- Recognize multiline escaped string keys when disambiguating eval hash references from blocks.
- Allow additional quiet time for `local::lib`, `Syntax::Kamelon`, and `DateTime::Event::Holiday::US` CPAN tests that exceed the default timeout during nested JVM launches, syntax highlighting, and recurrence-set construction (#1787, #1370, #1541).
- Honor Perl's `-T` behavior by excluding `PERL5LIB` from `@INC` while preserving explicit `-I` paths (#1787).
- Recover malformed HTML through Jsoup in `XML::LibXML`, decode HTML attribute entities by default, report `HTML::Parser` source positions, and allow nested `AUTOLOAD` tail calls from sort comparators (#1416, #1457, #1634).
- Preserve anonymous and eval caller metadata, including numeric `0` for eval-frame `hasargs`; retain source-relative require paths and deparse folded closure expressions; report the final initializer line for multiline imported DSL declarations (#1548, #1620).
- Preserve package-qualified anonymous caller names used by generated accessors (#1276).
- Reuse live lexical reachability snapshots across cleanup drains while roots remain unchanged, reducing repeated graph walks in large CPAN workloads (#1797).
- Implement `XML::LibXML::Dtd->parse_string` with a wrapped DTD node that serializes using XML::LibXML's node type and DTD syntax (#1348).
- Expand `HTML::Parser`'s `@attr` callback argspec, honor `empty_element_tags`, expose comment bodies through `tagname`, and suppress configured ignored elements for consumers such as HTML::Lint (#1416).
- Normalize HTML tag names during `XML::LibXML` HTML parsing and accept Windows `perl.exe` shebangs in the current runtime (#1634).
- Preserve late-bound fully qualified subroutine calls written with `->(...)` when the sub is loaded after its caller is compiled (#1634).
- Fix DBI `do()` overrides, DBD::Sponge initialization, and SQLite generated ID lookup.
- Track active pure-Perl DBI statements, prevent fallback dispatch recursion, handle legacy column bindings, and support Perl FTS4 tokenizers on SQLite (#1802, #1459, #1320).
- Tie pure-Perl DBI outer handles so non-JDBC driver `STORE` and bind hooks receive handle operations, reject DSNs without the `dbi:` prefix, and treat a missing hash slot dereferenced as an array in list context as empty (#1802, #1390, #1801).
- Parse escaped backslashes in transliteration lists once, inherit strict-vars
  settings in string eval, and ignore trailing shebang comments (#1783, #1454,
  #1524).
- Refresh bundled Perl 5 core modules and documentation, retaining PerlOnJava
  compatibility for CPAN enumeration and process pipe selection.
- Stage nested Module::Build modules and resolve compressed archive filenames
  against Perl's working directory so release plugins can consume the archive
  (#1432, #1514).
- Preserve Perl numeric scalar flags through mixed arithmetic, classify large
  finite floats as NVs, and retain zero padding during string autoincrement
  (#1643, #1352, #1354).
- Preserve persistent scalar cells when assigning to `state` variables in the
  interpreter, so Test::Mojo retains its application during server startup
  (#1644).
- Parse labeled blocks followed by postfix expressions in `grep` fallbacks, so
  `Test::More::skip` can leave its `SKIP` block during DBIx::Class module scans
  (#1646).
- Apply the generated subclass version fix to Exception-Class 1.46, and allow
  overloaded comparisons to tailcall through helper subs while keeping sort
  comparator tailcalls rejected (#1646).
- Skip Mojolicious 9.49's real-fork asset subtest when neither fork capability
  is available, while retaining the rest of its asset coverage (#1646).
- Route bundled `utf8` pragma imports through the native lexical hint handler,
  preserving UTF-8 source decoding when another pragma imports `utf8` on the
  interpreter (#1646).
- Buffer file reads while scanning large generated Perl sources in Module::Build,
  and support AF_UNIX datagram sockets through native Unix sockets (#1252, #1272).
- Keep closure-captured Unix socket handles alive across reads, supporting
  Log::Fast syslog clients that reconnect their AF_UNIX datagram socket (#1272).

- Preserve tied scalar lvalues returned by `AUTOLOAD` during increment and compound assignment, honor fatal recursion warnings on the interpreter, and accept legacy whitespace-padded module versions and numeric overloads used by Valiemon (#1207, #1222, #1419).
- Return Perl-compatible `undef` and errno on failed `truncate`, and cover append-mode scalar handles, bareword pipe methods, and scalar-reference output from filehandle input (#1415, #1314, #1216).
- Preserve all arguments when `warn` forwards an array in list context.
- Preserve Unicode text fetched from SQLite in Unicode string modes, normalize
  common `Encode` canonical charset names to Perl's spellings, and cover Unicode
  `tr///` deletion of U+00B4.
- Keep named CODE entries visible during stash traversal, invalidate method lookup after CODE-slot deletion, preserve whole-glob and saved IO alias identity across repeated localized replacements, and resolve forward CODE aliases after later definitions (#1700, #1610, #1630).
- Snapshot package stash glob slots before clearing them during stash-copy assignment, preserving methods for later dispatch; cover IO::File subclass `can` lookup and named-sub stash traversal (#1523, #1253, #1700).
- Match Perl's read-only default for `sysopen` creation without access flags,
  reject `truncate` on scalar-backed handles without changing the scalar, and
  cover UTF-8 byte offsets after seeks (#1431, #1520).

- Allow `%ARGV` under `strict vars`, matching system Perl (#1770).
- Parse indirect-object method calls with whitespace-separated arguments, compact arithmetic after `$$`, and recursive block-prototype calls from nested closures (#1429, #1329, #1763).
- Parse nested Language::BF callback-table dispatch and run Object::Pad `BUILD` blocks after field initialization (#1800, #1450).
- Resolve imported `length` subroutines ahead of the CORE builtin while keeping explicit `CORE::length` calls unchanged (#1239).
- Preserve live unblessed aggregates when weak-parent links are installed and during cleanup; reuse package-root and live-lexical snapshots across repeated cleanup and capture-owner checks; avoid full walks when targeted weak releases already have a positive root proof; skip dynamic stash views during scope cleanup; bound root snapshots by node and edge budgets, and treat capped root-walk results conservatively; propagate indirect `utf8` imports in interpreter mode for Mojolicious selector parity; preserve scalar `caller()` results when used as method invocants in interpreter mode; parse labeled blocks as blocks when they are followed by a call expression (#1642).
- Preserve fieldhash values and quoted/deferred subroutine metadata across Perl threads (#1413, #1420).
- Preserve blessed hash class tags through YAML::Any and localize dynamically named scalars without assignment on the interpreter (#1713).
- Keep regression coverage for JSONY null callback values (#1228).
- Preserve byte strings in Template Toolkit filters and UTF-8 values assembled from byte-mode regex captures; retain the newline after unterminated script tags (#1182, #1183, #1184).
- Support DBI class-level tracing, pure-Perl driver `data_sources`, and inherited pure-Perl driver connections (#1340, #1616, #1637).
- Parse postfix `unless` after eval heredocs, imported calls inside exception blocks, and `qq'...'` arguments to bareword functions (#1625, #1640, #1663).
- Preserve scalar context for `caller()` when used as a method invocant on the interpreter (#1744).

- Keep blessed lexical filehandle aliases alive through helper calls, then
  close their descriptors at Perl object destruction so scoped AnyEvent
  listeners release their ports and accept watchers can bind correctly.
- Close AnyEvent's listening socket when its server guard is dropped, allowing
  the same port to be rebound after the accept watcher leaves scope (#1757).

- Route compile-time `eval STRING` warnings through `$SIG{__WARN__}` (#1740).
- Keep Dancer2 upload tempfiles alive for the request lifetime and clean multipart parser tempdirs after parsing (#1741).
- Preserve the response object when immediately calling a coderef returned by a method, and retain UTF-8 source flags across imported pragmas (#1738, #1739).
- Include built test prerequisite libraries in CPAN distribution test `PERL5LIB`
  (#1736).
- Keep Cwd's Windows `chdir` path working without requiring the Win32 module.
- Add `HTTP::Cookies->clear()` and retain `Expires` and extension attributes
  such as `SameSite` when extracting cookies (#1742, #1743).
- Avoid false `illegalproto` warnings for valid escaped array prototypes such as `\@@` and `\@$` (#1615).
- Load the `Errno` Perl bootstrap when `use Errno` follows `%!` access, and
  preserve captured aggregate caches during targeted weak-reference sweeps so
  Pod::HtmlEasy can import errno constants and load its regex patterns (#1662).
- Preserve the caller's `DATA` handle when a compile-time required module ends with `__END__` (#1244).
- Bound captured subprocess output while continuing to drain child streams, and report output-reader errors (#1723).
- Match Perl's dividend-sign remainder for `%` under `use integer`.
- Flatten very deep parenthesized numeric lists during parsing to reduce stack
  and AST memory use, and preserve inherited `AUTOLOAD` dispatch for lexical
  forward stubs.
- Preserve `$!` when pathname `chmod` fails, report layered socket readiness
  from its underlying handle, and cover deletion of cookies with past
  `Expires` values (#1639, #1636, #1614).
- Preserve default prototype warnings when compile-time code locally sets `$^W` to false.
- Preserve captures from successful `do ... until` conditions, pass output and close through tied handles whose `TIEHANDLE` returns `undef`, and report uncaught `die` errors before END blocks (#1788, #1338).
- Report the canonical root-stash glob name and expose `\R` start-class and skip optimization metadata.
- Keep eval-created regex callback captures alive while their `qr//` values remain in scope.
- Avoid false experimental `@_` warnings for ordinary named calls inside signatured subroutines, and classify bare `@_` in a line sequence without failing compilation (#1422).
- Respect lexical `syntax::prototype` warning controls for prototype mismatch
  diagnostics while preserving default-enabled prototype warnings under
  `local $^W = 0`, including Math::Complex's intentional overrides (#1655).
- Support legacy Object::Pad `has` declarations and scalar `:accessor` fields
  with generated read/write methods (#1177).
- Keep `IO::Select` process pipe handles registered while polling, so gzip
  filters and similar child processes receive input and drain output without
  hanging (#1597).
- Match Perl's signed remainder and truncation toward zero for negative arithmetic under `use integer`, fixing `op/int.t` and DateTime subtraction across midnight by one nanosecond (#1720).
- Report the source package from `caller()` inside eval-closure `BEGIN` imports instead of the synthetic sandbox package (#1753).
- Keep `use strict` inside a module loaded during `BEGIN` or `use_ok` from leaking into the caller's compilation scope (#1684).
- Preserve a normal child exit status of 129 when reaping `IPC::Open3` processes, so `System::Command` reports it instead of treating it as SIGHUP (#1715).
- Parse indexed scalar expressions as sort-list items rather than scalar comparators, fixing Class::MethodMaker `hash.t` under `strict vars` (#1680).
- Suppress the `exiting` warning for a non-local `last SKIP` from `Test::More::skip()` and other callees that disable it lexically, and stop a labeled block that ends a sub from leaking an unmatched loop-control marker on the interpreter (#1482).
- Propagate non-local `last`, `next`, and `redo` through `map` and `grep` blocks on both execution backends (#1707).
- Return an empty list when a non-local `last LABEL` exits a labeled block at the end of a subroutine on the JVM (#1708).
- Parse `return` with imported subroutines followed by `map` expressions (#1584).
- Report file-scope and enclosing `our` variables from `PadWalker::peek_our`
  on both backends, including `our` assignments in subs (#1669).
- Report `ref()` of a reference to a read-only scalar as `SCALAR`, or `REF`
  when the scalar holds a reference.
- Preserve regex references when dereferencing a scalar that contains `qr//`, so
  object dumpers can traverse regex-bearing values.
- Release unreachable captured objects with `DESTROY` at scope boundaries, so
  request resources are cleaned up promptly.
- Report `ref($Pkg::{name})` as `""` for a constant sub or a forward declaration
  outside `main::`, matching blead; constant.pm proxies stay `SCALAR`.
- Report the call-site package in `caller()` for code compiled by eval STRING
  on the interpreter backend, so a callee in another package no longer changes
  the package reported for its caller.
- Parse `@{ NAME->... }` and similar braced dereferences of a constant or sub
  call as expressions instead of variable names.
- Keep a read-only package scalar shared when it is aliased by glob assignment,
  so `Scalar::Readonly` unlocks it through the alias.
- Ignore whitespace inside prototypes when checking them, and report
  prototype diagnostics under the lexical warning state of eval STRING code.
- Fix `Data::Util` loading by avoiding recursive shim evaluation during XS initialization (#1681).
- Stop reporting `mro::get_mro` as redefined when `mro` loads under `-w` (#1703).
- Preserve blessed IO classes during `can()` checks so socket-specific methods remain discoverable.
- Report native socketpair readiness from the descriptor instead of treating every event as ready.
- Apply IO::Handle blocking mode changes to native descriptors so nonblocking socket writes can return EAGAIN.
- Retain queued IO::Async call futures until dispatch completes, preserving queued worker results.
- Fix vstring numification: dotted-numeric literals (`49.46.48`, `v49.46.48`) now
  correctly numify via their character content ("1.0" → 1.0), fixing the
  `Scalar-List-Utils isvstring.t` `dotted num` assertion (#1683).
  Non-printable vstrings (e.g. `v5.6`) retain version-number numification
  (5.006) to preserve `require`-override compatibility.

- Autovivify undefined hash references when an element is read, including in
  `defined` checks.
- Support `sprintf` field widths up to 1,000,000 characters, including widths
  above the former 8192-character limit.
- Preserve bare carriage returns in quote-like strings and regex patterns read
  from Perl source files.
- Keep version-control conflict-marker diagnostics out of quoted strings and
  heredoc contents, including heredocs with punctuation in quoted labels.
- Parse bare phaser-name forward declarations such as `END;` after heredocs.
- Preserve diagnostics for malformed CSV rows, decode EUC-JP row-13 extension
  characters, accept open filehandles in `Tie::File`, and honor ZIP member
  `desiredCompressionMethod` and `desiredCompressionLevel` when writing
  archives.
- Add Java-backed `String::CRC32` support for byte strings, filehandles, and
  seeded incremental checksums.
- Deliver `SIGCHLD` for exited ProcessBuilder children, wake blocked event loops,
  and forward package-local filehandle input to `IPC::Open3` children.
- Match blead Perl's `re 'debug'` output for caseless negated ASCII singletons:
  no-fold-peer chars use `NEXACTb`, fold pairs use `NANYOFM`.
- Add Java-backed `Scalar::Readonly` support, fix caller-frame visibility for
  nested signature calls, and keep Test2 negation accessors visible to the
  interpreter.
- Preserve call-site package information in generated subroutine frames so Moo destructor croaks report the correct source location.
- Preserve generated-method call-site packages while Carp selects croak locations through eval wrappers.
- Pass the Image::ExifTool 13.55 test suite by preserving escaped
  transliteration ranges and numeric string flags, and allowing valid nested
  conditional `goto` targets.
- Compare owner-slot identities around DESTROY to distinguish new resurrection
  from preexisting global owners during global destruction.
- Retain positive closure-pad owner cycles per Perl runtime, record destruction
  separately from count sentinels, track deferred releases by owner-slot
  identity, guard bridge count overflow, and balance DESTROY callback ownership
  on exceptional exits.
- Register assignment-initialized lexical arrays and hashes as interpreter
  roots, and release aggregate-only closure captures when their frame exits.
- Register BEGIN-backed scalar and aggregate lexical pads as interpreter roots
  when they enter the main pad, preserving weak references at runtime sweeps.
- Count captured array and hash pads as closure owners and align named aggregate
  `B::SV::REFCNT` results with Perl.
- Keep captured aggregate ownership in native owner slots, compose slot counts
  with legacy owners for `B::SV::REFCNT`, and dispatch final scope cleanup when
  the last captured pad releases.
- Transfer aggregate capture owner slots when forward-declared subs adopt
  definitions, retain lazy capture ownership across forward-CV adoption, and
  release captures on `undef &sub`; keep Catalyst::Runtime's system and
  backtick tests active while skipping only its `fork()` assertions.
- Release closure captures when retired interpreter pad metadata is no longer a Perl owner.
- Keep END block captures alive through queued and active execution until END
  releases their lexical owners, including `die`-initiated shutdown, nested
  `exit`, and draining remaining END blocks after a callback fails. Match Perl
  5.45.4's exit status 22 for an uncaught END callback failure.
- Set the Windows CI unit gate budget to 75 minutes while preserving its
  per-test watchdogs.
- Document the 2026-10-03 imported core-suite milestone: 575 selected files
  completed without unexpected failures, with skips, TODOs, exclusions, and
  verification scope recorded in the testing guide.
- Stage MakeMaker inputs before `PL_FILES`, preserve generated nested modules,
  honor custom test targets, create the `pm_to_blib` marker, and expose install
  directory macros used by CPAN build tooling.
- Preserve Thrift's list-returning `MY::test` customization, including its
  generated-module include paths.
- Implement `Bit::Vector::Chunk_Store` used by Thrift's 64-bit protocol.
- Preserve binary HTTP response bytes so CPAN downloads remain extractable.
- Release captures from retired direct callback arguments, report the host's
  `EAGAIN` value for nonblocking `flock` conflicts, and release DBI statement
  handles without retaining their parent database handle.
- Keep array-size proxies usable while strong references to returned arrays
  remain in flight, preserving DBIx::Class nested-query bind records.
- Release weakly observed objects after their exited, unreachable closure pads
  stop owning them.
- Make strict test runs fail when a child process exits nonzero after complete TAP.
- Reuse one root snapshot when validating deferred owner scalars in a cleanup
  drain, avoiding repeated Catalyst-scale reachability walks (#1642).
- Preserve Unix executable permissions when extracting ZIP archive entries.
- Accept Perl's valid `\@;@` prototype without an `illegalproto` warning.
- Match current blead's fatal checks for differing in-scope `use VERSION`
  declarations, its `caller()` statement-line reporting, and its compiled
  representation for case-folded negated singleton regex classes.
- Remove deleted package stashes from their parent namespace in
  `Symbol::delete_package`.
- Forward only parent-declared named parameters to generated parent class
  constructors, preserving child fields and validation across inheritance.
- Preserve direct-call semantics for lexical and package `->&` methods across
  both backends, support `CORE::bless` and `CORE::break` code references, and
  allow same-finally local `goto` targets.
- Preserve raw-source DATA handles for `CORE::__DATA__` and lvalue behavior for
  `CORE::substr` code references.
- Match Perl diagnostics, lvalue behavior, and list context for callable
  `CORE::recv`, `CORE::select`, `CORE::splice`, and `CORE::reset`.
- Support callable `CORE::undef`, `CORE::sysread`, and `CORE::umask`, and validate
  callable `CORE::tie` and `CORE::tied` reference arguments.
- Support callable `CORE::close` and directory I/O wrappers with Perl-compatible
  false results and list-context behavior.
- Support `threads::shared::bless` and report Perl-compatible argument errors
  for shared storage, conditions, and locks.
- Preserve Perl diagnostics and lvalue behavior for callable `CORE::join`,
  `CORE::keys`, and `CORE::lock`, and support reference aliases to class
  aggregate fields. Allow callable `CORE::open` to use read-only literals as
  one-argument handle names without mutating the literal; preserve the default
  caller arrays for `CORE::pop` and `CORE::push`, and match callable `CORE::pos`,
  `CORE::prototype`, `CORE::read`, and `CORE::readline` type and context behavior.
- Preserve caller argument presence through `CORE::caller` references and
  support `CORE::continue` code references inside `given` blocks.
- Route callable `CORE::dbmopen` and `CORE::dbmclose` through the PerlOnJava DBM backend.
- Dispatch callable `CORE::die` with the original Perl call-site location.
- Support `CORE::evalbytes` code references with caller lexical hints and `CORE::each` references.
- Match Perl's strict-refs behavior for callable `CORE::accept`, preserve
  `CORE::truncate`'s bareword-only reference error, and propagate caller context
  through `CORE::wantarray` references.
- Preserve caller `unicode_strings` behavior in `CORE::fc` and support `CORE::glob` references.
- Keep lexical class methods visible across method declarations without
  installing them in the package stash, and support callable `CORE::bless`.

- Keep format captures bound to their active lexical cell and prevent reuse of unrelated active lexicals.
- Match Perl's reference count for the compile-time `%^H` hash.
- Run deeply nested conditional core tests with an adequate JVM stack.
- Preserve captured lexical aliases in nested eval `BEGIN` blocks.
- Preserve lexical sub references passed through the debugger's `DB::goto` hook.
- Resolve POSIX group records and retain supplementary IDs in `$(` and `$)`.
- Identify the runtime operating system in `Config::Config{myuname}`.
- Default bare `-t` file tests to `STDIN`.
- Inherit terminal `STDIN` in subprocesses launched by `system` and `qx`.
- Preserve setuid and setgid permission bits after in-place file editing.
- Provide a controlling pseudo-terminal for Perl core tests that require one.
- Supply the PerlOnJava launcher for core tests that spawn `./perl`.
- Keep `close` and `fileno` probes from creating nonexistent symbolic filehandles.
- Preserve typeglob values from scalar assignments and selected-handle lookups.
- Return EOF as undef from scalar-backed `getc`, and let argumentless `system()` wait.
- Resolve scalar pipe names as symbolic handles and reuse descriptor 0 after
  closing STDIN.
- Reject splice on read-only arrays and negative tied-array `FETCHSIZE` values.
- Reset array `each` iterators when replacing their contents.
- Fetch tied scalars during `study` and return `crypt` results without the
  UTF-8 flag.
- Report disabled `evalbytes` as a syntax error.
- Warn when inserting new keys into a hash during an active `each` traversal.
- Return the final expression from parenthesized lists in scalar context.
- Warn about bareword exponent suffixes following numeric literals.
- Preserve the empty string yielded by a range with two undefined endpoints.
- Avoid materializing values from empty list assignments in void context.
- Preserve omitted optional underscore prototype arguments after required arguments.
- Parse comma-delimited `q` and `qq` strings when disambiguating hashrefs from blocks.
- Clear `pos()` after a failed second match of a global match-once pattern.
- Validate typed hash dereferences against explicitly referenced `%FIELDS` tables.
- Warn about anonymous subroutines in void context and undef dynamic code references in place.
- Report explicitly referenced stash-backed subroutines as anonymous after deletion while preserving ordinary deleted CV names in `caller()`.
- Detect oversized repetition counts before they wrap during conversion.
- Run eval-block destructors before clearing `$@`, and report `ENOENT` from failed `rmdir` calls.
- Preserve `sprintf` numeric overload counts and format-string UTF-8 flags.
- Format infinities and NaNs with Perl's spelling across numeric `sprintf` conversions.
- Preserve runtime list context through short-circuit and ternary branches in empty-list assignments.
- Restore `EAGAIN` after alarm interrupts `sleep`, even when a signal handler changes `$!`.
- Preserve Unicode `-s` arguments when a core test launches a nested interpreter through the shell.
- Preserve non-ASCII byte arguments in unquoted shell commands and nested
  PerlOnJava launches under C locales and through Windows command shells.
- Apply Unicode character classes to interpolated Unicode regex patterns.
- Preserve combining-mark order in Unicode uppercase mappings and honor byte-string method names in `can`.
- Reject scalar constants passed to hash-reference prototypes with the expected diagnostic.
- Preserve malformed octets read through Perl's `:utf8` layer while decoding valid UTF-8.
- Keep `$^X` unflagged for shell command construction and preserve encoded input octets.
- Evaluate `readline` in list context when an empty-target assignment discards its results.
- Preserve valid Unicode goto targets after conditional labels, non-vivifying symbolic glob checks, compact pseudo-constant aliases after redefinition, and weak-reference cleanup when closure captures leave scope.

- Prevent stale CPAN archive-name entries and namespace-resolution errors from
  being recorded as compatibility regressions.

- Keep SQLite column metadata fetchable and quote reserved table names, support
  Perl-compatible SQLite `REGEXP`, clear successful DBI error strings, and
  delegate non-JDBC transaction methods to their drivers.

- Preserve objects with counted collection owners during weak-reference sweeps,
  and resolve deferred user-defined regex properties in the match caller's
  package.

- Fix Unicode `IsPrint` aliases in character classes, `/x` literal-brace
  warnings and matching, and Joni backtracking across repeated whitespace.

- Preserve debugger eval caller lines, expose overloaded callbacks through
  `$DB::sub`, initialize `$^V` as a `version` object with canonical string
  output, and diagnose loop control in unused subroutines.

- Keep imported `try`/`catch` and declared `dump` calls free of false CORE
  ambiguity warnings, support `chdir` and `chmod` through open filehandles,
  report directory `chdir` as unavailable without `dirfd`, restore
  invalid-descriptor errors, preserve dynamic package variables and monotonic
  clocks needed by AnyEvent::Tools, and reuse root reachability snapshots
  during weak-reference cleanup.

- Support ascending Perl version declarations, accept valid optional-array
  prototypes and fully qualified indirect constructors, and preserve text and
  entity boundaries across incremental HTML parsing.

- Preserve ordinary `goto` jumps between conditional branches while rejecting
  jumps into conditional blocks from outside.

- Support anonymous temporary files for read/write opens with undefined paths,
  report non-numeric process IDs passed to `kill()`, and release each result of
  a void-context `map` iteration before invoking the next block; diagnose the
  missing comma in malformed `grep` predicate syntax.

- Resolve Perl `IsWord` aliases without changing custom-property precedence;
  preserve default `/d` classes inside `(?^:...)`, recognize ordinary hex-like
  byte text during matching, and retain Unicode provenance when formatting
  compiled regex values.

- Keep imported `try`/`catch` and declared `dump` calls free of false CORE
  ambiguity warnings, restore filehandle `chdir` and invalid-descriptor errors,
  preserve dynamic package variables and monotonic clocks needed by
  AnyEvent::Tools, and reuse root reachability snapshots during weak-reference
  cleanup.

- Preserve selected filehandles across glob localization, named Unicode handle
  names, void tied-assignment tails, dynamic regex input encoding, syntax-error
  eval callers, and stdio layers; keep wide CLI diagnostics free of host print
  warnings and give the complete Windows unit gate adequate bounded time.

- Restore sparse tied-array reversal, typed declarations in `eval`, regex
  capture restoration across loop control, and `PERL5OPT` include ordering;
  match Perl's seeded random sequence and Unicode `quotemeta` rules.

- Preserve missing slots when assigning reversed tied arrays and restore the
  loop-entry regex captures when `next`, `redo`, or `last` exits nested scopes.

- Restore core-test compatibility for regex-set diagnostics (including
  POSIX-looking text in extended-class comments), classes and MRO, op subs,
  filesystem metadata, `die` state, and scalar flip-flop warnings on both
  execution backends.

- Resolve dynamic `require` package names as portable module paths before
  filesystem lookup, including on Windows.

- Preserve file-operator precedence for `eof`, `tell`, and `readline`; flush
  incomplete HTML tags at EOF; accept prototype block arguments; resolve
  imported `break` subs; skip adjacent POD sections after executable code; and
  bind concatenated filename expressions to `do` while preserving relative
  file paths used by loaded scripts.

- Parse `PERL5LIB` with the host platform's path separator.

- Restore `re/recompile.t`, `class/accessor.t`, `op/smartkve.t`, `comp/utf.t`,
  `op/gmagic.t`, and `uni/overload.t` compatibility.

- Preserve tied scalar magic when deleting tied hash elements and stash entries,
  without triggering tied `FETCH` in void context.

- Restore JVM/interpreter compatibility for `goto.t`, `qr.t`, `runlevel.t`, `select.t`,
  `sselect.t`, `perlio_fail.t`, `try.t`, and the three substitution tests,
  including source-site diagnostics, eval caller frames, and regex identity.

- Restore UTF-8 I/O warnings, defer control flow, directory reads, and
  version-declaration semantics on both execution backends.

- Unwind interpreter control-block entries after caught eval exceptions so
  subsequent loop control cannot re-enter an abandoned block.

- Route eval STRING loop control to the active caller loop, including while
  loops, and preserve eval BLOCK catchers during interpreter fallback.

- Fix source-site control-flow diagnostics, nested eval caller frames, try
  caller frames, regex identity, and other reported JVM/interpreter compatibility
  gaps.

- Restore `op/stash.t` namespace spellings, stash clearing, and forward-CV
  provenance on both execution backends.

- Restore `op/reset.t`, `io/perlio.t`, `uni/lex_utf8.t`, and `op/bop.t`
  compatibility for scoped reset, PerlIO encoding recursion, byte unpacking,
  and integer-mode bitwise behavior on both execution backends.

- Restore `op/bless.t` compatibility for empty-package warnings, deleted
  package stashes, and readonly scalar references on both execution backends.

- Fix `bless` of references returned by tied hash elements.

- Restore command-line Unicode and Perl shebang switch compatibility, including
  scoped `-Ci`/`-Co` open layers and `Module::Pluggable::Fast` loading.

- Restore `op/refstack.t` compatibility for prefix `!~` assignment parsing,
  special typeglob spellings, and typeglob numeric coercion on both execution
  backends.

- Restore `comp/retainedlines.t` debugger eval-source retention, `#line`
  mappings, and UNITCHECK diagnostics on both execution backends.

- Restore CGI::Simple multipart request parsing and `CORE::GLOBAL::time`
  overrides on both execution backends.

- Restore `op/caller.t` compatibility for eval source text, tied and freed
  `@DB::args`, anonymous stashes, hint hashes, nested `use` frames, and
  caller source-line tracking on both execution backends.

- Restore `uni/parser.t` Unicode parser diagnostics, typed declaration errors,
  and eval compilation messages on both execution backends.

- Run CPU-heavy and ordinary Perl test fixtures concurrently when using the
  runner's compatibility resource caps, while admitting long-running work
  first.

- Restore `op/ref.t` compatibility for regexp, lvalue, blessed-reference,
  standard-IO, and range refgen semantics on both execution backends.

- Retain source lines for `do FILE` under `$^P`, restoring `comp/line_debug.t`
  compatibility on both execution backends.

- Restore `op/kvhslice.t` compatibility for empty key/value slices, scalar
  warnings, invalid lvalue diagnostics, `foreach` aliases, and hash prototypes
  on both execution backends.

- Preserve integer-mode auto-increment and decrement through aggregate lvalue
  proxies, restoring Pod::Simple numbered-list validation.

- Restore `op/sort.t` compatibility for dynamic and glob comparators,
  scalar method-list expressions, comparator control flow, and temporary
  argument lifetimes on both execution backends.

- Preserve shared-scalar identity after an ithread locks it through a lexical
  reference, restoring recursive locks and condition operations on both
  execution backends.

- Restore BEGIN-captured container aliases, localized hash closure destruction,
  and lexical `no warnings 'signal'` handling on both execution backends.

- Restore `lex.t` compatibility for quote-like `#line` mapping, byte-source
  eval diagnostics, evalled substitutions, constant stash entries, and both
  execution backends.

- Restore special-block phaser behavior, including compile-time execution,
  lexical phaser-name calls, and Perl-compatible diagnostic boundaries.

- Implement Unix `socketpair` through real POSIX descriptors, preserving
  bidirectional I/O, socket options, shutdown, and scope-exit EOF semantics.

- Restore lexical lvalue alias isolation, `${^LAST_FH}` lexical filehandle
  identity, and user-defined Unicode property diagnostics on both backends.

- Preserve lexical-sub storage and CODE aliases across interpreter fallback,
  and reject writes to padded multi-variable foreach iterators on both backends.

- Restore scalar flip-flop semantics for `..`/`...` in `when` predicates and
  subroutines whose caller context is determined at runtime.

- Restore logical `when` predicate selection, preserving smartmatch semantics
  for non-topical logical expressions and boolean context for topic/captures.

- Preserve `DATA` handle semantics for commented marker text and empty
  top-level data sections, restoring `eof(DATA)` behavior in `given`/`when`.

- Restore `use integer` smartmatch semantics in `given`/`when`, including
  numeric scalar, array, and regex dispatch on both execution backends.

- Preserve Perl-compatible `EISDIR` readline behavior for filehandles opened
  on directories on Windows, and ensure `Config` does not advertise unsupported
  fork capabilities.
- Restore `op/split.t` nested array-assignment compatibility and split regex
  debug extflags on both execution backends.

- Preserve valid package and module version literals, restoring CPAN modules
  that use zero-padded dotted versions, large bare v-versions, or repeated
  identical `use VERSION` declarations across package changes.

- Restore the public `YAML::Syck` API and legacy template parsing, including
  exports, file helpers, percent placeholders, duplicate keys, and tabs.

- Restore package v-string declarations as `version` objects, including
  v-string comparisons and leading-zero diagnostics.

- Synchronize shared aggregate traversal during thread destruction, preventing
  intermittent `ConcurrentModificationException` failures in nested joins.

- Restore `op/ref.t` destructor reblessing semantics, invoking the new class's
  `DESTROY` method after an object is reblessed during destruction.

- Restore core compatibility for protected `DESTROY` invocants, tied hint-hash
  cloning, compile-time `__DIE__` diagnostics, and barehandle `eof` precedence.

- Restore core `gv`, `local`, and Unicode glob compatibility, including
  localized magic-stash slices and glob patterns whose first word is not a
  filehandle.

- Restore qx handling of leading POSIX environment assignments, unblocking
  Getopt::Complete shell completion on both execution backends.

- Preserve deferred string content when `Clone::clone` copies scalar values,
  restoring Dist::Zilla::Plugin::TrialVersionComment on both backends.

- Restore Mojolicious 9.49 loading by accepting valid `return sort map` pipelines.

- Preserve generated eval closure caller packages, restoring `Import::Into`
  exporters and Form::Tiny/Moo integration.

- Preserve localized standard-handle file descriptors when redirected output
  is active, restoring IO::Prompt::Tiny prompt reads on both execution backends.

- Restore Unicode 18 identifier acceptance and case-insensitive regex debug
  rendering for multi-character folds.

- Fix regex interpolation of `$|.` anchors, restoring `String::Errf` formatting
  with interpolated `/x` patterns on both execution backends.

- Restore `require` compatibility for dynamic `@INC` hooks, failed-open
  diagnostics, and hook-provided source locations on both execution backends.

- Restore `op/override.t` compatibility for `CORE::GLOBAL` overrides in string
  evals, v-string `require` versions, backticks, readline syntax, and
  zero-prototype lexical closures.

- Restore strict-reference diagnostics for dynamic subroutine calls, including
  numeric scalar invocants and both execution backends.

- Restore core method-lookup diagnostics for existing stashes and qualified
  method names.

- Preserve Perl-compatible NUL method diagnostics and ignore declared but
  undefined destructors.

- Preserve glob identity and literal immutability for method invocants on both
  execution backends.

- Restore the global-destruction warning when a `DESTROY` method revives its
  object.

- Avoid spurious global-destruction resurrection diagnostics from ordinary
  `DESTROY` resurrection and same-class reblessing during destruction.

- Restore `Hash::Util::FieldHash` `:all` imports and scalar `id` semantics,
  unblocking Cache::Ref's LRU implementation.

- Add a portable SQLite-backed DBM implementation for `dbmopen` and
  `dbmclose`, including persistence, binary-safe values, tied-hash iteration,
  and reopen support.

- Allow valid Moo-style constant closures that capture an initialized lexical
  within a `BEGIN` block.

- Restore `op/sub_lval.t` compatibility for lvalue subroutine returns, including
  nested calls, readonly values, list aliases, tied scalars, and both execution
  backends.

- Normalize bytecode-interpreter method-call operands in scalar context, restoring
  Moose role composition with constant methods.

- Allow the full core UAT sufficient wall-clock time to complete `re/anyof.t`
  under parallel load.

- Restore remaining core compatibility around format lexical scope warnings,
  glob IO handles, `-x` extraction, length diagnostics, and deterministic
  closure destruction.

- Restore braced typeglob IO-slot handles in `print`, unblocking core glob
  compatibility tests for both ASCII and Unicode symbol names.

- Restore core compatibility for UTF-8 `pack "U"` byte comparisons and
  whitespace-equivalent subroutine prototype declarations.

- Restore `op/const-optree.t` compatibility for lexical constant CVs,
  including mutation errors, refaliasing, closure ordering, redefinition
  diagnostics, and both execution backends.

- Restore core `op/magic.t` compatibility for wide `$0`, `%ENV` byte handling,
  `${^LAST_FH}`, `%!` void-context autoloading, signal wait statuses, shebang
  `$^X` identity, and subprocess output decoding.

- Restore `sysread`/`syswrite` validation and `sysseek` failure semantics,
  including tied-buffer magic access counts.

- Restore core compatibility for grouped subroutine prototypes, nested
  heredocs in interpolations, tied-handle EOF/write dispatch, and byte-string
  UTF-8 evals.

- Fix core compatibility gaps for UTF-8 eval sources, `lock &code` prototypes,
  nested `@ARGV` traversal, and in-place editing of existing backup files.

- Restore Perl-compatible warning order for prototype attributes and report
  failed in-place backup renames instead of moving files into a backup
  directory.

- Avoid spurious `imprecision` warnings when incrementing or decrementing
  exact integer literals beyond the IEEE-754 precision boundary, while
  preserving warnings for computed integer boundary values.

- Restore `op/tie.t` compatibility for tied scalar operators, output
  separators, deferred aliases, glob copies, and tied hash iteration on both
  execution backends.

- Improve `pack`/`unpack` compatibility for UUencoding, scoped Unicode modes,
  pointer strings, and native unsigned integers; correct interpreter string
  repetition for function calls in list context.

- Extend CPAN release acceptance coverage to Excel::Writer::XLSX with a timeout suitable for its large test suite.

- Complete `tr///` compatibility for extended Unicode and surrogate scalars,
  identity lvalues, and `chop`/`chomp` diagnostics on both execution backends.

- Reject Unicode named sequences in transliteration operands and preserve the
  Perl foreach-entry diagnostic for shadowing `goto` labels inside `eval`.

- Avoid materializing a key list when bytecode evaluates `keys %hash` in scalar
  context, restoring empty-hash performance for repeated hash-count queries.

- Reset embedded-script readline state between top-level programs and include
  the nested-class fixture required by the standalone unit-test corpus.

- Preserve literal exclamation marks in multiline `-e` arguments when Windows
  dispatches a child `jperl` process without invoking its batch launcher.

- Improve Perl-compatible compiler diagnostics for unterminated quoted strings
  and here-document delimiters.

- Restore `local` compatibility for tied hash and array elements, sparse
  arrays, magic stashes, implicit `$_` foreach aliases (including early
  return), and localized regex captures on both execution backends.

- Classify scalars above Unicode's ceiling as `Cn`/`Unassigned` in regex
  properties, including Perl-compatible warnings and global matching.

- Reuse interpreter deparse source text when cloning closures, substantially
  improving closure-heavy JSON workloads.

- Run Gradle builds without a persistent daemon so worker JVMs inherit the
  launcher's process priority.

- Keep debugger EOF from terminating embedded Gradle test workers on Windows.


- Restore source-scoped eval diagnostic numbering; reject Unicode punctuation
  in lexical declarations; diagnose invalid `delete` and `exists` targets; and
  report clean control-flow errors from `defer` and `finally` blocks. Require
  block arguments for feature-gated `all` and `any` keywords, with
  Perl-compatible syntax diagnostics, and diagnose invalid indirect arguments
  to `return` without rejecting valid return statement modifiers. Reject
  reference-valued `bless` class names, including values from tied scalars.
  Diagnose `when` and `default` used outside a `given` topicalizer.
  Reject assignments to unknown `%SIG` hooks and diagnose defined assignments
  to the removed `${^ENCODING}` special variable.
  Reject assignments of Perl class objects to typeglobs.
  Diagnose aggregate operands to numeric and string bitwise assignments.
  Diagnose aggregate lvalues passed to `substr` and `vec`.
  Report Perl-compatible hash, private-hash, and typeglob diagnostics for
  invalid `push`, `pop`, `shift`, and `unshift` operands, including every
  direct invalid operation in a compilation.
  Report undefined hash-reference diagnostics when aggregate values are used
  as hash references.
  Preserve mismatched array and hash literal delimiters in syntax-error
  context, matching Perl's diagnostics.
  Report evaluated missing labels for the legacy `CORE::dump` operator.
  Report Perl-compatible undefined subroutine-reference errors for ordinary
  and tied scalar codereferences.
  Reject attempts to reopen active filehandles as directory handles (and vice
  versa), with Perl-compatible lexical and Unicode handle diagnostics.
  Report Perl-compatible UTF-8-layer errors from `sysread` and `syswrite`.
  Reject non-reference and wrong-reference-type values in declared-reference
  `foreach` iterators with Perl-compatible diagnostics.

- Avoid transient helper allocation while counting ordinary Perl UTF strings.

- Reuse static literal regular-expression match wrappers per runtime and call
  site, reducing recurring pattern-resolution and compilation overhead.

- Restore lexical-sub debugger dispatch and `glob` fallback behavior after an
  undefined `CORE::GLOBAL::glob` slot on both execution backends.

- Restore `run/switches.t` command-line compatibility: Perl shebang switch
  processing, `-E` builtins, in-place-edit failure handling, record-separator
  chomping, and warning diagnostics on both execution backends.

- Restore `op/sub.t` compatibility for aliased subroutines, tied-local eval
  cleanup, argument-array undef, and scalar-return lexical destruction.

- Restore MRO method caching through whole-glob aliases, CODE-slot replacement,
  localized aliases, and undefined-stub vivification on both execution backends.

- Restore scope-aware label resolution, loop-entry validation, and runtime
  package restoration for `goto` on both execution backends.

- Fix direct execution of scripts generated with a PerlOnJava `$^X` shebang and update the Java-backed `Compress::Raw::{Bzip2,Zlib}` providers to the audited 2.224 compatibility level.

- Add guarded compiler fast paths for BMP substring offsets, small negative
  integer literals, and scalar captured-integer closure additions.

- Restore Perl-compatible integer increment/decrement semantics, imprecision
  warnings, numeric overload fallback, and postfix-reference lifetime handling.

- Restore Perl continuation-picture ellipsis, lexical and multiline
  argument-block, text-record, and eval-error semantics for `write` and
  `formline`.

- Preserve Perl control-verb boundaries through nested common-prefix regex
  alternatives, restoring `re/regexp.t` compatibility on both backends.

- Restore indented here-doc delimiters with whitespace, eval-string substitution
  bodies, EOF termination, Perl-compatible diagnostics, and source positions on
  both backends.

- Report Perl-compatible `Usage:` diagnostics for invalid prototype-bypassing
  calls to `Internals::SvREADONLY`, `SvREFCNT`, and `hv_clear_placeholders`.

- Restore Perl smartmatch dispatch for arrays, hashes, regexes, predicates,
  tied hashes, overloaded objects, and both execution backends.

- Preserve Perl's divisor-sign modulus semantics in dynamically compiled
  methods under `no overloading`.

- Restore file-test error, stat-cache, glob-reference, and `tell` bareword
  behavior while preserving `${^LAST_FH}` for ordinary scalar arguments.

- Decode Perl extended UTF-8 `C0U*` sequences, including surrogate scalars,
  and report malformed byte streams through Perl warning hooks.

- Restore Perl full case-fold matching across adjacent character classes,
  including literal-delimited and evaluated regex patterns.

- Complete Perl-compatible signature argument binding, defaults, diagnostics,
  closure capture, and experimental `@_` warnings.

- Preserve state-variable initialization across `goto` loops after nested
  closure compilation and parenthesized logical defaults on both execution
  backends.

- Preserve async Future ownership across interpreter suspension and resume.

- Make key/value hash slices supply writable values when used as a `foreach`
  source, matching Perl on both execution backends.

- Bind `for \\%hash (@hashrefs)` loop variables to each referenced hash on
  both execution backends, restoring constant-sub core-test coverage.

- Restore parser diagnostics for malformed quoted-string escapes,
  overlong identifiers, invalid typed loop declarations, and version-control
  conflict markers; accept Unicode identifiers in normal Unicode-string `eval`
  calls; evaluate `keys %hash` as a scalar temporary in lvalue consumers; and
  retain subroutine prototypes for deprecated quote-qualified declarations and
  diagnose unknown one-letter filetest operators and constant `read` or
  `undef` operands and bareword list-assignment targets; preserve qualified
  subroutine names that begin with `CORE::`; and parse empty braces as an
  indirect-method hash-reference invocant; reject empty braced interpolation
  in substitution replacements; and preserve Unicode capture provenance during
  interpolated evaluated substitutions; reject semicolons within
  parenthesized unprototyped calls; reject aggregate substitutions and
  transliterations that lack a mutable scalar target; and retain the original
  syntax diagnostic and context for malformed braced interpolation.

- Identify PerlOnJava, its copyright, and its dual-license terms in
  `jperl -v` output while retaining the standard Perl text.

- Preserve source files when extensionless in-place editing aborts, and treat
  a lone `'*'` in-place extension like Perl's extensionless form.
- Prevent eval-created named subs from treating lexical variables as
  same-named constant calls, restoring `Types::Numbers` loading through
  `Data::Float`.

- Restore Perl-compatible `<>` and `<<>>` ARGV traversal, `eof()` behavior,
  diagnostics, and warning handling on both execution backends.

- Implement undef-aware experimental equality operators (`===`, `!==`, `equ`,
  and `neu`) with lexical warnings and single-evaluation chained comparisons.

- Pass state returned beside an `@INC` hook generator to each generator call,
  restoring stateful module source loading on both execution backends.

- Make an absent `maybe::next::method` return an empty list in list context,
  restoring MooX::Options metadata and command-line parsing.

- Support `local *$globref` dynamic typeglob localization, including its IO
  slot, so Test::Trap and Test::Spec can load their temporary-handle helpers.

- Fixed large dynamic named-subexpression grammars hanging during regex compilation.

- Restore PPR's complete suite by correcting recursive duplicate-name captures,
  nullable recursion checks, and callback regex reuse.

- Route argumentless `readline` through localized `@ARGV`, matching Perl's
  diamond-reader behavior and keeping PPR's self-document test warning-free.

- Preserve Data::Dumper's pure-Perl numeric-string behavior for
  Test::Differences, including copied `qw` values and numeric zero fixtures.

- Correct named-unary operand precedence, so `! scalar @array % 2` evaluates
  the modulo operation before its logical negation.

- Preserve tied-scalar magic through `utf8::encode` and `utf8::decode`.

- Preserve IO::Async thread callback results and accepted listener sockets on
  both execution backends, retain binary channel payload octets, and align its
  notifier-loop refcount expectation with native Perl.

- Amortize repeated scalar `.=` growth, avoiding quadratic JSON decoding and
  allowing Selenium::Remote::Driver's recorded mock responses to load.

- Preserve buffered IPC::Open3 stdout and stderr until consumed before
  reporting EOF, preventing IPC::Open3::Utils handler loss and pipe hangs.

- Fix parsing of dense Mo::Inline expressions that use `::` as a bareword.

- Preserve UTF-8 HTML octets through HTML::Parser and no-op entity decoding,
  restoring complete Thai text in HTML::Formatter output.

- Return `undef` from false `if` expressions without an `else`, preserving
  omitted optional arguments for `Params::Validate` and DateTime formatters.
- Preserve caller-owned array and hash lifetimes across generated coercion
  callbacks, so `Types::Const` freezes cloned values without modifying the
  original reference.

- Keep deferred interpreter-fallback return values alive while a replacement
  scalar reference releases a guard, restoring Object::Event callback-guard
  assignment semantics.

- Make PPIx::Regexp 0.092's upstream suite pass by clearing its private weak
  parent-map test hook at the post-parse quiescence point.

- Restore the #1238 UAT baseline across I/O, eval/control flow, interpreter
  parity, and core-test TAP accounting; all rows previously reported negative
  now meet or exceed their reference counts.

- Restore selected-handle format state, recursive format argument blocks, and
  cross-subroutine loop control; preserve bytecode socket and tied-handle I/O
  results.

- Restore bytecode interpreter loop scope, regex-state, and scalar-context
  parity for `redo`, `continue`, and `while`.

- Fix numeric compound assignments on `vec` lvalues, preventing high-precision date arithmetic from producing `NaN` and hanging.
- Preserve the last element for interpreter list-to-scalar localization assignments, restoring DateTime::Precise arithmetic parity.
- Keep non-array localized scalar assignment RHS expressions in scalar context, restoring CRLF readline/seek behavior.
- Fix `Encode::encodings` failing after JCodings' relocated charset provider
  was discovered through Java's service loader.

- Enter the compatibility and performance phase: the broad language
  implementation is in place, and active development now focuses on remaining
  Perl compatibility gaps, wider CPAN coverage, and CPU and memory performance.
  The 2026-09-03 imported upstream compatibility run reports 669,688 of 673,847
  checks passing (99.4%); the 2026-09-02 sampled CPAN report records 8,315 of
  16,443 tested modules passing all tests (50.6%). See the
  [current project status](roadmap.md#current-project-status) for scope and
  methodology.

- Exclude upstream Perl release-engineering `t/porting` tests from the
  selectively imported compatibility fixture.

- Fix format declarations being discarded during compilation, unblocking `write` execution.

- Make `write FILEHANDLE` use that handle's active `$~` format, including when the format undefines its own glob during execution.

- Clear weakened references after a nested method releases its final
  array-slot owner, restoring `Algorithm::SlidingWindow` eviction and clear
  behavior on both execution backends.
- Release captured closure owners when their callback is discarded, preventing
  stale refcounts after a temporary global owner (such as an IO::Async loop
  notifier) is removed, and retire unreachable eval-capture ownership before
  global destruction.
- Release interpreter hash-slice RHS staging owners after their durable hash
  slots are created, restoring Net::Async::HTTP connection refcounts.
- Correct bundled `HTTP::Cookies` Cookie2 quoting and restore gzip and bzip2
  content-coding wrappers used by `Net::Async::HTTP`.
- Add Mojolicious 9.49 support through `jcpan`; 109 files and 4,194 tests pass
  in 955 seconds with only upstream developer/optional-feature skips.
- Make Catalyst::Runtime pass 199 supported files, and DBIx::Class pass all tests.
- Improve listener polling and socket ownership, streaming gzip/zlib detection,
  JSON/YAML byte handling, and use the upstream `File::Temp` implementation.
- Attribute CPAN tester results to the package represented by each distribution,
  avoiding alias-package misattribution in compatibility reports.
- Fix parser diagnostics, Unicode split and global-regex progression, and
  persistent-app closure cleanup while preserving DBIx::Class leak behavior.
- Complete `goto &sub` tail-call parity, including eval diagnostics, sparse
  `@_` reification, late `AUTOLOAD`, completed-handoff temporary cleanup,
  dynamic-coderef calls from eval, preserved saved-coderef identity across
  named redefinition, and top-level anonymous-coderef invocation.
- Route uncaught Perl diagnostics through the active `STDERR` handle, so a
  closed `STDERR` suppresses a bare `die` like standard Perl.
- Preserve process-pipe descriptors through returned and argument-aliased
  aggregates, and align compound-assignment lvalue order across both backends.
- Keep Windows `sysopen` raw unless lexical `use open` applies, preserve exact
  emulated mode bits in `stat`, make tempfile handle stats reflect creation
  modes.
- Restore the post-acceptance core UAT baseline on `9b2377b6f`: value-producing
  `defer` bodies remain verifier-safe, `PerlIO->import` rejects code injection
  without inheriting `UNIVERSAL` export errors, and repeated `$#array` lvalues
  stay writable on JVM and interpreter backends.

* Add JDBC-backed `DBD::mysql` and `DBD::Pg` compatibility shims and preserve
  SQLite URI-file schema state across DBI connections.

- Fix typeglob slot semantics exposed by `Symbol::Util`: `undef *Pkg::name` and
  `undef $Pkg::{name}` now detach every slot (so `*Pkg::name{ARRAY}` and friends
  read back as undef) while leaving referenced containers intact for
  re-installation, `&name` inside `defined eval { ... }` is called instead of
  being turned into a code reference, typeglob assignment correctly replaces
  `@ISA`, and `require` no longer adds a phantom `DATA` entry to the requiring
  package's stash.
- Report the enclosing statement's source line for calls inside multi-line
  expressions, so `caller`, `warn`, and Test::Builder diagnostics identify the
  statement instead of the closing `)->method` line of a chained call.
- Parse fully-qualified indirect constructors followed by method calls, and
  stage generated nested pure-Perl MakeMaker modules correctly (including
  NetAddr::IP's `-noxs` installation path).
- Preserve `CORE::__SUB__` from enclosing named subroutines inside sort blocks.
- Taint `Cwd` results under `-T` (`getcwd`, `cwd`, `fastcwd`, `fastgetcwd`,
  `abs_path`, `realpath`, `fast_abs_path`, `fast_realpath`), matching standard
  Perl and restoring Data::Compare's taint-mode plugin guard.
- Distinguish the logical from the physical current directory in `Cwd`:
  `cwd` and `fastgetcwd` now report a validated `$ENV{PWD}` while `getcwd` and
  `fastcwd` stay physical, matching standard Perl on Unix-like platforms.
- Propagate argument taint through `File::Spec` `canonpath`, `catdir`, and
  `catfile`, so `rel2abs`/`abs2rel` taint their `Cwd`-derived results under
  `-T` like standard Perl.
- Preserve the lifetime of borrowed `+>&=` filehandle aliases, restoring
  `Tie::File::Indexed` file-backed array storage.
- Add a pure-Perl `JSON::Parse` compatibility layer backed by bundled `JSON::PP`.
- Recognize retired `experimental::isa` and `experimental::alpha_assertions`
  warning categories for Perl source compatibility.
- Fix Object::HashBase deferred Role::Tiny composition.
- Fix localization of numbered regex captures.
- Fix IO-handle type checks and uninitialized-value warning locations.
- Fix numeric-zero results from failed `s///` substitutions.
- Preserve references in `utf8::downgrade`.
- Bound `Compress::Raw::Bunzip2` output when callers enable `LimitOutput`.
- Resolve bare named filehandle methods in the filehandle’s current package.
- Treat undef-like overloaded regex subjects as the empty string.
- Preserve strict-subs imports for `Compress::Raw::Zlib` constants.
- Evaluate `ref` operands in scalar context on the interpreter backend.
- Fix RFC 2047 header decoding for Email::MIME.
- Load the MIME-Header codec when `Encode::decode` first encounters it.
- Parse quoted display names and address groups in the Email::Address shim.
- Recognize inherited `fields` entries in typed hash access.
- Match Storable's default and optional export lists.
- Fix XML::Parser streaming from native filehandles before `IO::Handle` has
  been explicitly loaded.
- Bundle the complete CPAN `File::Path` 2.18 implementation, including modern
  `rmtree`/`remove_tree` options such as `keep_root`, `error`, `result`,
  `safe`, and `verbose`.
- Add `Time::Moment` 0.46 as a Java-backed bundled provider using `java.time`.
- Add `Crypt::Rijndael` 1.16 as a Java-backed AES provider with ECB, CBC,
  CFB128, OFB, and CTR compatibility.
- Preserve string-compatible scalar channels for arithmetic results derived
  from string operands on both execution backends.
- Honor imported overrides of the core `chmod` and `lock` built-ins.
- Preserve plain-string semantics for `%vd` formatting instead of treating
  dotted numeric strings as v-strings.
- Package Unicode::Collate DUCET tables in the runtime JAR.
- Bundle `Class::MethodMaker` 2.25 with its pure-Perl accessor engine and
  portable generated-subroutine naming support.
- Accept Perl-compatible whitespace in `open` mode strings, such as the `'< '`
  used by `Perl6::Slurp`.
- Duplicate the underlying handle when `open` is given a dup mode for a tied
  filehandle, as `CPAN.pm` does with a tied `STDOUT`.
- Preserve objects captured by live closures across weak-reference sweeps and
  release them when the final closure is discarded.

- Serialize XML::LibXSLT results directly instead of applying the stylesheet a second time (#1892).

- Diagnose version-control conflict markers only in Perl source, preserving marker text in quote-like strings, heredocs, and `__DATA__`/`__END__` sections while retaining source-level errors.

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
  - Fix scoped `%^H` guard destruction.
  - [Multiplicity — per-runtime isolation for concurrent Perl interpreters](https://github.com/fglock/PerlOnJava/pull/480): `PerlRuntime` with `ThreadLocal`-based isolation; all mutable state (globals, I/O, regex, caller stack, method caches) moved to per-runtime instances; 122/126 concurrent interpreter tests pass; pending closure/method dispatch optimization
  - Moose - most tests pass
  - XML::LibXML - some tests pass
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
