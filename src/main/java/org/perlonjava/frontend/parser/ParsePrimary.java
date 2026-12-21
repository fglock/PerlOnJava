package org.perlonjava.frontend.parser;

import org.perlonjava.frontend.astnode.*;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.frontend.semantic.SymbolTable;
import org.perlonjava.runtime.perlmodule.Strict;
import org.perlonjava.runtime.perlmodule.Warnings;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.runtimetypes.*;

import java.nio.charset.StandardCharsets;

import static org.perlonjava.frontend.parser.ParserNodeUtils.scalarUnderscore;
import static org.perlonjava.frontend.parser.TokenUtils.peek;
import static org.perlonjava.runtime.runtimetypes.GlobalVariable.existsGlobalCodeRef;

/**
 * The ParsePrimary class is responsible for parsing primary expressions in Perl source code.
 *
 * <p>Primary expressions are the basic building blocks of the language, including:
 * <ul>
 *   <li>Identifiers (variables, subroutines, keywords)</li>
 *   <li>Literals (numbers, strings)</li>
 *   <li>Operators (unary and special operators)</li>
 *   <li>Grouping constructs (parentheses, brackets, braces)</li>
 * </ul>
 *
 * <p>This class handles the complex logic of Perl's syntax, including:
 * <ul>
 *   <li>Core function overriding via CORE::GLOBAL::</li>
 *   <li>Feature-based operator enabling (say, fc, state, etc.)</li>
 *   <li>Autoquoting with the fat comma (=>)</li>
 *   <li>Reference operators (\)</li>
 *   <li>File test operators (-f, -d, etc.)</li>
 * </ul>
 *
 * @see Parser
 * @see Node
 */
public class ParsePrimary {

    // Round 23: was an inline Set.of() call inside parsePrimary() — recreated per call.
    private static final java.util.Set<String> INFIX_KEYWORD_OPERATORS =
            java.util.Set.of("eq", "ne", "equ", "neu", "lt", "gt", "le", "ge", "cmp");

    /**
     * Parses a primary expression from the parser's token stream.
     *
     * <p>This is the main entry point for parsing primary expressions. It consumes
     * the next token from the input stream and delegates to appropriate parsing
     * methods based on the token type.
     *
     * @param parser The parser instance containing the token stream and parsing context
     * @return A Node representing the parsed primary expression, or null for EOF
     * @throws PerlCompilerException if an unexpected token is encountered
     */
    public static Node parsePrimary(Parser parser) {
        LexerToken token = TokenUtils.consume(parser); // Consume the next token from the input
        // consume() may cross a newline and, while doing so, skip an entire
        // pending heredoc body. Quote-like parsers backtrack to startIndex, so
        // it must identify the token actually consumed rather than the stale
        // position before whitespace/heredoc processing.
        int startIndex = parser.tokenIndex - 1;
        String operator = token.text;
        Node operand;

        // Infix keyword operators are also legal bareword keys before a fat
        // comma (for example C<eq => '(==)'>). Handle this before dispatching
        // the operator token through the infix parser.
        if (token.type == LexerTokenType.OPERATOR
                && INFIX_KEYWORD_OPERATORS.contains(operator)) {
            int nextIndex = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
            if (parser.tokens.get(nextIndex).text.equals("=>")) {
                return new StringNode(operator, parser.tokenIndex);
            }
        }

        // Control keyword plugins must yield to fat-comma autoquoting.
        if (token.type == LexerTokenType.IDENTIFIER
                && parser.getKeywordPlugin(token.text) != null
                && peek(parser).text.equals("=>")) {
            return new StringNode(token.text, parser.tokenIndex);
        }

        switch (token.type) {
            case IDENTIFIER:
                // Handle identifiers: variables, subroutines, keywords, etc.
                if (token.text.getBytes(StandardCharsets.UTF_8).length >= 1020) {
                    parser.throwCleanError("Identifier too long");
                }
                ParserKeywordPlugin keywordPlugin = parser.getKeywordPlugin(token.text);
                if (keywordPlugin != null) {
                    int afterKeyword = parser.tokenIndex;
                    parser.tokenIndex = startIndex;
                    Node keywordExpression = keywordPlugin.parseExpression(parser, token.text);
                    if (keywordExpression != null) return keywordExpression;
                    parser.tokenIndex = afterKeyword;
                }
                if (parser.ctx.compilerOptions.isByteStringSource) {
                    for (int i = 0; i < token.text.length(); ) {
                        int codePoint = token.text.codePointAt(i);
                        if (codePoint > 0x7f) {
                            parser.throwCleanError("Unrecognized character "
                                    + String.format("\\x%02X", codePoint)
                                    + "; marked by <-- HERE after $x =<-- HERE near column 5");
                        }
                        i += Character.charCount(codePoint);
                    }
                }
                return parseIdentifier(parser, startIndex, token, operator);
            case NUMBER:
                // Handle numeric literals (integers, floats, hex, octal, binary)
                return NumberParser.parseNumber(parser, token);
            case STRING:
                // STRING tokens reaching primary-expression parsing are not
                // quoted literals: the lexer uses this category for a code
                // point which cannot participate in an identifier or an
                // operator.  Preserve Perl's Unicode-aware diagnostic.
                // A NUL embedded in a bareword is a syntax error rather than
                // an identifier-character diagnostic (for example, `require
                // strict\\0::invalid`).
                if (!token.text.isEmpty() && token.text.codePointAt(0) == 0) {
                    parser.throwCleanError("syntax error");
                }
                parser.throwUnrecognizedCharacter(startIndex, token.text);
                return null; // unreachable
            case OPERATOR:
                // Handle operators and special constructs
                return parseOperator(parser, token, operator, startIndex);
            case EOF:
                // Handle end of input gracefully
                return null;
            case CONFLICT_MARKER:
                return new StringNode(token.text, startIndex);
            default:
                // Any other token type is a syntax error
                throw new PerlCompilerException(parser.tokenIndex, "syntax error", parser.ctx.errorUtil);
        }
    }

    /**
     * Parses an identifier token, which could be a keyword, subroutine call, or variable.
     *
     * <p>This method handles several complex cases:
     * <ul>
     *   <li>Autoquoting: identifiers before => are treated as strings</li>
     *   <li>CORE:: prefix: explicit core function calls (CORE::print)</li>
     *   <li>Feature checking: some operators require specific features (say, fc, state)</li>
     *   <li>Function overriding: checks for user-defined overrides of core functions</li>
     *   <li>Core operators: delegates to CoreOperatorResolver for built-in operators</li>
     *   <li>Subroutine calls: defaults to parsing as a subroutine call</li>
     * </ul>
     *
     * @param parser     The parser instance
     * @param startIndex The token index where this identifier started
     * @param token      The identifier token being parsed
     * @param operator   The text of the identifier (same as token.text)
     * @return A Node representing the parsed identifier construct
     * @throws PerlCompilerException if CORE:: is used with a non-keyword
     */
    private static Node parseIdentifier(Parser parser, int startIndex, LexerToken token, String operator) {
        String nextTokenText = parser.tokens.get(parser.tokenIndex).text;
        String peekTokenText = peek(parser).text;

        if (FutureAsyncAwaitParser.isEnabled()) {
            if (operator.equals("async")
                    && (peekTokenText.equals("sub") || peekTokenText.equals("method"))) {
                Node asyncSub = FutureAsyncAwaitParser.parseAsyncSubExpression(parser, startIndex);
                if (asyncSub != null) {
                    return asyncSub;
                }
            }
            if (operator.equals("await")) {
                return FutureAsyncAwaitParser.parseAwait(parser, startIndex);
            }
        }

        // Check for autoquoting: bareword => is treated as "bareword"
        if (peekTokenText.equals("=>")) {
            // Autoquote: convert identifier to string literal
            return new StringNode(token.text, parser.tokenIndex);
        }

        boolean operatorEnabled = false;
        boolean calledWithCore = false;

        // Check if this is an explicit CORE:: call (e.g., CORE::print)
        // IMPORTANT: Check this BEFORE lexical subs, because "state sub CORE" shouldn't break CORE::uc
        if (token.text.equals("CORE") && nextTokenText.equals("::")) {
            calledWithCore = true;
            operatorEnabled = true; // CORE:: functions are always enabled
            TokenUtils.consume(parser);  // consume "::"
            // The whitespace skipper recognizes bare data markers and moves
            // directly to EOF.  Inspect this raw token first so the qualified
            // CORE spelling reaches the same data-section implementation.
            if (parser.tokenIndex < parser.tokens.size()) {
                LexerToken marker = parser.tokens.get(parser.tokenIndex);
                if (marker.text.equals("__DATA__") || marker.text.equals("__END__")) {
                    parser.tokenIndex = DataSection.parseDataSection(
                            parser, parser.tokenIndex, parser.tokens, marker);
                    return new ListNode(startIndex);
                }
            }
            token = TokenUtils.consume(parser); // consume the actual operator
            operator = token.text;
            // CORE::print::helper and CORE::foo'bar are ordinary qualified
            // subroutine names, not explicit calls to CORE::print or
            // CORE::foo.  Let the subroutine-name parser consume all package
            // components before deciding whether a CORE builtin was named.
            String followingNameToken = parser.tokenIndex < parser.tokens.size()
                    ? parser.tokens.get(parser.tokenIndex).text : "";
            if (followingNameToken.equals("::") || followingNameToken.equals("'")) {
                parser.tokenIndex = startIndex;
                return SubroutineParser.parseSubroutineCall(parser, false);
            }
        }

        // IMPORTANT: Check for lexical subs AFTER CORE::, but before checking for quote-like operators!
        // This allows "my sub y" to shadow the "y///" transliteration operator
        // But doesn't interfere with CORE:: prefix handling
        // ALSO: Don't treat as lexical sub if :: follows - that's a qualified name like Encode::is_utf8
        if (!calledWithCore && !nextTokenText.equals("::")) {
            String lexicalKey = "&" + operator;
            SymbolTable.SymbolEntry lexicalEntry = parser.ctx.symbolTable.getSymbolEntry(lexicalKey);
            if (lexicalEntry != null && lexicalEntry.ast() instanceof OperatorNode) {
                // This is a lexical sub - parse it as a subroutine call
                parser.tokenIndex = startIndex;   // backtrack
                return SubroutineParser.parseSubroutineCall(parser, false);
            }
        }

        // Check for quote-like operators that should always be parsed as operators

        if (isIsQuoteLikeOperator(operator)) {
            operatorEnabled = true;
        } else if (!nextTokenText.equals("::")) {
            // Check if the operator is enabled in the current scope
            // Some operators require specific features to be enabled
            operatorEnabled = switch (operator) {
                case "all" -> parser.ctx.symbolTable.isFeatureCategoryEnabled("keyword_all");
                case "any" -> parser.ctx.symbolTable.isFeatureCategoryEnabled("keyword_any");
                case "say", "fc", "state", "evalbytes", "isa" -> parser.ctx.symbolTable.isFeatureCategoryEnabled(operator);
                case "__SUB__" -> parser.ctx.symbolTable.isFeatureCategoryEnabled("current_sub");
                case "__CLASS__" -> parser.ctx.symbolTable.isFeatureCategoryEnabled("class");
                // `method Package LIST` is legacy indirect method-call syntax,
                // even where the class feature is enabled.  Anonymous methods
                // start with a signature, attribute, or body instead.
                case "method" -> parser.ctx.symbolTable.isFeatureCategoryEnabled("class")
                        && (peekTokenText.equals("(") || peekTokenText.equals(":") || peekTokenText.equals("{"));
                case "try", "catch" -> parser.ctx.symbolTable.isFeatureCategoryEnabled("try");
                default -> true; // Most operators are always enabled
            };
        }

        if (operator.equals("evalbytes") && !operatorEnabled && !calledWithCore) {
            var location = parser.ctx.errorUtil.getSourceLocationAccurate(startIndex);
            throw new PerlParserException("syntax error at " + location.fileName()
                    + " line " + location.lineNumber() + ", near \"evalbytes\"");
        }

        // Check for overridable operators (unless explicitly called with CORE::)
        if (!calledWithCore && operatorEnabled && ParserTables.OVERRIDABLE_OP.contains(operator)) {
            // Core functions can be overridden in two ways:
            // 1. By explicit declaration: use subs 'name', or imported via Exporter (typeglob assignment)
            // 2. By defining a subroutine in CORE::GLOBAL::
            //
            // NOTE: Simply defining 'sub close { ... }' in the current package does NOT
            // override the built-in. Perl 5 requires an explicit import or 'use subs'
            // declaration. The isSubs flag is set by: use subs, Exporter imports (via
            // typeglob CODE assignment in RuntimeGlob.set()), and subs::mark_overridable.

            // Special case: 'do' followed by '{' is a do-block, not a function call
            if (operator.equals("do") && peekTokenText.equals("{")) {
                // This is a do block, not a do function call - let CoreOperatorResolver handle it
            } else {

                // Check for local package override (only if explicitly imported/declared)
                String fullName = parser.ctx.symbolTable.getCurrentPackage() + "::" + operator;
                if (isLocalCoreOperatorOverride(fullName)) {
                    // Example: 'use subs "hex"; sub hex { 456 } print hex("123"), "\n"'
                    // Or: 'use Time::HiRes "time"; print time, "\n"' (sub imported at BEGIN time)
                    parser.tokenIndex = startIndex;   // backtrack to reparse as subroutine
                    return SubroutineParser.parseSubroutineCall(parser, false);
                }

                // Check for CORE::GLOBAL:: override
                String coreGlobalName = "CORE::GLOBAL::" + operator;
                // An explicitly undef'd CODE slot leaves its typeglob present,
                // but it no longer overrides the builtin.  In particular,
                // glob must then resume its File::Glob::csh_glob fallback.
                boolean coreGlobalOverride = isCompileTimeCoreGlobalOverride(coreGlobalName);
                // `caller` remains a nullary term when it is overridden via
                // CORE::GLOBAL. If followed by a word operator, build the
                // no-argument override call directly.
                if (operator.equals("caller") && coreGlobalOverride
                        && ParserTables.INFIX_OP.contains(peekTokenText)) {
                    OperatorNode codeRef = new OperatorNode("&",
                            new IdentifierNode(coreGlobalName, startIndex), startIndex);
                    codeRef.setAnnotation("directNamedCall", true);
                    codeRef.setAnnotation("parseTimeCodeRef",
                            GlobalVariable.getGlobalCodeRef(coreGlobalName));
                    return new BinaryOperatorNode("(", codeRef,
                            new ListNode(startIndex), startIndex);
                }
                if (!operator.equals("readpipe")
                        && coreGlobalOverride) {
                    // Example: 'BEGIN { *CORE::GLOBAL::hex = sub { 456 } } print hex("123"), "\n"'
                    
                    // Special handling for 'require' - need to convert bareword module name to string
                    // before passing to the override subroutine, to avoid strict subs violation
                    if (operator.equals("require")) {
                        // Parse the require argument using standard require handling
                        Node requireNode = CoreOperatorResolver.parseCoreOperator(parser, token, startIndex);
                        if (requireNode instanceof OperatorNode requireOp && requireOp.operator.equals("require")) {
                            // Convert to CORE::GLOBAL::require subroutine call with the parsed argument
                            // Use &CORE::GLOBAL::require(...) form to properly call as code ref
                            OperatorNode codeRef = new OperatorNode("&",
                                    new IdentifierNode(coreGlobalName, startIndex),
                                    startIndex);
                            codeRef.setAnnotation("directNamedCall", true);
                            codeRef.setAnnotation("parseTimeCodeRef",
                                    GlobalVariable.getGlobalCodeRef(coreGlobalName));
                            // Defensive: ensure operand is a ListNode
                            ListNode operandList = (requireOp.operand instanceof ListNode)
                                    ? (ListNode) requireOp.operand
                                    : ListNode.makeList(requireOp.operand);
                            return new BinaryOperatorNode("(",
                                    codeRef,
                                    operandList,
                                    startIndex);
                        }
                    }

                    // A zero-prototype time override has no tokenized argument
                    // to reparse.  Rewriting its token stream loses the call and
                    // leaves the core time operator in the AST, so construct the
                    // pinned direct-CV call explicitly.
                    if (operator.equals("time") && !nextTokenText.equals("(")) {
                        OperatorNode codeRef = new OperatorNode("&",
                                new IdentifierNode(coreGlobalName, startIndex), startIndex);
                        codeRef.setAnnotation("directNamedCall", true);
                        codeRef.setAnnotation("parseTimeCodeRef",
                                GlobalVariable.getGlobalCodeRef(coreGlobalName));
                        return new BinaryOperatorNode("(", codeRef,
                                new ListNode(startIndex), startIndex);
                    }
                    
                    // Skip whitespace to find the actual position of the operator token.
                    // startIndex may point to a whitespace token before the operator,
                    // and inserting CORE::GLOBAL:: before whitespace would leave the
                    // whitespace between GLOBAL:: and the operator, causing a parse error.
                    int insertPos = Whitespace.skipWhitespace(parser, startIndex, parser.tokens);
                    parser.tokenIndex = insertPos;   // backtrack to operator position
                    // Rewrite the tokens to call CORE::GLOBAL::operator
                    parser.tokens.add(insertPos, new LexerToken(LexerTokenType.IDENTIFIER, "CORE"));
                    parser.tokens.add(insertPos + 1, new LexerToken(LexerTokenType.OPERATOR, "::"));
                    parser.tokens.add(insertPos + 2, new LexerToken(LexerTokenType.IDENTIFIER, "GLOBAL"));
                    parser.tokens.add(insertPos + 3, new LexerToken(LexerTokenType.OPERATOR, "::"));
                    Node overrideCall = SubroutineParser.parseSubroutineCall(parser, false);
                    if (overrideCall instanceof BinaryOperatorNode call
                            && call.left instanceof OperatorNode codeRef
                            && codeRef.operator.equals("&")) {
                        RuntimeScalar overrideRef = GlobalVariable.getGlobalCodeRef(coreGlobalName);
                        codeRef.setAnnotation("parseTimeCodeRef", overrideRef);
                        if (overrideRef.value instanceof RuntimeCode runtimeCode
                                && runtimeCode.defined()) {
                            codeRef.setAnnotation("retainTargetIfDeletedBeforeCallsiteInstall", true);
                            codeRef.setAnnotation("deferredDirectCallTarget",
                                    GlobalVariable.snapshotDeferredDirectCallTarget(overrideRef));
                        }
                    }
                    return overrideCall;
                }
            }
        }

        // Try to parse as a core operator/keyword
        if (operatorEnabled) {
            Node operation = CoreOperatorResolver.parseCoreOperator(parser, token, startIndex, calledWithCore);
            if (operation != null) {
                // A declared package sub with the same spelling does not
                // override a CORE operator by itself. Perl still diagnoses
                // the ambiguity when the bare call resolves to CORE.
                if (!calledWithCore && ParserTables.OVERRIDABLE_OP.contains(operator)) {
                    String fullName = parser.ctx.symbolTable.getCurrentPackage() + "::" + operator;
                    if (GlobalVariable.existsGlobalCodeRef(fullName)) {
                        RuntimeScalar codeRef = GlobalVariable.getGlobalCodeRef(fullName);
                        if (codeRef.value instanceof RuntimeCode code
                                && code.isDeclared
                                && !code.isBuiltin
                                && (code.attributes == null || !code.attributes.contains("method"))) {
                            String location = parser.ctx.errorUtil == null
                                    ? "" : parser.ctx.errorUtil.warningLocation(startIndex);
                            Warnings.warnWithCategory("ambiguous",
                                    "Ambiguous call resolved as CORE::" + operator
                                            + "(), qualify as such or use &",
                                    location);
                        }
                    }
                }
                return operation;
            }
        }

        // If CORE:: was used but the operator wasn't recognized, it's an error
        if (calledWithCore) {
            throw new PerlCompilerException(parser.tokenIndex,
                    "CORE::" + operator + " is not a keyword", parser.ctx.errorUtil);
        }

        // Default: treat as a subroutine call or bareword
        parser.tokenIndex = startIndex;   // backtrack
        return SubroutineParser.parseSubroutineCall(parser, false);
    }

    /**
     * CORE::GLOBAL only overrides syntax when its CODE slot was actually
     * declared or installed through a typeglob CODE assignment.  A scalar
     * stored in the stash creates a visible glob too, but must not turn a
     * builtin such as {@code lock} into a subroutine call.
     */
    private static boolean isCompileTimeCoreGlobalOverride(String name) {
        if (!RuntimeGlob.isGlobAssigned(name)
                || !GlobalVariable.isGlobalCodeRefDefined(name)) {
            return false;
        }
        RuntimeScalar codeRef = GlobalVariable.getGlobalCodeRef(name);
        return GlobalVariable.isSubs.getOrDefault(name, false)
                || (codeRef.value instanceof RuntimeCode code && code.isDeclared);
    }

    /**
     * A stale imported-sub marker must not shadow CORE after a lexical pragma
     * removes the imported CODE slot (for example, {@code no autodie}).
     */
    private static boolean isLocalCoreOperatorOverride(String name) {
        if (!GlobalVariable.isSubs.getOrDefault(name, false)
                || !GlobalVariable.existsGlobalCodeRef(name)) {
            return false;
        }
        RuntimeScalar codeRef = GlobalVariable.getGlobalCodeRef(name);
        return !(codeRef.value instanceof RuntimeCode code && code.isBuiltin);
    }

    static boolean isIsQuoteLikeOperator(String operator) {
        return operator.equals("q") || operator.equals("qq") ||
                operator.equals("qw") || operator.equals("qx") ||
                operator.equals("qr") ||
                operator.equals("m") || operator.equals("s") ||
                operator.equals("tr") || operator.equals("y");
    }

    /**
     * Parses operator tokens and special constructs.
     *
     * <p>This method handles a wide variety of operators and special constructs:
     * <ul>
     *   <li>Grouping operators: (), [], {}</li>
     *   <li>Quote operators: ', ", /, `, etc.</li>
     *   <li>Reference operator: \</li>
     *   <li>Sigils: $, @, %, *, &</li>
     *   <li>Unary operators: !, +, -, ~, ++, --</li>
     *   <li>File test operators: -f, -d, etc.</li>
     *   <li>Special constructs: <<heredoc, diamond operator <></li>
     * </ul>
     *
     * @param parser   The parser instance
     * @param token    The operator token being parsed
     * @param operator The operator text (same as token.text)
     * @return A Node representing the parsed operator construct
     * @throws PerlCompilerException if the operator is not recognized or used incorrectly
     */
    static Node parseOperator(Parser parser, LexerToken token, String operator, int startIndex) {
        // Check for autoquoting: keyword operators before => should be treated as barewords
        // This handles keyword operators used as ordinary hash/list keys.
        if (operator.equals("and") || operator.equals("or") || operator.equals("xor")
                || operator.equals("eq") || operator.equals("ne")
                || operator.equals("equ") || operator.equals("neu")
                || operator.equals("lt") || operator.equals("gt")
                || operator.equals("le") || operator.equals("ge")
                || operator.equals("cmp")) {
            int nextIndex = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
            String peekTokenText = parser.tokens.get(nextIndex).text;
            if (peekTokenText.equals("=>")) {
                // Autoquote: convert operator keyword to string literal
                return new StringNode(token.text, parser.tokenIndex);
            }
        }

        Node operand = null;
        switch (token.text) {
            case "(":
                // Parentheses create a list context and group expressions
                ListNode deeplyNestedList = ListParser.parseDeepParenthesizedNumericList(parser);
                if (deeplyNestedList != null) {
                    return deeplyNestedList;
                }
                ListNode parenthesizedList = new ListNode(
                        ListParser.parseList(parser, ")", 0), parser.tokenIndex);
                parenthesizedList.parenthesized = true;
                return parenthesizedList;

            case "{":
                // Curly braces create anonymous hash references
                return new HashLiteralNode(ListParser.parseList(parser, "}", 0, parser.tokenIndex - 1), parser.tokenIndex);

            case "[":
                // Square brackets create anonymous array references
                return new ArrayLiteralNode(ListParser.parseList(parser, "]", 0, parser.tokenIndex - 1), parser.tokenIndex);

            case ".":
                // Dot at the beginning of a primary expression is a fractional number (.5)
                return NumberParser.parseFractionalNumber(parser);

            case "<", "<<":
                // Diamond operator <> or heredoc <<EOF
                return OperatorParser.parseDiamondOperator(parser, token);

            case "'", "\"", "/", "//", "/=", "`":
                // Quote-like operators for strings, regexes, and command execution
                return StringParser.parseRawString(parser, token.text);

            case "::":
                // Leading :: can mean either:
                // 1. Function call: ::foo() -> main::foo()
                // 2. Function call: ::foo if main::foo exists at compile time
                // 3. Bareword string: ::foo when no such sub exists
                LexerToken nextToken2 = peek(parser);
                if (nextToken2.type == LexerTokenType.IDENTIFIER) {
                    String identifierName = nextToken2.text;
                    // Look ahead to see if this is a function call with parens
                    int lookAhead = parser.tokenIndex + 1;
                    // Skip whitespace
                    while (lookAhead < parser.tokens.size() &&
                           parser.tokens.get(lookAhead).type == LexerTokenType.WHITESPACE) {
                        lookAhead++;
                    }
                    String afterIdentifier = lookAhead < parser.tokens.size() ?
                                            parser.tokens.get(lookAhead).text : "";
                    // Check if the sub exists at compile time. Do NOT use getGlobalCodeRef() here:
                    // it autovivifies an undefined CV placeholder, and RuntimeScalar.getDefinedBoolean()
                    // returns true for every CODE slot — so ::e was always treated as main::e (Mo.pm
                    // and other minified sources use $pkg.$_.::e → must stay bareword "::e").
                    String fullSubName = "main::" + identifierName;
                    boolean subExists = GlobalVariable.isGlobalCodeRefDefined(fullSubName);

                    if (afterIdentifier.equals("(") || subExists) {
                        // Function call: ::foo() or ::foo (when sub exists)
                        // Insert "main" before the :: to create main::identifier
                        parser.tokens.add(parser.tokenIndex - 1, new LexerToken(LexerTokenType.IDENTIFIER, "main"));
                        parser.tokenIndex--; // Go back to process "main"
                        return parseIdentifier(parser, parser.tokenIndex,
                                new LexerToken(LexerTokenType.IDENTIFIER, "main"), "main");
                    } else {
                        // Bareword: ::foo -> '::foo'
                        parser.tokenIndex++; // Consume the identifier
                        return new StringNode("::" + identifierName, parser.tokenIndex);
                    }
                }
                // In an expression such as `$pkg.::.':E'`, Perl treats `::`
                // as a bareword string.  This spelling is emitted by
                // Mo::Inline and is especially common inside braced hash
                // dereferences.  It is not a package-qualified subroutine
                // when the following token is the concatenation operator.
                if (nextToken2.text.equals(".")) {
                    return new StringNode("::", parser.tokenIndex);
                }
                throw new PerlCompilerException(parser.tokenIndex, "syntax error", parser.ctx.errorUtil);

            case "\\":
                // Reference operator: \$var, \@array, \%hash, \&sub
                // `\state %hash` is a state declaration whose result is
                // referenced, not a reference to the bareword `state` followed
                // by a hash operator.  Normalizing it here gives both backends
                // the ordinary `\(state %hash)` tree, including the stable
                // persistent-id and lexical-scope registration performed by
                // parseVariableDeclaration.
                if (peek(parser).type == LexerTokenType.IDENTIFIER
                        && peek(parser).text.equals("state")
                        && parser.ctx.symbolTable.isFeatureCategoryEnabled("state")) {
                    int stateIndex = parser.tokenIndex;
                    TokenUtils.consume(parser, LexerTokenType.IDENTIFIER);
                    OperatorNode declaration = OperatorParser.parseVariableDeclaration(
                            parser, "state", stateIndex, stateIndex);
                    return new OperatorNode(token.text, declaration, stateIndex);
                }
                // Set flag to prevent &sub from being called during parsing
                parser.parsingTakeReference = true;
                if (peek(parser).text.equals("&")
                        && !parser.getHeredocNodes().isEmpty()
                        && !parser.deferHeredocProcessing) {
                    parser.deferHeredocProcessing = true;
                    parser.deferHeredocAfterCodeReference = true;
                }
                operand = parser.parseExpression(parser.getPrecedence(token.text) + 1);
                parser.parsingTakeReference = false;

                // \&CORE::push etc. — the wrapper is generated lazily at runtime
                // by CoreSubroutineGenerator (called from RuntimeCode.createCodeReference)

                return new OperatorNode(token.text, operand, parser.tokenIndex);

            case "$*":
                parser.throwCleanError("$* is no longer supported as of Perl 5.30");

            case "$", "$#", "@", "%", "*":
                // Variable sigils: $scalar, @array, %hash, *glob, $#array
                return Variable.parseVariable(parser, token.text);

            case "&":
                // Code sigil: &subroutine
                return Variable.parseCoderefVariable(parser, token);

            case "!", "+":
                // Simple unary operators
                operand = parser.parseExpression(parser.getPrecedence(token.text) + 1);
                if (operand == null) {
                    parser.throwError("syntax error");
                }
                return new OperatorNode(token.text, operand, parser.tokenIndex);

            case "!~":
                // The lexer normally combines !~ for the infix regex-binding
                // operator.  At the start of an expression Perl instead
                // reads it as the adjacent prefix operators ! and ~, as in
                // `pack "x", !~"" = ""`.  Preserve that contextual parse
                // without weakening ordinary infix !~ handling.
                operand = parser.parseExpression(parser.getPrecedence("~") + 1);
                if (operand == null) {
                    parser.throwError("syntax error");
                }
                OperatorNode prefixTilde = new OperatorNode("~", operand, parser.tokenIndex);
                prefixTilde.setAnnotation("useInteger",
                        parser.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_INTEGER));
                return new OperatorNode("!", prefixTilde, parser.tokenIndex);

            case "~", "~.":
                // Bitwise complement operators
                // ~ is string bitwise complement by default, binary~ with 'use feature "bitwise"'
                // ~. is always numeric bitwise complement
                if (parser.ctx.symbolTable.isFeatureCategoryEnabled("bitwise")) {
                    if (operator.equals("~")) {
                        operator = "binary" + operator; // Mark as binary bitwise
                    }
                } else {
                    if (operator.equals("~.")) {
                        // ~. requires bitwise feature
                        throw new PerlCompilerException(parser.tokenIndex, "syntax error", parser.ctx.errorUtil);
                    }
                }
                operand = parser.parseExpression(parser.getPrecedence(token.text) + 1);
                OperatorNode bitwiseNot = new OperatorNode(operator, operand, parser.tokenIndex);
                if (operator.equals("~") || operator.equals("binary~")) {
                    bitwiseNot.setAnnotation("useInteger",
                            parser.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_INTEGER));
                }
                return bitwiseNot;

            case "~~":
                // Handle prefix ~~ as double bitwise complement: ~(~EXPR)
                // This forces numeric scalar context (commonly used as ~~@array to count).
                String tildeOp = "~";
                if (parser.ctx.symbolTable.isFeatureCategoryEnabled("bitwise")) {
                    tildeOp = "binary~";
                }

                // Parse the operand at the same precedence as a single ~
                operand = parser.parseExpression(parser.getPrecedence("~") + 1);
                if (operand == null) {
                    parser.throwError("syntax error");
                }
                return new OperatorNode(tildeOp,
                        new OperatorNode(tildeOp, operand, parser.tokenIndex),
                        parser.tokenIndex);

            case "--":
            case "++":
                // Pre-increment/decrement operators
                operand = parser.parseExpression(parser.getPrecedence(token.text));
                return new OperatorNode(token.text, operand, parser.tokenIndex);

            case "-":
                // Unary minus or file test operator (-f, -d, etc.)
                LexerToken nextToken = parser.tokens.get(parser.tokenIndex);
                if (nextToken.type == LexerTokenType.IDENTIFIER && nextToken.text.length() == 1) {
                    // Check if this is a valid file test operator
                    String testOp = nextToken.text;
                    if (isValidFileTestOperator(testOp)) {
                        return parseFileTestOperator(parser, nextToken, operand);
                    } else {
                        // Not a valid filetest operator
                        // Check if there's a function with this name
                        String functionName = nextToken.text;
                        String fullName = parser.ctx.symbolTable.getCurrentPackage() + "::" + functionName;
                        // Do not autovivify a CV while probing: an undefined
                        // CODE slot is truthy as a RuntimeScalar but is not a
                        // callable subroutine, so `-F 1` must remain the
                        // invalid-filetest syntax rather than `-F(1)`.
                        if (GlobalVariable.isGlobalCodeRefDefined(fullName)) {
                            // There's a function with this name, treat as regular unary minus
                            // Don't do anything special here, just fall through to regular unary minus handling
                        } else {
                            // Not a valid filetest operator and no function with this name
                            // Check what comes after to decide how to handle
                            // Skip whitespace to find the next meaningful token
                            int afterIndex = parser.tokenIndex + 1;
                            while (afterIndex < parser.tokens.size() &&
                                    parser.tokens.get(afterIndex).type == LexerTokenType.WHITESPACE) {
                                afterIndex++;
                            }
                            if (afterIndex < parser.tokens.size()) {
                                LexerToken afterNext = parser.tokens.get(afterIndex);
                                // If there's something after the identifier that looks like an operand,
                                // it's probably an attempt to use a filetest operator, so give an error
                                if (afterNext.type == LexerTokenType.NUMBER ||
                                        afterNext.type == LexerTokenType.STRING ||
                                        afterNext.type == LexerTokenType.IDENTIFIER ||
                                        afterNext.text.equals("$") || afterNext.text.equals("@")) {
                                    parser.throwError("syntax error - Invalid filetest operator near \"" + testOp + " 1\"");
                                }
                            }
                            // Otherwise, fall through to regular unary minus handling (will treat as string)
                            // This handles cases like -a in strict mode where it should be "-a"
                        }
                    }
                }
                // Regular unary minus
                // Unary minus binds more tightly than =~/!~ but still admits
                // exponentiation on its operand (`-2**2` is `-(2**2)`).
                operand = parser.parseExpression(parser.getPrecedence("=~"));

                // Check for missing operand - this is a syntax error
                if (operand == null) {
                    parser.throwError("Syntax error: unary minus operator requires an operand");
                }

                if (operand instanceof IdentifierNode identifierNode) {
                    // Special case: -bareword becomes "-bareword" (string)
                    return new StringNode("-" + identifierNode.name, parser.tokenIndex);
                }
                OperatorNode unaryMinus = new OperatorNode("unaryMinus", operand, parser.tokenIndex);
                unaryMinus.setAnnotation("useInteger",
                        parser.ctx.symbolTable.isStrictOptionEnabled(Strict.HINT_INTEGER));
                return unaryMinus;

            case "*=":
                // Special variable glob "="
                return new OperatorNode("*", new IdentifierNode("=", parser.tokenIndex), parser.tokenIndex);

            case "**":
                // At the start of an expression, `**` is the typeglob named
                // `*`, not exponentiation. This appears in historical
                // typeglob assignment chains such as `*: = ** = *^= ...`.
                return new OperatorNode("*", new IdentifierNode("*", parser.tokenIndex), parser.tokenIndex);

            case "^=":
                // In the malformed-but-supported typeglob chain `*^=`, an
                // earlier `*` may already have been reduced as infix
                // multiplication. Recover the remaining token as the `*^`
                // special glob followed by its assignment operator.
                parser.tokens.add(parser.tokenIndex, new LexerToken(LexerTokenType.OPERATOR, "="));
                return new OperatorNode("*", new IdentifierNode("^", parser.tokenIndex), parser.tokenIndex);

            default:
                // Unknown operator
                throw new PerlCompilerException(startIndex, "syntax error", parser.ctx.errorUtil);
        }
    }

    private static Node parseFileTestOperator(Parser parser, LexerToken nextToken, Node operand) {
        String operator;
        // File test operator: -f filename, -d $dir, etc.
        operator = "-" + nextToken.text;
        int startLineNumber = parser.ctx.errorUtil.getLineNumber(parser.tokenIndex - 1); // Save line number before peek() side effects
        parser.tokenIndex++;
        nextToken = peek(parser);

        // Keep Perl's special diagnostic for the exact ambiguous `-C-` form.
        // The ordinary unary-minus parser reports its missing operand before
        // this method can recognize the completed file-test construct.
        if (nextToken.text.equals("-")
                && parser.tokenIndex + 1 < parser.tokens.size()
                && parser.tokens.get(parser.tokenIndex + 1).type == LexerTokenType.EOF) {
            WarnDie.warn(new RuntimeScalar("Warning: Use of \"" + operator
                            + "-\" without parentheses is ambiguous"),
                    new RuntimeScalar(parser.ctx.errorUtil.warningLocation(parser.tokenIndex)));
            String errorMsg = "syntax error at " + parser.ctx.errorUtil.getFileName() + " line " + startLineNumber + ", at EOF\n" +
                    "Execution of " + parser.ctx.errorUtil.getFileName() + " aborted due to compilation errors.\n";
            throw new PerlParserException(errorMsg);
        }

        if (nextToken.text.equals("=>")) {
            // autoquote ` -X => ... `
            return new StringNode(operator, parser.tokenIndex);
        }


        var hasParenthesis = false;
        if (nextToken.text.equals("(")) {
            hasParenthesis = true;
            TokenUtils.consume(parser);
            nextToken = peek(parser);
        }

        // File tests accept bareword filehandles; parse them before generic expression parsing
        // can turn them into subroutine calls. But '_' is special: it refers to the last stat buffer.
        // Don't treat as filehandle if followed by :: (qualified package name like CPAN::find_perl)
        if (nextToken.type == LexerTokenType.IDENTIFIER) {
            String name = nextToken.text;
            LexerToken afterName = parser.tokens.size() > parser.tokenIndex + 1 
                ? parser.tokens.get(parser.tokenIndex + 1) : null;
            boolean isQualifiedName = afterName != null && afterName.text.equals("::");
            boolean compileTimeConstant = name.equals("__FILE__") || name.equals("__LINE__")
                    || name.equals("__PACKAGE__") || name.equals("__CLASS__") || name.equals("__SUB__");
            if (!isQualifiedName && !compileTimeConstant && !name.equals("_")
                    && name.matches("^[A-Z_][A-Z0-9_]*$")) {
                TokenUtils.consume(parser);
                // autovivify filehandle and convert to globref
                GlobalVariable.getGlobalIO(FileHandle.normalizeBarewordHandle(parser, name));
                Node fh = FileHandle.parseBarewordHandle(parser, name);
                operand = fh != null ? fh : new IdentifierNode(name, parser.tokenIndex);
                if (hasParenthesis) {
                    TokenUtils.consume(parser, LexerTokenType.OPERATOR, ")");
                }
                return new OperatorNode(operator, operand, parser.tokenIndex);
            }
        }

        if (nextToken.text.equals("_")) {
            // Special case: -f _ uses the stat buffer from the last file test
            TokenUtils.consume(parser);
            operand = new IdentifierNode("_", parser.tokenIndex);
        } else if (hasParenthesis) {
            // Inside parentheses, parse full expression (allows assignment like -f ($x = $path))
            // But first check for empty parens -f()
            if (nextToken.text.equals(")")) {
                // Empty parentheses use the file test's default operand.
                operand = defaultFileTestOperand(parser, operator);
            } else {
                operand = parser.parseExpression(0);
                if (operand == null) {
                    // No argument provided, use the file test's default operand.
                    operand = defaultFileTestOperand(parser, operator);
                }
            }
        } else {
            // Parse the filename/handle argument
            ListNode listNode = ListParser.parseZeroOrOneList(parser, 0);
            if (listNode.elements.isEmpty()) {
                // No argument provided, use the file test's default operand.
                operand = defaultFileTestOperand(parser, operator);
            } else if (listNode.elements.size() == 1) {
                operand = listNode.elements.getFirst();
            } else {
                parser.throwError("syntax error");
            }
        }

        if (hasParenthesis) {
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, ")");
        }

        // Check for ambiguous cases like -C- where we have a unary minus without operand
        if (operand instanceof OperatorNode opNode &&
                "unaryMinus".equals(opNode.operator) && opNode.operand == null) {
            // This is an ambiguous case like -C- 
            // Use the saved line number from before peek() side effects
            String warningMsg = "Warning: Use of \"" + operator + "-\" without parentheses is ambiguous at " +
                    parser.ctx.errorUtil.getFileName() + " line " + startLineNumber + ".\n" +
                    "syntax error at " + parser.ctx.errorUtil.getFileName() + " line " + startLineNumber + ", at EOF\n" +
                    "Execution of " + parser.ctx.errorUtil.getFileName() + " aborted due to compilation errors.\n";
            throw new PerlParserException(warningMsg);
        }

        return new OperatorNode(operator, operand, parser.tokenIndex);
    }

    private static Node defaultFileTestOperand(Parser parser, String operator) {
        // Perl defines -t without an operand as a test of STDIN. Other file
        // tests default to $_, while _ itself refers to the previous stat.
        if ("-t".equals(operator)) {
            Node stdinHandle = FileHandle.parseBarewordHandle(parser, "STDIN");
            if (stdinHandle != null) {
                return stdinHandle;
            }
        }
        return scalarUnderscore(parser);
    }

    /**
     * Checks if a single character represents a valid file test operator.
     * Valid operators: r w x o R W X O e z s f d l p S b c t u g k T B M A C
     * Note: 'a' is NOT a valid file test operator (it's used for the -a command line switch)
     */
    private static boolean isValidFileTestOperator(String op) {
        return op.length() == 1 && "rwxoRWXOezsfdlpSbctugkTBMAC".indexOf(op.charAt(0)) >= 0;
    }
}
