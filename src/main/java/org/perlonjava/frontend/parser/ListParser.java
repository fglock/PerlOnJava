package org.perlonjava.frontend.parser;

import org.perlonjava.app.cli.CompilerOptions;

import org.perlonjava.frontend.astnode.ListNode;
import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.astnode.NumberNode;
import org.perlonjava.frontend.astnode.OperatorNode;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.frontend.semantic.SymbolTable;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.perlonjava.frontend.parser.TokenUtils.peek;

/**
 * The ListParser class provides methods to parse lists in various contexts,
 * such as function calls, array literals, and hash literals. It supports
 * parsing lists with or without parentheses and handles optional arguments.
 */
public class ListParser {

    /**
     * Parse very deep parenthesized numeric lists without using one Java stack
     * frame per level. A parenthesized list on the right side of a comma is
     * flattened into the surrounding Perl list, so this simple literal chain
     * has the same value as a flat list.
     *
     * This path is limited to numeric literal chains. Other expressions keep
     * using the normal parser and its existing diagnostics.
     */
    static ListNode parseDeepParenthesizedNumericList(Parser parser) {
        int cursor = parser.tokenIndex;
        int firstIndex = cursor;
        int depth = 1;
        final int minimumDepth = 128;

        while (cursor + 1 < parser.tokens.size()) {
            LexerToken head = parser.tokens.get(cursor);
            if (head.type != LexerTokenType.NUMBER
                    || !parser.tokens.get(cursor + 1).text.equals(",")) {
                return null;
            }
            cursor += 2;

            if (cursor < parser.tokens.size()
                    && parser.tokens.get(cursor).type == LexerTokenType.OPERATOR
                    && parser.tokens.get(cursor).text.equals("(")) {
                depth++;
                cursor++;
                continue;
            }

            if (cursor >= parser.tokens.size()
                    || parser.tokens.get(cursor).type != LexerTokenType.NUMBER) {
                return null;
            }
            cursor++;
            for (int i = 0; i < depth; i++) {
                if (cursor >= parser.tokens.size()
                        || parser.tokens.get(cursor).type != LexerTokenType.OPERATOR
                        || !parser.tokens.get(cursor).text.equals(")")) {
                    return null;
                }
                cursor++;
            }
            if (depth < minimumDepth) {
                return null;
            }

            List<Node> elements = new ArrayList<>(depth + 1);
            int tokenIndex = firstIndex;
            for (int i = 0; i < depth; i++) {
                elements.add(new NumberNode(parser.tokens.get(tokenIndex).text, tokenIndex));
                if (i < depth - 1) {
                    tokenIndex += 3;
                }
            }
            int finalIndex = tokenIndex + 2;
            elements.add(new NumberNode(parser.tokens.get(finalIndex).text, finalIndex));
            parser.tokenIndex = cursor;
            ListNode list = new ListNode(elements, cursor);
            list.parenthesized = true;
            return list;
        }
        return null;
    }

    /**
     * Parses a list with zero or one optional argument. The list can be enclosed
     * in parentheses or not. Commas are allowed after the argument.
     * <p>
     * Examples:
     * - rand()
     * - rand(10)
     * - rand, rand 10,
     *
     * @param parser   The parser instance.
     * @param minItems The minimum number of items required in the list.
     * @return A ListNode representing the parsed list.
     * @throws PerlCompilerException If the syntax is incorrect or the minimum number of items is not met.
     */
    static ListNode parseZeroOrOneList(Parser parser, int minItems) {
        return parseZeroOrOneList(parser, minItems, null);
    }

    /**
     * @param tooManyArgsForBuiltin if non-null and more than one parenthesized argument is parsed,
     *                              emit {@code Too many arguments for <name>} (Perl builtin wording)
     *                              instead of a generic syntax error.
     */
    static ListNode parseZeroOrOneList(Parser parser, int minItems, String tooManyArgsForBuiltin) {
        if (looksLikeEmptyList(parser)) {
            // Return an empty list if it looks like an empty list
            if (minItems > 0) {
                parser.throwError("syntax error");
            }
            return new ListNode(parser.tokenIndex);
        }

        ListNode expr;
        LexerToken token = TokenUtils.peek(parser);
        if (token.text.equals("(")) {
            // Argument in parentheses, can be 0 or 1 argument: rand(), rand(10)
            // Commas are allowed after the single argument: rand(10,)
            TokenUtils.consume(parser);
            expr = new ListNode(parseList(parser, ")", 0), parser.tokenIndex);
            if (expr.elements.size() > 1) {
                if (tooManyArgsForBuiltin != null) {
                    if (tooManyArgsForBuiltin.equals("undef")) {
                        int closeIndex = Math.max(0, parser.tokenIndex - 1);
                        int argumentIndex = Math.max(0, closeIndex - 1);
                        var location = parser.ctx.errorUtil.getSourceLocationAccurate(closeIndex);
                        String near = TokenUtils.toText(parser.tokens, argumentIndex, closeIndex);
                        parser.deferDiagnostic("Too many arguments for undef operator at "
                                + location.fileName() + " line " + location.lineNumber()
                                + ", near \"" + near + "\"\n");
                        return expr;
                    }
                    parser.throwError("Too many arguments for " + tooManyArgsForBuiltin);
                } else {
                    parser.throwError("syntax error");
                }
            }
        } else if (token.type == LexerTokenType.EOF || isListTerminator(parser, token) || token.text.equals(",")
                || (token.text.equals("isa") && token.type == LexerTokenType.IDENTIFIER
                    && parser.ctx.symbolTable.isFeatureCategoryEnabled("isa"))) {
            // No argument
            // 'isa' when enabled as a feature is an infix operator, not a bareword argument
            expr = new ListNode(parser.tokenIndex);
        } else if (token.text.equals("?")) {
            // `defined ? expr : expr` (zero-arg defined uses $_), `rand ? expr : expr`, etc.
            // Do not parse the ternary `?` as the unary operator's optional operand.
            expr = new ListNode(parser.tokenIndex);
        } else {
            // Argument without parentheses
            expr = ListNode.makeList(parser.parseExpression(parser.getPrecedence("isa") + 1));
        }
        if (expr.elements.size() < minItems) {
            parser.throwError("syntax error");
        }
        return expr;
    }

    /**
     * Parses a list with zero or more arguments. The list can be enclosed in
     * parentheses or not. Supports various parsing contexts such as block nodes,
     * file handles, and regex patterns.
     *
     * @param parser          The parser instance.
     * @param minItems        The minimum number of items required in the list.
     * @param wantBlockNode   Indicates if a block node is expected.
     * @param obeyParentheses Indicates if parentheses should be obeyed.
     * @param wantFileHandle  Indicates if a file handle is expected.
     * @param wantRegex       Indicates if a regex pattern is expected.
     * @return A ListNode representing the parsed list.
     * @throws PerlCompilerException If the syntax is incorrect or the minimum number of items is not met.
     */
    static ListNode parseZeroOrMoreList(Parser parser, int minItems, boolean wantBlockNode, boolean obeyParentheses, boolean wantFileHandle, boolean wantRegex) {
        return parseZeroOrMoreList(parser, minItems, wantBlockNode, obeyParentheses, wantFileHandle, wantRegex, false);
    }

    static ListNode parseZeroOrMoreList(Parser parser, int minItems, boolean wantBlockNode, boolean obeyParentheses, boolean wantFileHandle, boolean wantRegex, boolean autovivifyUnknownBarewordFileHandle) {
        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parseZeroOrMoreList start");
        ListNode expr = new ListNode(parser.tokenIndex);

        int currentIndex = parser.tokenIndex;
        boolean hasParen = false;
        LexerToken token;

        if (wantRegex) {
            boolean matched = false;
            if (TokenUtils.peek(parser).text.equals("(")) {
                TokenUtils.consume(parser);
                hasParen = true;
            }
            if (TokenUtils.peek(parser).text.equals("/") || TokenUtils.peek(parser).text.equals("//") || TokenUtils.peek(parser).text.equals("/=")) {
                TokenUtils.consume(parser);
                Node regex = StringParser.parseRawString(parser, "/");
                if (regex != null) {
                    matched = true;
                    // Continue parsing the expression to handle infix operators like .0 in split//.0
                    // Start with regex as left operand, then parse any infix operators
                    Node left = regex;
                    int precedence = parser.getPrecedence(",");

                    // Check for infix operators after the regex (like . for concatenation)
                    while (true) {
                        token = TokenUtils.peek(parser);
                        if (token.type == LexerTokenType.EOF || isListTerminator(parser, token)) {
                            break;
                        }
                        int tokenPrecedence = parser.getPrecedence(token.text);
                        if (tokenPrecedence <= precedence) {
                            break;
                        }
                        // Parse the infix operation
                        if (ParserTables.RIGHT_ASSOC_OP.contains(token.text)) {
                            left = ParseInfix.parseInfixOperation(parser, left, tokenPrecedence - 1);
                        } else {
                            left = ParseInfix.parseInfixOperation(parser, left, tokenPrecedence);
                        }
                    }

                    expr.elements.add(left);
                    token = TokenUtils.peek(parser);
                    if (token.type != LexerTokenType.EOF && !isListTerminator(parser, token)) {
                        // Consume comma
                        PrototypeArgs.consumeCommaIfPresent(parser, false);
                    }
                }
            }
            if (!matched) {
                // Backtrack
                parser.tokenIndex = currentIndex;
                hasParen = false;
            }
        }

        if (wantFileHandle) {
            // Save heredoc state before look-ahead, since skipWhitespace in FileHandle.parseFileHandle
            // may trigger parseHeredocAfterNewline which consumes heredoc content. If we backtrack
            // (no filehandle found), we need to restore the heredoc state.
            List<OperatorNode> savedHeredocNodes = ParseHeredoc.saveHeredocState(parser);

            if (TokenUtils.peek(parser).text.equals("(")) {
                TokenUtils.consume(parser);
                hasParen = true;
            }
            expr.handle = FileHandle.parseFileHandle(parser, autovivifyUnknownBarewordFileHandle);
            if (expr.handle == null || !isSpaceAfterPrintBlock(parser)) {
                // Backtrack
                parser.debugHeredocState("FILEHANDLE_BEFORE_BACKTRACK");
                expr.handle = null;
                parser.tokenIndex = currentIndex;

                // Restore heredoc state if needed
                ParseHeredoc.restoreHeredocStateIfNeeded(parser, savedHeredocNodes);

                parser.debugHeredocState("FILEHANDLE_AFTER_BACKTRACK");
                hasParen = false;
            }
        }

        if (wantBlockNode) {
            if (TokenUtils.peek(parser).text.equals("(")) {
                TokenUtils.consume(parser);
                hasParen = true;
            }
            if (TokenUtils.peek(parser).text.equals("{")) {
                TokenUtils.consume(parser);
                int previousBlockOperatorFirstToken = parser.blockOperatorFirstTokenIndex;
                TokenUtils.peek(parser);
                parser.blockOperatorFirstTokenIndex = parser.tokenIndex;
                try {
                    expr.handle = ParseBlock.parseBlock(parser);
                } finally {
                    parser.blockOperatorFirstTokenIndex = previousBlockOperatorFirstToken;
                }
                TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
            }
            if (!isSpaceAfterPrintBlock(parser) || looksLikeEmptyList(parser)) {
                parser.throwError("syntax error");
            }
        }

        if (!looksLikeEmptyList(parser, true)) {
            // It doesn't look like an empty list
            token = TokenUtils.peek(parser);
            // obeyParentheses means "if the WHOLE arg list is wrapped in parens,
            // consume them as delimiters". Only honour this when no args have
            // been consumed yet (e.g. for split, the regex arg may have been
            // consumed above; a later `(` mid-stream is grouping, not
            // whole-list-parens, and we must keep parsing more comma-separated
            // args after the `)` closes).
            if (obeyParentheses && expr.handle == null && expr.elements.isEmpty() && token.text.equals("(")) {
                // Arguments in parentheses, can be 0 or more arguments: print(), print(10)
                // Commas are allowed after the arguments: print(10,)
                TokenUtils.consume(parser);
                expr.elements.addAll(parseList(parser, ")", 0));
            } else {
                while (token.type != LexerTokenType.EOF && !isListTerminator(parser, token)) {
                    // Argument without parentheses
                    expr.elements.add(parser.parseExpression(parser.getPrecedence(",")));
                    token = TokenUtils.peek(parser);
                    if (isComma(token)) {
                        // Perl accepts a comma immediately before a postfix
                        // method call as a separator terminating an indirect
                        // call's argument list:
                        //
                        //     new Set::Scalar $a, $b, $c,->intersection(...)
                        //     create threads sub { ... } =>->join->()()
                        //
                        // Consume only that separator here.  The surrounding
                        // expression parser must see the arrow so it binds to
                        // the completed call, rather than treating `->` as the
                        // start of another list argument.
                        if (isFollowedByArrow(parser)) {
                            TokenUtils.consume(parser);
                            break;
                        }
                        token = consumeCommas(parser);
                    } else {
                        break;
                    }
                }
            }
        }

        if (hasParen) {
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, ")");
        }
        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parseZeroOrMoreList end: " + expr);

        if (expr.elements.size() < minItems) {
            parser.throwError("syntax error");
        }
        return expr;
    }

    static boolean isComma(LexerToken token) {
        return token.text.equals(",") || token.text.equals("=>");
    }

    private static boolean isFollowedByArrow(Parser parser) {
        int index = parser.tokenIndex + 1;
        while (index < parser.tokens.size()
                && parser.tokens.get(index).type == LexerTokenType.WHITESPACE) {
            index++;
        }
        return index < parser.tokens.size()
                && parser.tokens.get(index).text.equals("->");
    }

    static LexerToken consumeCommas(Parser parser) {
        LexerToken token = TokenUtils.peek(parser);
        while (isComma(token)) {
            TokenUtils.consume(parser);
            token = TokenUtils.peek(parser);
        }
        return token;
    }

    // Keywords and comparison operators that can be autoquoted as hash keys
    // when followed by =>.  The comparison operators are tokenized as infix
    // operators, so this check must happen before the list parser decides that
    // a call has no arguments (for example, token(eq => value)).
    private static final Set<String> AUTOQUOTABLE_KEYWORDS = Set.of(
            "and", "or", "xor", "when", "if", "unless", "while", "until", "for", "foreach",
            "eq", "ne", "equ", "neu", "lt", "gt", "le", "ge", "cmp"
    );

    static boolean isAutoquotableFatCommaKey(Parser parser, LexerToken token) {
        if (!AUTOQUOTABLE_KEYWORDS.contains(token.text)) {
            return false;
        }
        // This is a lookahead used while parsing optional arguments. Do not
        // call TokenUtils.consume/peek here: those process newlines and may
        // realize a pending heredoc, which would mutate parser state merely
        // because an argument boundary was checked.
        int nextIndex = parser.tokenIndex + 1;
        while (nextIndex < parser.tokens.size()
                && parser.tokens.get(nextIndex).type == LexerTokenType.WHITESPACE) {
            nextIndex++;
        }
        return nextIndex < parser.tokens.size()
                && parser.tokens.get(nextIndex).text.equals("=>");
    }

    /**
     * Checks if a token is a list terminator, with special handling for autoquoting.
     * Keywords like "and", "or", "xor", "if", "unless", "while", "until", "for", "foreach", "when"
     * should not terminate a list if followed by "=>", as they should be treated as hash keys
     * in that context.
     */
    static boolean isListTerminator(Parser parser, LexerToken token) {
        if (!ParserTables.LIST_TERMINATORS.contains(token.text)) {
            return false;
        }

        // A user-defined when(&) call can appear after a comma in an
        // unparenthesized argument list. Keep it in the list when its block
        // argument and visible prototype identify a function call; otherwise
        // the expression parser mistakes it for the postfix switch modifier.
        if (token.text.equals("when") && isUserDefinedWhenBlockCall(parser)) {
            return false;
        }

        // Special case: keywords before => should be treated as barewords, not terminators
        if (AUTOQUOTABLE_KEYWORDS.contains(token.text)) {
            // Look ahead to see if => follows
            int saveIndex = parser.tokenIndex;
            TokenUtils.consume(parser); // consume keyword
            LexerToken nextToken = TokenUtils.peek(parser);
            parser.tokenIndex = saveIndex; // restore
            return !nextToken.text.equals("=>"); // Not a terminator, it's a hash key
        }

        return true;
    }

    private static boolean isUserDefinedWhenBlockCall(Parser parser) {
        int nextIndex = parser.tokenIndex + 1;
        while (nextIndex < parser.tokens.size()
                && parser.tokens.get(nextIndex).type == LexerTokenType.WHITESPACE) {
            nextIndex++;
        }
        if (nextIndex >= parser.tokens.size()
                || !parser.tokens.get(nextIndex).text.equals("{")) {
            return false;
        }

        SymbolTable.SymbolEntry lexicalEntry = parser.ctx.symbolTable.getSymbolEntry("&when");
        if (lexicalEntry != null && lexicalEntry.ast() instanceof OperatorNode lexicalSub) {
            Object prototype = lexicalSub.getAnnotation("prototype");
            if (prototype instanceof String value && value.startsWith("&")) {
                return true;
            }
        }

        String currentPackage = parser.ctx.symbolTable.getCurrentPackage();
        String subroutineName = currentPackage + "::when";
        if (!GlobalVariable.isGlobalCodeRefDefined(subroutineName)) {
            return false;
        }
        RuntimeScalar codeRef = GlobalVariable.getGlobalCodeRef(subroutineName);
        RuntimeScalar prototype = RuntimeCode.prototype(codeRef, currentPackage);
        return prototype.getDefinedBoolean() && prototype.toString().startsWith("&");
    }

    /**
     * Parses a generic list with a specified closing delimiter. This method is
     * used for parsing various constructs like parentheses, hash literals, and
     * array literals.
     * <p>
     * Example usage:
     * - new ListNode(parseList(")", 0), tokenIndex);
     * - new HashLiteralNode(parseList("}", 1), tokenIndex);
     * - new ArrayLiteralNode(parseList("]", 1), tokenIndex);
     *
     * @param parser   The parser instance.
     * @param close    The closing delimiter for the list.
     * @param minItems The minimum number of items required in the list.
     * @return A list of Nodes representing the parsed elements.
     * @throws PerlCompilerException If the syntax is incorrect or the minimum number of items is not met.
     */
    static List<Node> parseList(Parser parser, String close, int minItems) {
        return parseList(parser, close, minItems, -1);
    }

    /** Parse a delimited list, optionally retaining its opening token for diagnostics. */
    static List<Node> parseList(Parser parser, String close, int minItems, int openingTokenIndex) {
        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parseList start");
        ListNode expr;

        LexerToken token = TokenUtils.peek(parser);
        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parseList start at " + token);
        if (token.text.equals(close)) {
            // Empty list
            TokenUtils.consume(parser);
            expr = new ListNode(parser.tokenIndex);
        } else {
            try {
                expr = ListNode.makeList(parser.parseExpression(0));
            } catch (PerlCompilerException error) {
                int previousToken = parser.tokenIndex - 1;
                if (openingTokenIndex >= 0 && previousToken >= 0
                        && ((close.equals("]") && tokensText(parser, previousToken).equals("}"))
                            || (close.equals("}") && tokensText(parser, previousToken).equals("]")))) {
                    throw new PerlCompilerException(
                            parser.ctx.errorUtil.errorMessageIncludingDelimiter(openingTokenIndex, "syntax error"));
                }
                throw error;
            }
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parseList end at " + TokenUtils.peek(parser));

            // Check for closing delimiter with better error message for hash/array literals
            LexerToken closingToken = TokenUtils.peek(parser);
            if (openingTokenIndex >= 0 && closingToken.type == LexerTokenType.OPERATOR
                    && ((close.equals("]") && closingToken.text.equals("}"))
                        || (close.equals("}") && closingToken.text.equals("]")))) {
                throw new PerlCompilerException(
                        parser.ctx.errorUtil.errorMessageIncludingDelimiter(openingTokenIndex, "syntax error"));
            }
            if (closingToken.type == LexerTokenType.EOF && (close.equals("}") || close.equals("]"))) {
                String fileName = parser.ctx.errorUtil.getFileName();
                int lineNum = parser.ctx.errorUtil.getLineNumber(parser.tokenIndex);
                String errorMsg = "Missing right curly or square bracket at " + fileName + " line " + lineNum + ", at end of line\n" +
                        "syntax error at " + fileName + " line " + lineNum + ", at EOF\n" +
                        "Execution of " + fileName + " aborted due to compilation errors.\n";
                throw new PerlCompilerException(errorMsg);
            }

            TokenUtils.consume(parser, LexerTokenType.OPERATOR, close);
        }

        if (expr.elements.size() < minItems) {
            parser.throwError("syntax error");
        }
        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parseList end");

        return expr.elements;
    }

    private static String tokensText(Parser parser, int index) {
        return parser.tokens.get(index).text;
    }

    /**
     * Determines if the current token sequence looks like an empty list.
     *
     * @param parser The parser instance.
     * @return True if the sequence looks like an empty list, false otherwise.
     */
    public static boolean looksLikeEmptyList(Parser parser) {
        return looksLikeEmptyList(parser, false);
    }

    public static boolean looksLikeEmptyList(Parser parser, boolean allowEmptyRegex) {
        boolean isEmptyList = false;
        int previousIndex = parser.tokenIndex;

        // Save heredoc state before testing
        List<OperatorNode> savedHeredocNodes = ParseHeredoc.saveHeredocState(parser);

        LexerToken token = TokenUtils.consume(parser);
        LexerToken token1 = parser.tokenIndex < parser.tokens.size()
                ? parser.tokens.get(parser.tokenIndex)
                : new LexerToken(LexerTokenType.EOF, "");
        LexerToken nextToken = TokenUtils.peek(parser);  // After spaces

        // Check if this is a list terminator, but we need to restore position for the check
        boolean isTerminator = false;
        if (ParserTables.LIST_TERMINATORS.contains(token.text)) {
            // Special case: check if autoquotable keyword followed by =>
            if (AUTOQUOTABLE_KEYWORDS.contains(token.text)) {
                isTerminator = !nextToken.text.equals("=>"); // Not a terminator, it's a hash key
            } else {
                isTerminator = true;
            }
        }

        if (token.type == LexerTokenType.EOF || isTerminator || token.text.equals("->")) {
            isEmptyList = true;
        } else if (token.text.equals("-")) {
            // -d, -e, -f, -l, -p, -x
            // -$v
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parseZeroOrMoreList looks like file test operator or unary minus");
        } else if (token.type == LexerTokenType.IDENTIFIER && (token.text.equals("x") || token.text.equals("isa"))
                && ParserTables.INFIX_OP.contains(token.text)) {
            // 'x' and 'isa' are context-dependent: they are infix operators only when they have
            // a left operand. At the start of a list (no left operand), they are barewords
            // (labels for goto/last/next/redo, or function calls). This matches Perl 5 behavior.
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parseZeroOrMoreList looks like bareword " + token.text);
        } else if (ParserTables.INFIX_OP.contains(token.text) || token.text.equals(",")) {
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parseZeroOrMoreList infix `" + token.text + "` followed by `" + nextToken.text + "`");
            // Comparison operators are valid bareword hash keys before a fat
            // comma.  They look like infix operators here because there is no
            // left operand yet, but they must be parsed as the first call
            // argument instead of making the call appear argument-less.
            if (AUTOQUOTABLE_KEYWORDS.contains(token.text) && nextToken.text.equals("=>")) {
                // Leave isEmptyList false.
            } else if (token.text.equals("<") || token.text.equals("<<")) {
                // Looks like diamond operator
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parseZeroOrMoreList looks like <>");
            } else if (token.text.equals("+")) {
                // Looks like a prefix `+`, not an infix `+`
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parseZeroOrMoreList looks like prefix plus");
            } else if (token.text.equals("*")) {
                // Looks like a prefix `*`, not an infix `*`
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parseZeroOrMoreList looks like typeglob prefix");
            } else if (token.text.equals("&")) {
                // Looks like a subroutine call, not an infix `&`
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parseZeroOrMoreList looks like subroutine call");
            } else if (token.text.equals("%") && (nextToken.text.equals("$") || nextToken.text.equals("{")
                    // `%;` is the legal punctuation-named hash.  In
                    // `print%;` it must start the print argument list, not
                    // be interpreted as a leading modulus operator.
                    || nextToken.text.equals(";")
                    // `%%` is likewise a legal punctuation-named hash.  It
                    // must begin a list expression rather than be read as a
                    // modulus operator followed by a bare percent token.
                    || nextToken.text.equals("%")
                    // `%!` is the punctuation-named errno hash, not a
                    // leading modulus followed by unary negation.
                    || nextToken.text.equals("!")
                    // %+ and %- are Perl's named-capture hash variables. They
                    // are tokenized as a '%' sigil followed by '+'/'-', so
                    // keep them as a variable instead of treating '%' as
                    // modulus at the start of a return/list expression.
                    || nextToken.text.equals("+") || nextToken.text.equals("-")
                    || nextToken.type == LexerTokenType.IDENTIFIER
                    // Hash names may be numeric, as in %0.  At the start of
                    // a list this is a hash variable, not a modulus operator.
                    || nextToken.type == LexerTokenType.NUMBER
                    // Perl ignores an embedded NUL between a sigil and an
                    // identifier.  Treat this as a hash variable here so it
                    // is not mistaken for a leading modulus operator.
                    || (nextToken.type == LexerTokenType.STRING && nextToken.text.equals("\0")
                    && parser.tokenIndex + 1 < parser.tokens.size()
                    && (parser.tokens.get(parser.tokenIndex + 1).type == LexerTokenType.IDENTIFIER
                    || (parser.tokens.get(parser.tokenIndex + 1).type == LexerTokenType.OPERATOR
                    && !parser.tokens.get(parser.tokenIndex + 1).text.isEmpty()
                    && (Character.isLetter(parser.tokens.get(parser.tokenIndex + 1).text.charAt(0))
                    || parser.tokens.get(parser.tokenIndex + 1).text.charAt(0) == '_')))))) {
                // Looks like a hash deref, not an infix `%`
                // %$ref, %{expr}, %hash
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parseZeroOrMoreList looks like Hash: token=" + token.text + " nextToken=" + nextToken.text);
            } else if (token.text.equals("@") && nextToken.text.equals("{")) {
                // Looks like an array deref @{expr}, not an infix `@`
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parseZeroOrMoreList looks like Array deref");
            } else if (token.text.equals(".") && token1.type == LexerTokenType.NUMBER) {
                // Looks like a fractional number, not an infix `.`
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parseZeroOrMoreList looks like Number");
            } else if (token.text.equals("/") || (allowEmptyRegex && token.text.equals("//"))) {
                // Looks like a regex pattern (or empty regex m//), not division or defined-or,
                // when starting an argument list for an unprototyped/list-operator call.
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parseZeroOrMoreList looks like regex");
            } else {
                // Subroutine call with zero arguments, followed by infix operator: `pos = 3`
                if (CompilerOptions.DEBUG_ENABLED) {
                    String dbgTok = parser.tokenIndex < parser.tokens.size()
                            ? String.valueOf(parser.tokens.get(parser.tokenIndex))
                            : "EOF";
                    parser.ctx.logDebug("parseZeroOrMoreList return zero at `" + dbgTok + "`");
                }
                // if (LVALUE_INFIX_OP.contains(token.text)) {
                //    throw new PerlCompilerException(tokenIndex, "Can't modify non-lvalue subroutine call", ctx.errorUtil);
                // }
                isEmptyList = true;
            }
        }
        parser.debugHeredocState("LOOKS_LIKE_EMPTY_BEFORE_BACKTRACK");
        parser.tokenIndex = previousIndex;

        // Restore heredoc state if needed
        ParseHeredoc.restoreHeredocStateIfNeeded(parser, savedHeredocNodes);

        parser.debugHeredocState("LOOKS_LIKE_EMPTY_AFTER_BACKTRACK");
        return isEmptyList;
    }

    public static boolean isSpaceAfterPrintBlock(Parser parser) {
        int currentIndex = parser.tokenIndex;
        LexerToken token = peek(parser);
        boolean isSpace = false;
        switch (token.type) {
            case EOF:
            case IDENTIFIER:
            case NUMBER:
            case STRING:
                isSpace = true;
                break;
            case OPERATOR:
                switch (token.text) {
                    // `print HANDLE` can omit its list before a block closes;
                    // parsePrint supplies the implicit `$_` in that case.
                    case "[", "\"", "//", "\\", "`", "$", "$#", "@", "%", "&", "!", "~",
                         "+", "-", "/", "*", ";", "}", "<", "<<":
                        isSpace = true;
                        break;
                    case "++", "--":
                        // An increment adjacent to the handle variable is its
                        // postfix operator (`print $i++ . ...`), not the start
                        // of the argument list. A separated increment can
                        // still begin an argument after an indirect handle.
                        int operatorIndex = parser.tokenIndex;
                        int previousIndex = operatorIndex - 1;
                        isSpace = previousIndex >= 0
                                && parser.tokens.get(previousIndex).type == LexerTokenType.WHITESPACE;
                        break;
                    case ".":
                        // must be followed by NUMBER
                        TokenUtils.consume(parser);
                        if (parser.tokens.get(parser.tokenIndex).type == LexerTokenType.NUMBER) {
                            isSpace = true;
                        }
                        parser.tokenIndex = currentIndex;
                        break;
                    case "(", "'":
                        // must have space before
                        TokenUtils.consume(parser);
                        if (parser.tokenIndex != currentIndex) {
                            isSpace = true;
                        }
                        parser.tokenIndex = currentIndex;
                        break;
                }
                break;
        }
        return isSpace;
    }
}
