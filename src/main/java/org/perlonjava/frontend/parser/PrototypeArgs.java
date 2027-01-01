package org.perlonjava.frontend.parser;

import org.perlonjava.frontend.astnode.*;
import org.perlonjava.frontend.lexer.Lexer;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.runtime.HintHashRegistry;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;

import java.util.List;

import static org.perlonjava.frontend.parser.ListParser.consumeCommas;
import static org.perlonjava.frontend.parser.ListParser.isComma;
import static org.perlonjava.frontend.parser.ParserNodeUtils.scalarUnderscore;

/**
 * The PrototypeArgs class is responsible for parsing arguments based on a given prototype.
 * It handles different types of arguments such as scalars, arrays, hashes, and code references,
 * and manages optional arguments and comma-separated lists.
 * <p>
 * Perl prototype characters:
 * $ - scalar argument
 *
 * @ - array argument (consumes remaining args)
 * % - hash argument (consumes remaining args)
 * & - code reference or block
 * * - typeglob/filehandle
 * _ - scalar argument defaulting to $_
 * + - array/hash reference or scalar
 * \X - reference to type X (where X is $, @, %, &, *)
 * \[XYZ] - reference to any of types X, Y, Z
 * ; - separates required from optional arguments
 */
public class PrototypeArgs {

    private static boolean isOpenDupMode(Node modeNode) {
        if (modeNode instanceof StringNode stringNode) {
            String mode = stringNode.value;
            return mode.equals("<&") || mode.equals(">&") || mode.equals(">>&") ||
                    mode.equals("+<&") || mode.equals("+>&") || mode.equals("+>>&") ||
                    mode.equals("<&=") || mode.equals(">&=") || mode.equals(">>&=") ||
                    mode.equals("+<&=") || mode.equals("+>&=") || mode.equals("+>>&=");
        }
        return false;
    }

    /**
     * Qualify a named handle embedded in the two-argument form of open at
     * compile time.  In {@code package Foo; open FH, ">&SAVE"}, both FH and
     * SAVE belong to Foo.  The destination is already represented by a
     * package-qualified glob node, but the source is otherwise only a string
     * by the time IOOperator sees it and cannot reliably recover the lexical
     * package from caller().
     */
    private static Node qualifyTwoArgOpenDupMode(Parser parser, Node modeNode) {
        if (!(modeNode instanceof StringNode stringNode)) {
            return modeNode;
        }

        String mode = stringNode.value;
        String[] prefixes = {
                "+>>&=", "+<&=", "+>&=", ">>&=", "<&=", ">&=",
                "+>>&", "+<&", "+>&", ">>&", "<&", ">&"
        };
        for (String prefix : prefixes) {
            if (!mode.startsWith(prefix)) {
                continue;
            }
            String handleName = mode.substring(prefix.length());
            if (!handleName.contains("::") && isValidFilehandleName(handleName)) {
                String qualified = FileHandle.normalizeBarewordHandle(parser, handleName);
                return new StringNode(prefix + qualified, stringNode.isVString,
                        stringNode.forceByteString, stringNode.forceUnicodeString,
                        stringNode.vstringLiteralText, stringNode.getIndex());
            }
            break;
        }
        return modeNode;
    }

    /**
     * Throws a "Not enough arguments" error with the subroutine name if available.
     *
     * @param parser The parser instance
     */
    private static void throwNotEnoughArgumentsError(Parser parser) {
        String subName = parser.ctx.symbolTable.getCurrentSubroutine();
        String errorMsg = (subName == null || subName.isEmpty())
                ? "Not enough arguments"
                : "Not enough arguments for " + subName;
        parser.throwError(errorMsg);
    }

    /**
     * Throws a "Too many arguments" error with the subroutine name if available.
     *
     * @param parser The parser instance
     */
    private static void throwTooManyArgumentsError(Parser parser) {
        String subName = parser.ctx.symbolTable.getCurrentSubroutine();
        String errorMsg = (subName == null || subName.isEmpty())
                ? "Too many arguments"
                : "Too many arguments for " + subName;
        parser.throwError(errorMsg);
    }

    /**
     * Checks if the given prototype allows zero arguments.
     *
     * @param prototype The prototype string to check
     * @return true if zero arguments are allowed, false otherwise
     */
    private static boolean allowsZeroArguments(String prototype) {
        if (prototype == null || prototype.isEmpty()) {
            return true; // No prototype means any number of args
        }

        // Skip whitespace at the beginning
        int i = 0;
        while (i < prototype.length() && Character.isWhitespace(prototype.charAt(i))) {
            i++;
        }

        if (i >= prototype.length()) {
            return true; // Only whitespace
        }

        char firstChar = prototype.charAt(i);
        return firstChar == ';' || firstChar == '@' || firstChar == '%' || firstChar == '_';
    }

    /**
     * Checks if the prototype represents a named unary operator.
     * In Perl, functions with exactly prototype ($) or (_) are parsed as named unary
     * operators with higher precedence than comparison operators.
     * Prototypes like ($;), (_;), ($;$) are NOT named unary - the trailing semicolon
     * makes them list operators.
     *
     * @param prototype The prototype string
     * @return true if the prototype is "$", "_", ";$", or ";_"
     */
    private static boolean isNamedUnaryPrototype(String prototype) {
        if (prototype.length() == 1) {
            char first = prototype.charAt(0);
            return first == '$' || first == '_';
        }
        // ";$" and ";_" are also named unary (optional single scalar argument).
        // This matters for expressions like ArrayRef[Int] | HashRef[Int] where
        // the | must NOT be consumed as part of ArrayRef's argument.
        if (prototype.length() == 2 && prototype.charAt(0) == ';') {
            char second = prototype.charAt(1);
            return second == '$' || second == '_';
        }
        return false;
    }

    /**
     * Check if the current token is an expression terminator or assignment operator
     * that should end argument parsing.
     */
    private static boolean isArgumentTerminator(Parser parser) {
        var next = TokenUtils.peek(parser);
        return next.type == LexerTokenType.EOF ||
                ListParser.isListTerminator(parser, next) ||
                (Parser.isExpressionTerminator(next) && !ListParser.isAutoquotableFatCommaKey(parser, next)) ||
                // Assignment operators should terminate argument parsing
                next.text.equals("=") ||
                next.text.equals("+=") ||
                next.text.equals("-=") ||
                next.text.equals("*=") ||
                next.text.equals("/=") ||
                next.text.equals("%=") ||
                next.text.equals("**=") ||
                next.text.equals("&=") ||
                next.text.equals("|=") ||
                next.text.equals("^=") ||
                next.text.equals("<<=") ||
                next.text.equals(">>=") ||
                next.text.equals("&&=") ||
                next.text.equals("||=") ||
                next.text.equals("//=") ||
                next.text.equals("x=") ||
                next.text.equals(".=") ||
                // Binary-only infix operators that cannot start a primary expression
                // should terminate argument parsing. For example, with `;$` prototype:
                //   Foo | Bar  → (Foo()) | (Bar())  not  Foo(| Bar)
                // This matches Perl's behavior where these operators signal
                // "no argument provided" to the function.
                (next.text.equals("//") && parser.definedOrTerminatesPrototypeArgs) ||
                next.text.equals("|") ||
                next.text.equals("^") ||
                next.text.equals("|.") ||
                next.text.equals("^.") ||
                next.text.equals("&.") ||
                // Concatenation is binary-only. An optional named-unary call
                // such as caller.'::' therefore has no argument and leaves
                // the dot for the enclosing expression.
                (next.text.equals(".") && !isFractionalNumberStart(parser)) ||
                next.text.equals("==") ||
                next.text.equals("!=") ||
                next.text.equals(">") ||
                next.text.equals(">=") ||
                next.text.equals("..") ||
                next.text.equals("...") ||
                next.text.equals("=~") ||
                next.text.equals("!~") ||
                next.text.equals("?");
    }

    /** A leading dot followed by digits starts a numeric literal (for example .5). */
    private static boolean isFractionalNumberStart(Parser parser) {
        int i = parser.tokenIndex;
        if (i >= parser.tokens.size() || !parser.tokens.get(i).text.equals(".")) {
            return false;
        }
        i++;
        while (i < parser.tokens.size()
                && parser.tokens.get(i).type == LexerTokenType.WHITESPACE) {
            i++;
        }
        return i < parser.tokens.size()
                && parser.tokens.get(i).type == LexerTokenType.NUMBER;
    }

    /**
     * Consumes arguments from the parser according to a specified prototype.
     * If the prototype is null, parses a list of zero or more elements.
     * Handles optional parentheses around arguments.
     *
     * @param parser    The parser instance used for parsing
     * @param prototype The prototype string defining the expected argument types and structure
     * @return A ListNode containing the parsed arguments
     * @throws PerlCompilerException if the arguments don't match the prototype
     */
    static ListNode consumeArgsWithPrototype(Parser parser, String prototype) {
        return consumeArgsWithPrototype(parser, prototype, true, false);
    }

    static ListNode consumeArgsWithPrototype(Parser parser, String prototype, boolean handleParen) {
        return consumeArgsWithPrototype(parser, prototype, handleParen, false);
    }

    static ListNode consumeArgsWithPrototype(Parser parser, String prototype, boolean handleParen, boolean definedOrTerminates) {
        boolean previousDefinedOrTerminates = parser.definedOrTerminatesPrototypeArgs;
        parser.definedOrTerminatesPrototypeArgs = definedOrTerminates;
        try {
            return consumeArgsWithPrototypeImpl(parser, prototype, handleParen);
        } finally {
            parser.definedOrTerminatesPrototypeArgs = previousDefinedOrTerminates;
        }
    }

    private static ListNode consumeArgsWithPrototypeImpl(Parser parser, String prototype, boolean handleParen) {
        int index = parser.tokenIndex;
        ListNode args = new ListNode(parser.tokenIndex);
        boolean hasParentheses = handleParen && handleOpeningParenthesis(parser);

        // For single-scalar prototypes ("$" or "_") without parentheses, parse as named
        // unary operator. In Perl, func($) acts like a named unary with higher precedence
        // than comparison operators. So `reftype $h eq 'HASH'` parses as
        // `(reftype($h)) eq 'HASH'`, not `reftype($h eq 'HASH')`.
        if (!hasParentheses && prototype != null && isNamedUnaryPrototype(prototype)) {
            if (isArgumentTerminator(parser) || TokenUtils.peek(parser).text.equals("=>") || isComma(TokenUtils.peek(parser))) {
                // No argument - check if optional
                if (!allowsZeroArguments(prototype)) {
                    throwNotEnoughArgumentsError(parser);
                }
                // _ prototype defaults to $_ when no argument is provided
                if (prototype.charAt(0) == '_') {
                    Node underscoreArg = new OperatorNode(
                            "$", new IdentifierNode("_", parser.tokenIndex), parser.tokenIndex);
                    underscoreArg.setAnnotation("context", "SCALAR");
                    args.elements.add(underscoreArg);
                }
                return args;
            }
            // Parse one argument at named unary precedence (higher than comparison ops)
            boolean wasParsingNamedUnaryPrototypeArgument =
                    parser.parsingNamedUnaryPrototypeArgument;
            parser.parsingNamedUnaryPrototypeArgument = true;
            Node expr;
            try {
                expr = parser.parseExpression(parser.getPrecedence("isa") + 1);
            } finally {
                parser.parsingNamedUnaryPrototypeArgument =
                        wasParsingNamedUnaryPrototypeArgument;
            }
            if (expr != null) {
                Node scalarArg = ParserNodeUtils.toScalarContext(expr);
                scalarArg.setAnnotation("context", "SCALAR");
                args.elements.add(scalarArg);
            }
            if (StringParser.isUnterminatedAdjacentSlashPattern(parser, parser.tokenIndex)) {
                args.setAnnotation("prototypeUnarySlashFollows", true);
            }
            return args;
        }

        // Check for => immediately after subroutine name (no parentheses)
        if (!hasParentheses && TokenUtils.peek(parser).text.equals("=>")) {
            // This is a subroutine call with zero arguments
            if (!allowsZeroArguments(prototype)) {
                throwNotEnoughArgumentsError(parser);
            }
            return args;
        }

        // A binary/ternary operator immediately after a bare subroutine name
        // belongs to the enclosing expression, not to the call's argument
        // list.  This applies to unprototyped calls too: `predicate ? a : b`
        // is `(predicate()) ? a : b`.  Named-unary prototypes already take
        // this path above, but the generic list parser cannot begin an
        // argument with `?` and used to report a syntax error instead.
        if (!hasParentheses && isArgumentTerminator(parser)) {
            if (!allowsZeroArguments(prototype)) {
                throwNotEnoughArgumentsError(parser);
            }
            return args;
        }

        // Comma is forbidden here, unless the prototype allows zero arguments
        if (prototype != null && !prototype.isEmpty() && isComma(TokenUtils.peek(parser)) && !allowsZeroArguments(prototype)) {
            parser.throwError("syntax error");
        }

        if (prototype == null) {
            args = ListParser.parseZeroOrMoreList(parser, 0, false, false, false, false);
            // When no prototype is given, arguments are evaluated in LIST context
//            for (Node element : args.elements) {
//                element.setAnnotation("context", "LIST");
//            }
        } else if (prototype.isEmpty()) {
            // Empty prototype "()" means zero arguments - nothing to parse.
            // Don't enter parsePrototypeArguments which would incorrectly check
            // for consecutive commas in the outer context (e.g., "Num ,=> Int").
        } else {
            parsePrototypeArguments(parser, args, prototype, hasParentheses);
            // Check for too many arguments without parentheses only if prototype expects 2+ args
            if (!hasParentheses && countPrototypeArgs(prototype) >= 2
                    && !Boolean.TRUE.equals(args.getAnnotation("callEndedAfterCodeBlock"))
                    && !(args.elements.isEmpty() && isComma(TokenUtils.peek(parser)))) {
                // Do not use TokenUtils.peek here: it runs Whitespace.skipWhitespace(), which
                // processes NEWLINE and may fill in a pending << heredoc before arguments are done.
                List<LexerToken> tokens = parser.tokens;
                int i = skipHorizontalWhitespaceTokens(tokens, parser.tokenIndex);
                if (i < tokens.size() && isComma(tokens.get(i))) {
                    int j = skipHorizontalWhitespaceAndIgnorableNewlines(tokens, i + 1, parser);
                    LexerToken nextToken = tokenAtOrEof(tokens, j);
                    // Trailing comma before the newline that starts a pending << heredoc body is valid
                    // (see op/exec.t package o block).
                    boolean trailingCommaBeforeHeredoc =
                            nextToken.type == LexerTokenType.NEWLINE && !parser.getHeredocNodes().isEmpty();
                    if (!trailingCommaBeforeHeredoc
                            && !Parser.isExpressionTerminator(nextToken)
                            && !isInfixOperatorAfterTrailingComma(nextToken)
                            && nextToken.type != LexerTokenType.EOF
                            && !nextToken.text.equals(")")) {
                        throwTooManyArgumentsError(parser);
                    }
                    if (trailingCommaBeforeHeredoc) {
                        parser.tokenIndex = i;
                        consumeCommas(parser);
                    }
                }
            }
        }

        if (hasParentheses) {
            // Consume any trailing commas before checking for closing parenthesis
            while (isComma(TokenUtils.peek(parser))) {
                consumeCommas(parser);
            }

            if (TokenUtils.peek(parser).text.equals("and") || TokenUtils.peek(parser).text.equals("or") || TokenUtils.peek(parser).text.equals("xor")) {
                // backtrack to the opening parenthesis
                parser.tokenIndex = index;
                Node expr = ParsePrimary.parsePrimary(parser);
                if (expr instanceof ListNode listNode) {
                    // Parenthesized low-precedence operators are reparsed as one
                    // expression. Keep the scalar context imposed by a leading
                    // scalar prototype, or a list on the right side of `and`/`or`
                    // can escape into the callee's argument list.
                    if (hasLeadingScalarPrototype(prototype)) {
                        Node scalarExpression = ParserNodeUtils.toScalarContext(listNode);
                        scalarExpression.setAnnotation("context", "SCALAR");
                        ListNode scalarArgument = new ListNode(listNode.getIndex());
                        scalarArgument.elements.add(scalarExpression);
                        return scalarArgument;
                    }
                    return listNode;
                }
                parser.throwError("Not implemented: and/or/xor in argument list " + expr);
            }

            if (!TokenUtils.peek(parser).text.equals(")")) {
                if (prototype == null && TokenUtils.peek(parser).text.equals(";")) {
                    parser.throwError("syntax error");
                }
                throwTooManyArgumentsError(parser);
            }
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, ")");
        }

        // Array or Hash dereference is forbidden here
        if (TokenUtils.peek(parser).text.equals("{") || TokenUtils.peek(parser).text.equals("[")) {
            parser.throwError("syntax error");
        }

        // Preserve the parser's existing multi-line direct call behaviour, but
        // match Perl for calls whose first prototype slot is `&`: once a normal
        // argument follows the code block, caller() reports that argument line.
        int callSiteIndex = firstNonCodeArgIndexAfterAmpersandPrototype(prototype, args);
        args.setIndex(callSiteIndex > 0 ? callSiteIndex : parser.tokenIndex);
        return args;
    }

    /** Advance past SPACE/TAB-only whitespace tokens; never consume NEWLINE (heredoc triggers). */
    private static int skipHorizontalWhitespaceTokens(List<LexerToken> tokens, int i) {
        while (i < tokens.size()) {
            LexerToken t = tokens.get(i);
            if (t.type == LexerTokenType.WHITESPACE) {
                i++;
                continue;
            }
            break;
        }
        return i;
    }

    /**
     * After a comma in a parenthesis-free multi-arg prototype call, Perl allows a trailing comma
     * before a statement terminator even when newlines appear before that terminator (e.g.
     * {@code throws_ok BLOCK, qr//, 'msg',} then newline then {@code ;} in DBIx::Class tests).
     * <p>
     * We only skip NEWLINEs when no {@code <<} heredoc is pending — otherwise the newline may begin
     * the heredoc body and must not be skipped for lookahead.
     */
    private static int skipHorizontalWhitespaceAndIgnorableNewlines(List<LexerToken> tokens, int i, Parser parser) {
        i = skipHorizontalWhitespaceTokens(tokens, i);
        while (i < tokens.size() && tokens.get(i).type == LexerTokenType.NEWLINE) {
            if (!parser.getHeredocNodes().isEmpty()) {
                break;
            }
            i++;
            i = skipHorizontalWhitespaceTokens(tokens, i);
        }
        return i;
    }

    private static LexerToken tokenAtOrEof(List<LexerToken> tokens, int i) {
        if (i >= tokens.size()) {
            return new LexerToken(LexerTokenType.EOF, Lexer.EOF);
        }
        return tokens.get(i);
    }

    /**
     * A comma after the final fixed-prototype argument may be followed by an
     * infix operator belonging to the enclosing expression.  For example,
     * DBM::Deep uses {@code vec $mask, $offset, 1, || vec ...}.  The comma is
     * trailing punctuation for vec(), not the start of a fourth argument.
     */
    private static boolean isInfixOperatorAfterTrailingComma(LexerToken token) {
        return switch (token.text) {
            case "||", "&&", "or", "and", "xor" -> true;
            default -> false;
        };
    }

    private static int firstNonCodeArgIndexAfterAmpersandPrototype(String prototype, ListNode args) {
        if (prototype == null || args.elements.size() < 2) {
            return -1;
        }

        for (int i = 0; i < prototype.length(); i++) {
            char c = prototype.charAt(i);
            if (Character.isWhitespace(c) || c == ';' || c == ',') {
                continue;
            }
            if (c != '&') {
                return -1;
            }

            Node firstNonCodeArg = args.elements.get(1);
            if (firstNonCodeArg == null) {
                return -1;
            }
            Object argumentStartIndex = firstNonCodeArg.getAnnotation("argumentStartIndex");
            if (argumentStartIndex instanceof Integer index) {
                return index;
            }
            return firstNonCodeArg.getIndex();
        }

        return -1;
    }

    private static void copyArgumentStartIndex(Node from, Node to) {
        if (from == null || to == null || from == to) {
            return;
        }
        Object argumentStartIndex = from.getAnnotation("argumentStartIndex");
        if (argumentStartIndex != null) {
            to.setAnnotation("argumentStartIndex", argumentStartIndex);
        }
    }

    /**
     * Count the number of arguments expected by a prototype.
     * This counts all arguments before @ or % (which consume all remaining).
     *
     * @param prototype The prototype string
     * @return The number of discrete arguments expected
     */
    private static int countPrototypeArgs(String prototype) {
        int count = 0;
        boolean inBackslash = false;
        boolean inGroup = false;

        for (int i = 0; i < prototype.length(); i++) {
            char c = prototype.charAt(i);

            if (inBackslash) {
                if (inGroup) {
                    if (c == ']') {
                        count++;
                        inGroup = false;
                        inBackslash = false;
                    }
                } else if (c == '[') {
                    inGroup = true;
                } else if (!inGroup) {
                    count++;
                    inBackslash = false;
                }
            } else {
                switch (c) {
                    case ' ', '\t', '\n', ';' -> {
                    } // Ignore whitespace and optional separator
                    case '\\' -> inBackslash = true;
                    case '@', '%' -> {
                        return count; // These consume all remaining args
                    }
                    case '$', '_', '*', '&', '+' -> count++;
                }
            }
        }

        return count;
    }

    private static boolean hasSlurpyPrototypeSlot(String prototype) {
        boolean inBackslash = false;
        boolean inGroup = false;

        for (int i = 0; i < prototype.length(); i++) {
            char c = prototype.charAt(i);

            if (inBackslash) {
                if (inGroup) {
                    if (c == ']') {
                        inGroup = false;
                        inBackslash = false;
                    }
                } else if (c == '[') {
                    inGroup = true;
                } else if (!inGroup) {
                    inBackslash = false;
                }
            } else if (c == '\\') {
                inBackslash = true;
            } else if (c == '@' || c == '%') {
                return true;
            }
        }

        return false;
    }

    /**
     * Checks for and consumes opening parenthesis if present.
     *
     * @param parser The parser instance
     * @return true if parentheses were found and consumed, false otherwise
     */
    private static boolean handleOpeningParenthesis(Parser parser) {
        if (TokenUtils.peek(parser).text.equals("(")) {
            TokenUtils.consume(parser);
            return true;
        }
        return false;
    }

    private static boolean hasLeadingScalarPrototype(String prototype) {
        if (prototype == null) {
            return false;
        }
        for (int i = 0; i < prototype.length(); i++) {
            char c = prototype.charAt(i);
            if (Character.isWhitespace(c) || c == ';' || c == ',') {
                continue;
            }
            return c == '$' || c == '_' || c == '+';
        }
        return false;
    }

    /**
     * Parse arguments according to the given prototype string.
     * Handles all prototype characters and their corresponding argument types.
     *
     * @param parser    The parser instance
     * @param args      The argument list to populate
     * @param prototype The prototype string to parse
     * @param hasParentheses Whether the function was called with explicit parentheses
     */
    private static void parsePrototypeArguments(Parser parser, ListNode args, String prototype, boolean hasParentheses) {
        boolean isOptional = false;
        boolean needComma = false;
        boolean codeReferenceBlockJustParsed = false;
        boolean singleArgumentPrototype = countPrototypeArgs(prototype) <= 1;
        int skipCount = 0;  // Number of prototype characters to skip (for flattened my/our/state)

        // Check for consecutive commas which should always be a syntax error
        if (isConsecutiveCommas(parser)) {
            parser.throwError("syntax error");
        }

        // Builtin Perl parsing (no parentheses): `symlink qw(a b)`, `atan2 qw(1 2)`, etc.
        // One parenthesis-free list literal fills successive leading `$` / `_` prototype slots.
        if (tryConsumeParenFreeWordListForLeadingScalars(parser, args, prototype, hasParentheses)) {
            return;
        }

        // If prototype starts with ';' and we're at a terminator or single comma, all arguments are optional
        if (prototype.startsWith(";") && (isArgumentTerminator(parser) || isComma(TokenUtils.peek(parser)))) {
            return;
        }

        for (int i = 0; i < prototype.length(); i++) {
            char prototypeChar = prototype.charAt(i);

            switch (prototypeChar) {
                case ' ', '\t', '\n' -> {
                } // Ignore whitespace
                case ';' -> isOptional = true;
                case '_' -> {
                    handleUnderscoreArgument(parser, args, isOptional, needComma);
                    needComma = true;
                }
                case '*' -> {
                    // Skip if we got extra arguments from flattening my/our/state
                    if (skipCount > 0) {
                        skipCount--;
                    } else {
                        int added = handleTypeGlobArgument(
                                parser, args, isOptional, needComma, hasParentheses,
                                singleArgumentPrototype);
                        // If more than 1 arg was added (flattened my/our/state), skip subsequent * chars
                        if (added > 1) {
                            skipCount = added - 1;
                        }
                        needComma = true;
                    }
                }
                case '$' -> {
                    boolean blockCanEndCall = codeReferenceBlockJustParsed && !hasParentheses;
                    if (blockCanEndCall && isComma(TokenUtils.peek(parser))) {
                        args.setAnnotation("callEndedAfterCodeBlock", true);
                        return;
                    }
                    handleScalarArgument(parser, args, isOptional, needComma);
                    needComma = true;
                    codeReferenceBlockJustParsed = false;
                }
                case '@', '%' -> {
                    if (codeReferenceBlockJustParsed) {
                        // A trailing list slot after a block callback only
                        // stops before an outer fat-comma chain. Ordinary
                        // whitespace or comma-separated list arguments still
                        // belong to the prototype's slurpy slot.
                        if (!TokenUtils.peek(parser).text.equals("=>")) {
                            handleListOrHashArgument(parser, args, needComma);
                        }
                    } else {
                        handleListOrHashArgument(parser, args, needComma);
                    }
                    // Slurpy @ and % consume all remaining arguments; any
                    // trailing characters after @ or % in the prototype are ignored.
                    return;
                }
                case '&' -> {
                    int blockStart = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
                    int oldSize = args.elements.size();
                    needComma = handleCodeReferenceArgument(parser, args, isOptional, needComma);
                    codeReferenceBlockJustParsed = oldSize < args.elements.size()
                            && blockStart < parser.tokens.size()
                            && parser.tokens.get(blockStart).text.equals("{");
                }
                case '+' -> {
                    handlePlusArgument(parser, args, isOptional, needComma);
                    needComma = true;
                }
                case '\\' -> {
                    i = handleBackslashArgument(parser, args, prototype, i + 1, isOptional, needComma, hasParentheses);
                    needComma = true;
                }
                case ',' -> {
                    // Comma in prototype makes following arguments optional
                    isOptional = true;
                }
                default -> parser.throwError("syntax error, unexpected prototype character '" + prototypeChar + "'");
            }
        }
    }

    /**
     * Perl builtins accept {@code symlink qw(a b)} without commas: a single qw list fills successive
     * leading scalar prototype slots (see {@code perl -MO=Deparse -e 'symlink qw(/x /y)'}).
     */
    private static boolean tryConsumeParenFreeWordListForLeadingScalars(
            Parser parser, ListNode args, String prototype, boolean hasParentheses) {
        if (hasParentheses || prototype == null || prototype.isEmpty()) {
            return false;
        }
        int slots = countLeadingConsecutiveDollarPrototypeSlots(prototype);
        if (slots < 2) {
            return false;
        }
        if (!nextTokenStartsQwWordList(parser)) {
            return false;
        }
        int saved = parser.tokenIndex;
        List<OperatorNode> savedHeredocs = ParseHeredoc.saveHeredocState(parser);
        Node expr = parser.parseExpression(parser.getPrecedence(","));
        if (expr instanceof ListNode ln
                && ln.elements.size() == slots
                && isPlainStringWordList(ln)) {
            for (Node word : ln.elements) {
                Node scalarArg = ParserNodeUtils.toScalarContext(word);
                copyArgumentStartIndex(word, scalarArg);
                scalarArg.setAnnotation("context", "SCALAR");
                args.elements.add(scalarArg);
            }
            return true;
        }
        parser.tokenIndex = saved;
        parser.getHeredocNodes().clear();
        parser.getHeredocNodes().addAll(savedHeredocs);
        return false;
    }

    /**
     * Counts leading {@code $} slots only (skipping whitespace). Used for the parenthesis-free
     * {@code qw(...)} merge optimization: prototypes like {@code $_} (template + implicit {@code $_})
     * must not run that lookahead — it would invoke {@code parseExpression} at a terminator and yield a
     * bogus syntax error instead of {@code Not enough arguments for unpack}.
     */
    private static int countLeadingConsecutiveDollarPrototypeSlots(String prototype) {
        int count = 0;
        for (int i = 0; i < prototype.length(); i++) {
            char c = prototype.charAt(i);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                continue;
            }
            if (c == '$') {
                count++;
                continue;
            }
            break;
        }
        return count;
    }

    private static boolean nextTokenStartsQwWordList(Parser parser) {
        int i = skipHorizontalWhitespaceTokens(parser.tokens, parser.tokenIndex);
        return i < parser.tokens.size()
                && parser.tokens.get(i).type == LexerTokenType.IDENTIFIER
                && parser.tokens.get(i).text.equals("qw");
    }

    /** True if every element is a {@link StringNode} (parenthesis-free qw word list). */
    private static boolean isPlainStringWordList(ListNode ln) {
        for (Node n : ln.elements) {
            if (!(n instanceof StringNode)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Parses an argument with optional comma handling.
     *
     * @param parser       The parser instance
     * @param isOptional   Whether the argument is optional
     * @param needComma    Whether a comma is required before the argument
     * @param expectedType Description of the expected argument type for error messages
     * @return The parsed argument node, or null if parsing failed and the argument was optional
     */
    private static Node parseArgumentWithComma(Parser parser, boolean isOptional, boolean needComma, String expectedType) {
        // Check if we're at the end of arguments before checking for comma
        if (isArgumentTerminator(parser)) {
            if (!isOptional) {
                throwNotEnoughArgumentsError(parser);
            }
            return null;
        }

        if (needComma && !consumeCommaIfPresent(parser, isOptional)) {
            return null;
        }
        return parseRequiredArgument(parser, isOptional);
    }

    private static void handleScalarArgument(Parser parser, ListNode args, boolean isOptional, boolean needComma) {
        Node arg = parseArgumentWithComma(parser, isOptional, needComma, "scalar argument");
        if (arg != null) {
            appendScalarArgument(parser, args, arg);
        }
    }

    private static void appendScalarArgument(Parser parser, ListNode args, Node arg) {
        String operatorName = parser.ctx.symbolTable.getCurrentSubroutine();
        if ("open".equals(operatorName) && args.elements.size() == 1) {
            arg = qualifyTwoArgOpenDupMode(parser, arg);
        }
        if (args.elements.isEmpty() && arg instanceof IdentifierNode idNode && isFilehandleOperator(operatorName)) {
            Node filehandleNode = FileHandle.parseBarewordHandle(parser, idNode.name);
            if (filehandleNode != null) {
                filehandleNode.setAnnotation("context", "SCALAR");
                args.elements.add(filehandleNode);
                return;
            }
            GlobalVariable.vivifyGlobalIO(FileHandle.normalizeBarewordHandle(parser, idNode.name));
        }
        Node scalarArg = ParserNodeUtils.toScalarContext(arg);
        copyArgumentStartIndex(arg, scalarArg);
        scalarArg.setAnnotation("context", "SCALAR");
        args.elements.add(scalarArg);
    }

    /**
     * Check if an operator accepts a filehandle as its first scalar argument.
     * These operators allow bareword filehandles even under 'use strict'.
     */
    private static boolean isFilehandleOperator(String operatorName) {
        if (operatorName == null) return false;
        return operatorName.equals("truncate") ||
                operatorName.equals("seek") ||
                operatorName.equals("tell") ||
                operatorName.equals("eof") ||
                operatorName.equals("binmode") ||
                operatorName.equals("fileno") ||
                operatorName.equals("getc") ||
                operatorName.equals("read") ||
                operatorName.equals("sysread") ||
                operatorName.equals("syswrite") ||
                operatorName.equals("sysseek");
    }

    private static void handleUnderscoreArgument(Parser parser, ListNode args, boolean isOptional, boolean needComma) {
        Node arg = parseArgumentWithComma(parser, true, needComma, "scalar argument");
        if (arg == null) {
            // `_` aliases $_ when it is the only available argument.  In a
            // prototype such as `$;_`, an omitted trailing `_` after the
            // required scalar leaves @_ unchanged instead of adding $_.
            if (args.elements.isEmpty() || !isOptional) {
                Node underscoreArg = scalarUnderscore(parser);
                underscoreArg.setAnnotation("context", "SCALAR");
                args.elements.add(underscoreArg);
            }
            return;
        }
        Node scalarArg = ParserNodeUtils.toScalarContext(arg);
        copyArgumentStartIndex(arg, scalarArg);
        scalarArg.setAnnotation("context", "SCALAR");
        args.elements.add(scalarArg);
    }

    /**
     * Handles a typeglob/filehandle argument for the '*' prototype character.
     * Returns the number of arguments added (usually 1, but can be more if 
     * my/our/state with multiple variables is flattened).
     */
    private static int handleTypeGlobArgument(Parser parser, ListNode args, boolean isOptional,
            boolean needComma, boolean hasParentheses, boolean singleArgumentPrototype) {
        if (needComma && !consumeCommaIfPresent(parser, isOptional)) {
            return 0;
        }

        // Check if we're at the end of arguments
        if (isArgumentTerminator(parser)) {
            if (!isOptional) {
                throwNotEnoughArgumentsError(parser);
            }
            return 0;
        }

        // A parenthesis-free single-argument * prototype is a named unary
        // operator. Leave lower-precedence logical operators outside the call,
        // as in `closedir PATH || carp(...)`. Multi-argument prototypes retain
        // comma-level precedence so expressions can supply a filehandle slot.
        int argumentPrecedence = !hasParentheses && singleArgumentPrototype
                ? parser.getPrecedence("isa") + 1
                : parser.getPrecedence(",");
        Node expr = parser.parseExpression(argumentPrecedence);
        if (expr == null) {
            if (!isOptional) {
                throwNotEnoughArgumentsError(parser);
            }
            return 0;
        }

        // Handle my/our/state with multiple variables: pipe(my ($r, $w))
        // These should flatten to multiple arguments while preserving the declaration
        if (expr instanceof OperatorNode opNode && 
            (opNode.operator.equals("my") || opNode.operator.equals("our") || opNode.operator.equals("state")) &&
            opNode.operand instanceof ListNode listNode && listNode.elements.size() > 1) {
            // Flatten all elements into args, wrapping each in the same declaration type
            String declOp = opNode.operator;
            for (Node element : listNode.elements) {
                // Wrap each element in the same declaration type (my/our/state)
                Node declNode = new OperatorNode(declOp, element, element.getIndex());
                Node scalarArg = ParserNodeUtils.toScalarContext(declNode);
                scalarArg.setAnnotation("context", "SCALAR");
                args.elements.add(scalarArg);
            }
            return listNode.elements.size();
        }

        // Handle different types
        if (expr instanceof OperatorNode opNode && opNode.operator.equals("*")) {
            // Typeglob - create a typeglob reference
            Node typeglobRef = new OperatorNode("\\", expr, expr.getIndex());
            typeglobRef.setAnnotation("context", "SCALAR");
            args.elements.add(typeglobRef);
        } else if (expr instanceof IdentifierNode idNode) {
            if (!isBuiltinOperator(parser)) {
                // User-defined `(*)` prototypes receive barewords as plain scalar
                // strings. Builtins such as open/close keep the legacy bareword
                // filehandle behavior handled below.
                Node stringArg = new StringNode(idNode.name, idNode.getIndex());
                stringArg.setAnnotation("context", "SCALAR");
                args.elements.add(stringArg);
                return 1;
            }

            // Builtin bareword filehandle - create a typeglob reference

            // autovivify the bareword handle
            GlobalVariable.vivifyGlobalIO(FileHandle.normalizeBarewordHandle(parser, idNode.name));

            Node typeglobRef = FileHandle.parseBarewordHandle(parser, idNode.name);
            args.elements.add(typeglobRef == null ? expr : typeglobRef);
        } else if (expr instanceof StringNode strNode
                && isBuiltinOperator(parser)
                && isValidFilehandleName(strNode.value)) {
            // Constant-string filehandle name in a Perl built-in that takes
            // a `*` (glob/filehandle) argument: open("FH", $path),
            // close "FH", binmode "FH", fileno "FH", eof "FH", and friends.
            // Real Perl looks the string up as a typeglob name (the legacy
            // "indirect filehandle" idiom). PerlOnJava used to pass the
            // literal through as a plain scalar, which produced
            // "Modification of a read-only value attempted" in open's case
            // and silent no-ops elsewhere.
            //
            // This is gated to **built-in** operators because the `*`
            // prototype is generic: for user-defined `sub foo (*) { }`,
            // real Perl passes a literal string through as a SCALAR
            // (only barewords and globs get typeglob conversion). See
            // comp/proto.t's `star "FOO"` / `star2 "FOO", "BAR"` cases.
            String name = strNode.value;
            GlobalVariable.getGlobalIO(FileHandle.normalizeBarewordHandle(parser, name));
            Node typeglobRef = FileHandle.parseBarewordHandle(parser, name);
            args.elements.add(typeglobRef == null ? expr : typeglobRef);
        } else {
            // Bare scalars
            Node scalarArg = ParserNodeUtils.toScalarContext(expr);
            scalarArg.setAnnotation("context", "SCALAR");
            args.elements.add(scalarArg);
        }
        return 1;
    }

    /**
     * True if the operator currently being parsed is a Perl built-in
     * (registered in {@link ParserTables#CORE_PROTOTYPES}). Used to
     * decide whether a literal-string argument in a `*` (glob) slot
     * should be looked up as a typeglob (built-in semantics) or passed
     * through as a plain scalar (user-defined sub semantics).
     */
    private static boolean isBuiltinOperator(Parser parser) {
        String name = parser.ctx.symbolTable.getCurrentSubroutine();
        return name != null && ParserTables.CORE_PROTOTYPES.containsKey(name);
    }

    /**
     * True if the given string is a syntactically valid Perl filehandle/glob name:
     * one or more identifier components (`[A-Za-z_][A-Za-z0-9_]*`) separated by
     * `::`. Used to recognise e.g. `open("FH", ...)` or `open("Pkg::FH", ...)`
     * and route the literal string to the same path as a bareword.
     */
    private static boolean isValidFilehandleName(String s) {
        if (s == null || s.isEmpty()) return false;
        int n = s.length();
        int i = 0;
        while (i < n) {
            char c = s.charAt(i);
            if (!(Character.isLetter(c) || c == '_')) return false;
            i++;
            while (i < n) {
                char d = s.charAt(i);
                if (Character.isLetterOrDigit(d) || d == '_') {
                    i++;
                } else {
                    break;
                }
            }
            if (i >= n) return true;
            // Expect "::" between identifier components
            if (i + 1 < n && s.charAt(i) == ':' && s.charAt(i + 1) == ':') {
                i += 2;
            } else {
                return false;
            }
        }
        return false;
    }

    private static void handleListOrHashArgument(Parser parser, ListNode args, boolean needComma) {
        if (needComma && !isComma(TokenUtils.peek(parser))) {
            return;
        }
        if (needComma) {
            consumeCommas(parser);
        }

        String operatorName = parser.ctx.symbolTable.getCurrentSubroutine();
        if ("open".equals(operatorName) && args.elements.size() >= 2 && isOpenDupMode(args.elements.get(1))) {
            int saveIndex = parser.tokenIndex;
            Node filehandle = FileHandle.parseFileHandle(parser);
            if (filehandle != null) {
                filehandle.setAnnotation("context", "SCALAR");
                args.elements.add(filehandle);

                // Parse any remaining arguments after the filehandle
                if (isComma(TokenUtils.peek(parser))) {
                    consumeCommas(parser);
                    ListNode remaining = ListParser.parseZeroOrMoreList(parser, 0, false, true, false, false);
                    args.elements.addAll(remaining.elements);
                }
                return;
            }

            // FileHandle.parseFileHandle() can consume tokens and then decide it's not a filehandle
            // (print-specific disambiguation). For open dup-modes, the third argument is allowed
            // to be a scalar filehandle variable, so we must backtrack if no filehandle was produced.
            parser.tokenIndex = saveIndex;
        }

        ListNode argList = ListParser.parseZeroOrMoreList(parser, 0, false, false, false, false);
        if ("all_keys".equals(operatorName) || (operatorName != null && operatorName.endsWith("::all_keys"))) {
            // Hash::Util::all_keys has two output arrays after its hash
            // argument. Preserve those lvalues as references for its XS-like
            // Java implementation instead of flattening their current values.
            for (Node node : argList.elements) {
                if (node instanceof OperatorNode sigil && sigil.operator.equals("@")) {
                    Node reference = new OperatorNode("\\", node, node.getIndex());
                    reference.setAnnotation("context", "SCALAR");
                    args.elements.add(reference);
                } else {
                    args.elements.add(node);
                }
            }
            return;
        }
        // @ and % consume remaining arguments in LIST context
//        for (Node element : argList.elements) {
//            element.setAnnotation("context", "LIST");
//        }
        args.elements.addAll(argList.elements);
    }

    private static boolean handleCodeReferenceArgument(Parser parser, ListNode args, boolean isOptional, boolean needComma) {
        if (needComma && !consumeCommaIfPresent(parser, isOptional)) {
            return true;
        }

        if (TokenUtils.peek(parser).text.equals("{")) {
            int callbackHintHashId = HintHashRegistry.snapshotCurrentHintHash();
            CompilerFlagNode callbackDefinitionFlags =
                    StatementParser.callbackDefinitionFlags(parser, callbackHintHashId);
            int callbackStartTokenIndex = parser.tokenIndex;
            TokenUtils.consume(parser);
            
            // Save and set subroutine body context so that shift/pop default to @_ instead of @ARGV
            boolean previousInSubroutineBody = parser.ctx.symbolTable.isInSubroutineBody();
            parser.ctx.symbolTable.setInSubroutineBody(true);
            
            try {
                Node callbackBody = ParseBlock.parseBlock(parser);
                if (callbackDefinitionFlags != null && callbackBody instanceof BlockNode blockBody) {
                    blockBody.elements.add(0, callbackDefinitionFlags);
                }
                TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
                Node block = new SubroutineNode(null, null, null,
                        callbackBody, false, callbackStartTokenIndex, parser.tokenIndex);
                // Code references/blocks are evaluated in SCALAR context
                block.setAnnotation("context", "SCALAR");
                args.elements.add(block);
                return false;
            } finally {
                // Restore previous subroutine body context
                parser.ctx.symbolTable.setInSubroutineBody(previousInSubroutineBody);
            }
        }

        // An ampersand prototype receives a code reference, not an invocation.
        // Without the reference mode, parseCoderefVariable treats `&name` as
        // a caller-sharing subroutine call and an undeclared name dies before
        // the callee can receive the reference (e.g. `lock &foo`).
        boolean oldParsingTakeReference = parser.parsingTakeReference;
        parser.parsingTakeReference = true;
        Node codeRef;
        try {
            codeRef = parseRequiredArgument(parser, isOptional);
        } finally {
            parser.parsingTakeReference = oldParsingTakeReference;
        }
        if (codeRef != null) {
            // Check if a bare array, hash, or scalar sigil was passed (e.g., @array, %hash, $scalar)
            // These should be rejected for (&) prototype
            if (codeRef instanceof OperatorNode opNode) {
                if (opNode.operator.equals("@") || opNode.operator.equals("%") || opNode.operator.equals("$")) {
                    // Reject bare arrays, hashes, and scalars
                    String subName = parser.ctx.symbolTable.getCurrentSubroutine();
                    if (subName != null && !subName.isEmpty()) {
                        parser.throwError("Type of arg 1 to " + subName + " must be block or sub {} (not " +
                                (opNode.operator.equals("@") ? "array" :
                                        opNode.operator.equals("%") ? "hash" : "scalar variable") + ")");
                    } else {
                        parser.throwError("Type of arg 1 must be block or sub {} (not " +
                                (opNode.operator.equals("@") ? "array" :
                                        opNode.operator.equals("%") ? "hash" : "scalar variable") + ")");
                    }
                }

                // Unwrap reference to code reference: \(&code) should be treated as &code
                // This matches Perl's behavior where prototype (&) unwraps REF to CODE
                if (opNode.operator.equals("\\")) {
                    // Check for direct OperatorNode operand (e.g., \@array, \%hash, \$scalar)
                    if (opNode.operand instanceof OperatorNode innerOp) {
                        if (innerOp.operator.equals("&")) {
                            // This is actually a direct \&code, not wrapped in parens - leave as is
                        } else if (innerOp.operator.equals("@") || innerOp.operator.equals("%") || innerOp.operator.equals("$")) {
                            // Reject non-code references like \@array, \%hash, \$scalar
                            String subName = parser.ctx.symbolTable.getCurrentSubroutine();
                            if (subName != null && !subName.isEmpty()) {
                                parser.throwError("Type of arg 1 to " + subName + " must be block or sub {} (not single ref constructor)");
                            } else {
                                parser.throwError("Type of arg 1 must be block or sub {} (not single ref constructor)");
                            }
                        }
                    }
                    // Check if it's a ListNode containing operators (e.g., \(&code))
                    else if (opNode.operand instanceof ListNode listNode && !listNode.elements.isEmpty()) {
                        Node firstElement = listNode.elements.get(0);
                        if (firstElement instanceof OperatorNode innerOp && innerOp.operator.equals("&")) {
                            // Unwrap: use the inner &code node instead of \&code
                            codeRef = innerOp;
                        } else if (firstElement instanceof OperatorNode innerOp &&
                                (innerOp.operator.equals("@") || innerOp.operator.equals("%") || innerOp.operator.equals("$"))) {
                            // Reject non-code references
                            String subName = parser.ctx.symbolTable.getCurrentSubroutine();
                            if (subName != null && !subName.isEmpty()) {
                                parser.throwError("Type of arg 1 to " + subName + " must be block or sub {} (not single ref constructor)");
                            } else {
                                parser.throwError("Type of arg 1 must be block or sub {} (not single ref constructor)");
                            }
                        }
                    }
                }
            }

            // Code references are evaluated in SCALAR context
            codeRef.setAnnotation("context", "SCALAR");
            args.elements.add(codeRef);
            return true;
        }
        return true;
    }

    private static void handlePlusArgument(Parser parser, ListNode args, boolean isOptional, boolean needComma) {
        Node arg = parseArgumentWithComma(parser, isOptional, needComma, "array or hash reference");
        if (arg == null) {
            return;
        }

        if (arg instanceof OperatorNode opNode && (opNode.operator.equals("@") || opNode.operator.equals("%"))) {
            Node refArg = new OperatorNode("\\", arg, arg.getIndex());
            refArg.setAnnotation("context", "SCALAR");
            args.elements.add(refArg);
        } else {
            Node scalarArg = ParserNodeUtils.toScalarContext(arg);
            copyArgumentStartIndex(arg, scalarArg);
            scalarArg.setAnnotation("context", "SCALAR");
            args.elements.add(scalarArg);
        }
    }

    /**
     * Unwraps my(@array) and my(%hash) declarations for backslash prototypes.
     *
     * <p>When Perl parses {@code tie(my(@bar), "Class")}, the {@code my(@bar)} produces
     * an AST like {@code OperatorNode("my", ListNode(OperatorNode("@")))}.
     * For the backslash prototype {@code \[$@%*]}, we need the same result as
     * {@code tie(my @bar, "Class")} which produces {@code OperatorNode("my", OperatorNode("@"))}.
     * This method unwraps the extra ListNode so the {@code \} operator correctly creates
     * an ARRAYREFERENCE or HASHREFERENCE.</p>
     *
     * @param arg The argument node to potentially unwrap
     * @return The unwrapped node if applicable, or the original node
     */
    private static Node unwrapMyListDeclaration(Node arg) {
        // Check if arg is my/our/local with a ListNode operand containing a single array/hash
        if (!(arg instanceof OperatorNode myOp)) return arg;
        if (!myOp.operator.equals("my") && !myOp.operator.equals("our") && !myOp.operator.equals("local")) return arg;
        if (!(myOp.operand instanceof ListNode listNode)) return arg;
        if (listNode.elements.size() != 1) return arg;

        Node element = listNode.elements.get(0);
        if (element instanceof OperatorNode varOp &&
                (varOp.operator.equals("@") || varOp.operator.equals("%") || varOp.operator.equals("*"))) {
            // Unwrap: my(ListNode(@bar)) → my(@bar)
            myOp.operand = element;
        }
        return arg;
    }

    /**
     * Unwraps unary plus from expressions like +(%hash) or +(@array) for backslash prototypes.
     * In Perl, +() is used for disambiguation but should be transparent for \% and \@ prototypes.
     *
     * @param arg     The argument node to potentially unwrap
     * @param refType The reference type from the prototype ('%', '@', etc.)
     * @return The unwrapped node if applicable, or the original node
     */
    private static Node unwrapUnaryPlus(Node arg, char refType) {
        // Only unwrap for \% and \@ prototypes
        if (refType != '%' && refType != '@') {
            return arg;
        }

        // Check if arg is unary plus: OperatorNode with operator "+"
        if (!(arg instanceof OperatorNode plusOp) || !plusOp.operator.equals("+")) {
            return arg;
        }

        // Get the operand of the unary plus
        Node operand = plusOp.operand;

        // If the operand is a ListNode with a single element, extract it
        if (operand instanceof ListNode listNode && listNode.elements.size() == 1) {
            operand = listNode.elements.get(0);
        }

        // Check if the operand is the expected type (hash or array variable)
        if (operand instanceof OperatorNode varOp) {
            String expectedSigil = (refType == '%') ? "%" : "@";
            if (varOp.operator.equals(expectedSigil)) {
                return operand;
            }
        }

        // Also check if operand is directly a ListNode containing a hash/array expression
        // This handles cases like +(%hash) where the parentheses create a list context
        if (operand instanceof ListNode listNode) {
            // In Perl +(%hash) should pass the hash itself, not a list
            // Look for a single hash or array variable inside the list
            if (listNode.elements.size() == 1) {
                Node element = listNode.elements.get(0);
                if (element instanceof OperatorNode varOp) {
                    String expectedSigil = (refType == '%') ? "%" : "@";
                    if (varOp.operator.equals(expectedSigil)) {
                        return element;
                    }
                }
            }
        }

        // Return original if no match
        return arg;
    }

    private static int handleBackslashArgument(Parser parser, ListNode args, String prototype, int prototypeIndex,
                                               boolean isOptional, boolean needComma, boolean hasParentheses) {
        if (prototypeIndex >= prototype.length()) {
            parser.throwError("syntax error, incomplete backslash reference in prototype");
        }

        boolean isGroup = prototype.charAt(prototypeIndex) == '[';
        char refType = isGroup ? ' ' : prototype.charAt(prototypeIndex);
        String expectedType = isGroup ? "reference" : "reference to " + refType;

        // Set flag for \& to prevent &sub from being called
        boolean oldParsingTakeReference = parser.parsingTakeReference;
        if (refType == '&' || isGroup) {
            parser.parsingTakeReference = true;
        }

        // Parse the backslash-prototype argument.
        // With parentheses: always parse at comma precedence (level 5).
        // Without parentheses:
        //   - Single-arg prototypes (e.g. \[$@%*], \$): parse at named-unary precedence
        //     so operators like && and == are NOT consumed. Example:
        //     tied *STDOUT && $cond  →  (tied *STDOUT) && $cond
        //   - Multi-arg prototypes (e.g. \$$, \$;$): parse at comma precedence
        //     so assignment and other operators ARE consumed. Example:
        //     sreftest my $a = 'val', $i++  →  sreftest(\(my $a = 'val'), $i++)
        Node referenceArg;
        boolean useNamedUnary = !hasParentheses
                && countPrototypeArgs(prototype) <= 1
                && !hasSlurpyPrototypeSlot(prototype);
        if (useNamedUnary) {
            referenceArg = parseBackslashArgWithComma(parser, isOptional, needComma, expectedType);
        } else {
            referenceArg = parseArgumentWithComma(parser, isOptional, needComma, expectedType);
        }

        // Restore flag
        parser.parsingTakeReference = oldParsingTakeReference;
        if (referenceArg != null) {
            // Handle +(%hash) and +(@array) constructs for \% and \@ prototypes
            // The unary + is used for disambiguation but should be transparent for prototypes
            referenceArg = unwrapUnaryPlus(referenceArg, refType);

            // A bare identifier has no scalar slot to reference.  In
            // particular, read($buffer, FILE, 1) must reject FILE as a
            // constant item rather than treating it as a mutable \$ buffer.
            if (refType == '$' && referenceArg instanceof IdentifierNode) {
                String operatorName = parser.ctx.symbolTable.getCurrentSubroutine();
                if (operatorName == null || operatorName.isEmpty()) {
                    operatorName = "operator";
                }
                parser.throwError("Can't modify constant item in " + operatorName);
            }

            // Handle my(@array) and my(%hash) for backslash prototypes.
            // When my(@bar) is parsed, it creates OperatorNode("my", ListNode(OperatorNode("@")))
            // but \my(@bar) should produce an ARRAYREFERENCE, same as \my @bar.
            // Unwrap the ListNode so we get OperatorNode("my", OperatorNode("@")).
            referenceArg = unwrapMyListDeclaration(referenceArg);

            validateBackslashPrototypeArgument(parser, args, refType, referenceArg);

            if (isGroup) {
                int groupStart = prototypeIndex + 1;
                int groupEnd = prototype.indexOf(']', groupStart);
                Character actualSigil = sigilForBackslashPrototypeArg(referenceArg);
                if (groupEnd >= 0 && actualSigil != null
                        && prototype.substring(groupStart, groupEnd).indexOf(actualSigil) < 0) {
                    String subName = parser.ctx.symbolTable.getCurrentSubroutine();
                    String subNamePart = (subName == null || subName.isEmpty()) ? "" : " to " + subName;
                    String missingRequired = groupEnd + 1 < prototype.length()
                            && prototype.substring(groupEnd + 1).indexOf('$') >= 0
                            && isArgumentTerminator(parser)
                            ? "\nNot enough arguments" : "";
                    parser.throwError("Type of arg " + (args.elements.size() + 1) + subNamePart
                            + " must be one of [" + prototype.substring(groupStart, groupEnd) + "] "
                            + "(not " + describeBackslashPrototypeArg(referenceArg) + ")" + missingRequired);
                }
            }

            // For \& prototype, check for invalid forms like &foo(), foo(), or bareword foo
            if (refType == '&') {
                String subName = parser.ctx.symbolTable.getCurrentSubroutine();
                String subNamePart = (subName == null || subName.isEmpty()) ? "" : " to " + subName;

                // Check for function calls: &foo() or foo()
                if (referenceArg instanceof BinaryOperatorNode binOp && binOp.operator.equals("(")) {
                    parser.throwError("Type of arg " + (args.elements.size() + 1) + subNamePart +
                            " must be subroutine (not subroutine entry)");
                }

                // Check for bareword (identifier without &)
                if (referenceArg instanceof IdentifierNode) {
                    parser.throwError("Type of arg " + (args.elements.size() + 1) + subNamePart +
                            " must be subroutine (not subroutine entry)");
                }
            }

            // Check if user passed an explicit reference when prototype expects auto-reference
            if (refType == '$' && referenceArg instanceof OperatorNode opNode &&
                    opNode.operator.equals("\\")) {
                // Get the subroutine name from the parser context
                String subName = parser.ctx.symbolTable.getCurrentSubroutine();
                String subNamePart = (subName == null || subName.isEmpty()) ? "" : " to " + subName;
                parser.throwError("Type of arg " + (args.elements.size() + 1) +
                        subNamePart +
                        " must be scalar (not single ref constructor)");
            }

            // A \$ prototype auto-references a scalar lvalue; an anonymous
            // subroutine is neither a scalar lvalue nor a legal implicit
            // reference target.  Reject it during parsing, as perl does,
            // instead of passing the CODE value through as an ordinary scalar.
            if (refType == '$' && referenceArg instanceof SubroutineNode) {
                String subName = parser.ctx.symbolTable.getCurrentSubroutine();
                String subNamePart = (subName == null || subName.isEmpty()) ? "" : " to " + subName;
                parser.throwError("Type of arg " + (args.elements.size() + 1)
                        + subNamePart + " must be scalar (not anonymous subroutine)");
            }

            // For groups like \[$@%*], check if SubroutineNode is allowed
            if (isGroup && referenceArg instanceof SubroutineNode) {
                // Extract the allowed types from the group
                int groupStart = prototypeIndex + 1;
                int groupEnd = prototype.indexOf(']', groupStart);
                if (groupEnd != -1) {
                    String allowedTypes = prototype.substring(groupStart, groupEnd);
                    if (!allowedTypes.contains("&")) {
                        // Match Perl's error message format
                        String subName = parser.ctx.symbolTable.getCurrentSubroutine();
                        if (subName != null && !subName.isEmpty()) {
                            parser.throwError("Can't modify anonymous subroutine in " + subName);
                        } else {
                            parser.throwError("Can't modify anonymous subroutine");
                        }
                    }
                }
            }

            // For groups like \[$@%*] (used by tie/untie/tied), reject a
            // bareword IdentifierNode that wasn't auto-converted to a glob.
            // Real Perl: `tie FH, 'main'` parses FH as a function call which
            // returns a constant, then rejects with "Can't modify constant
            // item in tie ... near 'main';". We emit the same error.
            //
            // Valid forms: `tie *FH, 'main'` (glob), `tie $s, 'main'`
            // (scalar lvalue), etc. Only the bare `tie FH, 'main'` is
            // rejected, and only inside a `\[...]` group prototype.
            //
            // To match Perl's error position ("near 'main';" rather than
            // "near , 'main'"), advance the parser past the rest of the
            // statement before throwing. Parser state is irrelevant — we're
            // about to throw a fatal compile error anyway.
            if (isGroup && referenceArg instanceof IdentifierNode idNode) {
                // Build the "near" text manually from the upcoming tokens so
                // the error matches real Perl's format exactly:
                //   "Can't modify constant item in tie at - line 3, near \"'main';\""
                StringBuilder nearSb = new StringBuilder();
                int peekIdx = parser.tokenIndex;
                int nonWs = 0;
                while (peekIdx < parser.tokens.size() && nonWs < 6) {
                    org.perlonjava.frontend.lexer.LexerToken tok = parser.tokens.get(peekIdx++);
                    if (tok.type == org.perlonjava.frontend.lexer.LexerTokenType.EOF
                            || tok.type == org.perlonjava.frontend.lexer.LexerTokenType.NEWLINE) break;
                    if (tok.text.equals("{") || tok.text.equals("}")) break;
                    if (tok.type != org.perlonjava.frontend.lexer.LexerTokenType.WHITESPACE) {
                        nonWs++;
                    }
                    nearSb.append(tok.text);
                }
                String nearText = nearSb.toString().replaceAll("^\\s+", "").replaceAll("^,\\s*", "");
                org.perlonjava.runtime.runtimetypes.ErrorMessageUtil.SourceLocation loc =
                        parser.ctx.errorUtil.getSourceLocationAccurate(parser.tokenIndex);
                String opName = parser.ctx.symbolTable.getCurrentSubroutine();
                if (opName == null || opName.isEmpty()) opName = "tie";
                String fullMessage = "Can't modify constant item in " + opName
                        + " at " + loc.fileName() + " line " + loc.lineNumber()
                        + ", near \"" + nearText + "\"\n";
                throw new org.perlonjava.runtime.runtimetypes.PerlCompilerException(fullMessage);
            }

            Node refNode = new OperatorNode("\\", referenceArg, referenceArg.getIndex());
            // References are evaluated in SCALAR context
            refNode.setAnnotation("context", "SCALAR");
            // Perl's tied/untie prototypes inspect a missing aggregate element
            // without creating it.  tie itself remains an lvalue operation and
            // must retain normal autovivification.
            String prototypeOperator = parser.ctx.symbolTable.getCurrentSubroutine();
            if ("tied".equals(prototypeOperator) || "untie".equals(prototypeOperator)) {
                refNode.setAnnotation("nonVivifyingReference", Boolean.TRUE);
            }
            args.elements.add(refNode);
        }

        if (!isGroup) {
            return prototypeIndex;  // Return the index of the character after '\X', not one beyond it
        }

        // Skip to the end of the group [...]
        while (prototypeIndex < prototype.length() && prototype.charAt(prototypeIndex) != ']') {
            prototypeIndex++;
        }
        return prototypeIndex;  // Return index of ']'; caller's i++ advances past it
    }

    private static void validateBackslashPrototypeArgument(Parser parser, ListNode args, char refType, Node referenceArg) {
        if (refType != '$' && refType != '@' && refType != '%') {
            return;
        }

        if (refType == '%' && isKeyValueSlice(referenceArg)) {
            String subName = parser.ctx.symbolTable.getCurrentSubroutine();
            String subNamePart = (subName == null || subName.isEmpty()) ? "" : " to " + subName;
            parser.throwError("Type of arg " + (args.elements.size() + 1) + subNamePart
                    + " must be hash (not " + keyValueSliceDescription(referenceArg) + ")");
        }

        Character actualSigil = sigilForBackslashPrototypeArg(referenceArg);
        if (refType == '%' && actualSigil == null) {
            String subName = parser.ctx.symbolTable.getCurrentSubroutine();
            String subNamePart = (subName == null || subName.isEmpty()) ? "" : " to " + subName;
            parser.throwError("Type of arg " + (args.elements.size() + 1) + subNamePart
                    + " must be hash (not " + describeBackslashPrototypeArg(referenceArg) + ")");
        }
        if (actualSigil == null || actualSigil == refType) {
            return;
        }

        String expected = switch (refType) {
            case '$' -> "scalar";
            case '@' -> "array";
            case '%' -> "hash";
            default -> "reference";
        };
        String subName = parser.ctx.symbolTable.getCurrentSubroutine();
        String subNamePart = (subName == null || subName.isEmpty()) ? "" : " to " + subName;
        parser.throwError("Type of arg " + (args.elements.size() + 1) + subNamePart
                + " must be " + expected + " (not " + describeBackslashPrototypeArg(referenceArg) + ")");
    }

    private static boolean isKeyValueSlice(Node node) {
        return node instanceof BinaryOperatorNode access
                && (access.operator.equals("{") || access.operator.equals("["))
                && access.left instanceof OperatorNode sigil
                && sigil.operator.equals("%");
    }

    private static String keyValueSliceDescription(Node node) {
        return node instanceof BinaryOperatorNode access && access.operator.equals("[")
                ? "index/value array slice" : "key/value hash slice";
    }

    private static Character sigilForBackslashPrototypeArg(Node node) {
        if (!(node instanceof OperatorNode opNode)) {
            return null;
        }
        if (opNode.operator.equals("$") || opNode.operator.equals("@") || opNode.operator.equals("%")) {
            return opNode.operator.charAt(0);
        }
        if (opNode.operator.equals("&") || opNode.operator.equals("*")) {
            return opNode.operator.charAt(0);
        }
        if (opNode.operator.equals("my") || opNode.operator.equals("our") || opNode.operator.equals("local")) {
            return sigilForBackslashPrototypeArg(opNode.operand);
        }
        return null;
    }

    private static String describeBackslashPrototypeArg(Node node) {
        String prefix = "";
        while (node instanceof OperatorNode opNode
                && (opNode.operator.equals("my") || opNode.operator.equals("our") || opNode.operator.equals("local"))) {
            if (opNode.operator.equals("my")) {
                prefix = "private ";
            } else if (opNode.operator.equals("our")) {
                prefix = "our ";
            } else {
                prefix = "local ";
            }
            node = opNode.operand;
        }

        Character sigil = sigilForBackslashPrototypeArg(node);
        if (sigil != null) {
            String type = switch (sigil) {
                case '$' -> "scalar";
                case '@' -> "array";
                case '%' -> "hash";
                default -> "reference";
            };
            return prefix + type;
        }
        return prefix + "constant item";
    }

    public static boolean consumeCommaIfPresent(Parser parser, boolean isOptional) {
        LexerToken peeked = TokenUtils.peek(parser);
        if (!isComma(peeked)) {
            if (isOptional) {
                return false;
            }
            // Check if we're at the end of arguments before requiring a comma
            if (isArgumentTerminator(parser)) {
                throwNotEnoughArgumentsError(parser);
            }
            parser.throwError("syntax error, expected comma");
        }
        consumeCommas(parser);
        return true;
    }

    private static Node parseRequiredArgument(Parser parser, boolean isOptional) {
        if (isArgumentTerminator(parser)) {
            if (isOptional) {
                return null;
            }
            throwNotEnoughArgumentsError(parser);
        }
        int argumentStartIndex = parser.tokenIndex;
        Node expr = parser.parseExpression(parser.getPrecedence(","));
        if (expr == null) {
            if (!isOptional) {
                throwNotEnoughArgumentsError(parser);
            }
        } else {
            expr.setAnnotation("argumentStartIndex", argumentStartIndex);
        }
        return expr;
    }

    /**
     * Parses a backslash-prototype argument at named-unary precedence.
     *
     * <p>Backslash prototypes like {@code \[$@%*]} expect a single variable term.
     * In Perl, these parse at named-unary precedence (between "isa" and shift operators),
     * so operators like {@code &&}, {@code ||}, {@code ==}, {@code <} are NOT consumed,
     * but arithmetic operators like {@code +}, {@code *}, {@code >>} ARE consumed.</p>
     *
     * @param parser       The parser instance
     * @param isOptional   Whether the argument is optional
     * @param needComma    Whether a comma is required before the argument
     * @param expectedType Description of the expected argument type for error messages
     * @return The parsed argument node, or null if parsing failed and the argument was optional
     */
    private static Node parseBackslashArgWithComma(Parser parser, boolean isOptional, boolean needComma, String expectedType) {
        if (isArgumentTerminator(parser)) {
            if (!isOptional) {
                throwNotEnoughArgumentsError(parser);
            }
            return null;
        }

        if (needComma && !consumeCommaIfPresent(parser, isOptional)) {
            return null;
        }

        if (isArgumentTerminator(parser)) {
            if (isOptional) {
                return null;
            }
            throwNotEnoughArgumentsError(parser);
        }

        // Parse at named-unary precedence (level 15, same as "isa")
        // This ensures that comparison and logical operators are NOT consumed as part of the argument
        Node expr = parser.parseExpression(parser.getPrecedence("isa"));
        if (expr == null) {
            if (!isOptional) {
                throwNotEnoughArgumentsError(parser);
            }
        }
        return expr;
    }

    /**
     * Checks if there are consecutive commas (like ", ,") which should be a syntax error.
     *
     * @param parser The parser instance
     * @return true if there are consecutive commas, false otherwise
     */
    private static boolean isConsecutiveCommas(Parser parser) {
        if (!isComma(TokenUtils.peek(parser))) {
            return false;
        }
        // Look ahead to see if the next token after the comma is also a comma
        int savedIndex = parser.tokenIndex;
        parser.tokenIndex++; // Move past the first comma
        boolean hasConsecutiveComma = isComma(TokenUtils.peek(parser));
        parser.tokenIndex = savedIndex; // Restore position
        return hasConsecutiveComma;
    }
}
