package org.perlonjava.frontend.parser;

import org.perlonjava.app.cli.CompilerOptions;

import org.perlonjava.frontend.astnode.*;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.PerlParserException;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarType;

import java.util.ArrayList;
import java.util.List;

import static org.perlonjava.frontend.parser.ParserTables.CORE_PROTOTYPES;
import static org.perlonjava.frontend.parser.PrototypeArgs.consumeArgsWithPrototype;
import static org.perlonjava.frontend.parser.TokenUtils.consume;
import static org.perlonjava.frontend.parser.TokenUtils.peek;

/**
 * The CoreOperatorResolver class is responsible for parsing core operators in the Perl language.
 * It provides a static method to interpret tokens and convert them into corresponding AST nodes.
 * This class handles a wide range of Perl operators, including unary, binary, and operators with
 * varying numbers of arguments.
 */
public class CoreOperatorResolver {

    /**
     * Parses a core operator from the given token and returns the corresponding AST node.
     *
     * @param parser     The parser instance containing the current parsing context.
     * @param token      The current lexer token representing the operator to be parsed.
     * @param startIndex The starting index of the token in the parser's token list.
     * @return A Node representing the parsed operator and its operands.
     */
    public static Node parseCoreOperator(Parser parser, LexerToken token, int startIndex) {
        return parseCoreOperator(parser, token, startIndex, false);
    }

    /**
     * @param coreQualified when true, the call was written as {@code CORE::name(...)} — always use
     *                      CORE's prototype for arity, never the current package's subroutine of
     *                      the same name (e.g. {@code CORE::close($fh)} with {@code sub close ()}).
     */
    public static Node parseCoreOperator(Parser parser, LexerToken token, int startIndex, boolean coreQualified) {
        int currentIndex = parser.tokenIndex;
        // ParsePrimary has already consumed the operator token. Some parsers use
        // currentIndex as a post-consume cursor, but die/warn need the actual
        // operator token for source locations.
        int sourceIndex = consumedTokenIndex(parser, token, startIndex);
        String operatorName = token.text;

        return switch (operatorName) {
            case "__LINE__" -> {
                handleEmptyParentheses(parser);
                // ParsePrimary enters this resolver after consuming the
                // pseudo-function.  The parser cursor may already have
                // advanced across a continuation token, so anchor the source
                // lookup at the consumed token rather than that cursor.
                int lineSourceIndex = Math.max(0, currentIndex - 1);
                int lineNumber;
                if (parser.baseLineNumber > 0) {
                    // Inside string interpolation sub-parser: count newlines in inner tokens
                    // up to current position and add to base line of the enclosing string
                    int newlineCount = 0;
                    for (int i = 0; i < parser.tokenIndex && i < parser.tokens.size(); i++) {
                        if (parser.tokens.get(i).type == LexerTokenType.NEWLINE) {
                            newlineCount++;
                        }
                    }
                    lineNumber = parser.baseLineNumber + newlineCount;
                } else {
                    lineNumber = parser.ctx.errorUtil
                            .getSourceLocationAccurate(lineSourceIndex).lineNumber();
                }
                NumberNode lineNode = new NumberNode(Integer.toString(lineNumber), parser.tokenIndex);
                lineNode.setAnnotation("sourcePseudoLine", true);
                yield lineNode;
            }
            case "__FILE__" -> {
                handleEmptyParentheses(parser);
                yield new StringNode(parser.ctx.errorUtil
                        .getSourceLocationAccurate(sourceIndex).fileName(), parser.tokenIndex);
            }
            case "__PACKAGE__" -> {
                handleEmptyParentheses(parser);
                yield new StringNode(parser.ctx.symbolTable.getCurrentPackage(), parser.tokenIndex);
            }
            case "__CLASS__" -> {
                handleEmptyParentheses(parser);
                if (!parser.isInMethod && !parser.isInFieldInitializer) {
                    throw PerlCompilerException.withSourceLocation(sourceIndex,
                            "Cannot use __CLASS__ outside of a method or field initializer expression",
                            parser.ctx.errorUtil);
                }
                yield new OperatorNode("__CLASS__", null, parser.tokenIndex);
            }
            case "__SUB__", "time", "times", "wait", "wantarray" -> {
                handleEmptyParentheses(parser);
                yield new OperatorNode(token.text, null, currentIndex);
            }
            case "not" -> OperatorParser.parseNot(parser, token, currentIndex);
            case "abs", "caller", "chdir", "chr", "cos", "exit", "exp", "fc",
                 "glob", "gmtime", "hex", "int", "lc", "lcfirst", "length", "localtime", "log",
                 "oct", "ord", "pop", "pos", "prototype", "quotemeta", "rand", "ref", "reset",
                 "rmdir", "shift", "sin", "sleep", "sqrt", "srand", "study", "uc",
                 "ucfirst" -> OperatorParser.parseOperatorWithOneOptionalArgument(parser, token);
            case "undef" -> OperatorParser.parseUndef(parser, token, currentIndex);
            case "select" -> OperatorParser.parseSelect(parser, token, currentIndex);
            case "stat", "lstat" -> OperatorParser.parseStat(parser, token, currentIndex);
            case "readpipe" -> OperatorParser.parseReadpipe(parser);
            case "bless" -> OperatorParser.parseBless(parser, currentIndex);
            case "split" -> OperatorParser.parseSplit(parser, token, currentIndex);
            case "push", "unshift", "join", "sprintf" ->
                    OperatorParser.parseJoin(parser, token, operatorName, currentIndex, sourceIndex);
            case "sort" -> ParseMapGrepSort.parseSort(parser, token);
            case "map", "grep", "all", "any" -> ParseMapGrepSort.parseMapGrep(parser, token);
            case "pack" -> OperatorParser.parsePack(parser, token, currentIndex);
            case "chomp", "chop" -> OperatorParser.parseChompChop(parser, token, currentIndex);
            case "splice", "mkdir" -> OperatorParser.parseReverse(parser, token, currentIndex);
            case "die", "warn" -> OperatorParser.parseDieWarn(parser, token, sourceIndex);
            case "system", "exec" -> OperatorParser.parseSystem(parser, token, currentIndex);
            case "readline", "eof", "tell" -> OperatorParser.parseReadline(parser, token, currentIndex);
            case "binmode" -> OperatorParser.parseBinmodeOperator(parser, token, currentIndex);
            case "seek" -> OperatorParser.parseSeek(parser, token, currentIndex);
            case "printf", "print", "say" -> OperatorParser.parsePrint(parser, token, currentIndex);
            case "delete", "exists" -> OperatorParser.parseDelete(parser, token, currentIndex);
            case "defined" -> OperatorParser.parseDefined(parser, token, currentIndex);
            case "scalar", "values", "keys", "each" -> OperatorParser.parseKeys(parser, token, currentIndex);
            case "lock" -> parseLock(parser, token, currentIndex, coreQualified);
            case "our", "state", "my" ->
                    OperatorParser.parseVariableDeclaration(parser, token.text, currentIndex, sourceIndex);
            case "local" -> OperatorParser.parseLocal(parser, token, currentIndex);
            case "last", "next", "redo" -> OperatorParser.parseLast(parser, token, currentIndex);
            case "goto" -> OperatorParser.parseGoto(parser, currentIndex);
            case "return" -> OperatorParser.parseReturn(parser, currentIndex);
            case "continue" -> {
                OperatorNode continueNode = new OperatorNode(
                        "next",
                        new ListNode(currentIndex), currentIndex);
                // `continue` in a when block is switch fall-through, whereas
                // an explicit `next` remains ordinary loop control. Preserve
                // the source spelling so parseWhenStatement can distinguish
                // the two after this normalization.
                continueNode.setAnnotation("whenContinue", true);
                boolean evalOutsideGiven = !parser.evalGivenDepthBaselines.isEmpty()
                        && parser.parsingGivenDepth <= parser.evalGivenDepthBaselines.peek();
                if (parser.parsingGivenDepth == 0 || evalOutsideGiven) {
                    continueNode.setAnnotation("switchControlOperator", "continue");
                }
                yield continueNode;
            }
            case "break" -> {
                OperatorNode breakNode = new OperatorNode(
                        "last",
                        new ListNode(currentIndex), currentIndex);
                // `break` exits a synthetic given boundary. Outside a given it
                // follows the existing ordinary-last path, which lets eval
                // report its normal runtime diagnostic.
                boolean evalOutsideGiven = !parser.evalGivenDepthBaselines.isEmpty()
                        && parser.parsingGivenDepth <= parser.evalGivenDepthBaselines.peek();
                if (parser.parsingGivenDepth > 0 && !evalOutsideGiven) {
                    breakNode.setAnnotation("switchBreak", true);
                }
                if (parser.parsingGivenDepth == 0 || evalOutsideGiven) {
                    breakNode.setAnnotation("switchControlOperator",
                            evalOutsideGiven && parser.parsingLoopTopicalizerDepth > 0
                                    ? "break-loop-topicalizer" : "break");
                }
                yield breakNode;
            }
            case "eval", "evalbytes" -> OperatorParser.parseEval(parser, token.text);
            case "do" -> OperatorParser.parseDoOperator(parser);
            case "require" -> OperatorParser.parseRequire(parser);
            case "sub" -> SubroutineParser.parseSubroutineDefinition(parser, false, null);
            case "method" -> parseAnonymousMethodExpression(parser, startIndex, false);
            case "q", "qq", "qx", "qw", "qr", "tr", "y", "s", "m" ->
                    OperatorParser.parseSpecialQuoted(parser, token, startIndex);
            // Perl's dump LABEL first resolves LABEL as a runtime value.  The
            // JVM cannot safely dump its own process, but it must preserve the
            // observable failure for an unresolved computed label.
            case "dump" -> {
                if (!coreQualified) {
                    var location = parser.ctx.errorUtil.getSourceLocationAccurate(sourceIndex);
                    throw new PerlParserException("dump() must be written as CORE::dump() as of Perl 5.30 at "
                            + location.fileName() + " line " + location.lineNumber() + ".\n");
                }
                ListNode labels = ListParser.parseZeroOrMoreList(parser, 0,
                        false, true, false, false);
                Node label = labels.elements.isEmpty()
                        ? new StringNode("", currentIndex)
                        : labels.elements.getFirst();
                ListNode message = new ListNode(currentIndex);
                message.elements.add(new BinaryOperatorNode(".",
                        new StringNode("Can't find label ", currentIndex), label, currentIndex));
                yield OperatorParser.dieWarnNode(parser, "die", message, currentIndex);
            }
            case "dbmopen" -> parseDbmOpen(parser, token, currentIndex, coreQualified);
            case "dbmclose" -> parseDbmClose(parser, token, currentIndex, coreQualified);
            case "format" ->
                // Format statements should be handled by StatementResolver, not as operators
                // Return null to allow StatementResolver to handle it
                    null;
            case "msgctl", "msgget", "msgrcv", "msgsnd", "semctl", "semget", "semop",
                 "shmctl", "shmget", "shmread", "shmwrite",
                 "endhostent", "endnetent", "endprotoent", "endservent", "gethostent",
                 "getnetbyaddr", "getnetbyname", "getnetent",
                 "getprotoent", "getservent", "sethostent",
                 "setnetent", "setprotoent", "setservent", "reverse" ->
                    parseWithPrototype(parser, token, currentIndex, coreQualified);
            default -> parseWithPrototype(parser, token, currentIndex, coreQualified);
        };
    }

    private static int consumedTokenIndex(Parser parser, LexerToken token, int startIndex) {
        int upper = Math.min(parser.tokenIndex - 1, parser.tokens.size() - 1);
        if (upper < 0) {
            return 0;
        }
        int lower = Math.max(0, Math.min(startIndex, upper));
        for (int i = upper; i >= lower; i--) {
            LexerToken candidate = parser.tokens.get(i);
            if (candidate.type == token.type && candidate.text.equals(token.text)) {
                return i;
            }
        }
        return upper;
    }

    private static Node parseWithPrototype(
            Parser parser, LexerToken token, int currentIndex, boolean coreQualified) {
        String operator = token.text;
        String fq = parser.ctx.symbolTable.getCurrentPackage() + "::" + operator;

        String coreProto = CORE_PROTOTYPES.get(operator);
        boolean packageSubOverrides = false;
        String prototype = coreProto;

        // Shadow CORE's compile-time prototype only for builtins that *have* a CORE
        // prototype string (e.g. gethostbyaddr $$). Keywords listed under CORE_PROTOTYPES
        // with a null entry (INIT, chomp, delete, …) are parsed/styled specially; a
        // package subroutine or constant with the same name (use constant INIT => 5; sub
        // INIT { }) must still resolve via SubroutineParser, not as OperatorNode — otherwise
        // we emit bogus core ops ("INIT doesn't have JVM descriptor").
        //
        // When coreProto != null, a defined package CV with an explicit prototype overrides
        // arity checking (Net::hostent gethostbyaddr ($;$) vs CORE $$).
        //
        // Explicit CORE::name(...) must never take the package CV's prototype — real Perl
        // always dispatches to the builtin (Image::BMP's "sub close ()" vs CORE::close $fh).
        if (!coreQualified
                && coreProto != null
                && GlobalVariable.existsGlobalCodeRef(fq)) {
            RuntimeScalar ref = GlobalVariable.getGlobalCodeRef(fq);
            if (ref.type == RuntimeScalarType.CODE && ref.value instanceof RuntimeCode code && code.defined()
                    && code.prototype != null) {
                packageSubOverrides = true;
                prototype = code.prototype;
            }
        }

        boolean coreUsesPrototypeParsing = coreProto != null;
        if (!packageSubOverrides && !coreUsesPrototypeParsing) {
            return null;
        }

        if (CompilerOptions.DEBUG_ENABLED) {
            parser.ctx.logDebug("operator " + operator + " with prototype " + prototype
                    + (packageSubOverrides ? " (package sub)" : " (CORE)"));
        }
        String previousSubName = parser.ctx.symbolTable.getCurrentSubroutine();
        String previousPrototypeOperator = parser.parsingPrototypeOperator;
        parser.ctx.symbolTable.setCurrentSubroutine(operator);
        parser.parsingPrototypeOperator = operator;
        try {
            boolean definedOrTerminates = !packageSubOverrides && isDefinedOrTerminatorOperator(operator);
            ListNode arguments = consumeArgsWithPrototype(parser, prototype, true, definedOrTerminates);
            return new OperatorNode(operator, arguments, currentIndex);
        } finally {
            parser.ctx.symbolTable.setCurrentSubroutine(previousSubName);
            parser.parsingPrototypeOperator = previousPrototypeOperator;
        }
    }

    private static boolean isDefinedOrTerminatorOperator(String operator) {
        return "getc".equals(operator)
                || "readlink".equals(operator)
                || "umask".equals(operator);
    }

    /** lock's prototype accepts several reference kinds, but the core op itself needs one. */
    private static Node parseLock(
            Parser parser, LexerToken token, int currentIndex, boolean coreQualified) {
        LexerToken next = peek(parser);
        if (next.type == LexerTokenType.EOF || next.text.equals(";")
                || next.text.equals("}") || next.text.equals(")")) {
            parser.throwError("Not enough arguments for lock");
        }
        parser.parsedLocal = true;
        return parseWithPrototype(parser, token, currentIndex, coreQualified);
    }

    /**
     * Perl's dbmopen/dbmclose operators are syntactic sugar around a tied
     * hash.  PerlOnJava's SQLite-backed Java module provides the portable
     * persistence backend, so lower the operators to the existing tie
     * machinery rather than duplicating tied-hash dispatch in each backend.
     */
    private static Node parseDbmOpen(
            Parser parser, LexerToken token, int currentIndex, boolean coreQualified) {
        Node parsed = parseWithPrototype(parser, token, currentIndex, coreQualified);
        if (!(parsed instanceof OperatorNode operator) || !(operator.operand instanceof ListNode arguments)) {
            throw new PerlParserException("dbmopen requires a hash and database arguments");
        }
        arguments.elements.add(1, new StringNode("PerlOnJava::DBM", operator.getIndex()));
        // dbmopen implicitly loads AnyDBM_File before tying.  The runtime
        // DBM implementation is selected by PerlOnJava, but preserve the
        // availability check so an empty @INC still reports that no DBM is
        // available, as native Perl does.  ModuleOperators intentionally
        // restores the bundled library path while requiring ordinary modules;
        // dbmopen must check the caller's original @INC first.
        OperatorNode tie = new OperatorNode("tie", arguments, currentIndex);
        OperatorNode require = new OperatorNode(
                "require",
                ListNode.makeList(new StringNode("AnyDBM_File.pm", operator.getIndex())),
                operator.getIndex());
        Node inc = new OperatorNode("@", new IdentifierNode("INC", operator.getIndex()), operator.getIndex());
        Node noDbm = new OperatorNode(
                "die",
                ListNode.makeList(new StringNode("No dbm on this machine", operator.getIndex())),
                operator.getIndex());
        Node loadDbm = new TernaryOperatorNode("?", new OperatorNode("!", inc, operator.getIndex()),
                noDbm, require, operator.getIndex());
        return new BlockNode(List.of(loadDbm, tie), currentIndex);
    }

    /** Lower dbmclose HASH to the existing untie implementation. */
    private static Node parseDbmClose(
            Parser parser, LexerToken token, int currentIndex, boolean coreQualified) {
        Node parsed = parseWithPrototype(parser, token, currentIndex, coreQualified);
        if (!(parsed instanceof OperatorNode operator) || !(operator.operand instanceof ListNode arguments)) {
            throw new PerlParserException("dbmclose requires a hash argument");
        }
        return new OperatorNode("untie", arguments, currentIndex);
    }

    static Node parseAnonymousMethodExpression(Parser parser, int currentIndex, boolean async) {
        String prototype = null;
        List<String> attributes = new ArrayList<>();
        String attrDisplayName = parser.ctx.symbolTable.getCurrentPackage() + "::__ANON__";
        String prevAttrProto = null;
        while (peek(parser).text.equals(":")) {
            String attrProto = SubroutineParser.consumeAttributes(parser, attributes,
                    prototype, attrDisplayName, prevAttrProto);
            if (attrProto != null) {
                prevAttrProto = prototype;
                prototype = attrProto;
            }
        }

        int methodScopeIndex = parser.ctx.symbolTable.enterScope();
        parser.ctx.symbolTable.addVariable("$self", "my", null);

        ListNode signatureAST = null;
        if (peek(parser).text.equals("(")) {
            signatureAST = SignatureParser.parseSignature(parser, null, true);
        }

        try {
            while (peek(parser).text.equals(":")) {
                String attrProto = SubroutineParser.consumeAttributes(parser, attributes,
                        prototype, attrDisplayName, prevAttrProto);
                if (attrProto != null) {
                    prevAttrProto = prototype;
                    prototype = attrProto;
                }
            }

            if (!attributes.isEmpty()) {
                org.perlonjava.runtime.operators.ModuleOperators.require(new RuntimeScalar("attributes.pm"));
            }

            if (!peek(parser).text.equals("{")) {
                throw new RuntimeException("Expected '{' after method declaration");
            }

            consume(parser, LexerTokenType.OPERATOR, "{");
            boolean wasInMethod = parser.isInMethod;
            boolean wasInSubroutineBody = parser.ctx.symbolTable.isInSubroutineBody();
            boolean wasAsync = parser.parsingFutureAsyncAwaitSub;
            String previousForbiddenContext = parser.futureAsyncAwaitForbiddenContext;
            BlockNode block;
            try {
                parser.isInMethod = true;
                parser.ctx.symbolTable.setInSubroutineBody(true);
                parser.parsingFutureAsyncAwaitSub = async;
                parser.futureAsyncAwaitForbiddenContext = null;
                block = ParseBlock.parseBlock(parser);
            } finally {
                parser.isInMethod = wasInMethod;
                parser.ctx.symbolTable.setInSubroutineBody(wasInSubroutineBody);
                parser.parsingFutureAsyncAwaitSub = wasAsync;
                parser.futureAsyncAwaitForbiddenContext = previousForbiddenContext;
            }
            consume(parser, LexerTokenType.OPERATOR, "}");
            injectAnonymousMethodSelf(block, signatureAST, currentIndex);

            SubroutineNode method = new SubroutineNode(
                    null,
                    prototype,
                    attributes.isEmpty() ? null : attributes,
                    block,
                    false,
                    currentIndex
            );
            method.setAnnotation("isMethod", true);
            method.setAnnotation("methodSelfInjected", true);
            if (async) {
                FutureAsyncAwaitParser.markAsync(method, currentIndex);
            }
            if (signatureAST != null && !signatureAST.elements.isEmpty()) {
                method.setAnnotation("signatureAST", signatureAST);
            }
            return method;
        } finally {
            parser.ctx.symbolTable.exitScope(methodScopeIndex);
        }
    }

    private static void injectAnonymousMethodSelf(BlockNode block, ListNode signatureAST, int tokenIndex) {
        ListNode mySelfDecl = new ListNode(tokenIndex);
        OperatorNode mySelf = new OperatorNode("my",
                new OperatorNode("$", new IdentifierNode("self", tokenIndex), tokenIndex),
                tokenIndex);
        mySelfDecl.elements.add(mySelf);

        OperatorNode shiftOp = new OperatorNode("shift",
                new OperatorNode("@", new IdentifierNode("_", tokenIndex), tokenIndex),
                tokenIndex);
        BinaryOperatorNode selfAssign = new BinaryOperatorNode("=", mySelfDecl, shiftOp, tokenIndex);
        block.elements.addFirst(selfAssign);

        if (signatureAST != null && !signatureAST.elements.isEmpty()) {
            int insertPos = 1;
            for (Node sigElement : signatureAST.elements) {
                block.elements.add(insertPos++, sigElement);
            }
        }
    }

    private static void handleEmptyParentheses(Parser parser) {
        LexerToken nextToken = peek(parser);
        // Handle optional empty parentheses
        if (nextToken.text.equals("(")) {
            consume(parser);
            consume(parser, LexerTokenType.OPERATOR, ")");
        }
    }
}
