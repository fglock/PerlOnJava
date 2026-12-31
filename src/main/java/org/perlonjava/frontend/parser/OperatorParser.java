package org.perlonjava.frontend.parser;

import org.perlonjava.app.cli.CompilerOptions;

import org.perlonjava.backend.jvm.EmitterContext;
import org.perlonjava.backend.jvm.EmitterMethodCreator;
import org.perlonjava.frontend.astnode.*;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.operators.ReferenceOperators;
import org.perlonjava.runtime.perlmodule.Strict;
import org.perlonjava.runtime.mro.InheritanceResolver;
import org.perlonjava.runtime.perlmodule.Universal;
import org.perlonjava.runtime.runtimetypes.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.perlonjava.frontend.lexer.LexerTokenType.*;
import static org.perlonjava.frontend.parser.NumberParser.parseNumber;
import static org.perlonjava.frontend.parser.ParserNodeUtils.*;
import static org.perlonjava.frontend.parser.SubroutineParser.consumeAttributes;
import static org.perlonjava.frontend.parser.TokenUtils.consume;
import static org.perlonjava.frontend.parser.TokenUtils.peek;

/**
 * This class provides methods for parsing various Perl operators and constructs.
 */
public class OperatorParser {

    /**
     * Parses the 'do' operator.
     *
     * @param parser The Parser instance.
     * @return A Node representing the parsed 'do' operator.
     */
    static Node parseDoOperator(Parser parser) {
        LexerToken token;
        Node block;
        // Handle 'do' keyword which can be followed by a block or filename
        token = TokenUtils.peek(parser);
        if (token.type == OPERATOR && token.text.equals("{")) {
            TokenUtils.consume(parser, OPERATOR, "{");
            boolean parsingTakeReference = parser.parsingTakeReference;
            parser.parsingTakeReference = false;
            block = ParseBlock.parseBlock(parser);
            parser.parsingTakeReference = parsingTakeReference;
            TokenUtils.consume(parser, OPERATOR, "}");
            // Mark as a do-block so that scope-exit cleanup skips flushing
            // the mortal list. Like subroutine bodies, do-block return values
            // are on the JVM operand stack and must not be destroyed before
            // the caller captures them (e.g., $self->{cursor} ||= do { ... }).
            block.setAnnotation("blockIsDoBlock", true);
            // Perl passes a do-block through op_scope(), so a single-statement
            // body reports the enclosing statement's line.
            if (block instanceof BlockNode doBlock) {
                StatementCopline.markOpScopedBlock(doBlock);
            }
            return block;
        }
        // `do return EXPR` is a statement form of do, not a do-file operand.
        // It is especially important in expression chains such as
        // `MATCH and do return PAIR`, where the return statement supplies the
        // expression's result.
        if (token.type == IDENTIFIER && token.text.equals("return")) {
            TokenUtils.consume(parser);
            return CoreOperatorResolver.parseCoreOperator(
                    parser, token, parser.tokenIndex - 1);
        }
        // A raw NUL immediately after `do` terminates the file-name operand
        // in Perl's lexer.  It must not leave the bytes after that sentinel to
        // be parsed as a second expression (perl5_t/op/lex.t's `do\0...`
        // regression).  NUL remains valid between a sigil and an identifier;
        // that normalization is deliberately handled by IdentifierParser.
        if (token.type == STRING && token.text.equals("\0")) {
            while (parser.tokenIndex < parser.tokens.size()
                    && parser.tokens.get(parser.tokenIndex).type != EOF) {
                parser.tokenIndex++;
            }
            return new OperatorNode("undef", null, parser.tokenIndex);
        }
        // Since Perl 5.42, `do NAME(...)` is a syntax error rather than an
        // ambiguous do-file expression. CORE() retains its historical special
        // case and `do NAME` without parentheses is still parsed as do-file.
        if (token.type == IDENTIFIER
                && !token.text.equals("CORE")
                && !ParsePrimary.isIsQuoteLikeOperator(token.text)) {
            int nextIndex = Whitespace.skipWhitespace(
                    parser, parser.tokenIndex + 1, parser.tokens);
            if (nextIndex < parser.tokens.size()
                    && parser.tokens.get(nextIndex).type == OPERATOR
                    && parser.tokens.get(nextIndex).text.equals("(")) {
                parser.throwError("syntax error");
            }
        }
        // The same Perl 5.42 rule applies to a scalar code reference:
        // `do $subref(...)` is not a call and must not be accepted as a
        // do-file operand.  Keep plain `do $path` available for do FILE.
        if (token.text.equals("$")) {
            int variableIndex = Whitespace.skipWhitespace(
                    parser, parser.tokenIndex + 1, parser.tokens);
            if (variableIndex < parser.tokens.size()
                    && parser.tokens.get(variableIndex).type == IDENTIFIER) {
                int nextIndex = Whitespace.skipWhitespace(
                        parser, variableIndex + 1, parser.tokens);
                if (nextIndex < parser.tokens.size()
                        && parser.tokens.get(nextIndex).type == OPERATOR
                        && parser.tokens.get(nextIndex).text.equals("(")) {
                    parser.throwError("syntax error");
                }
            }
        }
        // `do` file
        ListNode operand;
        if (token.type == OPERATOR && token.text.equals("(")) {
            // For `do (expr) . suffix`, the parentheses group the start of the
            // filename expression; they do not end the do-file operand.
            // Parsing it as a regular parenthesized argument would leave the
            // concatenated suffix outside `do`.
            Node filename = parser.parseExpression(parser.getPrecedence("isa") + 1);
            operand = ListNode.makeList(filename);
        } else {
            operand = ListParser.parseZeroOrOneList(parser, 1);
        }
        return new OperatorNode("doFile", operand, parser.tokenIndex);
    }

    /**
     * Parses the 'eval' operator.
     *
     * @param parser The Parser instance.
     * @return An AbstractNode representing the parsed 'eval' operator.
     */
    static AbstractNode parseEval(Parser parser, String operator) {
        Node block;
        Node operand;
        LexerToken token;
        boolean usesDefaultTopic = false;
        // Handle 'eval' keyword which can be followed by a block or an expression
        token = TokenUtils.peek(parser);
        var index = parser.tokenIndex;
        if (token.type == OPERATOR && token.text.equals("{")) {
            // If the next token is '{', parse a block
            TokenUtils.consume(parser, OPERATOR, "{");
            // Set subroutine context to "(eval)" BEFORE parsing the block
            // This ensures source locations are saved with the correct context
            String previousSubroutine = parser.ctx.symbolTable.getCurrentSubroutine();
            parser.ctx.symbolTable.setCurrentSubroutine("(eval)");
            parser.evalGivenDepthBaselines.push(parser.parsingGivenDepth);
            try {
                block = ParseBlock.parseBlock(parser);
            } finally {
                parser.evalGivenDepthBaselines.pop();
                parser.ctx.symbolTable.setCurrentSubroutine(previousSubroutine);
            }
            TokenUtils.consume(parser, OPERATOR, "}");
            // A standalone eval BLOCK behaves as a bare block for loop
            // control.  The compiler defers to an enclosing bare block/loop
            // when one exists.
            if (block instanceof BlockNode blockNode) {
                blockNode.isLoop = true;
            }
            // transform:  eval { 123 }
            // into:  sub { 123 }->()  with useTryCatch flag
            // Use name "(eval)" so caller() reports this as an eval block (Perl behavior)
            // Keep the synthetic subroutine anchored at `eval`; bytecode uses
            // its token location for the interpreter's virtual eval caller frame.
            return new BinaryOperatorNode("->",
                    new SubroutineNode("(eval)", null, null, block, true, index), ParserNodeUtils.atUnderscoreArgs(parser), index);
        } else {
            // Otherwise, parse an expression, and default to $_
            operand = ListParser.parseZeroOrOneList(parser, 0);
            if (((ListNode) operand).elements.isEmpty()) {
                // create `$_` variable
                operand = ParserNodeUtils.scalarUnderscore(parser);
                usesDefaultTopic = true;
            }
        }
        EvalOperatorNode evalNode = new EvalOperatorNode(
                operator,
                operand,
                parser.ctx.symbolTable.snapShot(), // Freeze the scoped symbol table for the eval context
                index);
        // `eval` without an operand can carry non-local control flow from the
        // runtime contents of $_.  Preserve the distinction from an explicit
        // `eval $_`, whose caller has deliberately supplied the operand.
        if (usesDefaultTopic) {
            evalNode.setAnnotation("evalUsesDefaultTopic", true);
        }
        parser.parsedEvalOrRegex = true;
        return evalNode;
    }

    /**
     * Parses the diamond operator (<>).
     *
     * @param parser The Parser instance.
     * @param token  The current LexerToken.
     * @return A Node representing the parsed diamond operator.
     */
    static Node parseDiamondOperator(Parser parser, LexerToken token) {
        // Save the current token index to restore later if needed
        int currentTokenIndex = parser.tokenIndex;
        if (token.text.equals("<")) {
            LexerToken operand = parser.tokens.get(parser.tokenIndex);
            String tokenText = operand.text;

            // <ARGV> is special: it behaves like the diamond operator <>,
            // iterating over @ARGV (or STDIN if @ARGV is empty), rather than
            // reading from a single named filehandle. Treat it as <> so it
            // routes through DiamondIO.
            if (operand.type == IDENTIFIER && tokenText.equals("ARGV")
                    && parser.tokens.get(parser.tokenIndex + 1).text.equals(">")) {
                parser.tokenIndex += 2; // consume ARGV and >
                OperatorNode diamond = new OperatorNode(
                        "<>",
                        new ListNode(currentTokenIndex),
                        currentTokenIndex);
                diamond.setAnnotation("handleName", "ARGV");
                return diamond;
            }

            // <0>, <1>, … — numeric filehandles (e.g. Acme::Buffy "open 0" reads $0)
            if (operand.type == NUMBER && tokenText.matches("[0-9]+")
                    && parser.tokens.get(parser.tokenIndex + 1).text.equals(">")) {
                parser.tokenIndex++; // consume NUMBER
                TokenUtils.consume(parser); // consume '>'
                String digitName = operand.text;
                GlobalVariable.vivifyGlobalIO(FileHandle.normalizeBarewordHandle(parser, digitName));
                Node globRef = FileHandle.parseBarewordHandle(parser, digitName);
                if (globRef != null) {
                    BinaryOperatorNode readlineNode = new BinaryOperatorNode("readline",
                            globRef,
                            new ListNode(parser.tokenIndex), currentTokenIndex);
                    readlineNode.setAnnotation("handleName", digitName);
                    return readlineNode;
                }
                parser.tokenIndex = currentTokenIndex;
            }

            // Check if the token looks like a Bareword file handle
            if (operand.type == IDENTIFIER) {
                // Do not resolve a possible handle until the source actually
                // has the closing delimiter.  `<alpha beta>` is a glob pattern,
                // not a read from `alpha`; parsing the latter eagerly
                // autovivifies its IO glob and leaves a visible stash entry
                // before the glob expression has run.
                int nextTokenIndex = parser.tokenIndex + 1;
                while (nextTokenIndex < parser.tokens.size()
                        && parser.tokens.get(nextTokenIndex).type == WHITESPACE) {
                    nextTokenIndex++;
                }
                boolean maybeBarewordHandle = nextTokenIndex < parser.tokens.size()
                        && (parser.tokens.get(nextTokenIndex).text.equals(">")
                        || parser.tokens.get(nextTokenIndex).text.equals("::"));
                if (!maybeBarewordHandle) {
                    parser.tokenIndex = currentTokenIndex;
                    return StringParser.parseRawString(parser, token.text);
                }
                String readlineOverride = "CORE::GLOBAL::readline";
                // A real override is selected before resolving an otherwise
                // ordinary bareword handle.  Perl's pre-opened standard
                // handles remain syntax, so a non-CODE stash entry cannot
                // make `<STDOUT>` into a call (core_global_io_syntax.t).
                if (!tokenText.equals("STDIN") && !tokenText.equals("STDOUT")
                        && !tokenText.equals("STDERR")
                        && isCompileTimeReadlineOverride(readlineOverride)) {
                    parser.tokenIndex = currentTokenIndex;
                    return StringParser.parseRawString(parser, token.text);
                }
                // A bareword in diamond syntax is a filehandle even before
                // its IO slot has been opened.  In particular, `<y>` must
                // execute an unopened read rather than become the glob
                // pattern `y`.
                Node fileHandle = FileHandle.parseFileHandle(parser, true);
                // Preserve the existing quote-like parser's override dispatch
                // for ambiguous barewords.  Named core handles such as
                // <STDOUT> have already resolved above and remain reserved
                // syntax even if a non-CODE stash entry exists.
                if (fileHandle == null && parser.tokens.get(parser.tokenIndex).text.equals(">")
                        && isCompileTimeReadlineOverride(readlineOverride)) {
                    parser.tokenIndex = currentTokenIndex;
                    return StringParser.parseRawString(parser, token.text);
                }
                // parseFileHandle intentionally rejects a few ambiguous
                // barewords for print-style syntax. In diamond syntax the
                // closing `>` has already made this unambiguously a handle,
                // so ensure an unknown lowercase name receives its unopened
                // IO slot too.
                if (fileHandle == null && parser.tokens.get(parser.tokenIndex).text.equals(">")) {
                    GlobalVariable.vivifyGlobalIO(FileHandle.normalizeBarewordHandle(parser, tokenText));
                    fileHandle = FileHandle.parseBarewordHandle(parser, tokenText);
                }
                if (fileHandle != null) {
                    if (parser.tokens.get(parser.tokenIndex).text.equals(">")) {
                        TokenUtils.consume(parser); // Consume the '>' token
                        // Return a BinaryOperatorNode representing a readline operation
                        BinaryOperatorNode readlineNode = new BinaryOperatorNode("readline",
                                fileHandle,
                                new ListNode(parser.tokenIndex), parser.tokenIndex);
                        // Annotate with handle name for error messages (e.g., "FILE")
                        if (fileHandle instanceof IdentifierNode idNode) {
                            readlineNode.setAnnotation("handleName",
                                    idNode.name.startsWith("main::")
                                            ? idNode.name.substring("main::".length())
                                            : idNode.name);
                        } else if (fileHandle instanceof OperatorNode reference
                                && "\\".equals(reference.operator)
                                && reference.operand instanceof OperatorNode glob
                                && "*".equals(glob.operator)
                                && glob.operand instanceof IdentifierNode idNode) {
                            // FileHandle represents a fully-qualified bareword
                            // as \*pkg::HANDLE.  Keep the full spelling: ARGV
                            // is only magical in the main package, so
                            // <foo::ARGV> must remain an ordinary unopened
                            // handle rather than diamond input.
                            readlineNode.setAnnotation("handleName",
                                    idNode.name.startsWith("main::")
                                            ? idNode.name.substring("main::".length())
                                            : idNode.name);
                        } else {
                            // Standard and other pre-resolved bareword handles may be
                            // represented by a glob expression rather than an
                            // IdentifierNode. Preserve the source handle name so the
                            // generated readline path updates runtime-local diagnostics.
                            readlineNode.setAnnotation("handleName", tokenText);
                        }
                        return readlineNode;
                    }
                }
            }

            // Check if the token is a dollar sign, indicating a variable
            if (tokenText.equals("$")) {
                String readlineOverride = "CORE::GLOBAL::readline";
                String localReadline = NameNormalizer.normalizeVariableName(
                        "readline", parser.ctx.symbolTable.getCurrentPackage());
                if (isCompileTimeReadlineOverride(localReadline)
                        || isCompileTimeReadlineOverride(readlineOverride)) {
                    parser.tokenIndex = currentTokenIndex;
                    return StringParser.parseRawString(parser, token.text);
                }
                // Handle the case for <$fh>
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("diamond operator " + token.text + parser.tokens.get(parser.tokenIndex));
                parser.tokenIndex++;
                Node var = Variable.parseVariable(parser, "$"); // Parse the variable following the dollar sign
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("diamond operator var " + var);

                // Check if the next token is a closing angle bracket
                if (parser.tokens.get(parser.tokenIndex).text.equals(">")) {
                    TokenUtils.consume(parser); // Consume the '>' token
                    // Return a BinaryOperatorNode representing a readline operation
                    BinaryOperatorNode readlineNode = new BinaryOperatorNode("readline",
                            var,
                            new ListNode(parser.tokenIndex), parser.tokenIndex);
                    // Annotate with handle name for error messages (e.g., "$f", "$fh")
                    if (var instanceof OperatorNode opNode && opNode.operator.equals("$")
                            && opNode.operand instanceof IdentifierNode idNode) {
                        readlineNode.setAnnotation("handleName", "$" + idNode.name);
                    }
                    return readlineNode;
                }
            }

            // Restore the token index
            parser.tokenIndex = currentTokenIndex;

            // Check if the token is one of the standard input sources
            if (tokenText.equals("STDIN") || tokenText.equals("DATA") || tokenText.equals("ARGV")) {
                // Handle the case for <STDIN>, <DATA>, or <ARGV>
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("diamond operator " + token.text + parser.tokens.get(parser.tokenIndex));
                parser.tokenIndex++;

                // Check if the next token is a closing angle bracket
                if (parser.tokens.get(parser.tokenIndex).text.equals(">")) {
                    TokenUtils.consume(parser); // Consume the '>' token
                    // Return a BinaryOperatorNode representing a readline operation
                    BinaryOperatorNode readlineNode = new BinaryOperatorNode("readline",
                            new IdentifierNode("main::" + tokenText, currentTokenIndex),
                            new ListNode(parser.tokenIndex), parser.tokenIndex);
                    // Annotate with handle name for error messages
                    readlineNode.setAnnotation("handleName", tokenText);
                    return readlineNode;
                }
            }
        }
        // Restore the token index
        parser.tokenIndex = currentTokenIndex;

        if (token.text.equals("<<")) {
            String tokenText = parser.tokens.get(parser.tokenIndex).text;
            if (!tokenText.equals(">>")) {
                return ParseHeredoc.parseHeredoc(parser, tokenText);
            }
        }

        // Handle other cases like <>, <<>>, or <*.*> by parsing as a raw string
        return StringParser.parseRawString(parser, token.text);
    }

    static BinaryOperatorNode parsePrint(Parser parser, LexerToken token, int currentIndex) {
        Node handle;
        ListNode operand;

        parser.debugHeredocState("PRINT_START");

        if (isBracedGlobSlotHandle(parser)) {
            TokenUtils.consume(parser, OPERATOR, "{");
            parser.parsingForLoopVariable = true;
            // The handle may itself contain a braced glob slot, as in
            // `print {*FH{IO}} ...`.  Parsing only the primary consumes
            // `*FH` and leaves `{IO}` where the enclosing print-handle brace
            // expects its closing delimiter.  Parse the complete expression
            // so its postfix slot access remains part of the handle.
            handle = parser.parseExpression(0);
            parser.parsingForLoopVariable = false;
            TokenUtils.consume(parser, OPERATOR, "}");
            operand = ListParser.parseZeroOrMoreList(parser, 1, false, false, false, false);
            operand.handle = handle;
        } else try {
            // A parenthesized bareword call is part of print's argument list,
            // not a parenthesized filehandle form.  In particular, a CODE slot
            // may be installed through a typeglob only when this statement
            // runs, so filehandle probing cannot use the current glob slots to
            // disambiguate it.
            boolean parenthesizedBarewordCall = isParenthesizedBarewordCall(parser);
            operand = ListParser.parseZeroOrMoreList(
                    parser, 0, false, true, !parenthesizedBarewordCall, false, true);
            parser.debugHeredocState("PRINT_PARSE_SUCCESS");
        } catch (PerlCompilerException e) {
            parser.debugHeredocState("PRINT_BEFORE_BACKTRACK");
            // print $fh (1,2,3)
            parser.tokenIndex = currentIndex;
            parser.debugHeredocState("PRINT_AFTER_BACKTRACK");

            boolean paren = false;
            if (peek(parser).text.equals("(")) {
                TokenUtils.consume(parser);
                paren = true;
            }

            parser.parsingForLoopVariable = true;
            Node var = ParsePrimary.parsePrimary(parser);
            parser.parsingForLoopVariable = false;
            if (peek(parser).text.equals(",")) {
                parser.throwCleanError("No comma allowed after filehandle");
            }
            operand = ListParser.parseZeroOrMoreList(parser, 1, false, false, false, false);
            operand.handle = var;

            if (paren) {
                TokenUtils.consume(parser, OPERATOR, ")");
            }
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parsePrint: " + operand.handle + " : " + operand);
        }

        handle = operand.handle;
        operand.handle = null;
        // `$.' immediately followed by concatenation, as in
        // `print $..$ARGV.$_`, is a print argument rather than a filehandle.
        // The lexer represents the second dot as the following expression,
        // which otherwise makes the filehandle probe consume `$.' and discard
        // the leading output value.
        if (isInputLineNumber(handle)) {
            operand.elements.addFirst(handle);
            handle = null;
        }
        // In a print filehandle form, a parenthesized argument list can be
        // followed by `x N`. Perl includes that repetition in print's list;
        // leaving it for the surrounding expression parser repeats print's
        // return value and writes the argument only once. The ordinary
        // unparenthesized list path already consumes this operator.
        if (handle != null && operand.elements.size() == 1
                && peek(parser).text.equals("x")) {
            Node argument = operand.elements.remove(0);
            int precedence = parser.getPrecedence("x");
            operand.elements.add(ParseInfix.parseInfixOperation(parser, argument, precedence));
        }
        if (handle == null) {
            // `print` without arguments means `print to last selected filehandle`
            handle = new OperatorNode("select", new ListNode(currentIndex), currentIndex);
        }
        if (operand.elements.isEmpty()) {
            // `print` without arguments means `print $_`
            operand.elements.add(
                    ParserNodeUtils.scalarUnderscore(parser)
            );
        }
        return new BinaryOperatorNode(token.text, handle, operand, currentIndex);
    }

    private static boolean isBracedGlobSlotHandle(Parser parser) {
        return peek(parser).text.equals("{")
                && parser.tokens.size() > parser.tokenIndex + 2
                && parser.tokens.get(parser.tokenIndex + 1).text.equals("*");
    }

    private static boolean isInputLineNumber(Node node) {
        return node instanceof OperatorNode sigil
                && "$".equals(sigil.operator)
                && sigil.operand instanceof IdentifierNode identifier
                && ".".equals(identifier.name);
    }

    /** True for {@code print(foo(...), ...)}, but not {@code print(FH (...))}. */
    private static boolean isParenthesizedBarewordCall(Parser parser) {
        if (!peek(parser).text.equals("(")) {
            return false;
        }

        int index = parser.tokenIndex + 1;
        while (parser.tokens.get(index).type == WHITESPACE) {
            index++;
        }
        if (parser.tokens.get(index).type != IDENTIFIER) {
            return false;
        }
        index++;

        // Qualified calls such as print(Package::foo(), ...) follow the same
        // rule.  Do not skip whitespace before the call parenthesis: that is
        // the meaningful distinction from print(FH (...)).
        while (parser.tokens.get(index).text.equals("::")) {
            index++;
            if (parser.tokens.get(index).type != IDENTIFIER) {
                return false;
            }
            index++;
        }
        return parser.tokens.get(index).text.equals("(");
    }

    /**
     * Check if a variable name refers to a forced-global variable that cannot
     * be lexicalized with 'my' or 'state'.
     *
     * Perl rule: the following are always global:
     * - $_, @_, %_ (the underscore variables, since Perl 5.30)
     * - $0, $1, $2, ... (digit-only names)
     * - $!, $/, $@, $;, $,, $., $|, etc. (single punctuation character names)
     * - $^W, $^H, etc. (control character / caret variable names)
     */
    private static boolean isGlobalOnlyVariable(String name) {
        if (name == null || name.isEmpty()) return false;

        // Underscore: $_, @_, %_ are all forced global (since Perl 5.30)
        if (name.equals("_")) return true;

        // Digit-only names: $0, $1, $2, ...
        boolean allDigits = true;
        for (int i = 0; i < name.length(); i++) {
            if (!Character.isDigit(name.charAt(i))) {
                allDigits = false;
                break;
            }
        }
        if (allDigits) return true;

        // Single non-identifier character: $!, $/, $@, $;, and Unicode punctuation
        // such as $¶ are all global-only.  Inspect a Unicode code point rather
        // than a UTF-16 code unit so Letter_Number identifiers (for example
        // U+216B) are not mistaken for punctuation.
        if (name.codePointCount(0, name.length()) == 1) {
            int codePoint = name.codePointAt(0);
            if (codePoint != '_' && !IdentifierParser.isPerlIdentifierStart(codePoint)) return true;
        }

        // Control character prefix (caret variables like $^W stored as chr(23))
        if (name.charAt(0) < 32) return true;

        return false;
    }

    /**
     * Format a variable name for display in error messages.
     * Converts internal control character representation back to ^X form.
     * E.g., chr(23) + "" becomes "^W", chr(8) + "MATCH" becomes "^HMATCH".
     */
    private static String formatVarNameForDisplay(String name) {
        if (name == null || name.isEmpty()) return name;
        char first = name.charAt(0);
        if (first < 32) {
            // Control character: convert to ^X notation
            return "^" + (char) (first + 'A' - 1) + name.substring(1);
        }
        return name;
    }

    private static void addVariableToScope(Parser parser, String operator, OperatorNode node,
            int declarationSourceIndex) {
        EmitterContext ctx = parser.ctx;
        String sigil = node.operator;
        if ("$@%".contains(sigil)) {
            // not "undef"
            Node identifierNode = node.operand;
            if (identifierNode instanceof IdentifierNode) { // my $a
                String name = ((IdentifierNode) identifierNode).name;
                String var = sigil + name;

                // Check for global-only variables in my/state declarations
                // Perl: "Can't use global $0 in "my""
                if ((operator.equals("my") || operator.equals("state"))
                        && isGlobalOnlyVariable(name)) {
                    throw new PerlCompilerException(
                            declarationSourceIndex,
                            "Can't use global " + sigil + formatVarNameForDisplay(name)
                                    + " in \"" + operator + "\"",
                            ctx.errorUtil
                    );
                }

                // Check for redeclaration warnings
                if (operator.equals("our")) {
                    // For 'our', only warn if redeclared in the same package (matching Perl behavior)
                    if (ctx.symbolTable.isOurVariableRedeclaredInSamePackage(var)) {
                        System.err.println(
                                ctx.errorUtil.errorMessage(node.getIndex(),
                                        "\"our\" variable " + var + " redeclared"));
                    }

                    // Perl installs the declared glob slot while compiling the
                    // declaration, before a following initializer executes.
                    // BEGIN blocks (and circular module loads such as
                    // DateTime::Duration -> DateTime::Types) can therefore see
                    // `our $VERSION` in the package stash immediately.
                    String fullName = NameNormalizer.normalizeVariableName(
                            name, ctx.symbolTable.getCurrentPackage());
                    switch (sigil) {
                        case "$" -> {
                            // Materialize the glob only. `our` is lexical, so it does not
                            // make the variable visible to strict vars elsewhere; imports do.
                            GlobalVariable.getGlobalVariable(fullName);
                        }
                        case "@" -> {
                            GlobalVariable.getGlobalArray(fullName);
                            GlobalVariable.declareGlobalArray(fullName);
                        }
                        case "%" -> {
                            GlobalVariable.getGlobalHash(fullName);
                            GlobalVariable.declareGlobalHash(fullName);
                        }
                    }
                } else {
                    // For 'my'/'local', warn if redeclared in the same scope (warnings 'shadow')
                    boolean redeclaredInCurrentScope =
                            ctx.symbolTable.getVariableIndexInCurrentScope(var) != -1;
                    // A method's implicit $self lives in the scope surrounding
                    // its parsed body block. Treat a declaration in that body
                    // as same-scope shadowing, while leaving nested blocks with
                    // their ordinary lexical shadowing behavior.
                    boolean redeclaredImplicitMethodSelf = parser.isInMethod
                            && "$self".equals(var)
                            && ctx.symbolTable.getVariableIndexInParentScope(var) != -1;
                    if (WarningFlags.ckWarnForScope(ctx.symbolTable, "shadow")
                            && (redeclaredInCurrentScope || redeclaredImplicitMethodSelf)) {
                        WarnDie.warn(new RuntimeScalar(
                                        "\"" + operator + "\" variable " + var
                                                + " masks earlier declaration in same scope"),
                                new RuntimeScalar(ctx.errorUtil.warningLocation(node.getIndex())));
                    }
                }
                
                int lexicalPadSlot = ctx.symbolTable.addVariable(var, operator, node);
                node.setAnnotation("lexicalPadSlot", lexicalPadSlot);
                // Perl materializes the corresponding typeglob as soon as an
                // `our` declaration is compiled.  BEGIN blocks later in the
                // same compilation unit can therefore observe (for example)
                // `our $VERSION` through the package stash before its runtime
                // assignment executes.
                if (operator.equals("our")) {
                    String fullName = NameNormalizer.normalizeVariableName(
                            name, ctx.symbolTable.getCurrentPackage());
                    switch (sigil) {
                        case "$" -> {
                            GlobalVariable.getGlobalVariable(fullName);
                        }
                        case "@" -> {
                            GlobalVariable.declareGlobalArray(fullName);
                            GlobalVariable.getGlobalArray(fullName);
                        }
                        case "%" -> {
                            GlobalVariable.declareGlobalHash(fullName);
                            GlobalVariable.getGlobalHash(fullName);
                        }
                    }
                }
                // Note: the isDeclaredReference flag is stored in node.annotations
                // and will be used during code generation
            }
        }
    }

    static OperatorNode parseVariableDeclaration(Parser parser, String operator, int currentIndex,
            int declarationSourceIndex) {

        String varType = null;
        // Fullwidth and other compatibility letters are not XID_START, so
        // the lexer deliberately exposes them as STRING tokens.  In a typed
        // declaration they are nevertheless the class-name candidate and
        // Perl diagnoses a missing class before considering the target.
        if (peek(parser).type == STRING) {
            String packageName = peek(parser).text;
            int afterType = Whitespace.skipWhitespace(parser, parser.tokenIndex + 1, parser.tokens);
            String following = parser.tokens.get(afterType).text;
            if ("$".equals(following) || "@".equals(following) || "%".equals(following)
                    || "\\".equals(following) || "(".equals(following) || "=".equals(following)) {
                parser.throwCleanError("No such class " + packageName);
            }
        }
        if (peek(parser).type == IDENTIFIER) {
            String tokenText = peek(parser).text;

            // Handle 'my __PACKAGE__ $var' and 'my __CLASS__ $var' syntax.
            // __PACKAGE__ is a compile-time constant that resolves to the current
            // package name when used as a type annotation in variable declarations.
            if (tokenText.equals("__PACKAGE__") || tokenText.equals("__CLASS__")) {
                TokenUtils.consume(parser); // consume __PACKAGE__/__CLASS__
                varType = parser.ctx.symbolTable.getCurrentPackage();
            } else {
                // If a package name follows, then it is a type declaration.
                // In Perl, `my Foo::Bar $x` is valid when Foo::Bar is loaded.
                // We accept the type name at parse time when unambiguously followed
                // by a sigil ($, @, %, \) or opening paren, and defer the "No such class"
                // check to runtime — matching Perl's behavior while handling the JVM
                // architectural difference (entire file compiled before execution).
                int currentIndex2 = parser.tokenIndex;
                String packageName = IdentifierParser.parseSubroutineIdentifier(parser);
                String typeAlias = resolveTypedPackageConstant(
                        packageName, parser.ctx.symbolTable.getCurrentPackage());
                if (typeAlias != null) {
                    packageName = typeAlias;
                } else if (packageName.length() > 2 && packageName.endsWith("::")) {
                    // A bareword class name drops its trailing "::" (my Foo:: $x
                    // declares type Foo), unlike a class name given as a string.
                    packageName = packageName.substring(0, packageName.length() - 2);
                }
                LexerToken afterType = peek(parser);
                boolean followedBySigil = "$".equals(afterType.text) || "@".equals(afterType.text)
                        || "%".equals(afterType.text) || "\\".equals(afterType.text)
                        || "(".equals(afterType.text);
                if (followedBySigil) {
                    // Unambiguously a type annotation (followed by a variable sigil or paren list)
                    boolean evalSource = parser.ctx.compilerOptions.fileName != null
                            && parser.ctx.compilerOptions.fileName.startsWith("(eval");
                    if ((parser.parsingForLoopVariable || evalSource)
                            && !GlobalVariable.isPackageLoaded(packageName)) {
                        parser.throwCleanError("No such class " + packageName);
                    }
                    varType = packageName;
                } else if ("=".equals(afterType.text)
                        && packageName.codePoints().anyMatch(cp -> cp > 0x7F)
                        && !GlobalVariable.isPackageLoaded(packageName)) {
                    parser.throwCleanError("No such class " + packageName);
                } else if (GlobalVariable.isPackageLoaded(packageName)) {
                    varType = packageName;
                } else {
                    // Backtrack
                    parser.tokenIndex = currentIndex2;
                }
            }
        }

        // Check if this is a declared reference (my \$x, our \@array, etc.)
        boolean isDeclaredReference = false;
        if (peek(parser).type == OPERATOR && peek(parser).text.equals("\\")) {
            isDeclaredReference = true;

            // Check if declared_refs feature is enabled
            if (!parser.ctx.symbolTable.isFeatureCategoryEnabled("declared_refs")) {
                throw new PerlCompilerException(
                        currentIndex,
                        "The experimental declared_refs feature is not enabled",
                        parser.ctx.errorUtil
                );
            }

            // Emit experimental warning if warnings are enabled
            if (parser.ctx.symbolTable.isWarningCategoryEnabled("experimental::declared_refs")) {
                // Use WarnDie.warn to respect $SIG{__WARN__} handler
                try {
                    WarnDie.warn(
                            new RuntimeScalar("Declaring references is experimental"),
                            new RuntimeScalar(parser.ctx.errorUtil.warningLocation(currentIndex))
                    );
                } catch (Exception e) {
                    // If warning system isn't initialized yet, fall back to System.err
                    System.err.println("Declaring references is experimental" + parser.ctx.errorUtil.warningLocation(currentIndex) + ".");
                }
            }

            TokenUtils.consume(parser, OPERATOR, "\\");
        }

        // Create OperatorNode ($, @, %), ListNode (includes undef), SubroutineNode
        // An `our` alias is visible inside its initializer. Register a simple
        // target before parsing it so strict-vars resolution of an initializer
        // such as `our $V = $V = 119` sees the package alias on the RHS.
        String earlyOurTarget = null;
        if (operator.equals("our")) {
            int targetIndex = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
            if (targetIndex < parser.tokens.size()) {
                String sigil = parser.tokens.get(targetIndex).text;
                if ((sigil.equals("$") || sigil.equals("@") || sigil.equals("%"))
                        && targetIndex + 1 < parser.tokens.size()
                        && parser.tokens.get(targetIndex + 1).type == IDENTIFIER) {
                    String name = parser.tokens.get(targetIndex + 1).text;
                    boolean simpleName = !name.contains("::")
                            && (targetIndex + 2 >= parser.tokens.size()
                                || !parser.tokens.get(targetIndex + 2).text.equals("::"));
                    int afterName = Whitespace.skipWhitespace(parser, targetIndex + 2, parser.tokens);
                    String variable = sigil + name;
                    if (simpleName && afterName < parser.tokens.size()
                            && parser.tokens.get(afterName).text.equals("=")
                            && parser.ctx.symbolTable.getSymbolEntry(variable) == null) {
                        parser.ctx.symbolTable.addVariable(variable, "our_initializer", null);
                        if (sigil.equals("$")) {
                            String fullName = NameNormalizer.normalizeVariableName(
                                    name, parser.ctx.symbolTable.getCurrentPackage());
                            GlobalVariable.getGlobalVariable(fullName);
                        }
                        earlyOurTarget = variable;
                    }
                }
            }
        }

        // Suppress strict vars check while parsing the variable being declared
        boolean savedParsingDeclaration = parser.parsingDeclaration;
        parser.parsingDeclaration = true;
        Node operand = ParsePrimary.parsePrimary(parser);
        parser.parsingDeclaration = savedParsingDeclaration;
        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parseVariableDeclaration " + operator + ": " + operand + " (ref=" + isDeclaredReference + ")");

        validateQualifiedDeclarationTarget(parser, operator, operand);

        // A declaration list may only contain declaration targets.  Keep the
        // two special forms Perl diagnoses explicitly from falling through to
        // the generic emitter's "Not implemented" error.
        if (operand instanceof ListNode listNode && listNode.elements.size() == 1) {
            Node declared = listNode.elements.getFirst();
            if (declared instanceof TernaryOperatorNode) {
                throwDeclarationEofError(parser,
                        "Can't declare conditional expression in \"" + operator + "\"");
            }
            if (declared instanceof BlockNode block && block.getBooleanAnnotation("blockIsDoBlock")) {
                throwDeclarationEofError(parser,
                        "Can't declare do block in \"" + operator + "\"");
            }
        }

        OperatorNode nestedDeclaration = findNestedDeclaration(operand);
        if (nestedDeclaration != null) {
            ErrorMessageUtil.SourceLocation location =
                    parser.ctx.errorUtil.getSourceLocationAccurate(nestedDeclaration.tokenIndex);
            throw new PerlParserException("Can't redeclare \"" + nestedDeclaration.operator
                    + "\" in \"" + operator + "\" at " + location.fileName()
                    + " line " + location.lineNumber() + ", near \""
                    + nestedDeclarationContext(parser, nestedDeclaration) + "\"");
        }

        // Add variables to the scope
        if (operand instanceof ListNode listNode) { // my ($a, $b)  our ($a, $b)
            // process each item of the list; then returns the list
            List<Node> transformedElements = new ArrayList<>();
            boolean hasTransformation = false;

            for (int i = 0; i < listNode.elements.size(); i++) {
                Node element = listNode.elements.get(i);
                if (element instanceof OperatorNode operandNode) {
                    if (operator.equals("state") && operandNode.id == 0) {
                        // Parenthesized declarations keep their targets in a
                        // ListNode. Give each target the same persistent id
                        // assigned to a direct `state $var` declaration.
                        operandNode.id = EmitterMethodCreator.classCounter.getAndIncrement();
                    }
                    // Check if this element is a reference operator (backslash)
                    // This handles cases like my(\$x) where the backslash is inside the parentheses
                    if (operandNode.operator.equals("\\") && operandNode.operand instanceof OperatorNode varNode) {
                        // This is a declared reference inside parentheses: my(\$x), my(\@arr), my(\%hash)

                        // Check if declared_refs feature is enabled
                        if (!parser.ctx.symbolTable.isFeatureCategoryEnabled("declared_refs")) {
                            throw new PerlCompilerException(
                                    operandNode.tokenIndex,
                                    "The experimental declared_refs feature is not enabled",
                                    parser.ctx.errorUtil
                            );
                        }

                        // Emit experimental warning if warnings are enabled
                        if (parser.ctx.symbolTable.isWarningCategoryEnabled("experimental::declared_refs")) {
                            // Use WarnDie.warn to respect $SIG{__WARN__} handler
                            try {
                                WarnDie.warn(
                                        new RuntimeScalar("Declaring references is experimental"),
                                        new RuntimeScalar(parser.ctx.errorUtil.warningLocation(operandNode.tokenIndex))
                                );
                            } catch (Exception e) {
                                // If warning system isn't initialized yet, fall back to System.err
                                System.err.println("Declaring references is experimental" + parser.ctx.errorUtil.warningLocation(operandNode.tokenIndex) + ".");
                            }
                        }

                        // Declared references always create scalar variables
                        // Convert the variable to a scalar if it's an array or hash
                        OperatorNode scalarVarNode = varNode;
                        if (varNode.operator.equals("@") || varNode.operator.equals("%")) {
                            // Create a scalar version of the variable
                            scalarVarNode = new OperatorNode("$", varNode.operand, varNode.tokenIndex);
                        }
                        scalarVarNode.setAnnotation("isDeclaredReference", true);
                        scalarVarNode.setAnnotation("declaredReferenceOriginalSigil", varNode.operator);
                        addVariableToScope(parser, operator, scalarVarNode, declarationSourceIndex);
                        // Also mark the original nodes
                        varNode.setAnnotation("isDeclaredReference", true);
                        operandNode.setAnnotation("isDeclaredReference", true);

                        // Transform the AST: replace \@arr with $arr in the list
                        transformedElements.add(scalarVarNode);
                        hasTransformation = true;
                    } else {
                        if (isDeclaredReference) {
                            operandNode.setAnnotation("isDeclaredReference", true);
                        }
                        addVariableToScope(parser, operator, operandNode, declarationSourceIndex);
                        if (earlyOurTarget != null
                                && element instanceof OperatorNode declaredTarget
                                && declaredTarget.operand instanceof IdentifierNode declaredName
                                && (declaredTarget.operator + declaredName.name).equals(earlyOurTarget)) {
                            parser.ctx.symbolTable.replaceVariable(
                                    earlyOurTarget, "our", declaredTarget);
                        }
                        transformedElements.add(element);
                    }
                } else {
                    transformedElements.add(element);
                }
            }

            // If we transformed any elements, replace the list elements
            if (hasTransformation) {
                listNode.elements.clear();
                listNode.elements.addAll(transformedElements);
            }
        } else if (operand instanceof OperatorNode operandNode) {

            if (operator.equals("state")) {
                // Give the variable a persistent id (See: PersistentVariable.java)
                if (operandNode.id == 0) {
                    operandNode.id = EmitterMethodCreator.classCounter.getAndIncrement();
                }
            }

            if (isDeclaredReference) {
                operandNode.setAnnotation("isDeclaredReference", true);
            }
            addVariableToScope(parser, operator, operandNode, declarationSourceIndex);
            if (earlyOurTarget != null) {
                parser.ctx.symbolTable.replaceVariable(earlyOurTarget, "our", operandNode);
            }
        }

        OperatorNode decl = new OperatorNode(operator, operand, currentIndex);
        if (operator.equals("our")) {
            decl.setAnnotation("ourPackage", parser.ctx.symbolTable.getCurrentPackage());
        }
        if (isDeclaredReference) {
            decl.setAnnotation("isDeclaredReference", true);
        }
        if (varType != null) {
            decl.setAnnotation("varType", varType);
            // Typed lexicals retain their type on the declaration target as
            // well as on the wrapping `my` node.  Later postfix parsing (for
            // example $obj->{field} and @obj{...}) resolves the lexical via
            // the symbol table and therefore cannot recover metadata kept
            // solely on the declaration wrapper.
            if (operand instanceof OperatorNode operandNode) {
                operandNode.setAnnotation("varType", varType);
            } else if (operand instanceof ListNode listNode) {
                for (Node element : listNode.elements) {
                    if (element instanceof OperatorNode elementNode) {
                        elementNode.setAnnotation("varType", varType);
                    }
                }
            }
        }

        // Initialize a list to store any attributes the declaration might have.
        List<String> attributes = new ArrayList<>();
        // While there are attributes (denoted by a colon ':'), we keep parsing them.
        //
        // But the ':' may also belong to an enclosing ternary expression — e.g.
        // `COND ? my $var : $fallback`. We disambiguate by looking past the ':':
        //   - IDENTIFIER       → attribute name                 → parse
        //   - `=` `;` `,` `)`  → empty attribute list           → parse (consume ':')
        //   - anything else    → looks like a ternary alt       → break
        //
        // The look-ahead scans the raw tokens array and does not mutate
        // parser.tokenIndex so the rollback is always exact.
        while (peek(parser).text.equals(":")) {
            int lookIdx = parser.tokenIndex + 1;
            while (lookIdx < parser.tokens.size()
                    && parser.tokens.get(lookIdx).type == WHITESPACE) {
                lookIdx++;
            }
            if (lookIdx >= parser.tokens.size()) break;
            LexerToken after = parser.tokens.get(lookIdx);
            boolean looksLikeAttr =
                    after.type == IDENTIFIER
                            || after.text.equals("=")
                            || after.text.equals(";")
                            || after.text.equals(",")
                            || after.text.equals(")");
            if (!looksLikeAttr) {
                break;
            }
            consumeAttributes(parser, attributes);
        }

        // Detect scalar/array/hash dereferences in my/our/state declarations.
        // E.g., "our ${""}", "my $$foo" — these are dereferences, not simple variables.
        // Perl 5: "Can't declare scalar dereference in 'our'" etc.
        if (!attributes.isEmpty() || peek(parser).text.equals("=") || peek(parser).text.equals(";")) {
            checkForDereference(parser, operator, operand);
        }

        if (!attributes.isEmpty()) {
            // Determine the package for MODIFY_*_ATTRIBUTES lookup
            String attrPackage = varType != null ? varType : parser.ctx.symbolTable.getCurrentPackage();
            
            // Validate and dispatch variable attributes.
            // For 'our': dispatch at compile time (global vars already exist).
            // For 'my'/'state': validate at compile time, dispatch at runtime
            //   (the actual lexical variable doesn't exist yet during parsing).
            callModifyVariableAttributes(parser, attrPackage, operator, operand, attributes);

            // Add the attributes and package to the operand annotations
            // so the emitter can dispatch at runtime for my/state variables.
            java.util.Map<String, Object> newAnnotations;
            if (decl.annotations != null) {
                newAnnotations = new java.util.HashMap<>(decl.annotations);
            } else {
                newAnnotations = new java.util.HashMap<>();
            }
            newAnnotations.put("attributes", attributes);
            newAnnotations.put("attributePackage", attrPackage);
            decl.annotations = newAnnotations;
        }

        return decl;
    }

    /** Lexicals cannot declare a package-qualified variable target. */
    /** Resolve a compile-time constant used as a typed lexical's class name. */
    private static String resolveTypedPackageConstant(String candidate, String currentPackage) {
        String constantName = NameNormalizer.normalizeVariableName(candidate, currentPackage);
        RuntimeScalar constantRef = GlobalVariable.createPseudoConstantCodeRef(constantName);
        if (constantRef == null || !(constantRef.value instanceof RuntimeCode code)
                || code.constantValue == null || code.constantValue.elements.size() != 1) {
            return null;
        }
        RuntimeBase value = code.constantValue.elements.getFirst();
        if (value == null) {
            return null;
        }
        String packageName = value.scalar().toString();
        return GlobalVariable.isPackageLoaded(packageName) ? packageName : null;
    }

    private static void validateQualifiedDeclarationTarget(Parser parser, String declaration, Node operand) {
        if (!(operand instanceof OperatorNode variable)
                || !(variable.operand instanceof IdentifierNode identifier)) {
            return;
        }
        String name = identifier.name;
        if (!name.contains("::")) {
            return;
        }
        String rendered = variable.operator + name;
        if ("our".equals(declaration)) {
            parser.throwCleanError("No package name allowed for variable " + rendered + " in \"our\"");
        }
        if ("my".equals(declaration) || "state".equals(declaration)) {
            parser.throwCleanError("\"" + declaration + "\" variable " + rendered
                    + " can't be in a package");
        }
    }

    /** A declaration list cannot contain another my/our/state declaration. */
    private static OperatorNode findNestedDeclaration(Node node) {
        if (node instanceof OperatorNode operatorNode) {
            if (operatorNode.operator.equals("my") || operatorNode.operator.equals("our")
                    || operatorNode.operator.equals("state")) {
                return operatorNode;
            }
            return null;
        }
        if (node instanceof ListNode listNode) {
            for (Node element : listNode.elements) {
                OperatorNode nested = findNestedDeclaration(element);
                if (nested != null) return nested;
            }
        }
        return null;
    }

    /**
     * Perl includes the punctuation immediately preceding a nested declaration
     * in its diagnostic, such as {@code (our} or {@code , our}.
     */
    private static String nestedDeclarationContext(Parser parser, OperatorNode declaration) {
        // Declaration nodes retain the parser position immediately after the
        // declaration keyword.  Locate the keyword itself before collecting
        // the preceding punctuation and its intervening whitespace.
        int declarationIndex = Math.min(declaration.tokenIndex, parser.tokens.size() - 1);
        while (declarationIndex >= 0
                && !declaration.operator.equals(parser.tokens.get(declarationIndex).text)) {
            declarationIndex--;
        }
        if (declarationIndex < 0) {
            return declaration.operator;
        }

        int contextStart = declarationIndex - 1;
        while (contextStart >= 0
                && parser.tokens.get(contextStart).type == WHITESPACE) {
            contextStart--;
        }
        StringBuilder context = new StringBuilder();
        for (int index = Math.max(0, contextStart); index <= declarationIndex; index++) {
            context.append(parser.tokens.get(index).text);
        }
        return context.toString();
    }

    private static void throwDeclarationEofError(Parser parser, String message) {
        int locationIndex = parser.tokenIndex;
        if (locationIndex > 0 && locationIndex < parser.tokens.size()
                && parser.tokens.get(locationIndex).type == NEWLINE) {
            // Parsing stops on the terminator token; use the last token of the
            // declaration rather than the next physical source line.
            locationIndex--;
        } else if (locationIndex > 1 && locationIndex < parser.tokens.size()
                && parser.tokens.get(locationIndex).type == EOF
                && parser.tokens.get(locationIndex - 1).type == NEWLINE) {
            // The core-test harness writes a trailing newline.  Attribute an
            // EOF declaration error to the physical line that contains the
            // declaration, as Perl does.
            locationIndex -= 2;
        }
        var location = parser.ctx.errorUtil.getSourceLocationAccurate(locationIndex);
        throw new PerlParserException(message + " at " + location.fileName()
                + " line " + location.lineNumber() + ", at EOF");
    }

    /**
     * Check if a variable in a my/our/state declaration is actually a dereference.
     * E.g., "our ${""}", "my $$foo" — Perl 5 errors with:
     * "Can't declare scalar dereference in 'our'" etc.
     */
    private static void checkForDereference(Parser parser, String operator, Node operand) {
        if (!(operand instanceof OperatorNode opNode)) return;
        String sigil = opNode.operator;
        if (!"$@%".contains(sigil)) return;

        // A simple variable has IdentifierNode as operand.
        // A dereference has OperatorNode, BlockNode, etc.
        if (opNode.operand instanceof IdentifierNode) return;

        String typeName = switch (sigil) {
            case "$" -> "scalar";
            case "@" -> "array";
            case "%" -> "hash";
            default -> "scalar";
        };
        throw new PerlCompilerException(
                opNode.tokenIndex,
                "Can't declare " + typeName + " dereference in \"" + operator + "\"",
                parser.ctx.errorUtil
        );
    }

    static OperatorNode parseOperatorWithOneOptionalArgument(Parser parser, LexerToken token) {
        Node operand;
        // Handle operators with one optional argument
        String text = token.text;
        int argumentIndex = parser.tokenIndex;
        if (text.equals("chdir")) {
            int argumentStart = parser.tokenIndex;
            boolean parenthesized = TokenUtils.peek(parser).text.equals("(");
            if (parenthesized) {
                TokenUtils.consume(parser);
            }
            LexerToken next = TokenUtils.peek(parser);
            if (next.type == IDENTIFIER && next.text.matches("^[A-Z_][A-Z0-9_]*$")) {
                TokenUtils.consume(parser);
                String name = next.text;
                GlobalVariable.vivifyGlobalIO(FileHandle.normalizeBarewordHandle(parser, name));
                operand = FileHandle.parseBarewordHandle(parser, name);
                if (operand != null) {
                    if (parenthesized) {
                        TokenUtils.consume(parser, OPERATOR, ")");
                    }
                    return new OperatorNode(text, operand, parser.tokenIndex);
                }
                // A same-named subroutine is not a filehandle. Restore the
                // ordinary argument path when FileHandle rejects the name.
                parser.tokenIndex = argumentStart;
            } else {
                // Let the standard argument parser handle strings, variables,
                // and other non-bareword operands below.
                parser.tokenIndex = argumentStart;
            }
        }
        boolean implicitArray = (text.equals("shift") || text.equals("pop"))
                && !TokenUtils.peek(parser).text.equals("(");
        operand = ListParser.parseZeroOrOneList(parser, 0, text);
        implicitArray = implicitArray && ((ListNode) operand).elements.isEmpty()
                && parser.ctx.symbolTable.isInSubroutineBody();
        if (text.equals("chdir") && operand instanceof ListNode list
                && list.elements.size() == 1
                && list.elements.getFirst() instanceof IdentifierNode identifier) {
            String name = identifier.name;
            GlobalVariable.vivifyGlobalIO(FileHandle.normalizeBarewordHandle(parser, name));
            Node fileHandle = FileHandle.parseBarewordHandle(parser, name);
            if (fileHandle != null) {
                list.elements.set(0, fileHandle);
            }
        }
        if (((ListNode) operand).elements.isEmpty()) {
            switch (text) {
                case "sleep":
                    operand = new NumberNode(Long.toString(Long.MAX_VALUE), parser.tokenIndex);
                    break;
                case "pop":
                case "shift":
                    // create `@_` variable
                    // in main program, use `@ARGV`
                    boolean isSub = parser.ctx.symbolTable.isInSubroutineBody();
                    operand = isSub ? atUnderscore(parser) : atArgv(parser);
                    break;
                case "localtime":
                case "gmtime":
                case "caller":
                case "reset":
                case "select":
                    // default to empty list
                    break;
                case "srand":
                    operand = new OperatorNode("undef", null, parser.tokenIndex);
                    break;
                case "exit":
                    // create "0"
                    operand = new NumberNode("0", parser.tokenIndex);
                    break;
                case "undef":
                    operand = null;
                    break;  // leave it empty
                case "rand":
                    // create "1"
                    operand = new NumberNode("1", parser.tokenIndex);
                    break;
                default:
                    // create `$_` variable
                    operand = ParserNodeUtils.scalarUnderscore(parser);
                    break;
            }
        }
        if ((text.equals("pop") || text.equals("shift")) && operand instanceof ListNode listNode
                && !listNode.elements.isEmpty()) {
            Node argument = listNode.elements.getFirst();
            Node arrayOperand = argument;
            if (arrayOperand instanceof OperatorNode declaration
                    && (declaration.operator.equals("my")
                    || declaration.operator.equals("our")
                    || declaration.operator.equals("local"))) {
                arrayOperand = declaration.operand;
                if (arrayOperand instanceof ListNode declaredList
                        && declaredList.elements.size() == 1) {
                    arrayOperand = declaredList.elements.getFirst();
                }
            }
            if (!(arrayOperand instanceof OperatorNode operatorNode && operatorNode.operator.equals("@"))) {
                String kind = arrayOperationArgumentKind(parser, arrayOperand);
                String message = "Type of arg 1 to " + text + " must be array (not " + kind + ")";
                if (kind.equals("constant item")) {
                    parser.throwError(argumentIndex, message);
                }
                parser.deferErrorAtToken(argumentIndex, message);
            }
        }
        OperatorNode result = new OperatorNode(text, operand, parser.tokenIndex);
        if (implicitArray) {
            DeparseSource.noteImplicitArrayBuiltin(parser, result, argumentIndex);
        }
        return result;
    }

    public static OperatorNode parseSelect(Parser parser, LexerToken token, int currentIndex) {
        // Handle 'select' operator with two different syntaxes:
        // 1. select FILEHANDLE or select (returns/sets current filehandle)
        // 2. select RBITS,WBITS,EBITS,TIMEOUT (syscall)
        ListNode listNode1 = ListParser.parseZeroOrMoreList(parser, 0, false, true, false, false);
        int argCount = listNode1.elements.size();
        if (argCount == 1) {
            // select FILEHANDLE
            if (listNode1.elements.getFirst() instanceof IdentifierNode identifierNode) {
                // Autovivify the filehandle IO slot so parseBarewordHandle succeeds
                GlobalVariable.vivifyGlobalIO(FileHandle.normalizeBarewordHandle(parser, identifierNode.name));
                Node handle = FileHandle.parseBarewordHandle(parser, identifierNode.name);
                if (handle != null) {
                    // handle is Bareword
                    listNode1.elements.set(0, handle);
                }
            }
            return new OperatorNode(token.text, listNode1, currentIndex);
        } else if (argCount == 0 || argCount == 4) {
            // select or
            // select RBITS,WBITS,EBITS,TIMEOUT (syscall version)
            return new OperatorNode(token.text, listNode1, currentIndex);
        } else {
            throw new PerlCompilerException(parser.tokenIndex,
                    "Wrong number of arguments for select: expected 0, 1, or 4, got " + argCount,
                    parser.ctx.errorUtil);
        }
    }

    static OperatorNode parseKeys(Parser parser, LexerToken token, int currentIndex) {
        String operator = token.text;
        Node operand;
        // Handle operators with a single operand. `scalar` binds less tightly
        // than arithmetic operators, so its operand includes expressions such
        // as `scalar @array % 2`. keys/values/each retain their conventional
        // single-aggregate operand boundary (`keys(%hash) * 4`).
        if (operator.equals("scalar") || operator.equals("values") || operator.equals("keys") || operator.equals("each")) {
            // parseExpression stops before an operator whose precedence is
            // equal to the supplied floor. scalar needs the named-unary
            // boundary above relational operators while admitting arithmetic
            // and binding operators such as %, +, and =~. The aggregate
            // operators must stop before those arithmetic operations.
            int operandPrecedence = operator.equals("scalar")
                    ? parser.getPrecedence("isa") + 1
                    : parser.getPrecedence("=~");
            int argumentIndex = parser.tokenIndex;
            // A parenthesized scalar operand is already a complete expression.
            // Parsing it with the low precedence used by bare `scalar EXPR`
            // would continue past the closing parenthesis and absorb following
            // arithmetic (for example, `2 * scalar(keys %h) + 2`).
            operand = operator.equals("scalar") && peek(parser).text.equals("(")
                    ? ParsePrimary.parsePrimary(parser)
                    : parser.parseExpression(operandPrecedence);
            // Check if operand is null (no argument provided)
            if (operand == null) {
                throw new PerlCompilerException(currentIndex, "Not enough arguments for " + operator, parser.ctx.errorUtil);
            }
            // Perl parses a trailing parenthesis-free qw list as an extra
            // argument here. Consume it so the scalar aggregate diagnostic is
            // emitted by the operator at runtime rather than by the lexer.
            if (!operator.equals("scalar") && peek(parser).text.equals("qw")) {
                ParsePrimary.parsePrimary(parser);
            }
            // scalar can accept comma expressions like scalar((nil) x 3, 1)
            // but values/keys/each need single operand check
            if (!operator.equals("scalar")) {
                operand = ensureOneOperand(parser, token, operand);
                if (operand instanceof IdentifierNode) {
                    parser.throwError(argumentIndex,
                            "Type of arg 1 to " + operator + " must be hash or array (not constant item)");
                }
            }
        } else {
            operand = ParsePrimary.parsePrimary(parser);
            // Check if operand is null (no argument provided)
            if (operand == null) {
                throw new PerlCompilerException(currentIndex, "Not enough arguments for " + operator, parser.ctx.errorUtil);
            }
            operand = ensureOneOperand(parser, token, operand);
        }
        if (operator.equals("scalar")) {
            // Retain scalar's context through prototype-driven call argument
            // compilation, where the bytecode backend otherwise sees only
            // the enclosing list context.
            markScalarRanges(operand);
        }
        return new OperatorNode(operator, operand, currentIndex);
    }

    private static void markScalarRanges(Node node) {
        if (node instanceof BinaryOperatorNode range
                && (range.operator.equals("..") || range.operator.equals("..."))) {
            range.setAnnotation("forceScalarRange", true);
            return;
        }
        if (node instanceof ListNode list && !list.elements.isEmpty()) {
            // scalar LIST returns its final expression.
            markScalarRanges(list.elements.getLast());
        }
    }

    public static Node ensureOneOperand(Parser parser, LexerToken token, Node operand) {
        if (operand instanceof ListNode listNode) {
            if (listNode.elements.size() != 1) {
                throw new PerlCompilerException(parser.tokenIndex, "Too many arguments for " + token.text, parser.ctx.errorUtil);
            }
            operand = listNode.elements.getFirst();
        }
        return operand;
    }

    static OperatorNode parseDelete(Parser parser, LexerToken token, int currentIndex) {
        Node operand;

        // Check for 'delete local' syntax
        LexerToken nextToken = peek(parser);
        if (nextToken.text.equals("local")) {
            parser.parsedLocal = true;
            TokenUtils.consume(parser); // consume 'local'
            parser.parsingTakeReference = true;
            operand = ListParser.parseZeroOrOneList(parser, 1);
            parser.parsingTakeReference = false;

            if (operand instanceof ListNode listNode) {
                transformCodeRefPatterns(parser, listNode, token.text);
            }

            return new OperatorNode("delete_local", operand, currentIndex);
        }

        // Handle 'delete' and 'exists' operators with special parsing context
        parser.parsingTakeReference = true;    // don't call `&subr` while parsing "Take reference"
        operand = ListParser.parseZeroOrOneList(parser, 1);
        parser.parsingTakeReference = false;

        // Handle &{string} patterns for delete/exists operators (no transformation, direct handling)
        if (operand instanceof ListNode listNode) {
            transformCodeRefPatterns(parser, listNode, token.text);
            if (listNode.elements.size() == 1) {
                Node argument = listNode.elements.getFirst();
                if (operatorNameIsInvalidExistsSubroutineCall(token.text, argument)) {
                    // At end of input the cursor sits after the synthetic newline;
                    // anchor this diagnostic at the closing call parenthesis.
                    parser.throwCleanError(Math.max(0, parser.tokenIndex - 2),
                            "exists argument is not a subroutine name");
                }
                if (!isDeleteExistsTarget(argument)) {
                    String requirement = token.text.equals("exists")
                            ? "a HASH or ARRAY element or a subroutine"
                            : "a HASH or ARRAY element or slice";
                    parser.throwCleanError(token.text + " argument is not " + requirement);
                }
            }
        }

        return new OperatorNode(token.text, operand, currentIndex);
    }

    private static boolean operatorNameIsInvalidExistsSubroutineCall(String operator, Node argument) {
        return operator.equals("exists")
                && argument instanceof BinaryOperatorNode call
                && call.operator.equals("(")
                && call.left instanceof OperatorNode callee
                && callee.operator.equals("&");
    }

    private static boolean isDeleteExistsTarget(Node argument) {
        if (argument instanceof ListNode list && list.elements.size() == 1) {
            return isDeleteExistsTarget(list.elements.getFirst());
        }
        if (argument instanceof BlockNode block && block.elements.size() == 1) {
            return isDeleteExistsTarget(block.elements.getFirst());
        }
        // A leading + is a Perl parse disambiguator, not part of the
        // lvalue target: exists +($ref // 0)->{key} is valid.
        if (argument instanceof OperatorNode unaryPlus && unaryPlus.operator.equals("+")) {
            return isDeleteExistsTarget(unaryPlus.operand);
        }
        if (argument instanceof OperatorNode operatorNode && operatorNode.operator.equals("&")) {
            return true;
        }
        if (argument instanceof BinaryOperatorNode binaryOperatorNode) {
            return binaryOperatorNode.operator.equals("{")
                    || binaryOperatorNode.operator.equals("[")
                    || binaryOperatorNode.operator.equals("->");
        }
        return false;
    }

    static BinaryOperatorNode parseBless(Parser parser, int currentIndex) {
        // Handle 'bless' operator with special handling for class name
        Node ref;
        Node className;

        // Parse the first argument (the reference to bless)
        ListNode operand1 = ListParser.parseZeroOrMoreList(parser, 1, false, true, false, false);
        ref = operand1.elements.get(0);

        if (operand1.elements.size() > 1) {
            // Second argument provided
            className = operand1.elements.get(1);

            // Handle bareword class names
            if (className instanceof IdentifierNode identifierNode) {
                // Convert bareword to string (like "Moo" -> StringNode("Moo")).
                // A package-literal bareword ending in "::" means the class
                // name without the trailing "::", matching standard Perl:
                //   bless $r, Foo::Bar::;   # class is "Foo::Bar", not "Foo::Bar::"
                String name = identifierNode.name;
                if (name.endsWith("::") && !name.equals("::")) {
                    name = name.substring(0, name.length() - 2);
                }
                className = new StringNode(name, currentIndex);
            }
        } else {
            // Preserve that the package came from one-argument bless: after a
            // package stash is deleted, Perl rejects the implicit form while
            // allowing an explicit package name to recreate the stash.
            className = new StringNode(ReferenceOperators.IMPLICIT_PACKAGE_PREFIX
                    + parser.ctx.symbolTable.getCurrentPackage(), currentIndex);
        }

        return new BinaryOperatorNode("bless", ref, className, currentIndex);
    }

    /**
     * Transforms &{string} patterns for defined/exists/delete operators based on standard Perl behavior.
     * - defined: transforms &{string} to \&{string} (both patterns supported)
     * - exists: keeps &{string} as-is (only &{string} supported, \&{string} should error)
     * - delete: keeps &{string} as-is (only &{string} supported, \&{string} should error)
     */
    private static void transformCodeRefPatterns(Parser parser, ListNode operand, String operator) {
        for (int i = 0; i < operand.elements.size(); i++) {
            Node element = operand.elements.get(i);

            // Check for \&{string} patterns - these should error for exists/delete
            if (element instanceof OperatorNode backslashOp &&
                    backslashOp.operator.equals("\\") &&
                    backslashOp.operand instanceof OperatorNode ampOp &&
                    ampOp.operator.equals("&") &&
                    ampOp.operand instanceof BlockNode blockNode &&
                    blockNode.elements.size() == 1 &&
                    blockNode.elements.get(0) instanceof StringNode) {

                if (operator.equals("exists") || operator.equals("delete")) {
                    throw new PerlCompilerException(operator + " argument is not a HASH or ARRAY element" +
                            (operator.equals("exists") ? " or a subroutine" : ""));
                }
                // For defined, \&{string} is allowed as-is
            }

            // Look for &{string} pattern: OperatorNode with "&" operator and BlockNode operand
            if (element instanceof OperatorNode operatorNode &&
                    operatorNode.operator.equals("&") &&
                    operatorNode.operand instanceof BlockNode blockNode &&
                    blockNode.elements.size() == 1 &&
                    blockNode.elements.get(0) instanceof StringNode stringNode) {

                // Don't transform &{string} patterns - handle them directly in emitter
                // This preserves the semantic difference between &{string} and \&{string}
                // For all operators (defined/exists/delete), keep &{string} as-is and handle in emitter
                // The emitter has proper logic to handle these patterns correctly
            }
        }
    }

    static OperatorNode parseDefined(Parser parser, LexerToken token, int currentIndex) {
        ListNode operand;
        // A direct `defined &sub` probes the CODE slot rather than calling it.
        // Do not let that context leak into nested expressions: in
        // `defined scalar(42, &sub)`, the ampersand is an old-style call and
        // the scalar expression's final value is what defined() checks.
        boolean parsingTakeReference = parser.parsingTakeReference;
        int argumentIndex = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
        boolean directCodeReference = argumentIndex < parser.tokens.size()
                && parser.tokens.get(argumentIndex).text.equals("&");
        if (!directCodeReference && argumentIndex < parser.tokens.size()
                && parser.tokens.get(argumentIndex).text.equals("(")) {
            int nestedIndex = Whitespace.skipWhitespace(parser, argumentIndex + 1, parser.tokens);
            directCodeReference = nestedIndex < parser.tokens.size()
                    && parser.tokens.get(nestedIndex).text.equals("&");
        }
        parser.parsingTakeReference = directCodeReference;
        operand = ListParser.parseZeroOrOneList(parser, 0, "defined");
        parser.parsingTakeReference = parsingTakeReference;
        if (operand.elements.isEmpty()) {
            // `defined` without arguments means `defined $_`
            operand.elements.add(
                    ParserNodeUtils.scalarUnderscore(parser)
            );
        }

        // Transform &{string} patterns to \&{string} patterns for defined operator
        transformCodeRefPatterns(parser, operand, "defined");

        return new OperatorNode(token.text, operand, currentIndex);
    }

    static OperatorNode parseUndef(Parser parser, LexerToken token, int currentIndex) {
        ListNode operand;
        // Handle 'undef' operator with special parsing context
        // Similar to 'defined', we need to prevent &subr from being auto-called
        boolean parsingTakeReference = parser.parsingTakeReference;
        parser.parsingTakeReference = true;    // don't call `&subr` while parsing "Take reference"
        int operandStart = parser.tokenIndex;
        LexerToken firstOperandToken = TokenUtils.peek(parser);
        if (firstOperandToken.text.equals("&")) {
            TokenUtils.consume(parser, OPERATOR, "&");
            if (TokenUtils.peek(parser).text.equals("{")) {
                int codeRefIndex = parser.tokenIndex;
                TokenUtils.consume(parser, OPERATOR, "{");
                Node codeRefExpression = parser.parseExpression(0);
                if (!TokenUtils.peek(parser).text.equals("}")) {
                    parser.throwError("Missing closing brace in code reference");
                }
                TokenUtils.consume(parser, OPERATOR, "}");
                // The opening brace is a delimiter for the dynamic code-ref
                // expression, not a Perl block to execute. parseExpression
                // represents the delimited form as a one-statement block, so
                // unwrap that parser wrapper and preserve the actual value.
                if (codeRefExpression instanceof BlockNode expressionBlock
                        && expressionBlock.elements.size() == 1) {
                    codeRefExpression = expressionBlock.elements.getFirst();
                }
                Node codeRef = new OperatorNode("&", codeRefExpression, codeRefIndex);
                operand = new ListNode(List.of(codeRef), codeRefIndex);
            } else {
                parser.tokenIndex = operandStart;
                operand = ListParser.parseZeroOrOneList(parser, 0, "undef");
            }
        } else {
            operand = ListParser.parseZeroOrOneList(parser, 0, "undef");
        }
        parser.parsingTakeReference = parsingTakeReference;
        if (operand.elements.isEmpty()) {
            // `undef` without arguments returns undef
            return new OperatorNode(token.text, null, currentIndex);
        }

        // `undef foo` targets a bareword constant, not a scalar slot.  It
        // bypasses ordinary prototype parsing, so reject it here before the
        // compiler treats the identifier as an rvalue expression.
        if (operand.elements.size() == 1
                && operand.elements.getFirst() instanceof IdentifierNode) {
            parser.throwError("Can't modify constant item in undef operator");
        }

        return new OperatorNode(token.text, operand, currentIndex);
    }

    static Node parseSpecialQuoted(Parser parser, LexerToken token, int startIndex) {
        // Handle special-quoted domain-specific arguments
        String operator = token.text;
        // Rewind to the operator and consume it.  Unlike ordinary operators,
        // quote-like syntax permits whitespace to be its delimiter: `m 0 0`
        // matches a single space.  Do not skip that whitespace here.
        parser.tokenIndex = startIndex;
        consume(parser);
        boolean skippedWhitespace = false;
        while (parser.tokenIndex < parser.tokens.size()) {
            LexerToken token1 = parser.tokens.get(parser.tokenIndex);
            if (token1.type == WHITESPACE || token1.type == NEWLINE) {
                parser.tokenIndex++;
                skippedWhitespace = true;
            } else if (skippedWhitespace && token1.type == OPERATOR && "#".equals(token1.text)) {
                // Perl permits a comment between a quote-like operator and
                // its delimiter.  The lexer intentionally keeps `#` as a
                // token because it is also a valid delimiter (q#...#), so
                // only treat it as a comment when whitespace preceded it.
                parser.tokenIndex++;
                while (parser.tokenIndex < parser.tokens.size()
                        && parser.tokens.get(parser.tokenIndex).type != NEWLINE) {
                    parser.tokenIndex++;
                }
                skippedWhitespace = true;
            } else {
                break;
            }
        }
        return StringParser.parseRawString(parser, token.text);
    }

    static OperatorNode parseNot(Parser parser, LexerToken token, int currentIndex) {
        Node operand;
        // Handle 'not' keyword as a unary operator with an operand
        if (TokenUtils.peek(parser).text.equals("(")) {
            TokenUtils.consume(parser);
            if (TokenUtils.peek(parser).text.equals(")")) {
                operand = new OperatorNode("undef", null, currentIndex);
            } else {
                // Parentheses group a full expression; allow low-precedence operators like `and`/`or`.
                operand = parser.parseExpression(0);
            }
            TokenUtils.consume(parser, OPERATOR, ")");
            return new OperatorNode(token.text, operand, currentIndex);
        }
        operand = parser.parseExpression(parser.getPrecedence(token.text) + 1);
        return new OperatorNode(token.text, operand, currentIndex);
    }

    static OperatorNode parseStat(Parser parser, LexerToken token, int currentIndex) {
        // Handle 'stat' and 'lstat' operators with special handling for `stat _`
        LexerToken nextToken = peek(parser);
        boolean paren = false;
        if (nextToken.text.equals("(")) {
            TokenUtils.consume(parser);
            nextToken = peek(parser);
            paren = true;
        }

        if (nextToken.text.equals("_")) {
            TokenUtils.consume(parser);
            if (paren) {
                TokenUtils.consume(parser, OPERATOR, ")");
            }
            return new OperatorNode(token.text,
                    new IdentifierNode("_", parser.tokenIndex), parser.tokenIndex);
        }

        // stat/lstat: bareword filehandle (typically ALLCAPS) should be treated as a typeglob.
        // Consume it here, before generic expression parsing can turn it into a subroutine call.
        if (nextToken.type == IDENTIFIER) {
            String name = nextToken.text;
            if (name.matches("^[A-Z_][A-Z0-9_]*$")) {
                TokenUtils.consume(parser);
                // autovivify filehandle and convert to globref
                GlobalVariable.vivifyGlobalIO(FileHandle.normalizeBarewordHandle(parser, name));
                Node fh = FileHandle.parseBarewordHandle(parser, name);
                Node operand = fh != null ? fh : new IdentifierNode(name, parser.tokenIndex);
                if (paren) {
                    TokenUtils.consume(parser, OPERATOR, ")");
                }
                return new OperatorNode(token.text, operand, currentIndex);
            }
        }

        // Parse optional single argument (or default to $_)
        // If we've already consumed '(', we must parse a full expression up to ')'.
        // Using parseZeroOrOneList here would parse without parentheses and may stop
        // at low-precedence operators like the ternary ?:, leading to parse errors.
        ListNode listNode;
        if (paren) {
            listNode = new ListNode(ListParser.parseList(parser, ")", 0), parser.tokenIndex);
        } else {
            listNode = ListParser.parseZeroOrOneList(parser, 0);
        }
        Node operand;
        if (listNode.elements.isEmpty()) {
            // No arg: default to $_ (matches existing behavior of parseOperatorWithOneOptionalArgument)
            operand = ParserNodeUtils.scalarUnderscore(parser);
        } else if (listNode.elements.size() == 1) {
            operand = listNode.elements.getFirst();
        } else {
            parser.throwError("syntax error");
            return null; // unreachable
        }

        return new OperatorNode(token.text, operand, currentIndex);
    }

    static BinaryOperatorNode parseReadline(Parser parser, LexerToken token, int currentIndex) {
        String operator = token.text;
        boolean explicitEmptyCall = parser.tokenIndex < parser.tokens.size()
                && "(".equals(parser.tokens.get(parser.tokenIndex).text);
        // A conventional bareword filehandle is the complete operand.  Parse
        // it before the generic list parser so a following low-precedence
        // operator remains outside the call: `eof F ? yes : no` means
        // `(eof F) ? yes : no`, not `eof(F ? yes : no)`.
        LexerToken nextToken = peek(parser);
        if (!explicitEmptyCall && nextToken.type == IDENTIFIER
                && nextToken.text.matches("^[A-Z_][A-Z0-9_]*$")) {
            TokenUtils.consume(parser);
            String name = nextToken.text;
            GlobalVariable.vivifyGlobalIO(FileHandle.normalizeBarewordHandle(parser, name));
            Node handle = FileHandle.parseBarewordHandle(parser, name);
            if (handle == null) {
                handle = new IdentifierNode(name, currentIndex);
            }
            return new BinaryOperatorNode(operator, handle,
                    new ListNode(new java.util.ArrayList<>(), currentIndex), currentIndex);
        }
        // Handle file-related operators with special handling for default handles
        // These operators take at most one handle expression. The zero-or-one
        // parser keeps low-precedence operators outside a bare call while
        // preserving full expression parsing inside parentheses: `!eof $fh
        // || $error` is `(!eof($fh)) || $error` (and likewise for tell and
        // readline).
        ListNode operand = ListParser.parseZeroOrOneList(parser, 0);
        boolean hadReadlineArgument = !operand.elements.isEmpty();
        Node handle;
        boolean implicitArgvReadline = false;
        if (operand.elements.isEmpty()) {
            String defaultHandle = switch (operator) {
                case "readline" -> "main::ARGV";
                case "eof", "tell" -> null;
                case "truncate" ->
                        throw new PerlCompilerException(parser.tokenIndex, "Not enough arguments for " + token.text, parser.ctx.errorUtil);
                default ->
                        throw new PerlCompilerException(parser.tokenIndex, "Unexpected value: " + token.text, parser.ctx.errorUtil);
            };
            if (defaultHandle == null) {
                handle = new OperatorNode("undef", null, currentIndex);
            } else {
                handle = new IdentifierNode(defaultHandle, currentIndex);
                implicitArgvReadline = operator.equals("readline");
            }
        } else {
            handle = operand.elements.removeFirst();

            if (handle instanceof IdentifierNode idNode) {
                String name = idNode.name;
                // `tell foo` treats a bareword as a filehandle even when it
                // is not conventionally upper-case.  Handle that while the
                // syntactic identity is available: at runtime both a
                // bareword and an ordinary string scalar are strings, but
                // `$0` and similar scalar expressions must not vivify an IO
                // slot or produce an unopened-handle warning.
                if (operator.equals("tell") || name.matches("^[A-Z_][A-Z0-9_]*$")) {
                    GlobalVariable.vivifyGlobalIO(FileHandle.normalizeBarewordHandle(parser, name));
                    Node fh = FileHandle.parseBarewordHandle(parser, name);
                    if (fh != null) {
                        handle = fh;
                    }
                }
            }
        }
        if (operator.equals("eof") && operand.elements.isEmpty()
                && explicitEmptyCall && !hadReadlineArgument) {
            // Preserve the distinction between `eof` (tied EOF flag 0) and
            // `eof()` (tied EOF flag 2); both otherwise have an empty AST list.
            operand.elements.add(new NumberNode("2", currentIndex));
        }
        BinaryOperatorNode result = new BinaryOperatorNode(operator, handle, operand, currentIndex);
        if (implicitArgvReadline) {
            result.setAnnotation("implicitArgvReadline", true);
        }
        return result;
    }

    static BinaryOperatorNode parseSplit(Parser parser, LexerToken token, int currentIndex) {
        ListNode operand;
        // Handle 'split' operator with special handling for separator
        operand = ListParser.parseZeroOrMoreList(parser, 0, false, true, false, true);
        Node separator =
                operand.elements.isEmpty()
                        ? new StringNode(" ", currentIndex)
                        : operand.elements.removeFirst();
        if (separator instanceof OperatorNode) {
            if (((OperatorNode) separator).operator.equals("matchRegex")) {
                ((OperatorNode) separator).operator = "quoteRegex";
            }
        }
        // A fat comma is an ordinary list separator, including immediately
        // after a quote-like split pattern: `split // => $text`.  The regex
        // list parser deliberately leaves it as a terminator, so consume it
        // here and parse the remaining argument explicitly.
        if (TokenUtils.peek(parser).text.equals("=>")) {
            TokenUtils.consume(parser);
            operand.elements.add(parser.parseExpression(0));
        }
        // If no string argument provided, default to $_
        // This is needed so both JVM and bytecode backends resolve $_ correctly
        // at runtime (the bytecode backend otherwise compiles the empty ListNode
        // in scalar context, producing a spurious value instead of $_ fallback)
        if (operand.elements.isEmpty()) {
            operand.elements.add(ParserNodeUtils.scalarUnderscore(parser));
        }
        return new BinaryOperatorNode(token.text, separator, operand, currentIndex);
    }

    static BinaryOperatorNode parseJoin(Parser parser, LexerToken token, String operatorName, int currentIndex,
            int sourceIndex) {
        Node separator;
        ListNode operand;
        if (TokenUtils.peek(parser).text.equals(",")) {
            parser.throwError(sourceIndex, "Not enough arguments for " + operatorName + " or string");
        }
        int firstArgIndex = parser.tokenIndex;
        // Handle operators with a RuntimeList operand
        operand = ListParser.parseZeroOrMoreList(parser, 1, false, true, false, false);
        if (operand.elements.isEmpty()) {
            parser.throwError(sourceIndex, "Not enough arguments for " + operatorName + " or string");
        }
        separator = operand.elements.removeFirst();

        if (token.text.equals("push") || token.text.equals("unshift")) {
            var op = separator;
            // Unwrap my/our/local declarations to get to the underlying array.
            // Parenthesized declarations such as push our(@A), $x parse as
            // our(ListNode(@A)); Perl still treats that as an array lvalue.
            if (op instanceof OperatorNode operatorNode && 
                    (operatorNode.operator.equals("my") || 
                     operatorNode.operator.equals("our") || 
                     operatorNode.operator.equals("local"))) {
                op = operatorNode.operand;
                if (op instanceof ListNode listNode && listNode.elements.size() == 1) {
                    op = listNode.elements.get(0);
                    operatorNode.operand = op;
                }
            }
            if (!isArrayOperationTarget(op)) {
                // Perl 5.24+: pushing/unshifting onto scalar variable or expression is forbidden
                // But literals get a different error message
                String argumentKind = arrayOperationArgumentKind(parser, op);
                if (argumentKind.equals("constant item")
                        && (op instanceof OperatorNode || op instanceof BinaryOperatorNode)) {
                    parser.throwError(firstArgIndex, "Experimental " + operatorName + " on scalar is now forbidden");
                }
                // Perl points prototype-style push/unshift diagnostics at the
                // value being inserted for aggregate and glob operands.
                int errorIndex = argumentKind.equals("constant item")
                        ? firstArgIndex : Math.max(0, parser.tokenIndex - 1);
                String message = "Type of arg 1 to " + operatorName
                        + " must be array (not " + argumentKind + ")";
                if (argumentKind.equals("constant item")) {
                    parser.throwError(errorIndex, message);
                }
                parser.deferErrorAtToken(errorIndex, message);
            }
        }

        BinaryOperatorNode result = new BinaryOperatorNode(token.text, separator, operand, currentIndex);
        if (token.text.equals("join")) {
            DeparseSource.noteJoin(parser, result, sourceIndex, firstArgIndex, parser.tokenIndex);
        }
        return result;
    }

    private static boolean isArrayOperationTarget(Node operand) {
        if (operand instanceof OperatorNode operatorNode) {
            if (operatorNode.operator.equals("@")) {
                return true;
            }
            // Unary plus disambiguates a postfix dereference from the
            // surrounding list without changing its array lvalue semantics.
            if (operatorNode.operator.equals("+")) {
                return isArrayOperationTarget(operatorNode.operand);
            }
        }
        return false;
    }

    /** Return Perl's diagnostic category for a non-array array-operation operand. */
    private static String arrayOperationArgumentKind(Parser parser, Node operand) {
        if (!(operand instanceof OperatorNode operatorNode)) {
            return "constant item";
        }
        if (operatorNode.operator.equals("*") || operatorNode.operator.equals("glob")) {
            return "ref-to-glob cast";
        }
        if (operatorNode.operator.equals("%") && operatorNode.operand instanceof IdentifierNode identifier) {
            var entry = parser.ctx.symbolTable.getSymbolEntry("%" + identifier.name);
            if (entry != null && (entry.decl().equals("my") || entry.decl().equals("state"))) {
                return "private hash";
            }
            return "hash dereference";
        }
        return "constant item";
    }

    static OperatorNode parseLast(Parser parser, LexerToken token, int currentIndex) {
        if (parser.isInFieldInitializer && token.text.equals("last")) {
            throw PerlCompilerException.withSourceLocation(currentIndex,
                    "Can't \"last\" out of field initialiser expression", parser.ctx.errorUtil);
        }
        int savedIndex = parser.tokenIndex;
        LexerToken next = TokenUtils.peek(parser);

        // Parentheses are accepted around a bare loop label. Treat this form
        // like `last LABEL` before ordinary expression parsing applies strict
        // subs checks to LABEL.
        if (next.text.equals("(")) {
            TokenUtils.consume(parser);
            LexerToken label = TokenUtils.peek(parser);
            String subroutineName = parser.ctx.symbolTable.getCurrentPackage() + "::" + label.text;
            if (label.type == IDENTIFIER
                    && !GlobalVariable.isSubs.getOrDefault(subroutineName, false)
                    && !GlobalVariable.isGlobalCodeRefDefined(subroutineName)) {
                int labelIndex = parser.tokenIndex;
                TokenUtils.consume(parser);
                if (TokenUtils.peek(parser).text.equals(")")) {
                    TokenUtils.consume(parser, OPERATOR, ")");
                    LexerToken afterLabel = TokenUtils.peek(parser);
                    if (afterLabel.type == EOF || ListParser.isListTerminator(parser, afterLabel)) {
                        rejectNonAsciiByteSourceLabel(parser, label);
                        ListNode labels = new ListNode(currentIndex);
                        labels.elements.add(new IdentifierNode(label.text, labelIndex));
                        return new OperatorNode(token.text, labels, currentIndex);
                    }
                }
            }
            parser.tokenIndex = savedIndex;
        }

        // In Perl, `last FOO` / `next FOO` / `redo FOO` uses the bareword as
        // the literal loop label FOO. A constant subroutine named FOO must not
        // rewrite that bareword into a dynamic label expression.
        if (next.type == IDENTIFIER && !ListParser.isListTerminator(parser, next)) {
            int labelIndex = parser.tokenIndex;
            TokenUtils.consume(parser);
            LexerToken afterLabel = TokenUtils.peek(parser);
            parser.tokenIndex = savedIndex;

            if (afterLabel.type == EOF || ListParser.isListTerminator(parser, afterLabel)) {
                rejectNonAsciiByteSourceLabel(parser, next);
                TokenUtils.consume(parser);
                ListNode labels = new ListNode(currentIndex);
                labels.elements.add(new IdentifierNode(next.text, labelIndex));
                return new OperatorNode(token.text, labels, currentIndex);
            }
        } else {
            parser.tokenIndex = savedIndex;
        }

        Node operand = ListParser.parseZeroOrMoreList(parser, 0, false, false, false, false);
        if (operand instanceof ListNode list && !list.elements.isEmpty() && isEmptyLoopControlOperand(list)) {
            operand = new ListNode(currentIndex);
        }
        return new OperatorNode(token.text, operand, currentIndex);
    }

    private static boolean isEmptyLoopControlOperand(Node node) {
        if (node instanceof ListNode list) {
            for (Node element : list.elements) {
                if (!isEmptyLoopControlOperand(element)) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private static void rejectNonAsciiByteSourceLabel(Parser parser, LexerToken label) {
        if (!parser.ctx.compilerOptions.isByteStringSource) {
            return;
        }
        for (int i = 0; i < label.text.length();) {
            int codePoint = label.text.codePointAt(i);
            if (codePoint > 0x7f) {
                parser.throwCleanError(String.format(
                        "Unrecognized character \\x%02X;", codePoint));
            }
            i += Character.charCount(codePoint);
        }
    }

    static OperatorNode parseReturn(Parser parser, int currentIndex) {
        Node operand;
        // Handle 'return' keyword as a unary operator with an operand.
        //
        // Special case: `return ~~ EXPR` — `~~` here is the prefix
        // double-bitwise-complement (numeric-scalar idiom), not binary
        // smartmatch. parseZeroOrMoreList's looksLikeEmptyList sees `~~`
        // as an infix operator and would treat the list as empty,
        // silently dropping EXPR. Force a prefix parse in that case.
        if (TokenUtils.peek(parser).text.equals("~~")) {
            Node expr = parser.parseExpression(parser.getPrecedence(",") + 1);
            ListNode list = new ListNode(currentIndex);
            list.elements.add(expr);
            return new OperatorNode("return", list, currentIndex);
        }
        rejectIndirectMapArgumentToReturn(parser);
        operand = ListParser.parseZeroOrMoreList(parser, 0, false, false, false, false);
        return new OperatorNode("return", operand, currentIndex);
    }

    /**
     * Perl rejects {@code return NAME map ...} as an attempted indirect
     * argument; return has no filehandle/indirect-object form. Detect it
     * before normal list parsing reaches map and reports a generic error.
     */
    private static void rejectIndirectMapArgumentToReturn(Parser parser) {
        int nameIndex = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
        if (nameIndex >= parser.tokens.size() || parser.tokens.get(nameIndex).type != IDENTIFIER
                || isReturnStatementModifier(parser.tokens.get(nameIndex).text)
                // A core operator can validly consume a map expression, such as
                // `return sort map { ... } LIST`. Only an ordinary bareword
                // before map is an attempted indirect argument to return.
                || ParserTables.CORE_PROTOTYPES.containsKey(parser.tokens.get(nameIndex).text)
                // An imported or locally declared subroutine also consumes
                // the following map expression as its argument list, e.g.
                // `return sum map { ... } LIST`.
                || GlobalVariable.isGlobalCodeRefDefined(
                        parser.ctx.symbolTable.getCurrentPackage() + "::"
                                + parser.tokens.get(nameIndex).text)) {
            return;
        }
        int mapIndex = Whitespace.skipWhitespace(parser, nameIndex + 1, parser.tokens);
        if (mapIndex >= parser.tokens.size()
                || !parser.tokens.get(mapIndex).text.equals("map")) {
            return;
        }

        int argumentEnd = mapIndex;
        for (int i = mapIndex + 1; i < parser.tokens.size(); i++) {
            LexerToken token = parser.tokens.get(i);
            if (token.type == NEWLINE || token.type == EOF || token.text.equals(";")) {
                parser.throwError(argumentEnd, "Missing comma after first argument to return");
            }
            if (token.type != WHITESPACE) {
                argumentEnd = i;
            }
        }
    }

    private static boolean isReturnStatementModifier(String token) {
        return token.equals("if") || token.equals("unless") || token.equals("while")
                || token.equals("until") || token.equals("for") || token.equals("foreach")
                || token.equals("when");
    }

    static OperatorNode parseGoto(Parser parser, int currentIndex) {
        // A bare v-number in goto position is a label name, not a v-string
        // expression.  Perl accepts labels such as `v23:` and consequently
        // `goto v23`; normal expression parsing would turn the latter into
        // the control character represented by the v-string.
        LexerToken next = peek(parser);
        if (next.type == IDENTIFIER && next.text.matches("v\\d+")) {
            TokenUtils.consume(parser);
            List<Node> elements = new ArrayList<>();
            elements.add(new StringNode(next.text, currentIndex));
            return new OperatorNode("goto", new ListNode(elements, currentIndex), currentIndex);
        }
        Node operand;
        // Handle 'goto' keyword - operand is optional (bare `goto` is a runtime error)
        // A bareword after goto is always a label, even if a subroutine with
        // the same name is already visible.  Letting the general list parser
        // resolve it as a call changes `goto skip` into `skip()` when test
        // helpers (or user code) provide that subroutine.
        LexerToken target = peek(parser);
        // `goto sub { ... }` tail-calls an anonymous coderef.  `sub` is
        // normally dispatched by CoreOperatorResolver, but goto owns its
        // operand parsing so the general list parser never gets that chance.
        // Parse the anonymous sub here instead of mistaking the keyword for a
        // static label and leaving its block behind as a syntax error.
        if (target.text.equals("sub")) {
            consume(parser);
            operand = new ListNode(List.of(
                    SubroutineParser.parseSubroutineDefinition(parser, false, null)), currentIndex);
        } else if (target.type == IDENTIFIER) {
            // A bareword is a static label only when it is the complete goto
            // operand.  Keywords can begin computed expressions: in
            // `goto state $label = ...`, treating `state` as a label leaves
            // the declaration behind and produces a syntax error.  This is
            // the same complete-operand distinction used by last/next/redo.
            int labelIndex = parser.tokenIndex;
            consume(parser);
            LexerToken afterLabel = peek(parser);
            parser.tokenIndex = labelIndex;
            if (afterLabel.type == EOF || ListParser.isListTerminator(parser, afterLabel)) {
                rejectNonAsciiByteSourceLabel(parser, target);
                consume(parser);
                operand = new ListNode(List.of(new IdentifierNode(target.text, labelIndex)), currentIndex);
            } else {
                operand = ListParser.parseZeroOrMoreList(parser, 0, false, false, false, false);
            }
        } else {
            operand = ListParser.parseZeroOrMoreList(parser, 0, false, false, false, false);
        }
        // Always return a goto operator - the emitter handles &sub vs LABEL distinction
        parser.parsedGoto = true;
        return new OperatorNode("goto", operand, currentIndex);
    }

    static OperatorNode parseLocal(Parser parser, LexerToken token, int currentIndex) {
        parser.parsedLocal = true;
        // Check if this is a declared reference (local \$x, local \@array, etc.)
        boolean isDeclaredReference = false;
        if (peek(parser).type == OPERATOR && peek(parser).text.equals("\\")) {
            isDeclaredReference = true;

            // Check if declared_refs feature is enabled
            if (!parser.ctx.symbolTable.isFeatureCategoryEnabled("declared_refs")) {
                throw new PerlCompilerException(
                        currentIndex,
                        "The experimental declared_refs feature is not enabled",
                        parser.ctx.errorUtil
                );
            }

            // Emit experimental warning if warnings are enabled
            if (parser.ctx.symbolTable.isWarningCategoryEnabled("experimental::declared_refs")) {
                // Use WarnDie.warn to respect $SIG{__WARN__} handler
                try {
                    WarnDie.warn(
                            new RuntimeScalar("Declaring references is experimental"),
                            new RuntimeScalar(parser.ctx.errorUtil.warningLocation(currentIndex))
                    );
                } catch (Exception e) {
                    // If warning system isn't initialized yet, fall back to System.err
                    System.err.println("Declaring references is experimental" + parser.ctx.errorUtil.warningLocation(currentIndex) + ".");
                }
            }

            TokenUtils.consume(parser, OPERATOR, "\\");
        }

        Node operand;
        // Handle 'local' keyword as a unary operator with an operand
        if (peek(parser).text.equals("(")) {
            operand = ParsePrimary.parsePrimary(parser);
        } else {
            operand = parser.parseExpression(parser.getPrecedence("++"));
        }

        // `local` only accepts package variables.  Named subroutines are
        // compiled lazily by the JVM backend, but Perl reports this error
        // while compiling the enclosing program even when the sub is never
        // called.  Validate direct lexical scalars here, while their scope is
        // still represented by the parser's symbol table.
        Node localTarget = operand;
        if (operand instanceof BinaryOperatorNode assignment
                && assignment.operator.equals("=")) {
            localTarget = assignment.left;
        }
        if (localTarget instanceof OperatorNode scalar
                && scalar.operator.equals("$")
                && scalar.operand instanceof IdentifierNode identifier) {
            String variableName = "$" + identifier.name;
            var entry = parser.ctx.symbolTable.getSymbolEntry(variableName);
            if (entry != null && !"our".equals(entry.decl())) {
                var location = parser.ctx.errorUtil.getSourceLocationAccurate(currentIndex);
                throw new PerlCompilerException("Can't localize lexical variable " + variableName
                        + " at " + location.fileName() + " line " + location.lineNumber() + ".");
            }
        }

        // Check for declared references inside parentheses: local(\$x)
        if (operand instanceof ListNode listNode) {
            for (Node element : listNode.elements) {
                if (element instanceof OperatorNode operandNode) {
                    // Check if this element is a reference operator (backslash)
                    // This handles cases like local(\$x) where the backslash is inside the parentheses
                    if (operandNode.operator.equals("\\") && operandNode.operand instanceof OperatorNode) {
                        // This is a declared reference inside parentheses: local(\$x), local(\@arr), local(\%hash)

                        // Check if declared_refs feature is enabled
                        if (!parser.ctx.symbolTable.isFeatureCategoryEnabled("declared_refs")) {
                            throw new PerlCompilerException(
                                    operandNode.tokenIndex,
                                    "The experimental declared_refs feature is not enabled",
                                    parser.ctx.errorUtil
                            );
                        }

                        // Emit experimental warning if warnings are enabled
                        if (parser.ctx.symbolTable.isWarningCategoryEnabled("experimental::declared_refs")) {
                            // Use WarnDie.warn to respect $SIG{__WARN__} handler
                            try {
                                WarnDie.warn(
                                        new RuntimeScalar("Declaring references is experimental"),
                                        new RuntimeScalar(parser.ctx.errorUtil.warningLocation(operandNode.tokenIndex))
                                );
                            } catch (Exception e) {
                                // If warning system isn't initialized yet, fall back to System.err
                                System.err.println("Declaring references is experimental" + parser.ctx.errorUtil.warningLocation(operandNode.tokenIndex) + ".");
                            }
                        }

                        // Mark the nodes as declared references
                        operandNode.setAnnotation("isDeclaredReference", true);
                        if (operandNode.operand instanceof OperatorNode varNode) {
                            varNode.setAnnotation("isDeclaredReference", true);
                        }
                    }
                }
            }
        }

        qualifyLocalOurTargets(localTarget, parser.ctx.symbolTable.getCurrentPackage());

        OperatorNode localNode = new OperatorNode(token.text, operand, currentIndex);
        if (isDeclaredReference) {
            localNode.setAnnotation("isDeclaredReference", true);
        }
        return localNode;
    }

    private static void qualifyLocalOurTargets(Node target, String currentPackage) {
        if (target instanceof ListNode list) {
            for (Node element : list.elements) {
                qualifyLocalOurTargets(element, currentPackage);
            }
        } else if (target instanceof OperatorNode variable) {
            if (variable.getBooleanAnnotation("isDeclaredReference")
                    && variable.operator.equals("\\")) {
                qualifyLocalOurTargets(variable.operand, currentPackage);
            } else if (variable.operand instanceof IdentifierNode identifier
                    && variable.getAnnotation("ourPackage") instanceof String ourPackage
                    && !ourPackage.equals(currentPackage)) {
                // local saves the package slot bound by the lexical our declaration.
                String qualifiedName = NameNormalizer.normalizeVariableName(identifier.name, ourPackage);
                if (!qualifiedName.equals(NameNormalizer.normalizeVariableName(identifier.name, currentPackage))) {
                    variable.operand = new IdentifierNode(qualifiedName, identifier.getIndex());
                }
            }
        }
    }

    static OperatorNode parseReverse(Parser parser, LexerToken token, int currentIndex) {
        Node operand;
        // Handle operators with any number of arguments
        operand = ListParser.parseZeroOrMoreList(parser, 0, false, true, false, false);
        return new OperatorNode(token.text, operand, currentIndex);
    }

    /**
     * Parse {@code chomp} / {@code chop}.  Both behave like list operators
     * <em>with parentheses</em> (any number of args) but as named-unary
     * operators <em>without parentheses</em> (one term, stop at the comma).
     * That mirrors upstream Perl, where {@code is(chomp @a, 3, "ok")} parses
     * as {@code is(chomp(@a), 3, "ok")} rather than gobbling the rest of the
     * comma-separated list.
     */
    static OperatorNode parseChompChop(Parser parser, LexerToken token, int currentIndex) {
        ListNode operand;
        LexerToken next = TokenUtils.peek(parser);
        if (next.text.equals("(")) {
            // Parenthesized form: chomp(LIST)
            TokenUtils.consume(parser);
            operand = new ListNode(ListParser.parseList(parser, ")", 0), parser.tokenIndex);
        } else if (next.type == org.perlonjava.frontend.lexer.LexerTokenType.EOF
                || ListParser.isListTerminator(parser, next)
                || next.text.equals(",")) {
            // No argument: chomp / chop without args means chomp $_
            operand = new ListNode(parser.tokenIndex);
        } else {
            // Bareword form without parens: take exactly one expression and
            // stop before any "," at the same precedence level.
            operand = ListNode.makeList(parser.parseExpression(parser.getPrecedence(",") + 1));
        }
        if (containsTransliteration(operand)) {
            parser.throwError("Can't modify transliteration (tr///) in " + token.text);
        }
        return new OperatorNode(token.text, operand, currentIndex);
    }

    private static boolean containsTransliteration(Node node) {
        if (node instanceof OperatorNode operator) {
            if (operator.operator.equals("tr") || operator.operator.equals("transliterate")) return true;
            return false;
        }
        if (node instanceof BinaryOperatorNode binary) {
            return (binary.operator.equals("=~") || binary.operator.equals("!~"))
                    && containsTransliteration(binary.right);
        }
        if (node instanceof ListNode list) {
            for (Node element : list.elements) if (containsTransliteration(element)) return true;
        }
        return false;
    }

    static OperatorNode parseDieWarn(Parser parser, LexerToken token, int currentIndex) {
        int dieKeywordIndex = currentIndex;  // Capture token position BEFORE parsing args
        ListNode operand = ListParser.parseZeroOrMoreList(parser, 0, false, true, false, false);
        return dieWarnNode(parser, token.text, operand, dieKeywordIndex);
    }

    static OperatorNode dieWarnNode(Parser parser, String operator, ListNode args, int tokenIndex) {
        var node = new OperatorNode(operator, args, tokenIndex);
        // Use getSourceLocationAccurate to honor #line directives
        var loc = parser.ctx.errorUtil.getSourceLocationAccurate(tokenIndex);
        node.setAnnotation("line", loc.lineNumber());
        node.setAnnotation("file", loc.fileName());
        return node;
    }

    static OperatorNode parseSystem(Parser parser, LexerToken token, int currentIndex) {
        Node operand;
        // Handle `system {$program} @args`
        operand = ListParser.parseZeroOrMoreList(parser, 0, false, true, true, false);
        return new OperatorNode(token.text, operand, currentIndex);
    }

    static BinaryOperatorNode parseBinmodeOperator(Parser parser, LexerToken token, int currentIndex) {
        ListNode operand;
        // Handle 'binmode' operator with a FileHandle and List operands
        Node handle;
        operand = ListParser.parseZeroOrMoreList(parser, 1, false, true, false, false);
        handle = operand.elements.removeFirst();
        return new BinaryOperatorNode(token.text, handle, operand, currentIndex);
    }

    static BinaryOperatorNode parseSeek(Parser parser, LexerToken token, int currentIndex) {
        ListNode operand;
        Node handle;
        // Handle 'seek' operator with a FileHandle and List operands
        operand = ListParser.parseZeroOrMoreList(parser, 3, false, true, false, false);
        handle = operand.elements.removeFirst();
        return new BinaryOperatorNode(token.text, handle, operand, currentIndex);
    }

    static OperatorNode parseReadpipe(Parser parser) {
        Node operand;
        // Handle 'readpipe' operator with one optional argument
        operand = ListParser.parseZeroOrOneList(parser, 0, "readpipe");
        if (((ListNode) operand).elements.isEmpty()) {
            // Create `$_` variable if no argument is provided
            operand = ParserNodeUtils.scalarUnderscore(parser);
        }
        return new OperatorNode("qx", operand, parser.tokenIndex);
    }

    static OperatorNode parsePack(Parser parser, LexerToken token, int currentIndex) {
        ListNode operand = ListParser.parseZeroOrMoreList(parser, 0, false, true, false, false);
        if (operand.elements.isEmpty()) {
            parser.throwError("Not enough arguments for pack");
        }
        return new OperatorNode(token.text, operand, currentIndex);
    }

    static OperatorNode parseRequire(Parser parser) {
        // Handle 'require' operator
        LexerToken token;
        // Handle 'require' keyword which can be followed by a version, bareword or filename
        token = peek(parser);
        Node operand;

        // The diamond form is meaningful in ordinary expressions, but Perl
        // rejects it specifically as a require argument rather than trying to
        // load a file named after the input handle.
        if (token.type == OPERATOR && token.text.equals("<")) {
            int next = Whitespace.skipWhitespace(parser, parser.tokenIndex + 1, parser.tokens);
            while (next < parser.tokens.size() && parser.tokens.get(next).type != EOF) {
                if (parser.tokens.get(next).text.equals(">")) {
                    parser.throwError("<> at require-statement should be quotes");
                }
                if (parser.tokens.get(next).type == NEWLINE || parser.tokens.get(next).text.equals(";")) break;
                next++;
            }
        }

        // `require` version
        if (token.type == NUMBER) {
            consume(parser);
            operand = parseNumber(parser, token);
        } else if (token.text.matches("^v\\d+(?:\\.\\d+)*$")) {
            consume(parser);
            operand = StringParser.parseVstring(parser, token.text, parser.tokenIndex);
        } else if (token.type == IDENTIFIER
                && !ParsePrimary.isIsQuoteLikeOperator(token.text)
                // `require eval EXPR` has a computed filename.  Do not consume
                // `eval` as a bare module name and leave EXPR unparsed.
                && !token.text.equals("eval")
                && !token.text.equals("evalbytes")
                && !token.text.equals("undef")) {
            // `require` bareword module name - parse directly without going through expression parser
            // This avoids treating module names like "Encode" as subroutine calls when a sub
            // with the same name exists in the current package (e.g., sub Encode in Image::ExifTool)
            // But don't intercept quote-like operators like q(), qq(), etc.
            int savedIndex = parser.tokenIndex;
            String moduleName = IdentifierParser.parseSubroutineIdentifier(parser, false, true);
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("require module name `" + moduleName + "`");
            if (moduleName == null) {
                throw new PerlCompilerException(parser.tokenIndex, "Syntax error", parser.ctx.errorUtil);
            }

            // If the bareword is followed by `->`, this is actually an expression like
            // `require File::Spec->catfile(...)` — restore the position and fall through
            // to expression parsing below.
            LexerToken afterToken = peek(parser);
            if (afterToken.type == OPERATOR && afterToken.text.equals("->")) {
                parser.tokenIndex = savedIndex;
                ListNode op = ListParser.parseZeroOrOneList(parser, 1);
                operand = op;
                return fileScopeRequireNode(parser, operand);
            }

            // CORE::foo is an explicitly qualified builtin invocation, not a
            // module name.  In particular, `require CORE::lc "THREADS"`
            // computes a filename and must reach the ordinary expression
            // parser (perl #24482).
            if (moduleName.startsWith("CORE::")) {
                parser.tokenIndex = savedIndex;
                ListNode op = ListParser.parseZeroOrOneList(parser, 1);
                return fileScopeRequireNode(parser, op);
            }

            // Check if module name starts with ::
            if (moduleName.startsWith("::")) {
                throw new PerlCompilerException(parser.tokenIndex, "Bareword in require must not start with a double-colon: \"" + moduleName + "\"", parser.ctx.errorUtil);
            }

            String fileName = NameNormalizer.moduleToFilename(moduleName);
            GlobalVariable.ensurePackageStash(moduleName);
            operand = ListNode.makeList(new StringNode(fileName, parser.tokenIndex));
        } else {
            // Check for the specific pattern: :: followed by identifier (which is invalid for require)
            if (token.type == OPERATOR && token.text.equals("::")) {
                // Look ahead to see if there's an identifier after ::
                int savedIndex = parser.tokenIndex;
                consume(parser); // consume ::
                LexerToken nextToken = peek(parser);
                if (nextToken.type == IDENTIFIER) {
                    // This is ::bareword which is not allowed in require
                    throw new PerlCompilerException(parser.tokenIndex, "Bareword in require must not start with a double-colon: \"" + token.text + nextToken.text + "\"", parser.ctx.errorUtil);
                }
                // Restore position if not ::identifier pattern
                parser.tokenIndex = savedIndex;
            }

            ListNode op = ListParser.parseZeroOrOneList(parser, 0);
            if (op.elements.isEmpty()) {
                // `require $_`
                op.elements.add(scalarUnderscore(parser));
                operand = op;
            } else {
                Node firstElement = op.elements.getFirst();

                if (firstElement instanceof IdentifierNode identifierNode) {
                    // `require` module
                    String moduleName = identifierNode.name;
                    if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("name `" + moduleName + "`");
                    if (moduleName == null) {
                        throw new PerlCompilerException(parser.tokenIndex, "Syntax error", parser.ctx.errorUtil);
                    }

                    // Check if module name starts with ::
                    if (moduleName.startsWith("::")) {
                        throw new PerlCompilerException(parser.tokenIndex, "Bareword in require must not start with a double-colon: \"" + moduleName + "\"", parser.ctx.errorUtil);
                    }

                    String fileName = NameNormalizer.moduleToFilename(moduleName);
                    operand = ListNode.makeList(new StringNode(fileName, parser.tokenIndex));
                } else {
                    // `require` file
                    operand = op;
                }
            }
        }
        return fileScopeRequireNode(parser, operand);
    }

    private static OperatorNode fileScopeRequireNode(Parser parser, Node operand) {
        OperatorNode node = new OperatorNode("require", operand, parser.tokenIndex);
        node.setAnnotation("requireFileScope", !parser.ctx.symbolTable.isInSubroutineBody());
        return node;
    }

    /**
     * Dispatch variable attributes via MODIFY_*_ATTRIBUTES at compile time.
     *
     * <p>For each variable in the declaration, checks if the package has
     * MODIFY_SCALAR_ATTRIBUTES, MODIFY_ARRAY_ATTRIBUTES, or MODIFY_HASH_ATTRIBUTES
     * and calls it. Follows the same pattern as SubroutineParser.callModifyCodeAttributes().
     */
    private static void callModifyVariableAttributes(Parser parser, String packageName,
                                                      String operator, Node operand,
                                                      List<String> attributes) {
        // Ensure attributes.pm is loaded so that attributes::get() is available
        org.perlonjava.runtime.operators.ModuleOperators.require(new RuntimeScalar("attributes.pm"));

        // Collect the variables from the declaration
        List<Node> variables = new ArrayList<>();
        if (operand instanceof ListNode listNode) {
            variables.addAll(listNode.elements);
        } else {
            variables.add(operand);
        }

        for (Node varNode : variables) {
            if (!(varNode instanceof OperatorNode opNode)) continue;
            
            // Handle declared refs: \$x, \@x, \%x — unwrap backslash to get inner sigil
            if (opNode.operator.equals("\\") && opNode.operand instanceof OperatorNode innerOp) {
                opNode = innerOp;
            }

            String sigil = opNode.operator;

            // For declared refs in parenthesized form (my (\@h) : attr), the parser
            // transforms \@h to $h and stores the original sigil in an annotation.
            if (opNode.annotations != null && opNode.annotations.containsKey("declaredReferenceOriginalSigil")) {
                sigil = (String) opNode.annotations.get("declaredReferenceOriginalSigil");
            }

            String svtype;
            switch (sigil) {
                case "$": svtype = "SCALAR"; break;
                case "@": svtype = "ARRAY"; break;
                case "%": svtype = "HASH"; break;
                default: continue;
            }

            // Filter out built-in attributes
            List<String> nonBuiltinAttrs = new ArrayList<>();
            for (String attr : attributes) {
                if ("shared".equals(attr)) {
                    // 'shared' is handled by threads::shared after declaration.
                    continue;
                }
                nonBuiltinAttrs.add(attr);
            }

            if (nonBuiltinAttrs.isEmpty()) {
                return;
            }

            // Check if the package has MODIFY_*_ATTRIBUTES
            String modifyMethod = "MODIFY_" + svtype + "_ATTRIBUTES";
            RuntimeArray canArgs = new RuntimeArray();
            RuntimeArray.push(canArgs, new RuntimeScalar(packageName));
            RuntimeArray.push(canArgs, new RuntimeScalar(modifyMethod));

            boolean previousAutoloadEnabled = InheritanceResolver.isAutoloadEnabled();
            InheritanceResolver.setAutoloadEnabled(false);
            RuntimeList codeList;
            try {
                codeList = Universal.can(canArgs, RuntimeContextType.SCALAR);
            } finally {
                InheritanceResolver.setAutoloadEnabled(previousAutoloadEnabled);
            }

            boolean hasHandler = codeList.size() == 1 && codeList.getFirst().getBoolean();

            if (hasHandler) {
                if (operator.equals("our")) {
                    // For 'our' variables: dispatch at compile time (global vars already exist)
                    // Get the variable name for creating a reference
                    String varName;
                    if (opNode.operand instanceof IdentifierNode identNode) {
                        varName = identNode.name;
                    } else {
                        continue;
                    }

                    // Resolve full variable name
                    String fullVarName = NameNormalizer.normalizeVariableName(varName, parser.ctx.symbolTable.getCurrentPackage());

                    // Get a reference to the global variable
                    RuntimeScalar varRef;
                    switch (sigil) {
                        case "$":
                            varRef = GlobalVariable.getGlobalVariable(fullVarName).createReference();
                            break;
                        case "@":
                            varRef = GlobalVariable.getGlobalArray(fullVarName).createReference();
                            break;
                        case "%":
                            varRef = GlobalVariable.getGlobalHash(fullVarName).createReference();
                            break;
                        default:
                            continue;
                    }

                    RuntimeScalar method = codeList.getFirst();
                    // Build args: ($package, \$var, @attributes)
                    RuntimeArray callArgs = new RuntimeArray();
                    RuntimeArray.push(callArgs, new RuntimeScalar(packageName));
                    RuntimeArray.push(callArgs, varRef);
                    for (String attr : nonBuiltinAttrs) {
                        RuntimeArray.push(callArgs, new RuntimeScalar(attr));
                    }

                    // Push caller frames so that Attribute::Handlers can find the source file/line
                    String fileName = parser.ctx.compilerOptions.fileName;
                    int lineNum = parser.ctx.errorUtil != null
                            ? parser.ctx.errorUtil.getLineNumber(parser.tokenIndex) : 0;
                    CallerStack.push(packageName, fileName, lineNum);
                    CallerStack.push(packageName, fileName, lineNum);
                    try {
                        RuntimeList result = RuntimeCode.apply(method, callArgs, RuntimeContextType.LIST);

                        // If MODIFY_*_ATTRIBUTES returns any values, they are unrecognized attributes
                        RuntimeArray resultArray = result.getArrayOfAlias();
                        if (resultArray.size() > 0) {
                            SubroutineParser.throwInvalidAttributeError(svtype, resultArray, parser);
                        }
                    } finally {
                        CallerStack.pop();
                        CallerStack.pop();
                    }
                }
                // For 'my'/'state': handler will be dispatched at runtime by the emitter,
                // after the actual lexical variable is allocated.

                // Emit "may clash with future reserved word" warning at compile time
                emitReservedWordWarning(svtype, nonBuiltinAttrs, parser);
            } else {
                // No MODIFY_*_ATTRIBUTES handler found at compile time.
                // For 'our': error immediately (global vars are compile-time).
                // For 'my'/'state': defer to runtime dispatch — the handler may
                // not be visible yet (e.g., set via glob in enclosing eval).
                if (operator.equals("our")) {
                    SubroutineParser.throwInvalidAttributeError(svtype, nonBuiltinAttrs, parser);
                }
            }
        }
    }

    /**
     * A visible CORE::GLOBAL stash entry is not itself an override: assigning
     * a non-CODE value through {@code $CORE::GLOBAL::{readline}} still leaves
     * the diamond operator's normal handle syntax intact.
     */
    private static boolean isCompileTimeReadlineOverride(String name) {
        if (!RuntimeGlob.isGlobAssigned(name)
                || !GlobalVariable.isGlobalCodeRefDefined(name)) {
            return false;
        }
        RuntimeScalar codeRef = GlobalVariable.getGlobalCodeRef(name);
        return GlobalVariable.isSubs.getOrDefault(name, false)
                || (codeRef.value instanceof RuntimeCode code && code.isDeclared);
    }

    /**
     * Emit "SCALAR/ARRAY/HASH package attribute(s) may clash with future reserved word(s)"
     * warning for non-built-in attributes accepted by MODIFY_*_ATTRIBUTES.
     * Respects 'no warnings "reserved"'.
     */
    private static void emitReservedWordWarning(String svtype, List<String> attrs, Parser parser) {
        if (attrs.isEmpty()) return;

        // Check compile-time warning scope directly (consistent with experimental:: checks)
        // Use "syntax::reserved" since "reserved" is an alias — use warnings enables
        // "syntax::reserved" via the all→syntax→syntax::reserved hierarchy
        if (!parser.ctx.symbolTable.isWarningCategoryEnabled("syntax::reserved")) return;

        // Only warn for all-lowercase attribute names (matching Perl 5's
        // grep { m/\A[[:lower:]]+(?:\z|\()/ } filter in attributes.pm)
        List<String> lowercaseAttrs = new ArrayList<>();
        for (String attr : attrs) {
            String baseName = attr.contains("(") ? attr.substring(0, attr.indexOf('(')) : attr;
            if (!baseName.isEmpty() && baseName.equals(baseName.toLowerCase())) {
                lowercaseAttrs.add(baseName);
            }
        }
        if (lowercaseAttrs.isEmpty()) return;

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lowercaseAttrs.size(); i++) {
            if (i > 0) sb.append(" : ");
            sb.append(lowercaseAttrs.get(i));
        }

        String loc = parser.ctx.errorUtil.warningLocation(parser.tokenIndex);
        String word = lowercaseAttrs.size() > 1 ? "words" : "word";
        String attrWord = lowercaseAttrs.size() > 1 ? "attributes" : "attribute";
        String msg = svtype + " package " + attrWord + " may clash with future reserved " + word + ": "
                + sb + loc + ".\n";
        WarnDie.warn(new RuntimeScalar(msg), new RuntimeScalar());
    }
}
