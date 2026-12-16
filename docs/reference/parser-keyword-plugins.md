# Parser keyword plugins

PerlOnJava's parser has an extension point for compile-time keywords that
produce the same AST consumed by the JVM and interpreter backends. Java
integrations should use the constrained SDK in
`org.perlonjava.api.parser`. The mutable parser interfaces in
`org.perlonjava.frontend.parser` remain internal integration APIs.

## Stable Java SDK

Implement `org.perlonjava.api.parser.ParserModuleProvider` and register the
class in
`META-INF/services/org.perlonjava.api.parser.ParserModuleProvider`. The
provider receives its module name, a lexical enable/disable flag, string
import arguments, and a `ParserExtensionContext`. Use that context to register
or remove keyword handlers; it does not expose the live `Parser`. Its methods
are valid only while `apply` is running.

`ParserKeywordHandler` receives a `KeywordParseContext` for one callback. The
context exposes immutable token views, whitespace-aware lookahead and
consumption, `expect`, normal Perl expression parsing, literal node helpers,
and source-located errors. The context expires when the callback returns and
must not be retained. Returning `null` from `parseExpression` declines the
keyword; the core parser restores the token cursor before ordinary identifier
parsing. A statement handler must consume the complete syntax it owns.

The contract is versioned as API version `1`. Its supported types and method
semantics are the compatibility boundary; the legacy interfaces documented
below do not receive that guarantee. The result type is the public AST `Node`
interface. Plugins can return a node from `parseExpression` or use the literal
helpers; AST implementation constructors remain internal.

This SDK supports Java service providers. It does not load Perl-level plugin
modules or provide source rewriting and token insertion.

## Plugin contract

The following lower-level interfaces are retained for bundled integrations
and existing embedders; they are not the stable SDK.

Implement `ParserKeywordPlugin` and register it under the keyword text. At a
statement boundary, `parse(Parser parser, String keyword)` receives the live
parser with `parser.tokenIndex` at the keyword. It must consume the tokens that
belong to its declaration and return ordinary AST nodes. A malformed
declaration should use the parser's source-aware diagnostic methods.

`parseExpression` is an optional hook for keywords that can also appear in
expression position. Return `null` when the keyword does not begin an
expression there; the parser then continues with normal identifier handling.
The statement hook is invoked only for a registered keyword and is expected to
return a node or report a parse error.

The interface is defined in
[`ParserKeywordPlugin.java`](../../src/main/java/org/perlonjava/frontend/parser/ParserKeywordPlugin.java).
`Parser.registerKeywordPlugin` and `removeKeywordPlugin` update the active
`ScopedSymbolTable`, so registrations follow lexical parser scopes.

## Module providers and lexical scope

`ParserExtensionRegistry` maps a module name to a provider callback. The
statement parser invokes that provider when it compiles `use Module` or
`no Module`; the callback registers or removes its keyword names in the
current lexical scope. Java integrations can register a provider with
`ParserExtensionRegistry.registerModuleProvider`. A provider receives the
parser, an enabled flag, and import arguments; it should remove its keywords
when disabled. Nested blocks and `eval` use the parser's existing scope and
snapshot behavior.

This registration hook and `ParserKeywordPlugin` are experimental embedding
interfaces. They expose the live parser and do not provide binary compatibility
guarantees. In expression position, a callback that returns `null` declines
the keyword, and any cursor changes made by that callback are discarded before
ordinary identifier parsing continues. A statement callback must consume the
whole construct or report a source-aware parse error.

The built-in `Function::Parameters` provider is a small example. It registers
`fun` and `method` by default, honors selective keyword imports, and lowers
named and anonymous declarations into the ordinary subroutine/signature AST.
See
[`ParserExtensionRegistry.java`](../../src/main/java/org/perlonjava/frontend/parser/ParserExtensionRegistry.java)
and
[`FunctionParametersKeywordPlugin.java`](../../src/main/java/org/perlonjava/frontend/parser/FunctionParametersKeywordPlugin.java).

Plugins operate on mutable parser state. Preserve the previous value of any
parser mode flags that the plugin changes, restore them in `finally`, and avoid
leaving temporary token edits or scope state behind after parsing. Parser
registration is compile-time and lexical; runtime `import` alone cannot make
new syntax available to source that has already been parsed.

## Java provider discovery

A Java plugin JAR may expose a `ParserModuleProvider` through
`META-INF/services/org.perlonjava.frontend.parser.ParserModuleProvider`.
Each provider names one Perl module and receives `use`/`no` updates with the
live parser and import arguments. Providers should register keywords when
enabled and remove them when disabled. This SPI does not load Perl-level
plugins and does not constrain the mutable parser; providers remain responsible
for restoring parser state when a callback declines or reports malformed input.
Service providers are discovered by the runtime class loader during parser
registry initialization.
