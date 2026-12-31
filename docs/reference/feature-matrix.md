# Perl on JVM Feature Matrix

This matrix is the canonical reference for supported Perl behavior and known
boundaries. PerlOnJava is actively developed in its
[compatibility and performance phase](../about/roadmap.md#current-project-status):
the broad language implementation is in place, but support is not complete and
an individual script may depend on one of the remaining gaps.

## Status Legend

- ✅ Implemented for the behavior described in the entry
- 🚧 Partially implemented
- 🟡 Implemented with limitations
- ❌ Not implemented
- N/A Intentionally not applicable to the JVM runtime
- `documented-divergence` Current Perl's executable rejects a form its POD describes

Implementation status is distinct from validation scope. A check mark does not
guarantee every edge case, execution backend, platform, or dependent CPAN module.
The [2026-10-03 core-suite snapshot](testing.md#core-suite-snapshot-2026-10-03)
records 575 selected files with no unexpected failures, together with the
skips, TODOs, exclusions, and backend limits.

---

## Table of Contents

1. [Compiler Usability](#compiler-usability)
2. [Testing](#testing)
3. [Autovivification](#autovivification)
4. [Scalars](#scalars)
5. [Objects](#objects)
6. [Operators](#operators)
7. [Arrays, Hashes, and Lists](#arrays-hashes-and-lists)
8. [Subroutines](#subroutines)
9. [Regular Expressions](#regular-expressions)
10. [Statements and Special Operators](#statements-and-special-operators)
11. [I/O Operations](#io-operations)
12. [Namespaces and Global Variables](#namespaces-and-global-variables)
13. [Perl Modules, Pragmas, Features](#perl-modules-pragmas-features)
    - [Pragmas](#pragmas)
    - [Core modules](#core-modules)
    - [Non-core modules](#non-core-modules)
    - [DBI module](#dbi-module)
14. [Concurrency and Perl Threads](#concurrency-and-perl-threads)
15. [Features Incompatible with JVM](#features-incompatible-with-jvm)
16. [Optimizations](#optimizations)

---

## Summary

PerlOnJava implements most core Perl features with some key differences:

✅ Implemented capability families (see individual entries for scope):
- Core language features (variables, loops, conditionals, subroutines)
- Most operators and built-in functions
- Basic OOP with packages, inheritance, and method calls
- Regular expressions: the native Joni implementation is complete across the
  documented capability families; diagnostic and representation limits are
  listed in [Regular Expressions](#regular-expressions)
- DBI with JDBC integration
- Subroutine prototypes
- Tied variables
- Taint mode (`-T`)
- Method Resolution Order
- Perl ithreads, `threads::shared`, `Thread::Queue`, and `Thread::Semaphore`
- Lexical strictness, warnings, UTF-8 source policy, and byte semantics
- Formats with executable argument lines and active lexical captures
- Native async/await through the bundled `Future::AsyncAwait`

🚧 Partially Supported:
- Some core modules and pragmas
- Platform-dependent native file operations
- Overload coverage beyond the specifically implemented operators below
- Source filters use buffered input. Closure and object filters are supported.

❌ Not Supported:
- Native C/XS binaries (documented Java replacements and pure-Perl fallbacks are supported)
- `fork`

### Advertised Runtime Configuration

The bundled [Config.pm](../../src/main/perl/lib/Config.pm) describes PerlOnJava's
runtime model rather than a native C Perl build. Capability flags help callers
select behavior; they are not evidence that every dependent test passes.

| Capability | Advertised configuration | Scope |
|---|---|---|
| 64-bit integers | `use64bitint`, `d_quad`, `d_longlong` are `define`; `ivsize` and `uvsize` are 8 | Integer storage is 64 bits. |
| Floating point | `nvtype` is `double`; `nvsize` is 8 | IEEE-754 double precision; `nv_preserves_uv_bits` is 53 and `d_nv_preserves_uv` is undefined. Converting integers to floating point can lose precision. |
| Threads and multiplicity | `useithreads`, `usethreads`, `usemultiplicity` are `define` | Isolated runtimes and explicitly shared values; see [threads](threads.md). |
| Process forking | `d_fork` and `d_pseudofork` are undefined | Neither native fork nor Perl pseudo-fork is implemented. |
| Host identity | `osname`, `osvers`, `myuname` reflect the host | Native facilities and symlink support depend on the platform. |

---

## Compiler Usability
- ✅  **Wrapper scripts**: (jperl/jperl.bat) for easier command-line usage.
- ✅  **Perl-like compile-time error messages**: Error messages mimic those in Perl for consistency.
- ✅  **Perl line numbers in bytecode**: Bytecode includes line numbers for better debugging.
- ✅  **Perl-like runtime error messages**: Runtime errors are formatted similarly to Perl's.
- ✅  **Comments**: Support for comments and POD (documentation) in code is implemented.
- ✅  **Environment**: Support for `PERL5LIB`, `PERL5OPT` environment variables.
- ✅  **Perl-like warnings**: Lexical and nested block scopes, category masks,
  `FATAL`/`NONFATAL`, and call-site restoration are implemented. Focused coverage
  includes `warnings_nested_scope_restore.t` and
  `warnings_block_callsite_restore.t` in `src/test/resources/unit`.

---

## Perl Debugger

The built-in Perl debugger (`perl -d`) provides interactive debugging. See [Debugger Reference](debugger.md) for full documentation.

### Execution Commands
| Command | Status | Description |
|---------|--------|-------------|
| `s` | ✅ | Step into - execute one statement, entering subroutines |
| `n` | ✅ | Next - execute one statement, stepping over subroutines |
| `r` | ✅ | Return - execute until current subroutine returns |
| `c [line]` | ✅ | Continue - run until breakpoint or specified line |
| `q` | ✅ | Quit - exit the debugger |

### Breakpoints
| Command | Status | Description |
|---------|--------|-------------|
| `b [line]` | ✅ | Set breakpoint at line |
| `b file:line` | ✅ | Set breakpoint at line in file |
| `B [line]` | ✅ | Delete breakpoint |
| `B *` | ✅ | Delete all breakpoints |
| `L` | ✅ | List all breakpoints |
| `b line condition` | ❌ | Conditional breakpoints |

### Source and Stack
| Command | Status | Description |
|---------|--------|-------------|
| `l [range]` | ✅ | List source code |
| `.` | ✅ | Show current line |
| `T` | ✅ | Stack trace |
| `w expr` | ❌ | Watch expression |
| `a line command` | ❌ | Set action at line |

### Expression Evaluation
| Command | Status | Description |
|---------|--------|-------------|
| `p expr` | ✅ | Print expression result |
| `x expr` | ✅ | Dump expression with Data::Dumper |

### Debug Variables
| Variable | Status | Description |
|----------|--------|-------------|
| `$DB::single` | ✅ | Single-step mode flag |
| `$DB::trace` | ✅ | Trace mode flag |
| `$DB::signal` | ✅ | Signal flag |
| `$DB::filename` | ✅ | Current filename |
| `$DB::line` | ✅ | Current line number |
| `%DB::sub` | ✅ | Subroutine locations (name → file:start-end) |
| `@DB::args` | ✅ | Current subroutine arguments |

### Not Implemented
- ❌  `perl5db.pl` compatibility
- ❌  `R` - Restart program
- ❌  History and command editing

### Custom Debugger Modules

- ✅ `-d:Module[=args]` loads `Devel::Module` through the debugger hooks;
  `-d:-Module` requests its unimport form. This enables compatible Perl debugger
  modules, but does not make arbitrary native XS profilers such as NYTProf
  available on the JVM.

---

## Command Line Switches

- ✅  Accept input program in several ways:
    1. **Piped input**: `echo 'print "Hello\n"' | ./jperl` - reads from pipe and executes immediately
    2. **Interactive input**: `./jperl` - shows a prompt and waits for you to type code, then press Ctrl+D (on Unix/Linux/Mac) or Ctrl+Z (on Windows) to signal end of input
    3. **File redirection**: `./jperl < script.pl` - reads from the file
    4. **With arguments**: `./jperl -e 'print "Hello\n"'` or `./jperl script.pl`
- ✅  UTF-16 is accepted in source code.

- ✅  Accept command line switches from the shebang line.
- ✅  Accept command line switches: `-c`, `-e`, `-E`, `-p`, `-n`, `-i`, `-I`, `-0`, `-a`, `-d`, `-f`, `-F`, `-m`, `-M`, `-g`, `-l`, `-h`, `-s`, `-S`, `-T`, `-x`, `-v`, `-V`, `-?`, `-w`, `-W`, `-X` are implemented.
- ✅ `-C[number/list]` controls supported Unicode I/O and argument policies.
- ✅ `-t` enables taint warnings; `-U` enables the unsafe-operation policy.
- 🟡 `-D[number/list]` is accepted with the release-Perl warning that native
  `DEBUGGING` instrumentation is unavailable. Use PerlOnJava's `--debug` for
  its own compiler diagnostics.
- ❌  Missing command line switches include:
  - `-u`: Dumps core after compiling.

---

## Testing
- ✅  **TAP tests**: Running standard Perl testing protocol.
- ✅  **CI/CD**: Github testing pipeline in Ubuntu and Windows.
- ✅ **Selected imported core corpus**: 575/575 files completed without
  unexpected failures on 2026-10-03. See the [testing guide](testing.md#core-suite-snapshot-2026-10-03)
  for counters, exclusions, and verification scope.

---

## Autovivification

Distinguish between contexts where undefined references should automatically create data structures versus where they should throw errors.

### When Autovivification Occurs:
- **Lvalue contexts**: `$arr->[0] = 'value'`, `$hash->{key} = 'value'`
- **Modifying operations**: `push @{$undef}, 'item'`, `pop @{$undef}`, `shift @{$undef}`, `unshift @{$undef}, 'item'`
- **Element access**: `$undef->[0]`, `$undef->{key}` (creates the container but not the element)
- **Operations that can modify through aliases**: `grep { $_ = uc } @{$undef}`, `map { $_ * 2 } @{$undef}`
- **Foreach loops**: `foreach (@{$undef}) { ... }`

### When Autovivification Does NOT Occur, and throws error in `strict` mode:
- **Non-modifying operations**: `sort @{$undef}`, `reverse @{$undef}`
- **Rvalue dereferencing**: `my @list = @{$undef}`, `my %hash = %{$undef}`
- **Scalar context**: `my $count = @{$undef}`

### Examples:
```perl
# These autovivify (create the data structure):
my $x;
$x->[0] = 'hello';        # $x becomes []
push @{$x}, 'world';      # works, autovivifies

my $y;
$y->{name} = 'Alice';     # $y becomes {}
$y->{age}++;              # autovivifies element

# These throw "Can't use an undefined value as an ARRAY/HASH reference":
my $z;
my @sorted = sort @{$z};  # ERROR
my @reversed = reverse @{$z};  # ERROR
my @copy = @{$z};         # ERROR
```

---

## Scalars
- ✅  **`my` variable declaration**: Local variables can be declared using `my`.
- ✅  **`our` variable declaration**: Global variables can be declared using `our`.
- ✅  **`local` variable declaration**: Dynamic variables are implemented.
- ✅  **`state` variable declaration**: State variables are implemented. State variables are initialized only once.
- ✅  **Declared references**: `my \$x`, `my(\@arr)`, `my(\%hash)` are implemented.
- ✅  **Variable assignment**: Basic variable assignment is implemented.
- ✅  **Basic types**: Integers, doubles, strings, v-strings, regex, CODE, undef, and references are supported.
- ✅  **String Interpolation**: Both array and scalar string interpolation are supported.
- ✅  **String Interpolation escapes**: Handles escape sequences like `\n`, `\N{name}`, `\Q`, `\E`, `\U`, `\L`, `\u`, `\l` within interpolated strings.
- ✅  **String numification**: Strings can be converted to numbers automatically.
- ✅  **Numbers with underscores**: Numbers with underscores (e.g., `1_000`) are supported.
- ✅  **Numbers in different bases**: Numbers in binary, hex, octal: `0b1010`, `0xAA`, `078`.
- ✅  **Infinity, -Infinity, NaN**: Special number values are implemented.
- ✅  **Hexadecimal floating point**: Numbers like 0x1.999aP-4 are supported.
- ✅  **References**: References to variables and data structures are supported.
- ✅  **Autovivification**: Autovivification is implemented.
- ✅  **File handles**: Support for file handles is implemented.
- ✅  **`local` special cases**: `local` is implemented for typeglobs and filehandles.
- ✅  **Typeglob as hash**: `*$val{$k}` for `SCALAR`, `ARRAY`, `HASH`, `CODE`, `IO` is implemented.
- ✅  **Use string as a scalar reference**: Support for scalar references from strings is implemented.
- ✅  **Tied Scalars**: Support for tying scalars to classes is implemented. See also [Tied Arrays](#arrays-hashes-and-lists), [Tied Hashes](#arrays-hashes-and-lists), [Tied Handles](#io-operations).
- ✅  **Taint checks**: `-T` marks external inputs, propagates taint through
  scalar and regular-expression operations, supports capture-based untainting,
  and rejects tainted values at security-sensitive operations. Supported by
  both JVM and interpreter backends. `-t` uses the same taint propagation but
  reports unsafe uses as warnings instead of rejecting them.
- ✅ **Localized typeglob identity**: Whole-glob localization installs a
  temporary glob and restores the outer binding and selected-handle lookup.
  Direct subroutine calls resolve through the localized CODE slot while the
  scope is active. Focused coverage includes `local_glob_filehandle.t`,
  `selected_glob_localization_restores_io.t`, and
  `issue_2305_localized_typeglob_direct_call.t` in `src/test/resources/unit`.
- ✅ **Custom variable attributes** use the package's `MODIFY_SCALAR_ATTRIBUTES`,
  `MODIFY_ARRAY_ATTRIBUTES`, and `MODIFY_HASH_ATTRIBUTES` hooks.

---

## Objects
- ✅  **Objects**: Creating classes and method call syntax are implemented.
- ✅  **Object operators**: `ref` and `bless`
- ✅  **Special variables**: `@ISA` is implemented.
- ✅  **Multiple Inheritance**: C3 method resolution is implemented.
- ✅  **Method caching**: Method resolution is cached.
- ✅  **Version check**: Method `VERSION ( [ REQUIRE ] )` is implemented.
- ✅  **Inheritance**: `SUPER::method` is implemented.
- ✅  **Autoload**: `AUTOLOAD` mechanism is implemented; `$AUTOLOAD` variable is implemented.
- ✅  **`class`**: `class` keyword fully supported with blocks.
- ✅  **Indirect object syntax** indirect object syntax is implemented.
- ✅  **`:isa`**: Class inheritance with version checking is implemented.
- ✅  **`method`**: Method declarations with automatic `$self`.
- ✅  **`field`**: Field declarations with all sigils supported.
- ✅  **`:param`**: Constructor parameter fields fully working.
- ✅  **`:reader`**: Reader methods with context awareness.
- ✅  **`ADJUST`**: `ADJUST` blocks with field transformation work.
- ✅  **Constructor generation**: Automatic `new()` method creation.
- ✅  **Field transformation**: Fields become `$self->{field}` in methods.
- ✅  **Lexical method calls**: `$self->&priv` syntax is implemented.
- ✅  **Object stringification**: Shows OBJECT not HASH properly.
- ✅  **Field defaults**: Default values for fields work.
- ✅  **Field inheritance**: Parent class fields are inherited.
- ✅ **`__CLASS__`** resolves to the active class in methods and field
  initializer expressions, including inherited methods and initializers.
- ✅ **Constructor parameter validation**: Generated class constructors reject
  unknown parameters; focused coverage includes
  `src/test/resources/unit/class_unknown_constructor_parameter.t`.
- ✅  **Moose / Class::MOP**: Moose 2.4000 is bundled.
  Upstream Moose tests pass ~99%; DBIx::Class (installed via `jcpan`)
  passes 100%. See
  [bundled modules](bundled-modules.md#moose--classmop).
- ✅  **`DESTROY`**: Destructor methods with selective reference counting.

---

## Operators

### Arithmetic and Comparison
- ✅  **Simple arithmetic**: Operators like `+`, `-`, `*`, and `%` are supported.
- ✅  **Numeric Comparison operators**: Comparison operators such as `==`, `!=`, `>`, `<`, etc., are implemented.
- ✅  **Chained operators**: Operations like `$x < $y <= $z` are implemented.
- ✅  **defined-or**: `//` operator.
- ✅  **low-precedence-xor**: `^^` and `^^=` operator.

### String Operators
- ✅  **String concat**: Concatenation of strings using `.` is supported.
- ✅  **String Comparison operators**: String comparison operators such as `eq`, `ne`, `lt`, `gt`, etc., are implemented.
- ✅  **`q`, `qq`, `qw`, `qx` String operators**: Various string quoting mechanisms are supported.
- ✅  **Scalar string and math operators**: `quotemeta`, `ref`, `undef`, `log`, `rand`, `oct`, `hex`, `ord`, `chr`, `int`, `sqrt`, `cos`, `sin`, `exp`, `atan2`, `lc`, `lcfirst`, `uc`, `ucfirst`, `chop`, `fc`, `index`, `rindex`, `prototype`.
- ✅  **`join`**: Join operator for combining array elements into a string is supported.
- ✅  **`sprintf`**: String formatting is supported.
- ✅  **`substr`**: Substring extraction is implemented.
- ✅  **Lvalue `substr`**: Assignable Substring extraction is implemented.
- ✅  **`chomp`**: `chomp` is implemented.

### Bitwise Operators
- ✅  **Bitwise operators**: Bitwise operations like `~`, `&`, `|`, `^`, `~.`, `&.`, `|.`, `^.`, `<<`, and `>>` are supported.
- ✅  **Bitwise operators**: Bitwise integer and string operations are implemented.
- ✅  **Bitwise operators return unsigned**: Emulate unsigned integers.
- ✅  **Vectors**: `vec` is implemented.
- ✅  **Lvalue `vec`**: Assignable `vec` is implemented.

### List and Array Operators
- ✅  **`grep`, `map`, `sort`**: List processing functions are implemented.
- ✅  **`pack` and `unpack` operators**: `pack` and `unpack` are implemented.

### Other Operators
- ✅  **Autoincrement, Autodecrement; String increment**: Increment and decrement operators, including for strings, are implemented.
- ✅  **Time-related functions**: `time`, `times`, `gmtime`, `localtime` are implemented.
- ✅  **`crypt` operator**: `crypt` is implemented.
- ✅  **`study`, `srand`**: `study`, `srand` are implemented.
- ✅  **`sleep`**: `sleep` is implemented. It takes fractional seconds.
- ✅  **`alarm`**: `alarm` is implemented with `$SIG{ALRM}` signal handling support.
- ✅  **`stat`**: `stat`, `lstat` are implemented. Some fields are not available in JVM and return `undef`.

---

## Arrays, Hashes, and Lists
- ✅  **Array, Hash, and List infrastructure**: Basic infrastructure for arrays, hashes, and lists is implemented.
- ✅  **List assignment**: Supports list assignment like `($a, undef, @b) = @c`.
- ✅  **`my LIST`**: Declaration of lists using `my` is supported.
- ✅  **Autoquote before `=>`**: Autoquoting before `=>` is implemented.
- ✅  **Select an element from a list**: Indexing into lists is supported.
- ✅  **List subscripts**: like: `(stat($file))[8]`
- ✅  **Taking References of a List**: like: `\(1,2,3)`
- ✅  **List assignment in scalar context**: List assignment in scalar context returns the number of elements produced by the expression on the right side of the assignment
- ✅  **`$#array`**: Operator for array count is implemented.
- ✅  **`scalar`**: Operator to get scalar value is implemented.
- ✅  **Array dereference**: Dereferencing arrays using `@$x`.
- ✅  **Hash dereference**: Dereferencing hashes using `%$x`.
- ✅  **Dereference with $$var{...}**: Dereferencing using `$$var{...}` and `$$var[...]` is implemented.
- ✅  **Basic Array Operations**: `push`, `unshift`, `pop`, `shift`, `splice`, `reverse` are implemented.
- ✅  **Slices**: Array and Hash slices like `@array[2, 3]`, `@hash{"a", "b"}` and `%hash{"a", "b"}` are implemented.
- ✅  **Array literals**: Array literals are supported.
- ✅  **Basic Hash Operations**: `keys`, `values`, `delete`, `exists`, `each` are implemented.
- ✅  **Hash literals**: Hash literals are supported.
- ✅  **List operator `..`**: List constructors are implemented.
- ✅  **Flip-flop operator `..` and `...`**: The flip-flop operators are implemented.
- ✅  **`$#array`**: Lvalue array count is implemented: `$#{$sl} = 10`.
- ✅  **Array exists**: `exists` for array indexes is implemented.
- ✅  **Array delete**: `delete` for array indexes is implemented.
- ✅  **Tied Arrays**: Tied arrays are implemented. See also [Tied Scalars](#scalars), [Tied Hashes](#arrays-hashes-and-lists), [Tied Handles](#io-operations).
- ✅  **Tied Hashes**: Tied hashes are implemented. See also [Tied Scalars](#scalars), [Tied Arrays](#arrays-hashes-and-lists), [Tied Handles](#io-operations).
- ✅ **Restricted hashes**: `Hash::Util` enforces allowed-key access and
  supports key/value/hash locking, unlocking, and restriction inspection.

---

## Subroutines
- ✅  **Subroutine hoisting**: Invoking subroutines before their actual declaration in the code.
- ✅  **Anonymous subroutines with closure variables**: Anonymous subs and closures are supported.
- ✅  **Return from inside a block**: Return statements within blocks work correctly.
- ✅  **Assigning to a closure variable mutates the variable in the original context**: Closure variable mutation is implemented.
- ✅  **`@_` contains aliases to the caller variables**: The `@_` array reflects caller arguments correctly.
- ✅  **Named subroutines**: Support for named subroutines is implemented.
- ✅  **Calling context**: `wantarray` is implemented.
- ✅  **exists**: `exists &sub` is implemented.
- ✅  **defined**: `defined &sub` is implemented.
- ✅  **CORE namespace**: `CORE` is implemented.
- ✅  **CORE::GLOBAL namespace**: `CORE::GLOBAL` and core function overrides are implemented.
- ✅  **alternate subroutine call syntax**: `&$sub`, `&$sub(args)` syntax is implemented.
- ✅  **Subroutine prototypes**: Prototypes `$`, `@`, `%`, `&`, `;`, `_`, `+`, `*`, `\@`, `\%`, `\$`, `\[@%]`, empty string and undef are supported.
- ✅  **Subroutine signatures**: Formal parameters are implemented.
- ✅  **`lvalue` subroutines**: Subroutines with attribute `:lvalue` are supported.
- ✅  **`Forcing main package`**: Identifiers starting with `::` are in `main` package.
- ✅  **Lexical subroutines**: Subroutines declared `my`, `state`, or `our` are supported.
- ✅ **Subroutine attributes** support `:lvalue`, `:prototype`, and custom
  attributes via `MODIFY_CODE_ATTRIBUTES` and `FETCH_CODE_ATTRIBUTES`.
  Custom CODE hooks receive the `attributes::import` caller frame required
  by lexical handlers.
- ✅  **CORE operator references**: `\&CORE::X` returns callable CODE refs for built-in functions with correct prototypes: `my $r = \&CORE::length; $r->("hello")`

---

## Regular Expressions

The native regex implementation is complete across the capability families
listed below. All selected direct and threaded regex files in the
[2026-10-03 default-mode core run](testing.md#core-suite-snapshot-2026-10-03)
completed without unexpected failures. That result retains skips and TODOs
and does not imply unlimited recursion or identical diagnostics for every
malformed pattern.

All production matching uses the vendored Joni fork through `RuntimeRegex` and
`JoniRegexPattern`. Status below means the named behavior is demonstrated by
integrated source and focused tests; exact diagnostic wording and delivery
validation are recorded separately.

The capability families below are reconciled against the current
`perlreref`, `perlrecharclass`, `perlrequick`, `perlrepository`, `perlre`,
`perlretut`, and `perlrebackslash` PODs. The generated inventory and its focused
evidence map live in
[`dev/regex/tools/regex_pod_capability_map.json`](../../dev/regex/tools/regex_pod_capability_map.json);
documentation-only POD material is not treated as a language capability. The
backticked names in the first column are stable semantic identities, and the
boundary column records narrower diagnostic or representation differences.

### Reading regex support

Each matrix row names the focused tracked tests that demonstrate the listed
behavior. `dev/architecture/regex.md` explains the ownership boundary between
Perl source policy, the runtime adapter, and the maintained Joni fork; the
callout-fork design records its runtime-neutral contract.

| Family | Status | Supported behavior and evidence | Boundary |
|---|---|---|---|
| `operations-interpolation-state` | ✅ | `qr//`, `m//`, `s///`, `split`, interpolation, `/g`, `/c`, `pos`, `\G`, match offsets, and Perl match variables; `RuntimeRegex.java`, `regex_g_pos.t`. | `$^N` follows capture-close order rather than `$+`'s highest numbered active capture. Read-only `@{^CAPTURE}` starts with `$1`, excludes the whole-match slot, and preserves `undef` for nonparticipating groups. Full-corpus parity remains a separate release gate. |
| `modifiers-quoting` | ✅ | Direct and scoped modifiers, comments, quoting, delimiters, byte/Unicode provenance, and lexical `re` defaults; `RegexFlags.java`, `RegexQuoteMeta.java`, `regex_xx.t`. | Lexical state covers `strict`, `eval`, `taint`, debug modes, `/a`, `/aa`, `/d`, `/i`, `/l`, `/m`, `/n`, `/p`, `/s`, `/u`, `/x`, and `/xx`, including explicit-charset precedence, selective `no re '/flags'`, and nested restoration. `enhanced_xx` is a distinct capability below. |
| `atoms-quantifiers-ordinary-classes` | ✅ | Ordinary atoms, anchors, groups, quantifiers, classes, atomic groups, and ordinary `\K`; `JoniRegexPattern.java`, `Parser.java`, `regex_atomic_group.t`, `joni_keep_progress.t`. | Alarm-backed pathological matching remains interruptible (`perl73464_alarm_interrupt.t`). Exact malformed-pattern wording is tracked under diagnostics; direct `\K` in lookaround has its own identity below. |
| `escapes-numeric-forms-references` | ✅ | Control, octal, hexadecimal, named, absolute, relative, and named-reference forms are parsed by Joni; `Lexer.java`, `numeric_escape_underscores.t`. | Exact `re 'strict'` presentation and values outside the ordinary Unicode/signed-scalar representation retain narrower differences. |
| `unicode-properties-names-class-algebra` | ✅ | Generated properties and aliases, `\p`/`\P`, deferred user properties, named characters and sequences, `(?[...])`, and property-value wildcards execute through Joni resolver hooks; `UnicodeResolver.java`, `unicode_all_property.t`. | Some unknown/restricted-name diagnostics differ. Generated-data provenance is recorded separately and does not by itself seal a release artifact. |
| `captures-names-branch-reset-backreferences` | ✅ | Named and numbered captures, duplicate names, branch reset, references, `/n`, `$^N`, and `@{^CAPTURE}`; `Regex.java`, `branch_reset_capture_semantics.t`. | Malformed-reference wording is a diagnostic boundary, not a second matcher path. |
| `lookarounds-alpha-aliases` | ✅ | Positive and negative lookahead, fixed and bounded lookbehind, nested assertions, and alpha aliases; `Analyser.java`, `extended_unicode_lookbehind.t`. | Supported width and capture rules are enforced by Joni. Direct `\K` is classified separately. |
| `direct-keep-in-lookaround` | `documented-divergence` | Joni rejects direct `\K` inside positive and negative lookahead and lookbehind, matching the exact selected Perl v5.45.3 executable; ordinary `\K` and called-subpattern behavior remain covered separately. | Current Perl reports `\K not permitted in lookahead/lookbehind` for all four direct forms. The contrary POD sentence is an upstream POD/executable divergence, not a missing or partial PerlOnJava capability. |
| `calls-recursion-define-conditions` | ✅ | Whole-pattern and subpattern calls, recursion, `DEFINE`, capture/assertion/recursion conditions, and branch-reset calls; `Parser.java`, `recursive_patterns.t`. | Engine depth ceilings and malformed-condition diagnostics remain explicit limits. |
| `code-groups-dynamic-programs` | ✅ | Parser-created callbacks, callback conditions, and dynamic programs execute as matcher-local Joni callouts and resumable continuations; `RuntimeRegex.java`, `dynamic_patterns.t`. | Runtime text requires lexical `use re 'eval'`; untrusted interpolated callback text never acquires executable provenance. |
| `control-verbs-marks` | ✅ | ACCEPT, failure, pruning, skipping, THEN, COMMIT, marks, `$REGMARK`, and `$REGERROR`; `Regex.java`, `perl_control_verbs.t`. | Optimizer facts yield where matcher control flow requires it; performance acceptance is separate. |
| `script-runs` | ✅ | Ordinary and atomic script runs, Script_Extensions, Japanese and Unknown handling, digit-set rules, backtracking, and nested ACCEPT boundaries; `Parser.java`, `script_run_accept_boundary.t`. | Joni owns grammar, scoped execution, completion, atomicity, and unwind; PerlOnJava supplies the runtime-neutral script predicate. |
| `warnings-diagnostics-debug` | ✅ | Source-positioned compile events, `re 'strict'`, lexical debug modes, native facts, and warning policy; `RegexDiagnosticFormatter.java`, `native_compile_diagnostics.t`, `anyof_posix_provenance_contract.t`. | Debug labels are presentation over compiled Joni facts, including locale-sensitive `ANYOFL` extended-class singletons. Implemented event routing does not promise byte-identical wording for every malformed pattern. |
| `custom-c-regex-engine` | N/A | Perl's internal C `regexp_engine` ABI is not applicable on the JVM. | PerlOnJava exposes its maintained Joni engine only; it does not provide a host-defined engine protocol. |
| `enhanced-xx` | ✅ | Lexical `feature 'enhanced_xx'` enables native Joni `/xx` class whitespace/comment parsing and Perl warning policy; `StringParser.java`, `Lexer.java`, `enhanced_xx.t`, `enhanced_xx_corrections.t`. | The feature affects `/xx`, is independently scoped across nested blocks and string `eval`, ignores ASCII TAB through CR plus SPACE inside classes, and preserves byte NEL and U+0085/U+200E/U+200F/U+2028/U+2029 as members. |

### Known regex boundaries

Restricted-name/property diagnostics, source positions, malformed-input
wording, recursion depth, overflow, and internal representation can differ at
the boundaries identified above. Perl's internal C `regexp_engine` ABI is not
applicable on the JVM. Direct `\K` in lookaround follows the current Perl
executable's rejection even though one POD sentence describes it as allowed.

The current source-level architecture is described in
[`dev/architecture/regex.md`](../../dev/architecture/regex.md) and the
runtime-neutral callback contract in
[`docs/design/joni-callout-fork.md`](../design/joni-callout-fork.md). Delivery
validation is recorded in the regex implementation plan rather than duplicated
in this capability matrix.


## Statements and Special Operators
- ✅  **Context void, scalar, list**: Contexts for void, scalar, and list are supported.
- ✅  **`if`/`else`/`elsif` and `unless`**: Conditional statements are implemented.
- ✅  **3-argument `for` loop**: The `for` loop with three arguments is supported.
- ✅  **`foreach` loop**: The `foreach` loop is implemented.
- ✅  **`while` and `until` loop**: `while` and `until` loops are supported.
- ✅  **`if` `unless` Statement modifiers**: Conditional modifiers for `if` and `unless` are implemented.
- ✅  **`while` `until` Statement modifiers**: Loop modifiers for `while` and `until` are supported.
- ✅  **`while` `until` Statement modifiers**: `last`, `redo`, `next` give an error `Can't "last" outside a loop block`.
- ✅  **`for` `foreach` Statement modifiers**: Loop modifiers for `for` and `foreach` are implemented.
- ✅  **`continue` blocks**: `continue` blocks in looks are implemented.
- ✅  **`try`/`catch`** try-catch is supported; `Syntax::Keyword::Try` also supports
  finally-only blocks and ordered typed catches with `isa` and `=~` predicates.
- ✅  **`eval` string with closure variables**: String eval resolves lexicals used
  only by generated functions and nested callbacks, including overloaded
  expressions.
- ✅  **`eval` string sets `$@` on error; returns `undef`**: `eval` sets `$@` on error and returns `undef`.
- ✅  **`eval` block**: `eval` blocks are implemented.
- ✅  **`do` block**: `do` blocks are supported.
- ✅  **`do` file**: File execution using `do` is implemented.
- ✅  **`do \&subroutine`**: is implemented.
- ✅  **`print` operators**: `print`, `printf` and `say` statements are implemented, with support for file handles.
- ✅  **`printf` and `sprintf`**: String formatting is implemented.
- ✅  **Short-circuit and, or**: Short-circuit logical operators are supported.
- ✅  **Low-precedence/high precedence operators**: Logical operators like `not`, `or`, `and`, `xor` are supported.
- ✅  **Ternary operator**: The ternary conditional operator is implemented.
- ✅  **Compound assignment operators**: Compound assignment operators are implemented.
- ✅  **`package` declaration**: `package BLOCK` is also supported.
- ✅  **Typeglob operations**: Operations like `*x = sub {}`, `*x = \@a`, `*x = *y` are supported.
- ✅  **Code references**: Code references like `\&subr`, `\&$subname`, `\&{$subname}`, are implemented.
- ✅  **Special literals**: `__PACKAGE__`, `__FILE__`, `__LINE__`
- ✅  **`die`, `warn` operators**: `die`, `warn` are supported.
- ✅  **`die` related features**: `$SIG{__DIE__}`, `$SIG{__WARN__}`
- ✅  **`die` with object**: `PROPAGATE` method is supported.
- ✅  **`exit`**: `exit` is supported.
- ✅  **`kill`**: `kill` is supported.
- 🟡 **`waitpid`**: Supported for managed child processes; this is not a
  general replacement for native process waiting. Perl preserves the
  distinction between a child that exits with status 129 and one terminated
  by SIGHUP. Java's `Process` API exposes both as status 129, so PerlOnJava
  reports either case as a normal exit 129 on its managed-child path. This
  also affects `IPC::Open3` consumers such as `System::Command` (#1715).
- ✅  **`utime`**: `utime` is supported.
- ✅  **`umask`**: `umask` is supported.
- ✅  **`chown`**: `chown` is supported.
- ✅  **`readlink`**: `readlink` is supported.
- ✅  **`link`, `symlink`**: link is supported.
- ✅  **`rename`**: `rename` is supported.
- ✅  **`require` operator**: The `require` operator implemented; version checks are implemented.
- ✅  **`require` operator**: `pmc` files are supported.
- ✅  **`use` and `no` statements**: Module imports and version check via `use` and `no` are implemented; version checks are implemented. `use` arguments are executed at compile-time. Syntactically empty lists skip `import`, while a conditional expression that evaluates to an empty list still requests default exports.
- ✅  **`use version`**: `use version` enables the corresponding features, strictures, and warnings.
- ✅  **Import methods**: `import` and `unimport` are implemented.
- ✅  **`__SUB__`**: The `__SUB__` keyword is implemented.
- ✅  **`BEGIN` block**: `BEGIN` special block is implemented.
- ✅  **`END` block**: `END` special block is implemented.
- ✅  **`INIT`**: special block is implemented.
- ✅  **`CHECK`**: special block is implemented.
- ✅  **`UNITCHECK`**: special block is implemented.
- ✅  **Labels**: Labels are implemented.
- ✅  **Here-docs**: Here-docs for multiline string literals are implemented.
- ✅  **Preprocessor**: `# line` directive is implemented.
- ✅  **`glob`**: `glob` operator is implemented.
- ✅  **`<>`**: `<>` operator is implemented.
- ✅  **`<$fh>`**: `<$fh>` and `<STDIN>` operators are implemented.
- ✅  **`<ARGV>`**: `ARGV` and $ARGV are implemented.
- ✅  **`<*.*>`**: `<*.*>` glob operator is implemented.
- ✅  **End of file markers**: Source code control characters `^D` and `^Z`, and the tokens `__END__` and `__DATA__` are implemented. `__END__` stops source parsing even when same-line text follows.
- ❌  **Startup processing**: processing `$sitelib/sitecustomize.pl` at startup is not enabled.
- ✅  **Smartmatch operator**: `~~` and `given`/`when` behavior is supported on both backends. See the rerunnable [audit probe](../../dev/tools/feature-audit/remaining_semantics.t).
- ✅  **File test operators**: `-R`, `-W`, `-X`, `-O` (for real uid/gid), this implementation assumes that the real user ID corresponds to the current user running the Java application.
- ✅ **File test operators**: `-t` checks terminal handles; an omitted argument
  defaults to `STDIN`.
- 🟡 **File test operators**: `-p`, `-S`, `-b`, `-c`, `-u`, `-g`, and `-k`
  use native stat mode bits where available. Fallbacks without native stat
  remain approximations based on paths or Java permissions.
- ✅  **File test operators**: `-T` and `-B` (text/binary check) are implemented using a heuristic similar to Perl's approach.
- ✅  **File test operators**: Time-based operators (`-M`, `-A`, `-C`) return the difference in days as a floating-point number.
- ✅  **File test operators**: Using `_` as the argument reuses the last stat result.
- ✅  **File test operators**: Support stacked file test operators.
- ✅  **Directory operators**: `readdir`, `opendir`, `closedir`, `telldir`, `seekdir`, `rewinddir`, `mkdir`, `rmdir`, `chdir`.
- ✅  **`for` loop variable**: The `for` loop variable is aliased to list elements.
- ✅  **`for` loop variable**: Iterate over multiple values at a time is implemented.
- ✅  **`for` loop variable**: You can use fully qualified global variables as the variable in a for loop.
- ✅  **loop control operators**: `next LABEL`, `last LABEL`, `redo LABEL` with literal labels are implemented, including non-local control flow (jumping from subroutines to caller's loops).
- ✅  **`goto` operator**: `goto LABEL` with literal labels and `goto EXPR` with dynamic expressions are implemented.
- ✅  **`goto &name`**: Tail call optimization with trampoline is implemented.
- ✅  **`goto __SUB__`**: Recursive tail call is implemented.
- ✅  **loop control operators**: `next EXPR`, `last EXPR`, `redo EXPR` with dynamic expressions (e.g., `$label = "OUTER"; next $label`) are implemented.
- ✅  **setting `$_` in `while` loop with `<>`**: automatic setting `$_` in `while` loops is implemented.
- ✅  **`do BLOCK while`**: `do` executes once before the conditional is evaluated.
- ✅  **`...` ellipsis statement**: `...` is supported.
- ✅  **`system` operator**: `system` is implemented.
- ✅  **`exec` operator**: `exec` is implemented.
- ✅  **User/Group operators, Network info operators**: `getlogin`, `getpwnam`, `getpwuid`, `getgrnam`, `getgrgid`, `getpwent`, `getgrent`, `setpwent`, `setgrent`, `endpwent`, `endgrent`, `gethostbyname`, `gethostbyaddr`, `getservbyname`, `getservbyport`, `getprotobyname`, `getprotobynumber`.
- ✅  **Network enumeration operators**: `endhostent`, `endnetent`, `endprotoent`, `endservent`, `gethostent`, `getnetbyaddr`, `getnetbyname`, `getnetent`, `getprotoent`, `getservent`, `sethostent`, `setnetent`, `setprotoent`, `setservent`.
- 🟡 **System V IPC operators**: `msgctl`, `msgget`, `msgrcv`, `msgsnd`,
  `semctl`, `semget`, `semop`, `shmctl`, `shmget`, `shmread`, and `shmwrite`
  use runtime-local Java storage. They do not expose operating-system System V
  IPC objects shared with external processes.
- ✅ **`format`/`write`**: Argument lines execute Perl expressions, including
  side effects, tied values, and active lexical captures. Active-format (`$~`)
  selection, pagination, `^` consumption, and continuation pictures are
  implemented. Focused coverage includes `format_argument_line_execution.t`,
  `format_active_lexical.t`, `format_unavailable_lexical_shadow.t`, and
  `format_continuation_ellipsis.t` in `src/test/resources/unit`; the selected
  core run also completes `comp/form_scope.t`.
- ✅  **`formline` operator**: `formline` and `$^A` accumulator variable are implemented.

---

## I/O Operations

### Basic I/O Operators
- ✅  **`open`**: File opening is implemented with support for:
  - 2-argument forms: `<-`, `-`, `>-`, `filename`
  - 3-argument forms with explicit modes
  - In-memory files
  - Command pipes such as `open $fh, '-|', @cmd` and `open $fh, '|-', @cmd`.
  - 🟡 Commandless pipe opens such as `open $fh, '-|'` and `open $fh, '|-'`
    support common fork-open patterns through `exec` interception or replay
    in a child JVM. Replay can repeat work performed before the `open`.
    See the [fork emulation plan](../../dev/design/fork_open_emulation.md)
    for the existing pipe-open strategies.
  - ✅ file descriptor duplication modes: `<&`, `>&`, `<&=`, `>&=` (duplicate existing file descriptors)

- ✅  **`readline`**: Reading lines from filehandles
  - ✅  Paragraph mode ($/ = '' - empty string)
  - ✅  Record length mode ($/ = \2, $/ = \$foo where $foo is a number)
  - ✅  Slurp mode ($/ = undef)
  - ✅  Multi-character string separators ($/ = "34")

- ✅  **`sysopen`**: File opening.
- ✅  **`eof`**: End-of-file detection
- ✅  **`close`**: Closing filehandles
- ✅ **Lexical filehandle cleanup** flushes buffered writes and closes
  descriptors for ordinary files when the last lexical handle goes out of
  scope on both backends.
  See the [scope probe](../../dev/tools/feature-audit/autoclose_scope.t) and
  [descriptor probe](../../dev/tools/feature-audit/autoclose_fd.t).
- ✅ **Anonymous filehandle ownership** follows returned scalar values and
  filehandles stored through methods or attributes while their aliases remain
  in use. See `lazy_trace_filehandle_lifetime.t` and
  `psgi_response_raw_filehandle_transfer.t`.
- ✅  **`unlink`**: File deletion
- ✅  **`readpipe`**: Command output capture
- ✅  **`fileno`**: File descriptor retrieval
- ✅  **`getc`**: Character reading
- ✅  **`read`**: Block reading with length specification
- ✅  **`tell`**: Current file position
- ✅  **`select`**: `select(filehandle)` for default output selection
- ✅  **`select`**: `select(undef,undef,undef,$time)` for sleep function
- ✅  **`seek`**: File position manipulation.
- ✅  **`chmod`**: File permissions.
- ✅  **`sysread`**
- ✅  **`syswrite`**
- ✅  **Tied Handles**: Tied file handles are implemented. See also [Tied Scalars](#scalars), [Tied Arrays](#arrays-hashes-and-lists), [Tied Hashes](#arrays-hashes-and-lists).
- ✅  **`DATA`**: `DATA` file handle is implemented.
- ✅  **`truncate`**: File truncation
- ✅  **`flock`**: File locking with LOCK_SH, LOCK_EX, LOCK_UN, LOCK_NB
- 🟡 **`fcntl`**: Native descriptor operations through Java's Foreign Function
  & Memory API, with a limited fallback when native access is unavailable.
- 🟡 **`ioctl`**: Native device operations through the Foreign Function & Memory
  API, including integer and packed-buffer arguments on supported handles.
- ✅  **`syscall`**: System calls (SYS_gethostname)

### Socket Operations
- ✅  **`socket`**: Socket creation with domain, type, and protocol support
- ✅  **`bind`**: Socket binding to addresses
- ✅  **`listen`**: Socket listening for connections
- ✅  **`accept`**: Connection acceptance
- ✅  **`connect`**: Socket connection establishment
- ✅  **`send`**: Data transmission over sockets
- ✅  **`recv`**: Data reception from sockets
- ✅  **`shutdown`**: Socket shutdown
- ✅  **`setsockopt`**: Socket option configuration
- ✅  **`getsockopt`**: Socket option retrieval
- ✅  **`getsockname`**: Local socket address retrieval
- ✅  **`getpeername`**: Remote socket address retrieval
- ✅  **`socketpair`**: Connected socket pair creation

- ✅  **`pipe`**: Internal pipe creation for inter-process communication

### I/O Layers
- ✅  **Layer support**: `open` and `binmode` support these I/O layers:
  - `:raw` - Binary mode, no translation
  - `:bytes` - Similar to :raw, ensures byte semantics
  - `:crlf` - Convert CRLF to LF on input, LF to CRLF on output
  - `:utf8` - UTF-8 encoding/decoding
  - `:unix` - Unix-style line endings (LF only)
  - `:encoding(ENCODING)` - Specific character encoding
- ✅  **Layer stacking**: Multiple layers can be combined (e.g., `:raw:utf8`)
- ✅  **Multibyte encoding support for `seek`, `tell`, `truncate`**: Representative encoded-handle positioning and truncation pass on both backends. See the [audit probe](../../dev/tools/feature-audit/multibyte_io.t); additional platform/encoding edge cases remain suitable for follow-up coverage.

### Supported Encodings
The `:encoding()` layer supports all encodings provided by Java's `Charset.forName()` method:

**Standard Charsets (guaranteed available):**
- `US-ASCII` - Seven-bit ASCII
- `ISO-8859-1` - ISO Latin Alphabet No. 1 (Latin-1)
- `UTF-8` - Eight-bit UCS Transformation Format
- `UTF-16BE` - Sixteen-bit UCS, big-endian byte order
- `UTF-16LE` - Sixteen-bit UCS, little-endian byte order
- `UTF-16` - Sixteen-bit UCS with optional byte-order mark

**Common Extended Charsets (usually available):**
- `windows-1252` - Windows Western European
- `ISO-8859-2` through `ISO-8859-16` - Various ISO Latin alphabets
- `Shift_JIS` - Japanese
- `EUC-JP` - Japanese
- `GB2312`, `GBK`, `GB18030` - Chinese
- `Big5` - Traditional Chinese
- `EUC-KR` - Korean
- `windows-1251` - Windows Cyrillic
- `KOI8-R` - Russian

---

## Namespaces and Global Variables
- ✅  **Global variable infrastructure**: Support for global variables is implemented.
- ✅  **Namespaces**: Namespace support is implemented.
- ✅  **Stash**: Stash can be accessed as a hash, like: `$namespace::{entry}`.
- ✅  **`@_` and `$@` special variables**: Special variables like `@_` and `$@` are supported.
- ✅  **Special variables**: The special variables `%ENV`, `@ARGV`, `@INC`, `$0`, `$_`, `$.`, `$]`, `$"`, `$\\`, `$,`, `$/`, `$$`, `$a`, `$b`, `$^O`, `$^V`, `$^X` are implemented.
- ✅  **Strict variables**: Punctuation-only hash names such as `%~` are accepted.
- ✅  **I/O symbols**: `STDOUT`, `STDERR`, `STDIN`, `ARGV`, `ARGVOUT` are implemented.
- ✅  **Stash manipulation**: Alternative ways to create constants like: `$constant::{_CAN_PCS} = \$const`.
- ✅  **`reset("A-Z")`** resetting global variables is implemented.
- ✅  **Single-quote as package separator**: Legacy `$a'b` style package separator is supported.
- ✅  **Runtime-owned `@_`, `$_`, and regex state**: Each ithread receives an isolated runtime snapshot.
- 🟡  **Compiler hints and warning bits**: `$^H`, `%^H`, and
  `${^WARNING_BITS}` are tracked as lexical compile-time state and snapshots
  are exposed through the extended `caller` tuple on both backends. Some
  pragma-specific mutation and exact bitmask compatibility remain incomplete.
- ✅  **`caller` operator**: `caller` returns `($package, $filename, $line)`.
  - ✅  **Extended call stack information**: the full 11-field `caller($level)` tuple and key subroutine metadata are supported on both backends. See the [caller audit probe](../../dev/tools/feature-audit/caller_fields.t).<br>
    Exact hint and bitmask values remain runtime- and pragma-dependent.
  - ✅  **Statement line numbers**: `caller`, `warn`, and `die` report the line
    Perl 5.45.4 and later assign to a statement
    ([GH #24396](https://github.com/Perl/perl5/issues/24396)). A multi-line
    call with an anonymous sub argument reports the line where the call
    starts; Perl 5.44 and earlier report the line where it ends. Tests that
    hardcode the older line need adjusting, as the bundled DBIx::Class
    distropref does for `t/storage/txn.t`.

---

## Perl Modules, Pragmas, Features

- ❌ **No direct Perl-to-Java interoperability**: PerlOnJava does not provide Perl-side mechanisms like `Inline::Java` for directly calling Java methods or instantiating Java objects from Perl code. You cannot write Perl code that directly accesses arbitrary Java libraries or JVM languages.

- ✅ **Java-implemented Perl modules via XSLoader**: However, Perl modules can load Java-implemented subroutines using the standard `XSLoader` mechanism. This allows you to:
  - Write Perl module implementations in Java that expose a Perl API
  - Use PerlOnJava's internal API to create Java classes that register themselves as Perl subroutines
  - Load these Java implementations transparently from Perl code using `XSLoader`
  
  **Example**: The DBI module demonstrates this pattern:
  - `DBI.pm` - Standard Perl module that uses `XSLoader::load('DBI')` 
  - `DBI.java` - Java implementation that registers methods like `connect`, `prepare`, `execute` as Perl subroutines
  - From Perl's perspective, it's using a normal XS module, but the implementation is actually Java code

  See [XS Compatibility](xs-compatibility.md) for a complete list of modules with Java implementations.


### Pragmas

- ✅ **strict** pragma:
  - ✅ all `use strict` modes are implemented.
  - ✅ `no strict vars`, `no strict subs` are implemented.
  - ✅ `no strict 'refs'` permits symbolic references to package variables.
    Lexical (`my`) variables cannot be accessed by symbolic name in standard
    Perl either; this is not a missing feature.
- ✅  **parent** pragma
- ✅  **base** pragma
- ✅ **autovivification 0.18**: lexical `fetch`, `exists`, `delete`, and `store`
  controls, including `warn`, `strict`, and nested scope restoration on both
  backends; see `autovivification_pragma.t` in `src/test/resources/unit`.
- ✅  **constant** pragma
- ✅  **experimental** pragma
- ✅  **if** pragma
- ✅  **lib** pragma
- ✅  **mro** (Method Resolution Order) pragma
- ✅  **vars** pragma
- ✅  **version** pragma
- ✅  **subs** pragma
- ✅ **utf8** pragma: `use utf8` and `no utf8` control lexical source decoding,
  including nested scopes and eval compilation; see `utf8_pragma.t` and
  `interpreter_begin_eval_utf8_scope.t` in `src/test/resources/unit`. Source
  literals without `use utf8` retain byte semantics in heredocs, regexes, and
  transliteration; see `byte_string_utf8_flag_regressions.t` and
  `source_regex_use_utf8_flag.t`.
- ✅ **bytes** pragma: lexical octet semantics and scope restoration are
  implemented, including byte-indexed `substr`; focused coverage includes
  `bytes_scope_interpreter.t`, `bytes_regex_substitution.t`, and
  `byte_string_utf8_flag_regressions.t` in `src/test/resources/unit`.
- ✅ **feature** pragma supports lexical feature selection and version bundles.
  Supported features include `fc`, `say`, `current_sub`, `isa`, `state`,
  `try`, `defer`, `bitwise`, `postderef_qq`, `evalbytes`, `unicode_eval`,
  `refaliasing`, `declared_refs`, `module_true`, `signatures`, `class`,
  `keyword_all`, `keyword_any`, `smartmatch`, and `switch`. Postfix
  dereferencing is available without a feature flag. See the
  [audit probe for `unicode_strings`](../../dev/tools/feature-audit/unicode_strings.t).
- ✅ **warnings** pragma: lexical categories, fatality policy, warning masks,
  and scope restoration; see [Compiler Usability](#compiler-usability).
- ✅ **attributes** pragma supports custom `MODIFY_*_ATTRIBUTES` and
  `FETCH_*_ATTRIBUTES` hooks for subroutines and variables.
- ✅ **bignum** and **bigint** support arbitrary-precision division and
  integer arithmetic, respectively, on both backends. See the
  [bignum](../../dev/tools/feature-audit/numeric_bignum.t) and
  [bigint](../../dev/tools/feature-audit/numeric_bigint.t) probes.
- ✅  **bigrat** pragma: isolated rational-arithmetic probe passes on all backends; see the [audit probe](../../dev/tools/feature-audit/numeric_bigrat.t).
- ✅  **encoding** pragma: the supported encoding pragma forms pass the native/JVM/interpreter audit batch.
- ✅  **integer** pragma: native-width arithmetic and bitwise behavior pass the native/JVM/interpreter audit batch.
- 🟡 **locale** pragma supports lexical locale hints and locale-sensitive
  regular expressions. The regex runtime uses the active `LC_CTYPE`
  setting. Other built-ins have partial locale support.
- ❌  **ops** pragma
- ✅  **re** pragma: `is_regexp`, `regexp_pattern`, `optimization`, `strict`,
  `eval`, `taint`, debug modes, and complete lexical regex defaults/cancellation.
  See [Regular Expressions](#regular-expressions) for supported flags and
  documented boundaries.
- N/A **vmsish** is a no-op on non-VMS hosts.
- ✅  **subs** pragma.
- 🚧  **builtin** pragma:
  - ✅ Implemented: `true` `false` `is_bool` `inf` `nan` `weaken` `unweaken` `is_weak` `blessed` `refaddr` `reftype` `created_as_string` `created_as_number` `stringify` `ceil` `floor` `indexed` `trim` `is_tainted`.
  - ✅ `export_lexically`.
  - ❌ Missing: `load_module`
- 🚧  **overload** pragma:
  - ✅ Implemented: `""`, `0+`, `bool`, `fallback`, `nomethod`.
  - ✅ Implemented: `!`, `+`, `-`, `*`, `/`, `%`, `int`, `neg`, `log`, `sqrt`, `cos`, `sin`, `exp`, `abs`, `atan2`, `**`.
  - ✅ Implemented: `@{}`, `%{}`, `${}`, `&{}`, `*{}`.
  - ✅ Implemented: `<=>`, `cmp`, `<`, `<=`, `>`, `>=`, `==`, `!=`, `lt`, `le`, `gt`, `ge`, `eq`, `ne`.
  - ✅ Implemented: `qr`.
  - ✅ `overload::constant` handlers for `integer`, `float`, `binary`, and `qr`.
  - ✅ Implemented: `+=`, `-=`, `*=`, `/=`, `%=`.
  - ✅ Implemented: `<>`.
  - ✅ `++`, `.`, and `=` copy-constructor behavior pass focused audit tests.
  - ✅ Implemented: `&`, `|`, `^`, `~`, `<<`, `>>`, and `.=` dispatch.
  - ✅ `-X` file-test overloading, including stacked tests; focused coverage
    includes `filetest_overload.t` in `src/test/resources/unit`.
  - 🚧 Full overload coverage remains subject to operator-specific validation;
    the entries above do not establish every mutator, string-bitwise, or
    compound-assignment form.
- ✅  **overloading** pragma: lexical enable/disable behavior passes the focused audit batch.



### Core modules

- ✅  **Benchmark** use the same version as Perl.
- ✅  **Carp**: `carp`, `cluck`, `croak`, `confess`, `longmess`, `shortmess` are implemented.
- ✅ **Config** module: advertises the JVM runtime's numeric, thread, process,
  and host capabilities; see [Advertised Runtime Configuration](#advertised-runtime-configuration).
- ✅  **threads** module: isolated create/join, identity, listing, detach,
  state inspection, child exit, errors, `async`, `yield`, and supported import
  options. See the [Perl threads reference](threads.md).
- ✅  **threads::shared** module: shared scalar/array/hash storage, including
  blessed aggregate roots and supported tied-value conversions, recursive
  lexical locks, condition variables, and supported graph cloning.
- ✅  **Thread::Queue** module: blocking, timed, nonblocking, force, limit,
  insert, extract, and error behavior.
- ✅  **Thread::Semaphore** module: blocking, timed, nonblocking, force, and
  error behavior.
- ✅  **Cwd** module
- ✅  **Data::Dumper**: use the same version as Perl.
- ✅  **DirHandle** module.
- ✅  **Dumpvalue** module.
- ✅  **Digest** module
- ✅  **Digest::MD5** module
- ✅  **Digest::SHA** module
- ✅  **Encode** module.
- ✅  **Env** module
- ✅  **Errno** module.
- ✅ **Exporter** supports `@EXPORT_OK`, `@EXPORT`, `%EXPORT_TAGS`, and
  whole-typeglob exports such as `*name`.
- ✅  **ExtUtils::MakeMaker** module: PerlOnJava version installs pure Perl modules directly.
- ✅  **Fcntl** module
- ✅  **FileHandle** module
- 🟡 **Filter::Simple and Filter::Util::Call** support `FILTER`,
  `FILTER_ONLY`, and closure and object filters registered with `filter_add`.
  `filter_read` operates on buffered, line-oriented input. See the
  [source-filter design notes](../../dev/design/source_filters.md).
- ✅  **File::Basename** use the same version as Perl.
- ✅  **File::Find** use the same version as Perl.
- ✅  **File::Spec::Functions** module.
- ✅  **File::Spec** module.
- ✅  **Getopt::Long** module.
- ✅  **HTTP::Date** module.
- 🟡  **Internals**: `Internals::SvREADONLY` enforces read-only writes.
  Code references stored in read-only scalars remain callable through indirect
  method syntax.
  `Scalar::Util::readonly` recognizes compile-time read-only values but does
  not yet recognize every scalar marked read-only at runtime.
- ✅  **IO::File** module.
- ✅  **IO::Seekable** module.
- ✅  **IO::Socket** module.
- ✅  **IO::Socket::INET** module.
- ✅  **IO::Socket::UNIX** module.
- ✅  **Socket6** compatibility module backed by the core `Socket` IPv6 implementation.
- ✅  **Net::Gen** XS compatibility bridge for the Net-ext socket modules.
- ✅  **IO::Zlib** module.
- ✅  **List::Util**: module.
- ✅  **MIME::Base64** module
- ✅  **MIME::QuotedPrint** module
- ✅  **Perl::OSType** module.
- ✅  **Scalar::Util**: `blessed`, `reftype`, `set_prototype`, `dualvar`, and numeric introspection are implemented. `Scalar::Util::Numeric` provides the `isnum` classifiers; `Scalar::Util::LooksLikeNumber` preserves the raw `looks_like_number()` result.
- ✅  **SelectSaver**: module.
- ✅ **Storable**: Reads and writes the native Perl Storable binary format
  (`pst0` magic), interoperable with system Perl in both directions.
  `STORABLE_freeze`/`STORABLE_thaw` hooks support extra references, and nested
  tied arrays, hashes, and scalars retain the correct reference depth.
  `$Storable::canonical` enables deterministic hash-key serialization; see
  [the binary-format design](../../dev/modules/storable_binary_format.md).
- ✅  **Sys::Hostname** module.
- ✅  **Symbol**: `gensym`, `qualify` and `qualify_to_ref` are implemented.
- ✅  **Term::ANSIColor** module.
- ✅  **Test** module.
- ✅  **Test::More** module.
- ✅  **Text::Balanced** use the same version as Perl.
- ✅  **Tie::Array** module.
- ✅  **Tie::Handle** module.
- ✅  **Tie::Hash** module.
- ✅  **Tie::Hash::Indexed** module, with a Java replacement for its XS backend.
- ✅  **Tie::Scalar** module.
- ✅  **Time::HiRes** module.
- ✅  **Time::UTC::Now** module, backed by `java.time.Instant`; unbounded clocks return an undefined accuracy bound as documented.
- ✅  **Time::Local** module.
- ✅  **UNIVERSAL**: `isa`, `can`, `DOES`, `VERSION` are implemented. `isa` operator is implemented.
- ✅  **URI::Escape** module.
- ✅  **Socket** module: IPv4/IPv6 socket constants and functions, including
  sockaddr packing, address presentation conversion, `getaddrinfo`, and
  `getnameinfo`.
- 🟡  **Want** compatibility subset: scalar/list/void and lvalue contexts,
  assignment RHS values, `lnoreturn`, and the non-lvalue predicates needed by
  JSONP; full op-tree introspection remains planned.
- ✅  **Email::Address::XS** compatibility subset used by Email::Sender.
- ✅  **Unicode::UCD** module.
- 🟡 **XSLoader** module: loads supported Java replacements and pure-Perl
  fallbacks; it does not load arbitrary native C/XS binaries.
- 🟡 **DynaLoader** routes `bootstrap` through `XSLoader`. Native
  shared-library and symbol lookup functions report no match.
- 🟡 **HTTP::Tiny** uses Java's `HttpClient` for HTTP and HTTPS, including
  proxy configuration. On the Java transport, a generic proxy takes
  precedence over per-scheme settings and bypasses the `no_proxy` check.
- 🟡 **POSIX** provides a Java-backed subset that includes C99 math,
  locale functions, time conversion, host-dependent file descriptor and
  terminal operations, `pathconf(_PC_PATH_MAX)`, and `setuid`/`setgid`.
- ✅ **POSIX::strptime 0.13** on 64-bit Linux and macOS, backed by libc `strptime`; Windows is unsupported.
- ✅  **Unicode::Normalize**: canonical and compatibility normalization passes the focused audit batch.
- ✅  **Archive::Tar** module.
- ✅  **Archive::Zip** module.
- ✅  **String::CRC32** module for byte strings and filehandles, including seeded checksums.
- ✅  **IPC::Open2** module.
- ✅  **IPC::Open3** module.
- ✅  **Net::FTP** module.
- ✅  **Net::Cmd** module.
- ✅  **Safe** module: permit-only and default sandbox behavior passes the focused audit batch.

### Non-core modules
- 🟡 **XML::LibXML**: Java-backed XML DOM and parser APIs, with an
  `XML::LibXML::Devel` opaque node identity bridge. XPath empty results and
  diagnostics, programmatic attribute order, canonicalization, CDATA
  serialization, and element namespace access have focused compatibility
  coverage; native libxml2 pointers, reference counts, and owner fixups are
  unavailable.
- ✅ **Guard 1.023**: Java XS replacement for `scope_guard`, guard objects,
  cancellation, and cleanup exception routing through `$Guard::DIED`.
- ✅ **Future::AsyncAwait**: native suspension, resumption, cancellation,
  signatures, `defer`, and `CANCEL` blocks. The documented upstream gate covers
  52 files and 221 assertions; see [Recently Completed](../about/roadmap.md#recently-completed).
- 🟡 **Object::Pad** uses the native class compiler for classes, fields
  (including legacy `has`), methods, inheritance, roles with `:does`,
  `:repr(HASH)`, `BUILD`, `:strict(params)`, named `ADJUST :params`, and
  field parameters and accessors, including scalar `:accessor` fields.
  The MOP subset covers a loadable `Object::Pad::MOP::Class` module, class
  lookup, `name`, `superclasses`, and `add_method`.
- ✅  **JSON::DWIW**: relaxed JSON conversion implemented over the bundled
  pure-Perl `JSON::PP` backend.
- ✅  **Class::MethodMaker**: upstream 2.25 pure-Perl accessor generator with
  portable generated-subroutine naming.
- ✅  **Taint::Runtime**: Java XS replacement for runtime taint toggling and
  scalar taint inspection.
- ✅  **String::Similarity**: Java XS replacement for Unicode-aware string
  similarity scoring.
- ✅  **Text::Markdown::Hoedown**: Java XS replacement over commonmark-java,
  including HTML, table-of-contents, extension flags, and callback renderers.
- 🟡 **Authen::PAM**: the generated CPAN Perl API loads through a Java XS
  compatibility bridge and exposes PAM constants; native conversations are
  not yet implemented and return `PAM_SYSTEM_ERR`.
- ✅  **Crypt::Blowfish**: Java XS replacement backed by the bundled
  BouncyCastle engine, including the variable key sizes and 8-byte block API
  required by `Crypt::CBC`.
- ✅  **Proc::ProcessTable**: Java XS replacement for portable process
  enumeration and common process fields through `ProcessHandle`.
- ✅  **Crypt::Twofish2**: Java XS replacement backed by BouncyCastle, with
  upstream-compatible ECB, CBC, and CFB1 modes.
- ✅  **Crypt::Rijndael**: Java XS replacement backed by the JCA AES provider,
  with upstream-compatible ECB, CBC, CFB128, OFB, and CTR modes.
- 🟡 **CryptX** provides binary and base64 helpers, functional digests and
  HMAC, PBKDF2 key derivation, and functional ChaCha20-Poly1305 through the
  Java XS bridge. Stateful objects and other cipher and key APIs remain
  incomplete.
- ✅  **Tie::Array::Packed**: Java XS replacement for packed tied-array
  storage, mutation, splicing, rotation, and binary search.
- 🟡 **B::Flags**: portable OP/SV flag names over the bundled partial `B`
  model; host-Perl allocation flags are intentionally unavailable.
- ✅  **Data::Util**: Java-backed `is_value` and `is_string` preserve the
  native module's non-vivifying scalar inspection; the rest of the upstream
  API is supplied by its pure-Perl fallback.
- ✅  **Scalar::Type** module backed by PerlOnJava scalar metadata (replaces native XS).
- ✅  **Scalar::Readonly** scalar read-only query and mutation functions are backed by Java in place of XS.
- 🟡 **Const::XS** provides `const`, recursive read-only operations, read-only
  copies, and readonly status using PerlOnJava's runtime flags. Optional
  `Import::Export` integration is not bundled.
- 🟡 **meta** provides package lookup and caller-package lookup with named-sub
  installation; glob, variable, and symbol meta-objects remain unsupported.
- 🟡 **Scope::Upper** provides `want_at` for caller-frame contexts selected by
  integer depth, including `HERE` and `UP`; non-local unwind and dynamic scope
  operations are not implemented.
- ✅ **PadWalker** supports `peek_my`, `peek_our`, `var_name`, `peek_sub`,
  `closed_over`, and `set_closed_over` using runtime-maintained lexical
  metadata on both backends.
- 🟡 **Devel::Caller** supports `caller_cv` and `caller_args`.
  `called_with` and `caller_vars` expose argument values, and
  `called_as_method` is a stub.
- 🟡 **Variable::Magic** supports wizard private-data constructors and `set`
  callbacks on scalar variables through `wizard`, `cast`, `getdata`, and
  `dispell`. Other callbacks and array/hash magic are not implemented.
- ✅ **Devel::LexAlias** aliases local and captured lexical cells through
  code references and numeric caller levels on both backends.
- ✅  **HTTP::CookieJar** module.
- ✅  **JSON** module.
- ✅  **Cpanel::JSON::XS** module (JSON::PP-backed shim; same bundled encoder/decoder stack as `JSON`).
- ✅  **Text::CSV** module.
- ✅  **TOML** module.
- ✅  **XML::Parser** module backed by JDK SAX (replaces native libexpat XS).
- ✅  **XML::LibXSLT** core transformation API backed by JDK JAXP (replaces native libxslt XS).
- ✅  **YAML::PP** module.
- ✅  **YAML** module.
- ✅  **YAML::Syck** compatibility module backed by bundled `YAML::PP`.
- ✅  **IO::Socket::SSL** module backed by Java `javax.net.ssl` SSLEngine.
- ✅  **Net::SSLeay** module backed by Java security APIs (2327 CPAN tests pass).
  `RSA_generate_key` accepts 2048–8192-bit requests, rejecting weaker and
  unbounded sizes ([CodeQL guidance](https://codeql.github.com/codeql-query-help/java/java-insufficient-key-size/));
  3072 bits provides 128-bit NIST security strength ([SP 800-57, Part 1 Rev. 5](https://csrc.nist.gov/pubs/sp/800/57/pt1/r5/final)).
- ✅  **Plack::Handler::Netty** PSGI web server with HTTP/HTTPS, streaming, 32k+ req/sec. See [Web Server Guide](../../examples/http_server_plack/README.md).

### DBI module

#### JDBC Integration
The DBI module provides seamless integration with JDBC drivers:
- Configure JDBC drivers: See [Adding JDBC Drivers](../guides/database-access.md#adding-jdbc-drivers)
- Connect to databases: See [Database Connection Examples](../guides/database-access.md#database-connection-examples)

#### Implemented Methods
- `connect`, `prepare`, `execute`
- `fetchrow_arrayref`, `fetchrow_array`, `fetchrow_hashref`, `selectrow_array`, `selectrow_arrayref`, `selectrow_hashref`
- `fetchall_arrayref`, `selectall_arrayref`, `fetchall_hashref`, `selectall_hashref`
- `rows`, `disconnect`, `err`, `errstr`, `state`, `do`, `finish`, `last_insert_id`
- `begin_work`, `commit`, `rollback`
- `bind_param`, `bind_param_inout`, `bind_col`, `bind_columns`
- `table_info`, `column_info`, `primary_key_info`, `foreign_key_info`, `type_info`
- `clone`, `ping`, `trace`, `trace_msg`
- `available_drivers`, `data_sources`, `get_info`
- `prepare_cached`, `connect_cached`

#### Database Handle Attributes
- `RaiseError`, `PrintError`, `Username`, `Password`, `Name`, `Active`, `Type`, `ReadOnly`, `Executed`, `AutoCommit`

#### Statement Handle Attributes
- `NAME`, `NAME_lc`, `NAME_uc`, `NUM_OF_FIELDS`, `NUM_OF_PARAMS`, `Database`

---

## Concurrency and Perl Threads

PerlOnJava implements Perl interpreter multiplicity and ithreads on both the JVM
compiler and bytecode interpreter backends. The complete unchanged upstream
test distributions for `threads`, `threads::shared`, `Thread::Queue`, and
`Thread::Semaphore` pass on virtual and platform Java carriers.

| Capability | Status | Notes |
|---|---|---|
| `Config` flags | ✅ | `useithreads`, `usethreads`, and `usemultiplicity` are `define`. |
| Runtime isolation | ✅ | Mutable globals, dynamic state, hints, warnings, regex state, lifecycle queues, signals, alarms, and I/O registries are runtime-owned. |
| `threads->create`, `async`, `join`, `detach` | ✅ | A child receives a snapshot; ordinary parent and child values then evolve independently. Join results are cloned back to the caller. |
| Identity and state | ✅ | `self`, `tid`, `list`, equality, running/joinable/detached checks, errors, nested threads, and child-only `threads->exit` are supported. |
| `threads::shared` | ✅ | `share`, `is_shared`, `shared_clone`, and `:shared` support scalar/array/hash graphs. Shared aggregate writes reject private references before mutation and accept references whose referents are already shared. Nested fetches use runtime-local proxy views over common backing; blessing, ties, weak views, cycles, and final destruction follow the classified shared-storage policies. Loading `threads::shared` without `threads` retains its inactive single-thread behavior. |
| `Thread::Queue` and `Thread::Semaphore` | ✅ | The unchanged upstream distributions pass their blocking, timed, nonblocking, force, limit, insert/extract, and error tests. |
| Locks and conditions | ✅ | Recursive lexical `lock`, `cond_wait`, absolute `cond_timedwait`, `cond_signal`, and `cond_broadcast` are supported. |
| Platform threads | ✅ | Explicit compatibility mode and automatic fallback for a nonzero stack-size request. |
| Virtual threads | ✅ | Java 24 launcher default; snapshot, lifecycle, shared-storage, native-callback, DBI, and Test2 gates retain platform parity. |

The clone-versus-share rule is important: ordinary references are cloned with
aliasing and cycles preserved inside the child graph, but they are not the same
storage as their parent counterparts. Values explicitly shared through
`threads::shared` retain common backing storage.

### JVM execution and resource policies

| Policy | Effect |
|---|---|
| Thread signals | `threads->kill` targets live attached children and resolves the handler inside the child runtime. Completed and detached targets are not signalable. |
| Effective stack sizing | Platform-backed children honor supported `stack_size` create/import requests. A nonzero request under the default virtual policy transparently selects a platform child. |
| Additional introspection | `threads->object` and creation-context `wantarray` are implemented. CLI shutdown reports running and finished unjoined threads; detached children are silent. |
| Native resources and callbacks | File, socket, process, native-descriptor, scalar, layered, duplicated, borrowed, directory, and standard handles have explicit inheritance policies. Net::SSLeay handles remain runtime-owned and stored callbacks bind their registering runtime. |
| Upstream suite coverage | **Four-mode release gate:** the four bundled thread distributions pass 64 files and 1,891 assertions in each backend/carrier configuration, and the five non-regex core thread files pass 849/849 in all four modes. `make test-threads-core` runs each of the twelve regex wrappers after its same-commit direct companion and rejects lost TAP, added failures or incompleteness, timeouts, and execution errors. The callout-enabled Joni engine is integrated; remaining direct regex-language gaps are tracked separately and unchanged wrappers remain preservation tests. The ecosystem gate covers pinned Test2, Storable, and Moose thread tests on both backends, DBI ownership under both backends/carriers, Net::SSLeay 61/62, and the available DBIx::Class corpus (325 files and 43,017 assertions). |
| PSGI | The default single-runtime handler advertises `psgi.multithread => \0`. A bounded opt-in pool gives every concurrent request an independent app snapshot and advertises `\1`; pool size defaults to zero. |

See the [Perl threads reference](threads.md) for behavior and test commands and
[Concurrency and runtime isolation](../../dev/design/concurrency.md) for the
maintenance contract.

---

## Features Incompatible with JVM

- ❌  **`fork` operator**: `fork` is not implemented. Calling `fork` will always fail and return `undef`.
- ✅  **`DESTROY`**: Implemented with selective reference counting on top of JVM GC. Supports cascading destruction, closure capture tracking, `weaken`/`isweak`/`unweaken`, global destruction phase, and `Internals::SvREFCNT` introspection.
- 🟡  **Perl `XS` ecosystem**: native C/XS binaries cannot run on the JVM.
  PerlOnJava supports a documented set of Java replacements loaded through
  `XSLoader` and pure-Perl fallbacks; see [XS Compatibility](xs-compatibility.md).
- ❌  **Keywords related to the control flow of the Perl program**: `dump` operator.
- 🟡  **DBM file support**: `dbmopen` and `dbmclose` are implemented with a
  PerlOnJava-native SQLite format supporting tied-hash persistence, iteration,
  binary values, deletion, clearing, existence checks, and reopen. Native
  Berkeley DB/SDBM/NDBM/GDBM file compatibility is not provided.
- 🟡  **`DB_File`**: The bundled Java provider supports the tied HASH, BTREE,
  and RECNO interfaces, byte-string persistence, cursor operations, duplicate
  B-tree values, and DBM filters. HASH and BTREE use their own SQLite format.
  RECNO uses fixed-size or delimited records in flat files. The provider
  rejects native Berkeley DB files in keyed mode and cannot return a native
  file descriptor.

---

## Optimizations

- ✅  **Cached string/numeric conversions**: Numification caching is implemented.
- ✅  **Java segment size limitation**: A workaround is implemented to Java 64k bytes segment limit.
- ✅ **Constant subroutine inlining** includes eligible constants installed
  in `BEGIN` blocks.
- ✅ **Overload metadata caching** caches operator lookup metadata by class
  and invalidates it when method resolution changes.
- ✅ **Buffered record reads** scan for single-character separators directly
  in the regular-file channel's read-ahead buffer.
- ❌  **I/O optimization**: Extract I/O buffering code (StandardIO.java) into a new layer, and add it at the top before other layers.
