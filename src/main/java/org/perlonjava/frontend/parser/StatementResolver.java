package org.perlonjava.frontend.parser;

import org.perlonjava.app.cli.CompilerOptions;

import org.perlonjava.backend.jvm.ByteCodeSourceMapper;
import org.perlonjava.backend.jvm.EmitterMethodCreator;
import org.perlonjava.backend.bytecode.VariableCollectorVisitor;
import org.perlonjava.frontend.analysis.ConstantFoldingVisitor;
import org.perlonjava.frontend.astnode.*;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.frontend.semantic.SymbolTable;
import org.perlonjava.runtime.HintHashRegistry;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.runtimetypes.NameNormalizer;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.perlonjava.frontend.parser.OperatorParser.dieWarnNode;
import static org.perlonjava.frontend.parser.ParserNodeUtils.scalarUnderscore;
import static org.perlonjava.frontend.parser.TokenUtils.consume;
import static org.perlonjava.frontend.parser.TokenUtils.peek;

/**
 * The StatementResolver class is responsible for parsing individual statements in the source code.
 * It handles various types of statements such as control structures, declarations, and expressions.
 */
public class StatementResolver {

    // The expression before a statement modifier is the modifier's body.
    private static boolean isStatementModifier(LexerToken token) {
        if (token.type != LexerTokenType.IDENTIFIER) {
            return false;
        }
        return switch (token.text) {
            case "if", "unless", "while", "until", "for", "foreach" -> true;
            default -> false;
        };
    }

    /**
     * A special block may have a prototype, but an ordinary call to a lexical
     * sub named END (or another phaser name) must remain a call.  Distinguish
     * the two forms without consuming tokens: only a parenthesized prototype
     * immediately followed by a block starts a special-block declaration.
     */
    private static boolean hasSpecialBlockPrototype(Parser parser) {
        int index = parser.tokenIndex;
        int depth = 0;
        while (index < parser.tokens.size()) {
            String text = parser.tokens.get(index).text;
            if (text.equals("(")) {
                depth++;
            } else if (text.equals(")") && --depth == 0) {
                int next = index + 1;
                while (next < parser.tokens.size()
                        && parser.tokens.get(next).type == LexerTokenType.WHITESPACE) {
                    next++;
                }
                return next < parser.tokens.size() && parser.tokens.get(next).text.equals("{");
            }
            index++;
        }
        return false;
    }

    /**
     * Builtins often followed by a string argument with no {@code ,} or {@code (} between
     * (e.g. {@code like "...\x{100}" ...}). During {@link #isHashLiteral} pre-scan, the opening
     * {@code "} must start quoted-string mode; otherwise {@code \x{...}} is seen as raw
     * brace tokens, brace depth desynchronizes, and {@code =>} inside a later
     * {@code map { sprintf "%s" => $_ }} is misread as a hash fat comma at depth 1.
     */
    private static final Set<String> CORE_QUALIFIED_CONTROL_STATEMENTS = Set.of(
            "if", "unless", "for", "foreach", "while", "until", "given",
            "when", "default");

    /**
     * Parses a single statement from the parser's token stream.
     *
     * @param parser The parser instance used for parsing.
     * @param label  The label for the statement, if any.
     * @return A Node representing the parsed statement.
     */
    public static Node parseStatement(Parser parser, String label) {
        int currentIndex = parser.tokenIndex;
        LexerToken token = peek(parser);
        SourceByteUtf8.validateLine(parser, parser.tokenIndex);
        validateFunctionParametersHint(parser, currentIndex);
        boolean coreQualifiedControl = false;

        // Perl permits control-flow keywords to be explicitly qualified, e.g.
        // CORE::for (...) { ... }. ParsePrimary handles CORE:: function-style
        // operators, but statement keywords must be normalized before the
        // statement switch because they have dedicated grammar.
        if (token.type == LexerTokenType.IDENTIFIER && token.text.equals("CORE")
                && parser.tokenIndex + 2 < parser.tokens.size()
                && parser.tokens.get(parser.tokenIndex + 1).text.equals("::")) {
            LexerToken coreKeyword = parser.tokens.get(parser.tokenIndex + 2);
            if (coreKeyword.type == LexerTokenType.IDENTIFIER
                    && CORE_QUALIFIED_CONTROL_STATEMENTS.contains(coreKeyword.text)) {
                coreQualifiedControl = true;
                consume(parser, LexerTokenType.IDENTIFIER); // CORE
                consume(parser, LexerTokenType.OPERATOR, "::");
                currentIndex = parser.tokenIndex;
                token = peek(parser);
            }
        }
        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("parseStatement `" + token.text + "`");

        // `else` is only valid as part of the immediately preceding if
        // statement. Parsing it as an indirect method call after another
        // statement can execute source that Perl rejects at compile time.
        if (token.type == LexerTokenType.IDENTIFIER && token.text.equals("else")) {
            parser.throwError(currentIndex, "syntax error");
        }

        // Store the current source location - this will be used for stack trace generation
        ByteCodeSourceMapper.saveSourceLocation(parser.ctx, parser.tokenIndex);

        if (token.type == LexerTokenType.IDENTIFIER) {
            ParserKeywordPlugin plugin = parser.getKeywordPlugin(token.text);
            if (plugin != null) {
                if (plugin instanceof FunctionParametersKeywordPlugin
                        && "fun".equals(token.text)
                        && "(".equals(parser.tokens.get(
                                Whitespace.skipWhitespace(parser, parser.tokenIndex + 1, parser.tokens)).text)) {
                    // An anonymous Function::Parameters declaration can also
                    // be an expression statement, especially when immediately
                    // invoked with `->()`. Parse it through the expression path
                    // so postfix operators remain attached to the CV.
                    return parser.parseExpression(0);
                }
                return plugin.parse(parser, token.text);
            }
        }

        if (token.type == LexerTokenType.IDENTIFIER) {
            Node result = switch (token.text) {
                case "CHECK", "INIT", "UNITCHECK", "BEGIN", "END", "ADJUST", "BUILD", "ADJUSTPARAMS" -> {
                    // Check if next token is '{' - if not, this might be a lexical sub call
                    int specialBlockStart = parser.tokenIndex;
                    parser.tokenIndex++;
                    if (!"ADJUST".equals(token.text) && !"BUILD".equals(token.text)
                            && !"ADJUSTPARAMS".equals(token.text)
                            && (peek(parser).text.equals(";") || peek(parser).text.equals("}"))) {
                        // Perl accepts a phaser name by itself as a forward
                        // subroutine declaration (for example, `END;`).
                        // Leave it to the subroutine parser instead of
                        // treating the name as a strict-subs bareword.
                        parser.tokenIndex = currentIndex;
                        yield SubroutineParser.parseSubroutineDefinition(parser, true, "our");
                    }
                    if (peek(parser).text.equals("{")
                            || ("ADJUST".equals(token.text) && peek(parser).text.equals(":"))
                            || (peek(parser).text.equals("(") && hasSpecialBlockPrototype(parser))) {
                        if ("BUILD".equals(token.text) && !parser.isInClassBlock) {
                            parser.throwCleanError(currentIndex,
                                    "BUILD blocks are only allowed inside class blocks");
                        }
                        if ("ADJUSTPARAMS".equals(token.text) && !parser.isInClassBlock) {
                            parser.throwCleanError(currentIndex,
                                    "ADJUSTPARAMS blocks are only allowed inside class blocks");
                        }
                        parser.tokenIndex = specialBlockStart;
                        yield SpecialBlockParser.parseSpecialBlock(parser);
                    }
                    if ("BUILD".equals(token.text)) {
                        parser.throwCleanError(currentIndex,
                                parser.isInClassBlock
                                        ? "Malformed BUILD declaration: expected a block body"
                                        : "BUILD blocks are only allowed inside class blocks");
                    }
                    if ("ADJUSTPARAMS".equals(token.text)) {
                        parser.throwCleanError(currentIndex,
                                parser.isInClassBlock
                                        ? "Malformed ADJUSTPARAMS declaration: expected a block body"
                                        : "ADJUSTPARAMS blocks are only allowed inside class blocks");
                    }
                    // A diamond after a special block name is parsed as an
                    // attempted declaration, not an ordinary subroutine call.
                    // Preserve Perl's dedicated diagnostic instead of allowing
                    // the diamond parser to report a generic syntax error.
                    if (!"ADJUST".equals(token.text) && !"BUILD".equals(token.text)
                            && peek(parser).text.equals("<")) {
                        parser.throwCleanError(currentIndex,
                                "Illegal declaration of subroutine " + token.text);
                    }
                    // Not a special block, backtrack
                    parser.tokenIndex = currentIndex;
                    yield null;
                }

                case "AUTOLOAD", "DESTROY" -> {
                    parser.tokenIndex++;
                    if (peek(parser).text.equals("{")) {
                        parser.tokenIndex = currentIndex;  // point to the subroutine name
                        yield SubroutineParser.parseSubroutineDefinition(parser, true, "our");
                    }
                    // Otherwise backtrack
                    parser.tokenIndex = currentIndex;
                    yield null;
                }

                case "if", "unless" -> StatementParser.parseIfStatement(parser);

                case "for", "foreach" -> StatementParser.parseForStatement(parser, label);

                case "while", "until" -> StatementParser.parseWhileStatement(parser, label);

                case "given" -> (coreQualifiedControl || parser.ctx.symbolTable.isFeatureCategoryEnabled("switch"))
                        ? StatementParser.parseGivenStatement(parser)
                        : null;

                case "when" -> (coreQualifiedControl
                        || parser.ctx.symbolTable.isFeatureCategoryEnabled("switch"))
                        ? StatementParser.parseWhenStatement(parser)
                        : null;

                case "default" -> (coreQualifiedControl
                        || parser.ctx.symbolTable.isFeatureCategoryEnabled("switch"))
                        ? StatementParser.parseDefaultStatement(parser)
                        : null;

                case "try" -> parser.ctx.symbolTable.isFeatureCategoryEnabled("try")
                        ? StatementParser.parseTryStatement(parser)
                        : null;

                case "defer" -> parser.ctx.symbolTable.isFeatureCategoryEnabled("defer")
                        ? StatementParser.parseDeferStatement(parser)
                        : null;

                case "CANCEL" -> parser.parsingFutureAsyncAwaitSub
                        && FutureAsyncAwaitParser.isCancelEnabled()
                        ? StatementParser.parseCancelStatement(parser)
                        : null;

                case "package" -> StatementParser.parsePackageDeclaration(parser, token);

                case "class" -> parser.ctx.symbolTable.isFeatureCategoryEnabled("class")
                        ? StatementParser.parsePackageDeclaration(parser, token)
                        : null;

                // Object::Pad provides roles alongside its class feature.
                // `role` is not part of core feature 'class', so recognize it
                // independently when parsing a declaration.
                case "role" -> nextNonWhitespaceTokenIs(parser, currentIndex + 1, "{")
                        ? null
                        : StatementParser.parsePackageDeclaration(parser, token);

                case "use", "no" -> StatementParser.parseUseDeclaration(parser, token);

                case "async" -> {
                    if (!FutureAsyncAwaitParser.isEnabled()) {
                        yield null;
                    }
                    if (nextNonWhitespaceTokenIs(parser, currentIndex + 1, "sub")) {
                        int subIndex = Whitespace.skipWhitespace(parser, currentIndex + 1, parser.tokens);
                        int afterSubIndex = Whitespace.skipWhitespace(parser, subIndex + 1, parser.tokens);
                        LexerToken afterSub = afterSubIndex < parser.tokens.size()
                                ? parser.tokens.get(afterSubIndex)
                                : null;

                        // A named async sub is a declaration, but an anonymous async sub at
                        // statement position is still an expression. Leave the latter for
                        // parseExpression so postfix calls such as `async sub { ... }->()`
                        // bind to the returned code reference.
                        if (afterSub != null
                                && (afterSub.type == LexerTokenType.IDENTIFIER
                                || afterSub.text.equals("'")
                                || afterSub.text.equals("::"))) {
                            yield FutureAsyncAwaitParser.parseAsyncSubStatement(parser);
                        }
                        yield null;
                    }
                    if (nextNonWhitespaceTokenIs(parser, currentIndex + 1, "method")
                            && parser.ctx.symbolTable.isFeatureCategoryEnabled("class")) {
                        consume(parser); // consume "async" and reuse the class method parser
                        boolean previousAsync = parser.parsingFutureAsyncAwaitSub;
                        String previousForbiddenContext = parser.futureAsyncAwaitForbiddenContext;
                        parser.parsingFutureAsyncAwaitSub = true;
                        parser.futureAsyncAwaitForbiddenContext = null;
                        try {
                            Node method = parseStatement(parser, label);
                            FutureAsyncAwaitParser.markAsync(method, currentIndex);
                            yield method;
                        } finally {
                            parser.parsingFutureAsyncAwaitSub = previousAsync;
                            parser.futureAsyncAwaitForbiddenContext = previousForbiddenContext;
                        }
                    }
                    yield null;
                }

                case "sub" -> {
                    parser.tokenIndex++;
                    LexerToken nextToken = peek(parser);
                    if (nextToken.type == LexerTokenType.IDENTIFIER ||
                            nextToken.text.equals("'") ||
                            nextToken.text.equals("::")) {
                        yield SubroutineParser.parseSubroutineDefinition(parser, true, "our");
                    }
                    // Otherwise backtrack
                    parser.tokenIndex = currentIndex;
                    yield null;
                }

                case "field", "has" -> {
                    if (parser.ctx.symbolTable.isFeatureCategoryEnabled("class")) {
                        yield FieldParser.parseFieldDeclaration(parser);
                    }
                    yield null;
                }

                case "method" -> {
                    // With the class feature enabled, `method` is still ambiguous with
                    // Perl's long-standing indirect method-call syntax:
                    //
                    //     method Package (LIST)
                    //
                    // Only claim it as a declaration when its complete header is
                    // followed by a declaration body (or a forward-declaration
                    // semicolon).  Otherwise leave it to ParsePrimary, which turns
                    // the form above into Package->method(LIST).
                    if (parser.ctx.symbolTable.isFeatureCategoryEnabled("class")
                            && (parser.parsingFutureAsyncAwaitSub
                                || isMethodDeclaration(parser, currentIndex))) {
                        // Emit experimental warning for 'method' if warnings are enabled
                        if (parser.ctx.symbolTable.isWarningCategoryEnabled("experimental::class")) {
                            try {
                                WarnDie.warn(
                                        new RuntimeScalar("method is experimental"),
                                        new RuntimeScalar(parser.ctx.errorUtil.warningLocation(currentIndex))
                                );
                            } catch (Exception e) {
                                // If warning system isn't initialized yet, fall back to System.err
                                System.err.println("method is experimental" + parser.ctx.errorUtil.warningLocation(currentIndex) + ".");
                            }
                        }

                        // Parse method more directly
                        parser.tokenIndex++;  // consume "method"

                        // Get method name
                        LexerToken nameToken = peek(parser);
                        String methodName = null;
                        if (nameToken.type == LexerTokenType.IDENTIFIER) {
                            methodName = nameToken.text;
                            consume(parser);
                        }

                        // Parse attributes before the optional signature/block.
                        String prototype = null;
                        List<String> attributes = new ArrayList<>();
                        String attrDisplayName = methodName != null
                                ? NameNormalizer.normalizeVariableName(methodName, parser.ctx.symbolTable.getCurrentPackage())
                                : parser.ctx.symbolTable.getCurrentPackage() + "::__ANON__";
                        String prevAttrProto = null;
                        while (peek(parser).text.equals(":")) {
                            String attrProto = SubroutineParser.consumeAttributes(parser, attributes,
                                    prototype, attrDisplayName, prevAttrProto);
                            if (attrProto != null) {
                                prevAttrProto = prototype;
                                prototype = attrProto;
                            }
                        }

                        ListNode signatureAST = null;

                        // Enter a scope for the implicit $self and any signature parameters.
                        // This scope is exited after the method body is parsed so that
                        // the parse-time strict vars check can find $self and parameters.
                        int methodScopeIndex = parser.ctx.symbolTable.enterScope();
                        parser.ctx.symbolTable.addVariable("$self", "my", null);

                        if (peek(parser).text.equals("(")) {
                            // Parse the signature properly to generate parameter declarations
                            // Pass true for isMethod flag to account for implicit $self in error messages
                            boolean wasInMethod = parser.isInMethod;
                            parser.isInMethod = true;
                            try {
                                signatureAST = SignatureParser.parseSignature(parser, methodName, true);
                            } finally {
                                parser.isInMethod = wasInMethod;
                            }
                            // Note: SignatureParser consumes the closing )
                        }

                        try {
                        // Parse attributes after the optional signature as well.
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

                        // Check for forward declaration (method name;) or full definition (method name {...})
                        if (peek(parser).text.equals(";")) {
                            // Forward declaration - just consume the semicolon
                            consume(parser, LexerTokenType.OPERATOR, ";");

                            // Create a method stub with empty body for forward declaration
                            // The actual implementation will be provided later
                            BlockNode emptyBlock = new BlockNode(new ArrayList<>(), parser.tokenIndex);
                            SubroutineNode method = new SubroutineNode(
                                    methodName,
                                    prototype,
                                    attributes.isEmpty() ? null : attributes,
                                    emptyBlock,
                                    false, // useTryCatch
                                    parser.tokenIndex
                            );
                            method.setAnnotation("isMethod", true);
                            method.setAnnotation("isForwardDeclaration", true);

                            // Store signature if present
                            if (signatureAST != null) {
                                method.setAnnotation("signatureAST", signatureAST);
                            }

                            yield method;
                        } else if (peek(parser).text.equals("{")) {
                            // Full method definition with block
                            consume(parser, LexerTokenType.OPERATOR, "{");
                            boolean wasInMethod = parser.isInMethod;
                            boolean wasInSubroutineBody = parser.ctx.symbolTable.isInSubroutineBody();
                            parser.isInMethod = true; // Set method context
                            parser.ctx.symbolTable.setInSubroutineBody(true);
                            BlockNode block;
                            try {
                                block = ParseBlock.parseBlock(parser);
                            } finally {
                                parser.isInMethod = wasInMethod;
                                parser.ctx.symbolTable.setInSubroutineBody(wasInSubroutineBody);
                            }
                            consume(parser, LexerTokenType.OPERATOR, "}");

                            // Create subroutine node
                            SubroutineNode method = new SubroutineNode(
                                    methodName,
                                    prototype,
                                    attributes.isEmpty() ? null : attributes,
                                    block,
                                    false, // useTryCatch
                                    parser.tokenIndex
                            );
                            method.setAnnotation("isMethod", true);

                            // transformUnitClassMethod injects the implicit
                            // receiver and then places signature declarations
                            // after its shift.  The signature must be attached
                            // before that transformation, just as it is for a
                            // braced class transformed after parsing.
                            if (signatureAST != null && !signatureAST.elements.isEmpty()) {
                                method.setAnnotation("signatureAST", signatureAST);
                            }

                            // A braced class receives this transformation when its
                            // complete block is processed.  A unit class (`class
                            // Name;`) has no such closing block, so transform each
                            // method as it is parsed.
                            if (parser.ctx.symbolTable.currentPackageIsClass()
                                    && !parser.isInClassBlock) {
                                ClassTransformer.transformUnitClassMethod(method);
                                SubroutineParser.handleNamedSubWithFilter(parser, method.name, method.prototype,
                                        method.attributes, (BlockNode) method.block, false, null);
                            }

                            yield method;
                        }
                        } finally {
                            parser.ctx.symbolTable.exitScope(methodScopeIndex);
                        }
                    }
                    yield null;
                }

                case "our", "my", "state" -> {
                    String declaration = consume(parser).text;
                    LexerToken nextToken = peek(parser);
                    boolean futureAsyncAwaitSub = false;

                    // Future::AsyncAwait follows Perl's lexical-sub ordering:
                    // `my async sub name { ... }` (the declaration comes first).
                    if (nextToken.text.equals("async") && FutureAsyncAwaitParser.isEnabled()
                            && nextNonWhitespaceTokenIs(parser, parser.tokenIndex + 1, "sub")) {
                        consume(parser); // consume "async"
                        nextToken = peek(parser);
                        futureAsyncAwaitSub = true;
                    }

                    if (nextToken.text.equals("sub")) {
                        consume(parser); // consume "sub"
                        LexerToken nameToken = peek(parser);

                        // A lexical/package-qualified declaration without a
                        // name is distinct from an anonymous sub expression.
                        // Preserve Perl's declaration-specific diagnostic for
                        // `my sub;`, `our sub;`, and `state sub;`.
                        if (nameToken.text.equals(";") || nameToken.type == LexerTokenType.EOF) {
                            parser.throwCleanError("Missing name in \"" + declaration + " sub\"");
                        }

                        if (nameToken.type == LexerTokenType.IDENTIFIER) {
                            String subName = consume(parser).text;
                            int subNameIndex = parser.tokenIndex - 1; // Save the token index of the sub name

                            int qualifiedStart = Whitespace.skipWhitespace(parser, parser.tokenIndex, parser.tokens);
                            if (qualifiedStart < parser.tokens.size()
                                    && parser.tokens.get(qualifiedStart).text.equals("::")) {
                                int end = qualifiedStart;
                                StringBuilder qualified = new StringBuilder(subName);
                                while (end + 1 < parser.tokens.size()
                                        && parser.tokens.get(end).text.equals("::")
                                        && parser.tokens.get(end + 1).type == LexerTokenType.IDENTIFIER) {
                                    qualified.append("::").append(parser.tokens.get(end + 1).text);
                                    end += 2;
                                }
                                var location = parser.ctx.errorUtil.getSourceLocationAccurate(subNameIndex);
                                String diagnostic = declaration.equals("our")
                                        ? "No package name allowed for subroutine &" + qualified + " in \"our\""
                                        : "\"" + declaration + "\" subroutine &" + qualified
                                                + " can't be in a package";
                                parser.deferDiagnostic(diagnostic + " at " + location.fileName()
                                        + " line " + location.lineNumber() + ", near \""
                                        + declaration + " sub " + qualified + "\"\n");
                            }

                            if (declaration.equals("our")) {
                                // our sub works like our var - it creates a package sub AND a lexical alias
                                // The lexical alias stores the fully qualified name so it always resolves
                                // to the correct package sub regardless of the current package

                                // Parse as normal package sub
                                parser.tokenIndex--; // back up to just after "sub"

                                Node packageSub = SubroutineParser.parseSubroutineDefinition(parser, true, "our");

                                // Store the fully qualified name in the symbol table
                                // This allows calls to resolve to the correct package sub even after package switch
                                String fullSubName = NameNormalizer.normalizeVariableName(subName, parser.ctx.symbolTable.getCurrentPackage());
                                OperatorNode marker = new OperatorNode("our",
                                        new OperatorNode("&", new IdentifierNode(subName, subNameIndex), subNameIndex),
                                        subNameIndex);
                                marker.setAnnotation("isOurSub", true);
                                marker.setAnnotation("fullSubName", fullSubName);  // Store the full qualified name!
                                parser.ctx.symbolTable.addVariable("&" + subName, "our", marker);

                                // Return the package sub
                                yield packageSub;
                            } else {
                                // my sub or state sub - lexical only, not in package
                                // Generate unique hidden variable name
                                String packageSubName = NameNormalizer.normalizeVariableName(
                                        subName, parser.ctx.symbolTable.getCurrentPackage());
                                boolean packageSubAlreadyDefined = RuntimeCode.isCodeDefined(
                                        GlobalVariable.globalCodeRefs.get(packageSubName));
                                String hiddenVarName = subName + "__lexsub_"
                                        + (packageSubAlreadyDefined ? "preexisting_" : "")
                                        + parser.tokenIndex;

                                // Create the declaration: my/state $hiddenVarName
                                // First create the inner operand (the $hiddenVarName part)
                                OperatorNode innerVarNode = new OperatorNode("$", new IdentifierNode(hiddenVarName, parser.tokenIndex), parser.tokenIndex);
                                // The generated storage name is an implementation detail.
                                // Consumers that need to recognize lexical-sub storage
                                // must use this semantic metadata, never its spelling.
                                innerVarNode.setAnnotation("lexicalSubStorage", true);
                                innerVarNode.setAnnotation("lexicalSubName", subName);
                                boolean fileScopeLexicalSub = !parser.ctx.symbolTable.isInSubroutineBody()
                                        && parser.parsingRuntimeLoopBodyDepth == 0;
                                innerVarNode.setAnnotation("fileScopeLexicalSub", fileScopeLexicalSub);
                                Parser.LexicalSubWarningFrame lexicalSubOwnerFrame =
                                        parser.lexicalSubWarningFrames == null
                                                ? null : parser.lexicalSubWarningFrames.peek();
                                innerVarNode.setAnnotation("lexicalSubWarningFrame", lexicalSubOwnerFrame);

                                // For state variables, assign a unique ID for persistent tracking
                                if (declaration.equals("state")) {
                                    innerVarNode.id = EmitterMethodCreator.classCounter.getAndIncrement();
                                }

                                // Now create the outer declaration node (state/my $hiddenVarName)
                                OperatorNode varDecl = new OperatorNode(declaration, innerVarNode, parser.tokenIndex);

                                // Store the hidden variable name and declaring package as annotations for lookup
                                varDecl.setAnnotation("hiddenVarName", hiddenVarName);
                                varDecl.setAnnotation("declaringPackage", parser.ctx.symbolTable.getCurrentPackage());
                                varDecl.setAnnotation("lexicalSubStorage", true);
                                varDecl.setAnnotation("lexicalSubName", subName);
                                varDecl.setAnnotation("fileScopeLexicalSub", fileScopeLexicalSub);
                                varDecl.setAnnotation("lexicalSubWarningFrame", lexicalSubOwnerFrame);

                                // IMPORTANT: Manually add the hidden variable to the symbol table
                                // Since we're returning an assignment node, parseVariableDeclaration won't be called again
                                // So we need to register both the sub name (&p) and the hidden variable ($p__lexsub_N)

                                // IMPORTANT: Add the hidden variable NOW (before parsing body)
                                // But delay adding &subName until AFTER parsing the body to make the sub "invisible inside itself"

                                // For my/state subs: If there's already a forward declaration, we need to handle it
                                SymbolTable.SymbolEntry existingEntry = parser.ctx.symbolTable.getSymbolEntry("&" + subName);
                                boolean hadForwardDecl = existingEntry != null;

                                // Like a repeated lexical variable declaration, a repeated
                                // lexical sub declaration remains valid but warns under the
                                // scoped `shadow` category.  This must happen before the
                                // later body/forward-declaration paths replace the symbol.
                                if (hadForwardDecl
                                        && org.perlonjava.runtime.runtimetypes.WarningFlags
                                        .ckWarnForScope(parser.ctx.symbolTable, "shadow")) {
                                    WarnDie.warn(new RuntimeScalar("\"" + declaration
                                                    + "\" subroutine &" + subName
                                                    + " masks earlier declaration in same scope"),
                                            new RuntimeScalar(parser.ctx.errorUtil
                                                    .warningLocation(subNameIndex)));
                                }

                                // Add the hidden variable immediately (needed for state variable tracking)
                                if (hadForwardDecl) {
                                    parser.ctx.symbolTable.replaceVariable("$" + hiddenVarName, declaration, innerVarNode);
                                } else {
                                    parser.ctx.symbolTable.addVariable("$" + hiddenVarName, declaration, innerVarNode);
                                }

                                // DO NOT add &subName yet - it will be added after parsing the body

                                // Check if this is a forward declaration or a full definition
                                // Look ahead: after optional attributes (:attr) and prototype (...), is there a body {...}?
                                boolean hasBody = false;
                                String prototype = null;
                                List<String> attributes = new ArrayList<>();

                                // Parse attributes first (e.g., :prototype())
                                while (peek(parser).text.equals(":")) {
                                    String attrProto = SubroutineParser.consumeAttributes(parser, attributes,
                                            null, subName, null);
                                    if (attrProto != null) {
                                        prototype = attrProto;
                                    }
                                }

                                // Then check for prototype/signature
                                // When signatures are enabled, we need to look ahead:
                                // - (...) { ... } means signature + body
                                // - (...) ; means prototype (forward declaration)
                                if (prototype == null && peek(parser).text.equals("(")) {
                                    if (parser.ctx.symbolTable.isFeatureCategoryEnabled("signatures")) {
                                        // Look ahead to see if there's a body after the parens
                                        int savedIndex = parser.tokenIndex;
                                        StringParser.parseRawString(parser, "q"); // consume the parens
                                        boolean hasBodyAfterParens = peek(parser).text.equals("{");
                                        parser.tokenIndex = savedIndex; // restore position

                                        if (!hasBodyAfterParens) {
                                            // Forward declaration: (...) ; - parse as prototype
                                            prototype = ((StringNode) StringParser.parseRawString(parser, "q")).value;
                                        }
                                        // else: leave (...) for parseSubroutineDefinition to handle as signature
                                    } else {
                                        // Signatures not enabled - always parse as prototype
                                        prototype = ((StringNode) StringParser.parseRawString(parser, "q")).value;
                                    }

                                    // Emit illegal proto warning for (proto) syntax (like normal subs do)
                                    if (prototype != null) {
                                        SubroutineParser.emitIllegalProtoWarning(parser, prototype, subName);
                                    }

                                    // Parse attributes after prototype (e.g., my sub foo(bar) : prototype(baz) {})
                                    String prevAttrProto = null;
                                    while (peek(parser).text.equals(":")) {
                                        String attrProto = SubroutineParser.consumeAttributes(parser, attributes,
                                                prototype, subName, prevAttrProto);
                                        if (attrProto != null) {
                                            prevAttrProto = prototype;
                                            prototype = attrProto;
                                        }
                                    }
                                }

                                // Now check if there's a body
                                // When signatures are enabled, (...) followed by { also indicates a body
                                String peekText = peek(parser).text;
                                hasBody = peekText.equals("{") ||
                                        (peekText.equals("(") && parser.ctx.symbolTable.isFeatureCategoryEnabled("signatures"));

                                // A nested same-name `state sub` parses its body
                                // before the outer forward declaration can run.
                                // Perl uses the outer declaration's compile-time
                                // cell for the ordinary `sub name { ... }` in
                                // that nested body (lexsub.t's sb4 case). Keep
                                // that route distinct from sibling fulfillment
                                // in the same anonymous-closure scope.
                                if (hasBody && (declaration.equals("state") || declaration.equals("my"))
                                        && hadForwardDecl
                                        && existingEntry.ast() instanceof OperatorNode forwardVar
                                        && forwardVar.getBooleanAnnotation("runtimeLexicalSub")
                                        && forwardVar.getAnnotation("lexicalSubScopeIndex") instanceof Integer forwardScope
                                        && forwardScope < parser.ctx.symbolTable.currentScopeIndex()) {
                                    forwardVar.setAnnotation("runtimeLexicalSub", false);
                                }

                                if (hasBody) {
                                    // Retain whether this lexical declaration
                                    // already supplied a body.  A later plain
                                    // `sub name {}` is then a redefinition;
                                    // a bodyless lexical forward declaration
                                    // is merely fulfilled without warning.
                                    varDecl.setAnnotation("lexicalSubHasBody", true);
                                    // The hidden scalar is what closure analysis
                                    // captures, so preserve the same semantic fact
                                    // on that storage node.  Consumers must not
                                    // infer it from the generated storage name.
                                    innerVarNode.setAnnotation("lexicalSubHasBody", true);
                                    // Full definition: my sub name {...} or my sub name (...) {...}
                                    // Parse the rest as an anonymous sub
                                    Node anonSub = SubroutineParser.parseSubroutineDefinition(
                                            parser, false, null, futureAsyncAwaitSub);

                                    // Apply pre-parsed prototype and attributes to the SubroutineNode.
                                    // parseSubroutineDefinition returns a SubroutineNode with prototype=null
                                    // since we already consumed the prototype/attribute tokens.
                                    if ((prototype != null || !attributes.isEmpty()) && anonSub instanceof SubroutineNode subNode) {
                                        String finalProto = prototype != null ? prototype : subNode.prototype;
                                        List<String> finalAttrs = !attributes.isEmpty() ? attributes : subNode.attributes;
                                        anonSub = new SubroutineNode(subNode.name, finalProto, finalAttrs,
                                                subNode.block, subNode.useTryCatch, subNode.tokenIndex);
                                        if (futureAsyncAwaitSub) {
                                            FutureAsyncAwaitParser.markAsync(anonSub, currentIndex);
                                        }
                                    }
                                    // A lexical named sub can close over a mutable
                                    // lexical even when its body is a single scalar
                                    // read.  Only anonymous BEGIN-installed CVs use
                                    // the frozen simple-lexical-constant optimization.
                                    if (anonSub instanceof SubroutineNode subNode
                                            && SubroutineParser.isConstantCvBody(
                                                    subNode.prototype, subNode.block)) {
                                        // Literal lexical subs are constant CVs (and therefore
                                        // retain the normal undef warning), but unlike a lexical
                                        // scalar read they must not cache one shared return SV.
                                        anonSub.setAnnotation("lexicalLiteralConstantCv", true);
                                    }
                                    // This remains a closure, but caller() reports a
                                    // lexical sub by its lexical declaration name.
                                    anonSub.setAnnotation("lexicalSubDisplayName", subName);

                                    // NOW add &subName to symbol table AFTER parsing the body
                                    // This makes the sub "invisible inside itself" during compilation
                                    // Store prototype in varDecl annotation for call-site parsing
                                    if (prototype != null) {
                                        varDecl.setAnnotation("prototype", prototype);
                                    }
                                    if (hadForwardDecl) {
                                        parser.ctx.symbolTable.replaceVariable("&" + subName, declaration, varDecl);
                                    } else {
                                        parser.ctx.symbolTable.addVariable("&" + subName, declaration, varDecl);
                                    }
                                    parser.declareLexicalSubroutine(subName);

                                    // Check if we're inside a subroutine
                                    // Anonymous subroutines deliberately use an empty display
                                    // name, so getCurrentSubroutine() cannot distinguish them
                                    // from file scope. The explicit body flag can.
                                    boolean insideSubroutine = parser.ctx.symbolTable.isInSubroutineBody();

                                    // A state sub declared in a named sub is kept in that
                                    // named sub's persistent pad.  Capturing one of the
                                    // named sub's ordinary lexicals therefore retains the
                                    // first invocation's cell, rather than a fresh cell for
                                    // every call.  Perl reports that as the closure warning
                                    // "Variable ... will not stay shared".  Anonymous outer
                                    // subs are intentionally excluded: their state pads are
                                    // cloned alongside the closure.
                                    if (declaration.equals("state")
                                            && insideSubroutine
                                            && !parser.ctx.symbolTable.getCurrentSubroutine().isEmpty()) {
                                        warnStateSubCaptureInNamedSub(parser, anonSub);
                                    }

                                    // A state sub nested in any subroutine belongs to
                                    // that invocation's lexical state pad. It cannot be
                                    // installed by a parse-time BEGIN block: named outer
                                    // subs may themselves contain state lexicals, just as
                                    // anonymous ones do (lexsub.t test 79).
                                    boolean stateSubInSubroutine = declaration.equals("state")
                                            && insideSubroutine;

                                    boolean mySubInRuntimeLoop = declaration.equals("my")
                                            && parser.parsingRuntimeLoopBodyDepth > 0;
                                    if (!mySubInRuntimeLoop
                                            && ((declaration.equals("state") && !stateSubInSubroutine)
                                            || !insideSubroutine)) {
                                        // For state sub: Execute assignment immediately during parsing (like a BEGIN block)
                                        // This is crucial for cases like: state sub foo{...}; use overload => \&foo;
                                        // The closure is created once and reused across all calls
                                        //
                                        // For my sub at FILE SCOPE: Also execute at compile time so that
                                        // use statements (like use overload) can access the sub reference
                                        String declaringPackage = parser.ctx.symbolTable.getCurrentPackage();
                                        String qualifiedHiddenVarName = declaringPackage + "::" + hiddenVarName;
                                        OperatorNode varRef = new OperatorNode("$",
                                                new IdentifierNode(qualifiedHiddenVarName, parser.tokenIndex),
                                                parser.tokenIndex);
                                        varRef.setAnnotation("hiddenVarName", hiddenVarName);
                                        if (declaration.equals("state")) {
                                            varRef.id = innerVarNode.id;
                                        }
                                        BinaryOperatorNode compileTimeAssignment =
                                                new BinaryOperatorNode("=", varRef, anonSub, parser.tokenIndex);
                                        BlockNode beginBlock = new BlockNode(
                                                new ArrayList<>(List.of(compileTimeAssignment)), parser.tokenIndex);
                                        SpecialBlockParser.runSpecialBlock(parser, "BEGIN", beginBlock);

                                        // Return empty list since the assignment already executed
                                        yield new ListNode(parser.tokenIndex);
                                    } else {
                                        // For my sub in a runtime loop and a state sub nested in a
                                        // subroutine, emit the hidden
                                        // lexical declaration as part of the runtime AST.
                                        // A plain assignment leaves a fresh backend compiler
                                        // unaware that the generated name is lexical.
                                        varDecl.setAnnotation("runtimeLexicalSub", true);
                                        innerVarNode.setAnnotation("runtimeLexicalSub", true);
                                        BinaryOperatorNode lexicalAssignment =
                                                new BinaryOperatorNode("=", varDecl, anonSub, parser.tokenIndex);
                                        yield lexicalAssignment;
                                    }
                                } else {
                                    // Forward declaration: my sub name; or my sub name ($);
                                    // A lexical forward declaration inside an anonymous
                                    // sub is part of that closure's pad.  Its later
                                    // ordinary `sub name { ... }` definition must fill
                                    // this runtime cell, not a compiler-global one.
                                    boolean runtimeLexicalSub = (parser.ctx.symbolTable.isInSubroutineBody()
                                            && parser.ctx.symbolTable.getCurrentSubroutine().isEmpty())
                                            // A state lexical forward declaration which shadows an
                                            // existing package CV must keep its cell in the runtime
                                            // lexical pad. Installing its eventual definition through
                                            // a synthetic BEGIN instead captures the declaration in
                                            // that BEGIN frame, leaving the real state cell undefined.
                                            || (declaration.equals("state") && packageSubAlreadyDefined);
                                    if (runtimeLexicalSub) {
                                        varDecl.setAnnotation("runtimeLexicalSub", true);
                                        innerVarNode.setAnnotation("runtimeLexicalSub", true);
                                        varDecl.setAnnotation("lexicalSubScopeIndex",
                                                parser.ctx.symbolTable.currentScopeIndex());
                                        varDecl.setAnnotation("lexicalSubWarningFrame",
                                                parser.lexicalSubWarningFrames == null ? null : parser.lexicalSubWarningFrames.peek());
                                    }
                                    // For forward declarations, add &subName immediately since there's no body to be invisible in
                                    if (hadForwardDecl) {
                                        parser.ctx.symbolTable.replaceVariable("&" + subName, declaration, varDecl);
                                    } else {
                                        parser.ctx.symbolTable.addVariable("&" + subName, declaration, varDecl);
                                    }
                                    parser.declareLexicalSubroutine(subName);

                                    if (prototype != null) {
                                        // Store prototype in varDecl annotation
                                        varDecl.setAnnotation("prototype", prototype);

                                        // Create a stub RuntimeCode with the prototype set
                                        // This is needed so that prototype(\&sub) works for forward declarations
                                        // Create a subroutine stub with the prototype that returns undef
                                        // The body needs at least a return statement to avoid bytecode issues
                                        List<Node> stubBody = new ArrayList<>();
                                        stubBody.add(new OperatorNode("undef", null, parser.tokenIndex));
                                        SubroutineNode stubSub = new SubroutineNode(
                                                null,  // anonymous
                                                prototype,
                                                attributes.isEmpty() ? null : attributes,
                                                new BlockNode(stubBody, parser.tokenIndex),
                                                false,  // useTryCatch
                                                parser.tokenIndex
                                        );

                                        String declaringPackage = parser.ctx.symbolTable.getCurrentPackage();
                                        String qualifiedHiddenVarName = declaringPackage + "::" + hiddenVarName;
                                        // Create assignment: $hiddenVarName = sub { }
                                        OperatorNode varRef = new OperatorNode("$",
                                                new IdentifierNode(qualifiedHiddenVarName, parser.tokenIndex),
                                                parser.tokenIndex);
                                        varRef.setAnnotation("hiddenVarName", hiddenVarName);
                                        BinaryOperatorNode stubAssignment = new BinaryOperatorNode("=", varRef, stubSub, parser.tokenIndex);

                                        // Execute the stub assignment in a BEGIN block
                                        BlockNode beginBlock = new BlockNode(new ArrayList<>(List.of(stubAssignment)), parser.tokenIndex);
                                        SpecialBlockParser.runSpecialBlock(parser, "BEGIN", beginBlock);

                                        // Return empty list since stub was created
                                        yield new ListNode(parser.tokenIndex);
                                    }
                                    // Just declare the variable (no prototype case)
                                    yield varDecl;
                                }
                            }
                        } else {
                            // anonymous sub
                            yield SubroutineParser.parseSubroutineDefinition(parser, false, declaration);
                        }
                    } else if (nextToken.text.equals("method") && parser.ctx.symbolTable.isFeatureCategoryEnabled("class")) {
                        consume(parser); // consume "method"
                        LexerToken nameToken = peek(parser);

                        if (nameToken.type == LexerTokenType.IDENTIFIER) {
                            // my method name {...} -> similar transformation
                            String methodName = consume(parser).text;

                            // Generate unique hidden variable name
                            String hiddenVarName = methodName + "__lexmethod_" + parser.tokenIndex;
                            int lexicalMethodScope = parser.ctx.symbolTable.currentScopeIndex();
                            OperatorNode innerVarNode = new OperatorNode("$",
                                    new IdentifierNode(hiddenVarName, parser.tokenIndex), parser.tokenIndex);
                            OperatorNode varDecl = new OperatorNode(declaration,
                                    innerVarNode, parser.tokenIndex);
                            varDecl.setAnnotation("hiddenVarName", hiddenVarName);
                            varDecl.setAnnotation("declaringPackage", parser.ctx.symbolTable.getCurrentPackage());
                            varDecl.setAnnotation("runtimeLexicalSub", true);
                            varDecl.setAnnotation("lexicalMethodStorage", true);
                            // Register the actual pad cell as well as the name-to-cell
                            // binding. Method bodies capture this scalar when they use
                            // the lexical method, just as they capture class lexicals.
                            parser.ctx.symbolTable.addVariableInScope(
                                    lexicalMethodScope, "$" + hiddenVarName, declaration, innerVarNode);
                            // Lexical methods belong to the enclosing class pad. Keep the
                            // binding visible while parsing this method and later methods;
                            // the temporary method scope below is only for $self/signatures.
                            parser.ctx.symbolTable.addVariableInScope(
                                    lexicalMethodScope, "&" + methodName, declaration, varDecl);

                            // Parse attributes before the optional signature/block.
                            String prototype = null;
                            List<String> attributes = new ArrayList<>();
                            String attrDisplayName = NameNormalizer.normalizeVariableName(methodName,
                                    parser.ctx.symbolTable.getCurrentPackage());
                            String prevAttrProto = null;
                            while (peek(parser).text.equals(":")) {
                                String attrProto = SubroutineParser.consumeAttributes(parser, attributes,
                                        prototype, attrDisplayName, prevAttrProto);
                                if (attrProto != null) {
                                    prevAttrProto = prototype;
                                    prototype = attrProto;
                                }
                            }

                            // Enter scope for $self and signature parameters early,
                            // so they are visible during parse-time strict vars check.
                            int scopeIndex = parser.ctx.symbolTable.enterScope();
                            OperatorNode tempSelf = new OperatorNode("my",
                                    new OperatorNode("$", new IdentifierNode("self", parser.tokenIndex), parser.tokenIndex),
                                    parser.tokenIndex);
                            parser.ctx.symbolTable.addVariable("$self", "my", tempSelf);

                            // Parse signature if present
                            ListNode signatureAST = null;
                            if (peek(parser).text.equals("(")) {
                                // Pass true for isMethod flag to account for implicit $self in error messages
                                boolean wasInMethod = parser.isInMethod;
                                parser.isInMethod = true;
                                try {
                                    signatureAST = SignatureParser.parseSignature(parser, methodName, true);
                                } finally {
                                    parser.isInMethod = wasInMethod;
                                }
                            }

                            try {
                            // Parse attributes after the optional signature as well.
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

                            // Parse the method body
                            BlockNode block = null;
                            if (peek(parser).text.equals("{")) {
                                consume(parser, LexerTokenType.OPERATOR, "{");
                                boolean wasInMethod = parser.isInMethod;
                                boolean wasInSubroutineBody = parser.ctx.symbolTable.isInSubroutineBody();
                                parser.isInMethod = true; // Set method context for lexical method
                                parser.ctx.symbolTable.setInSubroutineBody(true);

                                // Parse the block contents (without creating another scope)
                                List<Node> elements = new ArrayList<>();
                                try {
                                    while (!peek(parser).text.equals("}")) {
                                        Node stmt = StatementResolver.parseStatement(parser, null);
                                        if (stmt != null) {
                                            elements.add(stmt);
                                        }
                                    }
                                } finally {
                                    parser.isInMethod = wasInMethod;
                                    parser.ctx.symbolTable.setInSubroutineBody(wasInSubroutineBody);
                                }
                                block = new BlockNode(elements, parser.tokenIndex);
                                consume(parser, LexerTokenType.OPERATOR, "}");
                            } else if (peek(parser).text.equals(";")) {
                                // Forward declaration
                                consume(parser, LexerTokenType.OPERATOR, ";");
                                block = new BlockNode(new ArrayList<>(), parser.tokenIndex);
                            } else {
                                throw new RuntimeException("Expected '{' or ';' after method declaration");
                            }

                            // Create anonymous method
                            SubroutineNode anonMethod = new SubroutineNode(
                                    null, // anonymous
                                    prototype,
                                    attributes.isEmpty() ? null : attributes,
                                    block,
                                    false, // useTryCatch
                                    parser.tokenIndex
                            );
                            anonMethod.setAnnotation("isMethod", true);
                            if (signatureAST != null) {
                                anonMethod.setAnnotation("signatureAST", signatureAST);
                            }

                            ListNode declList = new ListNode(parser.tokenIndex);
                            declList.elements.add(varDecl);

                            BinaryOperatorNode assignment = new BinaryOperatorNode("=", declList, anonMethod, parser.tokenIndex);

                            yield assignment;
                            } finally {
                                parser.ctx.symbolTable.exitScope(scopeIndex);
                            }
                        } else {
                            throw new RuntimeException("Method name expected after 'my method'");
                        }
                    }
                    // Otherwise backtrack
                    parser.tokenIndex = currentIndex;
                    yield null;
                }

                case "format" -> {
                    consume(parser); // consume "format"
                    String formatName = null;

                    // Check if format name is provided
                    LexerToken nextToken = peek(parser);
                    if (nextToken.type == LexerTokenType.IDENTIFIER
                            || nextToken.text.equals("'")
                            || nextToken.text.equals("::")) {
                        // Accept legacy package separator ' and leading :: like sub names
                        if (nextToken.text.equals("'")
                                && !parser.ctx.symbolTable.isFeatureCategoryEnabled("apostrophe_as_package_separator")) {
                            throwDisabledLeadingApostropheFormatError(parser);
                        }
                        formatName = IdentifierParser.parseSubroutineIdentifier(parser);
                    }

                    // Expect '=' after format name (or after "format" if no name)
                    if (peek(parser).text.equals("=")) {
                        consume(parser); // consume "="
                        yield FormatParser.parseFormatDeclaration(parser, formatName);
                    } else {
                        // Not a format declaration, backtrack
                        parser.tokenIndex = currentIndex;
                        yield null;
                    }
                }

                default -> null;
            };

            if (result != null) {
                return result;
            }
        }

        // Use pattern matching with switch expression for OPERATOR tokens
        if (token.type == LexerTokenType.OPERATOR) {
            Node result = switch (token.text) {
                case "..." -> {
                    TokenUtils.consume(parser);
                    // The yadayada operator `...` is only valid as a standalone statement.
                    // In expression contexts (e.g. "... + 0", "... if 1", "my $a = ..."), perl5
                    // reports a syntax error at compile time.
                    LexerToken next = TokenUtils.peek(parser);
                    boolean isStatementTerminator =
                            next.type == LexerTokenType.EOF ||
                                    next.text.equals(";") ||
                                    next.text.equals("}");
                    if (!isStatementTerminator) {
                        throw new PerlCompilerException(parser.tokenIndex, "syntax error", parser.ctx.errorUtil);
                    }
                    yield dieWarnNode(parser, "die", new ListNode(List.of(
                            new StringNode("Unimplemented", parser.tokenIndex)), parser.tokenIndex), parser.tokenIndex);
                }

                case "{" -> {
                    // A label makes a following brace a statement block even
                    // when the block is immediately called as an expression
                    // (for example, `SKIP: { ... } ()`). Do not let the
                    // expression lookahead reinterpret the labeled block as
                    // an anonymous hash constructor.
                    if (label != null || !isHashLiteral(parser)) {
                        int scopeIndex = parser.ctx.symbolTable.enterScope();
                        HintHashRegistry.enterScope(); // Save compile-time %^H

                        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
                        BlockNode block = ParseBlock.parseBlock(parser);

                        // Check for closing brace with better error message
                        LexerToken closingToken = TokenUtils.peek(parser);
                        if (closingToken.type == LexerTokenType.EOF) {
                            String fileName = parser.ctx.errorUtil.getFileName();
                            int lineNum = parser.ctx.errorUtil.getLineNumber(parser.tokenIndex);
                            String errorMsg = "Missing right curly or square bracket at " + fileName + " line " + lineNum + ", at end of line\n" +
                                    "syntax error at " + fileName + " line " + lineNum + ", at EOF\n" +
                                    "Execution of " + fileName + " aborted due to compilation errors.\n";
                            throw new PerlCompilerException(errorMsg);
                        }
                        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");

                        Node continueNode = null;
                        if (TokenUtils.peek(parser).text.equals("continue")) {
                            TokenUtils.consume(parser);
                            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
                            continueNode = ParseBlock.parseBlock(parser);
                            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
                        }

                        parser.ctx.symbolTable.exitScope(scopeIndex);
                        HintHashRegistry.exitScope(); // Restore compile-time %^H
                        // Snapshot restored %^H for block boundary hint hash tracking
                        int postBlockHintHashId = HintHashRegistry.snapshotCurrentHintHash();

                        For3Node blockNode = new For3Node(label,
                                true,
                                null, null,
                                null, block, continueNode,
                                false, true,
                                parser.tokenIndex);
                        blockNode.setAnnotation("postBlockHintHashId", postBlockHintHashId);
                        yield blockNode;
                    }
                    yield null;
                }

                default -> null;
            };

            if (result != null) {
                return result;
            }
        }

        // Parse expressions
        int expressionStartIndex = parser.tokenIndex;
        Node expression = parser.parseExpression(0);
        token = peek(parser);
        int followingTokenIndex = parser.tokenIndex;
        while (followingTokenIndex < parser.tokens.size()) {
            LexerToken followingToken = parser.tokens.get(followingTokenIndex);
            if (followingToken.type == LexerTokenType.WHITESPACE
                    || followingToken.type == LexerTokenType.NEWLINE
                    || followingToken.text.equals(";")) {
                followingTokenIndex++;
            } else if (followingToken.type == LexerTokenType.OPERATOR
                    && followingToken.text.equals("#")) {
                while (followingTokenIndex < parser.tokens.size()
                        && parser.tokens.get(followingTokenIndex).type != LexerTokenType.NEWLINE) {
                    followingTokenIndex++;
                }
            } else if (followingToken.text.equals("=")
                    && followingTokenIndex + 1 < parser.tokens.size()
                    && isPodDirective(parser.tokens.get(followingTokenIndex + 1))) {
                followingTokenIndex = Whitespace.skipPodSection(
                        followingTokenIndex, parser.tokens);
            } else if (DataSection.isSourceMarker(parser.tokens, followingTokenIndex)) {
                followingTokenIndex = parser.tokens.size();
            } else {
                break;
            }
        }
        boolean expressionIsDiscarded = followingTokenIndex < parser.tokens.size()
                && parser.tokens.get(followingTokenIndex).type != LexerTokenType.EOF
                && !parser.tokens.get(followingTokenIndex).text.equals("}")
                && !parser.tokens.get(followingTokenIndex).text.equals("sub")
                && !parser.tokens.get(followingTokenIndex).text.equals("package")
                && !isStatementModifier(token);

        if (!parser.isParsingRegexCallbackBody()
                && expression instanceof SubroutineNode anonymousSubroutine
                && anonymousSubroutine.name == null
                && expressionIsDiscarded) {
            String location = parser.ctx.errorUtil == null
                    ? "" : parser.ctx.errorUtil.warningLocation(expressionStartIndex);
            WarnDie.warnWithCategoryFromCode(
                    new RuntimeScalar("Useless use of anonymous subroutine in void context"),
                    new RuntimeScalar(location),
                    "void",
                    parser.ctx.symbolTable.getWarningBitsString());
        } else if (!parser.isParsingRegexCallbackBody()
                && (expression instanceof NumberNode || expression instanceof StringNode)
                && expressionIsDiscarded) {
            String constant = expression instanceof NumberNode numberNode
                    ? numberNode.value
                    : org.perlonjava.runtime.runtimetypes.ScalarUtils.printable(
                            ((StringNode) expression).value);
            String location = parser.ctx.errorUtil == null
                    ? "" : parser.ctx.errorUtil.warningLocation(expressionStartIndex);
            WarnDie.warnWithCategoryFromCode(
                    new RuntimeScalar("Useless use of a constant (" + constant
                            + ") in void context"),
                    new RuntimeScalar(location),
                    "void",
                    parser.ctx.symbolTable.getWarningBitsString());
        }

        if (token.type == LexerTokenType.IDENTIFIER) {
            // Handle statement modifiers using switch expression
            return switch (token.text) {
                case "if" -> {
                    TokenUtils.consume(parser);
                    Node modifierExpression = parser.parseExpression(0);
                    parseStatementTerminator(parser);
                    // Handle "my $x = EXPR if COND" - must declare variable even when condition is false
                    yield handleStatementModifierWithMy(expression, modifierExpression, "&&", parser.tokenIndex);
                }

                case "unless" -> {
                    TokenUtils.consume(parser);
                    boolean wasDeferringHeredocs = parser.deferHeredocProcessing;
                    Node modifierExpression;
                    try {
                        parser.deferHeredocProcessing = true;
                        modifierExpression = parser.parseExpression(0);
                        parseStatementTerminator(parser);
                    } finally {
                        parser.deferHeredocProcessing = wasDeferringHeredocs;
                    }
                    // Handle "my $x = EXPR unless COND" - must declare variable even when condition is true
                    yield handleStatementModifierWithMy(expression, modifierExpression, "||", parser.tokenIndex);
                }

                case "for", "foreach" -> {
                    if (expression instanceof AbstractNode expressionNode) {
                        expressionNode.setAnnotation("statementStartIndex", expressionStartIndex);
                    }
                    TokenUtils.consume(parser);
                    Node modifierExpression = parser.parseExpression(0);
                    parseStatementTerminator(parser);

                    // Special case: "EXPR for $_" when $_ is the list
                    // This is a loop that executes once with $_ aliased to itself
                    // Instead of creating a for loop with complex aliasing,
                    // transform it to a simple loop block: { EXPR }
                    // This avoids the aliasing issue while preserving loop semantics
                    if (modifierExpression instanceof OperatorNode opNode
                            && opNode.operator.equals("$")
                            && opNode.operand instanceof IdentifierNode idNode
                            && (idNode.name.equals("_") || idNode.name.equals("main::_"))) {
                        // Transform "EXPR for $_" to a simple block that executes once
                        // This preserves loop control (last, next, redo) but avoids aliasing
                        yield new BlockNode(List.of(expression), parser.tokenIndex);
                    }

                    // Hoist 'my' declarations from the foreach list expression.
                    // In Perl, "EXPR foreach my @w = LIST" declares @w in the enclosing
                    // scope, not inside the foreach. Since the statement modifier wraps
                    // the loop in a BlockNode (for local $_), we must hoist the 'my'
                    // declaration before the BlockNode to preserve correct scoping.
                    // This is analogous to handleStatementModifierWithMy for if/unless.
                    List<Node> hoistedMyDecls = new ArrayList<>();
                    modifierExpression = hoistMyAssignmentsFromForeachList(
                            modifierExpression, hoistedMyDecls, parser.tokenIndex);

                    // The hoisted declaration is visible after the modifier.
                    // The body shadows it with a fresh lexical whose scope
                    // ends at each iteration, as for a while/until modifier.
                    Node bodyHoistedMyDecl = hoistMyFromAssignment(expression);
                    Node body = bodyHoistedMyDecl == null ? expression
                            : new BlockNode(List.of(expression), expressionStartIndex);

                    // Statement modifier for loop: EXPR for LIST
                    // $_ is global, so needs array-of-alias and local wrapping
                    Node varNode = scalarUnderscore(parser);
                    if (varNode instanceof OperatorNode operatorNode && operatorNode.operator.equals("$")
                            && operatorNode.operand instanceof IdentifierNode identifierNode) {
                        String fullName = NameNormalizer.normalizeVariableName(identifierNode.name, parser.ctx.symbolTable.getCurrentPackage());
                        identifierNode.name = fullName;
                        For1Node forNode = new For1Node(null, false, varNode, modifierExpression, body, null, expressionStartIndex);
                        forNode.needsArrayOfAlias = true;
                        // The block only supplies the localized implicit $_;
                        // it is not an independent Perl statement. Attribute
                        // its debugger COP to the expression before `for`.
                        forNode.setAnnotation("statementStartIndex", expressionStartIndex);
                        BlockNode result = new BlockNode(
                                List.of(
                                        new OperatorNode("local", varNode, parser.tokenIndex),
                                        forNode
                                ), parser.tokenIndex);
                        result.setAnnotation("skipDebug", true);
                        if (!hoistedMyDecls.isEmpty() || bodyHoistedMyDecl != null) {
                            java.util.List<Node> hoisted = new java.util.ArrayList<>();
                            if (bodyHoistedMyDecl != null) hoisted.add(bodyHoistedMyDecl);
                            hoisted.addAll(hoistedMyDecls);
                            hoisted.add(result);
                            yield foreachModifierSequence(hoisted, parser.tokenIndex);
                        }
                        yield result;
                    }
                    Node result = new For1Node(null, false, varNode, modifierExpression, body, null, expressionStartIndex);
                    if (result instanceof AbstractNode resultNode) {
                        resultNode.setAnnotation("statementStartIndex", expressionStartIndex);
                    }
                    if (!hoistedMyDecls.isEmpty() || bodyHoistedMyDecl != null) {
                        java.util.List<Node> hoisted = new java.util.ArrayList<>();
                        if (bodyHoistedMyDecl != null) hoisted.add(bodyHoistedMyDecl);
                        hoisted.addAll(hoistedMyDecls);
                        hoisted.add(result);
                        yield foreachModifierSequence(hoisted, parser.tokenIndex);
                    }
                    yield result;
                }

                case "while", "until" -> {
                    TokenUtils.consume(parser);
                    Node modifierExpression = parser.parseExpression(0);
                    parseStatementTerminator(parser);
                    if (token.text.equals("until")) {
                        modifierExpression = new OperatorNode("not", modifierExpression, modifierExpression.getIndex());
                    }
                    boolean isDoWhile = expression instanceof BlockNode;
                    if (isDoWhile) {
                        // Special case: `do { BLOCK } while CONDITION`
                        // Executes the loop at least once
                        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("do-while " + expression);
                    }
                    // Hoist 'my' from the loop body, same as the for/foreach modifier.
                    // Skip for do-while: the `my` is inside an explicit BLOCK so its
                    // scope is already what perl expects.
                    // If we hoist, wrap the body in a BlockNode so the inner `my`
                    // shadows the outer hoisted one, matching perl's behavior where
                    // the outer variable stays untouched while each iteration
                    // creates a fresh instance.
                    Node bodyHoistedMyDecl = isDoWhile ? null : hoistMyFromAssignment(expression);
                    Node body = expression;
                    if (bodyHoistedMyDecl != null) {
                        body = new BlockNode(java.util.List.of(expression), parser.tokenIndex);
                    }
                    Node result = new For3Node(null,
                            false,
                            null, modifierExpression,
                            null, body, null,
                            isDoWhile, false,
                            parser.tokenIndex);
                    if (bodyHoistedMyDecl != null) {
                        yield new ListNode(java.util.List.of(bodyHoistedMyDecl, result), parser.tokenIndex);
                    }
                    yield result;
                }

                case "when" -> StatementParser.parseWhenModifier(parser, expression);

                default -> {
                    parser.throwError("Not implemented: " + token);
                    yield null;
                }
            };
        }

        parseStatementTerminator(parser);
        return expression;
    }

    private static ListNode foreachModifierSequence(List<Node> statements, int tokenIndex) {
        ListNode sequence = new ListNode(statements, tokenIndex);
        // Hoisted declarations share the enclosing scope and have no value of their own.
        sequence.setAnnotation("statementSequence", true);
        return sequence;
    }

    private static boolean isPodDirective(LexerToken token) {
        return Set.of("pod", "head1", "head2", "head3", "head4", "over",
                "item", "back", "begin", "for", "encoding", "cut")
                .contains(token.text);
    }

    /**
     * Returns whether the {@code method} token at {@code startIndex} begins a
     * named class-method declaration rather than an indirect method call.
     */
    private static boolean isMethodDeclaration(Parser parser, int startIndex) {
        int index = Whitespace.skipWhitespace(parser, startIndex + 1, parser.tokens);
        if (index >= parser.tokens.size()
                || parser.tokens.get(index).type != LexerTokenType.IDENTIFIER) {
            return false;
        }
        index = Whitespace.skipWhitespace(parser, index + 1, parser.tokens);

        // A declaration may have a signature.  Skip a balanced signature
        // before inspecting what follows it.
        if (index < parser.tokens.size() && parser.tokens.get(index).text.equals("(")) {
            int depth = 0;
            do {
                String text = parser.tokens.get(index++).text;
                if (text.equals("(")) {
                    depth++;
                } else if (text.equals(")")) {
                    depth--;
                }
            } while (index < parser.tokens.size() && depth > 0);
            if (depth != 0) {
                return false;
            }
            index = Whitespace.skipWhitespace(parser, index, parser.tokens);
        }

        // Attribute parsing below remains authoritative.  Here we only need
        // to recognise that attributes precede a real declaration body.
        while (index < parser.tokens.size() && parser.tokens.get(index).text.equals(":")) {
            index = Whitespace.skipWhitespace(parser, index + 1, parser.tokens);
            if (index >= parser.tokens.size()
                    || parser.tokens.get(index).type != LexerTokenType.IDENTIFIER) {
                return false;
            }
            index = Whitespace.skipWhitespace(parser, index + 1, parser.tokens);
            if (index < parser.tokens.size() && parser.tokens.get(index).text.equals("(")) {
                int depth = 0;
                do {
                    String text = parser.tokens.get(index++).text;
                    if (text.equals("(")) {
                        depth++;
                    } else if (text.equals(")")) {
                        depth--;
                    }
                } while (index < parser.tokens.size() && depth > 0);
                if (depth != 0) {
                    return false;
                }
                index = Whitespace.skipWhitespace(parser, index, parser.tokens);
            }
        }
        return index < parser.tokens.size()
                && (parser.tokens.get(index).text.equals("{") || parser.tokens.get(index).text.equals(";"));
    }

    private static void warnStateSubCaptureInNamedSub(Parser parser, Node anonSub) {
        if (!(anonSub instanceof SubroutineNode subNode)
                || subNode.block == null
                || !org.perlonjava.runtime.runtimetypes.WarningFlags
                .ckWarnForScope(parser.ctx.symbolTable, "closure")) {
            return;
        }
        Set<String> referenced = new HashSet<>();
        subNode.block.accept(new VariableCollectorVisitor(referenced));
        Map<Integer, SymbolTable.SymbolEntry> visible = parser.ctx.symbolTable.getAllVisibleVariables();
        for (String name : referenced) {
            if (!name.startsWith("$")) continue;
            SymbolTable.SymbolEntry entry = visible.values().stream()
                    .filter(candidate -> name.equals(candidate.name()))
                    .findFirst()
                    .orElse(null);
            if (entry == null || !("my".equals(entry.decl()) || "state".equals(entry.decl()))) {
                continue;
            }
            WarnDie.warn(new RuntimeScalar("Variable \"" + name + "\" will not stay shared"),
                    new RuntimeScalar(parser.ctx.errorUtil.warningLocation(subNode.tokenIndex)));
            return;
        }
    }

    private static boolean nextNonWhitespaceTokenIs(Parser parser, int index, String text) {
        int next = Whitespace.skipWhitespace(parser, index, parser.tokens);
        return next < parser.tokens.size()
                && parser.tokens.get(next).text.equals(text);
    }

    private static int skipLeadingNumber(List<LexerToken> tokens, int index) {
        int next = index + 1;
        if (next >= tokens.size()) {
            return next;
        }
        LexerToken first = tokens.get(index);
        LexerToken second = tokens.get(next);
        if (first.text.equals("0") && second.type == LexerTokenType.IDENTIFIER && !second.text.isEmpty()) {
            char prefix = Character.toLowerCase(second.text.charAt(0));
            if (prefix == 'x' || prefix == 'b' || prefix == 'o') {
                return next + 1;
            }
        }
        if (second.type == LexerTokenType.IDENTIFIER && !second.text.isEmpty()
                && Character.toLowerCase(second.text.charAt(0)) == 'e') {
            next++;
            if (second.text.length() == 1 && next + 1 < tokens.size()
                    && (tokens.get(next).text.equals("+") || tokens.get(next).text.equals("-"))
                    && tokens.get(next + 1).type == LexerTokenType.NUMBER) {
                next += 2;
            }
        }
        return next;
    }

    private static int skipKeyWhitespace(List<LexerToken> tokens, int index) {
        while (index < tokens.size()) {
            LexerTokenType type = tokens.get(index).type;
            if (type != LexerTokenType.WHITESPACE && type != LexerTokenType.NEWLINE) {
                break;
            }
            index++;
        }
        return index;
    }

    // Disambiguate an opening brace in statement position.
    public static boolean isHashLiteral(Parser parser) {
        int currentIndex = parser.tokenIndex;
        if (currentIndex == parser.blockOperatorFirstTokenIndex) {
            return true;
        }

        // Start after the opening '{'
        consume(parser, LexerTokenType.OPERATOR, "{");

        int braceCount = 1; // Track nested braces
        boolean hasHashIndicator = false;  // Found =>, or comma in hash-like context
        boolean hasBlockIndicator = false; // Found ;, or statement modifier
        boolean hasContent = false; // Track if we've seen any content
        boolean firstTokenIsSigil = false; // Track if first token is % or @ (hash/array)
        boolean inQuotedString = false; // Ignore hash/block indicators inside simple quoted strings
        String quoteDelimiter = null;
        String quoteOpenDelimiter = null;
        int quoteNesting = 0;
        boolean quoteEscapeNext = false;
        boolean awaitingQuoteLikeDelimiter = false;

        // Extra bits for the "{'a','b'}" / "{1,2}" / "{foo,1}" rule: real Perl
        // treats a braced expression as a hashref when the FIRST content token
        // is a hash-key-shaped thing (string, number, bareword identifier) and
        // at least one plain comma appears at depth 1.  Without this, such
        // expressions degraded to a block evaluating a comma list.
        boolean firstTokenIsKeyLike = false;
        boolean sawCommaAtDepth1 = false;
        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral START - initial braceCount: " + braceCount);

        // Check if the first token is % or @ - this strongly suggests a hash literal
        // e.g., { %hash } or { @array } or { %{$_} }
        LexerToken firstToken = TokenUtils.peek(parser);
        // A separator can select a constructor only immediately after the
        // first simple key, before any indexing, calls, or other operators.
        int leadingKeySeparator = switch (firstToken.type) {
            case IDENTIFIER, STRING -> skipKeyWhitespace(parser.tokens, parser.tokenIndex + 1);
            case NUMBER -> skipKeyWhitespace(parser.tokens, skipLeadingNumber(parser.tokens, parser.tokenIndex));
            default -> -1;
        };
        boolean inLeadingKeyQuote = false;
        // A qword list inside braces supplies alternating hash keys and
        // values: `{ qw[ one 1 two 2 ] }`. It has neither a literal comma nor
        // a fat comma for the generic scanner to observe, but Perl still
        // parses it as an anonymous hash rather than a statement block.
        boolean firstTokenIsQword = firstToken.type == LexerTokenType.IDENTIFIER
                && firstToken.text.equals("qw");
        if (firstToken.text.equals("%") || firstToken.text.equals("@")) {
            firstTokenIsSigil = true;
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral first token is sigil: " + firstToken.text);
        } else if (firstToken.type == LexerTokenType.STRING
                || firstToken.type == LexerTokenType.NUMBER
                || firstToken.text.equals("\"")
                || firstToken.text.equals("'")
                || firstToken.text.equals("`")) {
            // A string or number literal as first content makes this a hash
            // key context (if a comma at depth 1 follows — tracked below).
            // Quoted strings are lexed as an OPERATOR token for the opening
            // delimiter, so treat `"`, `'`, `` ` `` the same way.
            //
            // Barewords (IDENTIFIER) are deliberately NOT considered key-like
            // here: real Perl treats `{ foo, 1 }` as a block (evaluating the
            // comma expression), not a hashref, because the bareword might
            // be a function call.  Matching that behaviour also avoids
            // false positives from code like
            //   {  # comment
            //       some_function(...);
            //   }
            // where stray `{` / `}` tokens inside string arguments can
            // confuse this pre-parse scanner's brace balance — our scanner
            // walks the raw token stream without tracking string boundaries,
            // so it must stay conservative.  See perl5_t/t/re/pat.t for
            // real-world misbalanced regex fragments in string arguments.
            firstTokenIsKeyLike = true;
        }

        while (braceCount > 0) {
            // TokenUtils.consume() skips NEWLINE tokens. That is normally
            // harmless while scanning a quoted string, but it changes the
            // meaning of adjacent backslashes around a Perl line continuation:
            // in `{'a\\\n\\'b', ...}`, the first backslash escapes the
            // newline and the second escapes the quote. Preserve that newline
            // for the quote escape state machine before consume() skips it.
            if (inQuotedString && quoteEscapeNext
                    && parser.tokenIndex < parser.tokens.size()
                    && parser.tokens.get(parser.tokenIndex).type == LexerTokenType.NEWLINE) {
                parser.tokenIndex++;
                quoteEscapeNext = false;
                continue;
            }

            // TokenUtils.consume skips a # comment through end of line. That is
            // correct outside a string, but the quote boundary scan below must
            // see # and the tokens after it while inside a quoted value (for
            // example, the route target 'Login#index'). Otherwise a closing
            // quote is lost and braces in later entries corrupt the hash depth.
            LexerToken token;
            if (inQuotedString && parser.tokenIndex < parser.tokens.size()) {
                token = parser.tokens.get(parser.tokenIndex++);
            } else {
                token = consume(parser);
            }
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral token: '" + token.text + "' type:" + token.type + " braceCount:" + braceCount);

            if (token.type == LexerTokenType.EOF) {
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral EOF reached");
                break; // Let caller handle EOF error
            }

            // Any non-trivial token means the brace pair is not literally `{}`, even when
            // later branches `continue` (quote-like / string skip). Without this,
            // `{ q=bar= }` never sets hasContent and wrongly hits the empty-hashref rule.
            if (token.type != LexerTokenType.WHITESPACE && !token.text.equals("}")) {
                hasContent = true;
            }

            if (awaitingQuoteLikeDelimiter) {
                if (token.type == LexerTokenType.WHITESPACE) {
                    continue;
                }
                awaitingQuoteLikeDelimiter = false;
                inQuotedString = true;
                quoteOpenDelimiter = token.text;
                quoteDelimiter = switch (token.text) {
                    case "(" -> ")";
                    case "[" -> "]";
                    case "{" -> "}";
                    case "<" -> ">";
                    default -> token.text;
                };
                quoteNesting = quoteOpenDelimiter.equals(quoteDelimiter) ? 0 : 1;
                quoteEscapeNext = false;
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral entering quote-like string with delimiters " + quoteOpenDelimiter + " ... " + quoteDelimiter);
                continue;
            }

            // If we're currently scanning inside a simple quoted string, ignore all
            // disambiguation signals until we reach the closing delimiter.
            if (inQuotedString) {
                if (quoteOpenDelimiter != null && !quoteOpenDelimiter.equals(quoteDelimiter)) {
                    // Paired delimiter mode ((), {}, [], <>): track nesting.
                    if (token.type == LexerTokenType.OPERATOR && token.text.equals(quoteOpenDelimiter)) {
                        quoteNesting++;
                    } else if (token.type == LexerTokenType.OPERATOR && token.text.equals(quoteDelimiter)) {
                        quoteNesting--;
                        if (quoteNesting <= 0) {
                            inQuotedString = false;
                            quoteDelimiter = null;
                            quoteOpenDelimiter = null;
                            quoteNesting = 0;
                            quoteEscapeNext = false;
                            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral leaving paired quoted string");
                        }
                    }
                } else if (quoteEscapeNext) {
                    quoteEscapeNext = false;
                } else if (token.type == LexerTokenType.OPERATOR && token.text.equals("\\")) {
                    quoteEscapeNext = true;
                } else if (token.type == LexerTokenType.OPERATOR && token.text.equals(quoteDelimiter)) {
                    // Single delimiter mode ("...", '...', `...`, /.../, etc.)
                    inQuotedString = false;
                    quoteDelimiter = null;
                    quoteOpenDelimiter = null;
                    quoteNesting = 0;
                    quoteEscapeNext = false;
                    if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral leaving quoted string");
                }
                if (!inQuotedString && inLeadingKeyQuote) {
                    leadingKeySeparator = skipKeyWhitespace(parser.tokens, parser.tokenIndex);
                    inLeadingKeyQuote = false;
                }
                continue;
            }

            if (token.type == LexerTokenType.IDENTIFIER
                    && (token.text.equals("q") || token.text.equals("qq") || token.text.equals("qx"))) {
                // Only treat as quote-like operators when a real delimiter follows.
                // Comma is a valid q delimiter: `{q,a'b,,'foo'}` is a hashref
                // whose first key is the string `a'b`. A single quoted q-string
                // followed by a trailing comma still remains a block below.
                int peekIdx = parser.tokenIndex;
                while (peekIdx < parser.tokens.size()
                        && parser.tokens.get(peekIdx).type == LexerTokenType.WHITESPACE) {
                    peekIdx++;
                }
                if (peekIdx < parser.tokens.size()) {
                    String nextText = parser.tokens.get(peekIdx).text;
                    if (nextText.equals("=>") || nextText.equals(";")
                            || nextText.equals(")") || nextText.equals("}")) {
                        // Fall through: process `q` / `qq` like any other identifier.
                    } else {
                        if (token == firstToken) {
                            firstTokenIsKeyLike = true;
                            leadingKeySeparator = -1;
                            inLeadingKeyQuote = true;
                        }
                        awaitingQuoteLikeDelimiter = true;
                        continue;
                    }
                } else {
                    awaitingQuoteLikeDelimiter = true;
                    continue;
                }
            }

            // Enter simple quoted string scanning mode. This prevents punctuation
            // inside string literals (for example ';' in "x; y") from being
            // misinterpreted as block syntax at depth 1.
            if (token.type == LexerTokenType.OPERATOR
                    && (token.text.equals("\"") || token.text.equals("'") || token.text.equals("`"))) {
                int prevIndex = parser.tokenIndex - 2;
                while (prevIndex >= currentIndex
                        && parser.tokens.get(prevIndex).type == LexerTokenType.WHITESPACE) {
                    prevIndex--;
                }
                LexerToken prevToken = prevIndex >= currentIndex ? parser.tokens.get(prevIndex) : null;

                // The closing delimiter of a quoted hash key can be reached
                // while this raw-token scan is outside string mode. Do not
                // mistake that closing quote for a new string opener; the
                // value's quote after => starts the quoted region to track.
                int beforePrevIndex = prevIndex - 1;
                while (beforePrevIndex >= currentIndex
                        && parser.tokens.get(beforePrevIndex).type == LexerTokenType.WHITESPACE) {
                    beforePrevIndex--;
                }
                int afterQuoteIndex = parser.tokenIndex;
                while (afterQuoteIndex < parser.tokens.size()
                        && parser.tokens.get(afterQuoteIndex).type == LexerTokenType.WHITESPACE) {
                    afterQuoteIndex++;
                }
                boolean closesQuotedKey = prevToken != null
                        && prevToken.type == LexerTokenType.IDENTIFIER
                        && beforePrevIndex >= currentIndex
                        && parser.tokens.get(beforePrevIndex).type == LexerTokenType.OPERATOR
                        && parser.tokens.get(beforePrevIndex).text.equals(token.text)
                        && afterQuoteIndex < parser.tokens.size()
                        && parser.tokens.get(afterQuoteIndex).text.equals("=>");
                if (closesQuotedKey) {
                    continue;
                }

                // Only treat quote as opening when context suggests a string start.
                // This avoids latching onto trailing quote tokens emitted after
                // already-parsed quoted keys/values.
                // Any identifier can be a bareword call or operator before a
                // string argument (`die "..."`, `eq '...'`, or an imported
                // sub such as `check "..."`). Do not maintain a caller-name
                // whitelist here: this scanner only needs to identify the
                // quoted token boundary so punctuation inside its contents
                // cannot affect brace balancing.
                boolean isLikelyOpeningQuote = prevToken == null
                        || prevToken.type == LexerTokenType.IDENTIFIER
                        || (prevToken.type != LexerTokenType.NUMBER
                        && prevToken.type != LexerTokenType.STRING);
                if (!isLikelyOpeningQuote) {
                    continue;
                }

                inQuotedString = true;
                inLeadingKeyQuote = token == firstToken;
                quoteDelimiter = token.text;
                quoteOpenDelimiter = token.text;
                quoteEscapeNext = false;
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral entering quoted string with delimiter " + token.text);
                continue;
            }

            // Update brace count based on token
            int oldBraceCount = braceCount;
            braceCount = switch (token.text) {
                case "{", "(", "[" -> braceCount + 1;
                case ")", "}", "]" -> braceCount - 1;
                default -> braceCount;
            };

            if (oldBraceCount != braceCount) {
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral braceCount changed from " + oldBraceCount + " to " + braceCount);
            }

            // Only check for indicators at depth 1
            if (braceCount == 1 && !token.text.matches("[{(\\[)}\\]]")) {
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral checking token '" + token.text + "' at depth 1");

                boolean afterLeadingKey = parser.tokenIndex - 1 == leadingKeySeparator;
                switch (token.text) {
                    case "=>" -> hasHashIndicator |= afterLeadingKey;
                    case ";" -> {
                        // Semicolon is a definitive block indicator
                        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral found ; (block indicator)");
                        hasBlockIndicator = true;
                    }
                    case "=" -> {
                        // Some lexer paths split fat-comma `=>` into separate `=` and `>` tokens.
                        // In that case this is a hash key/value separator, not assignment.
                        if (parser.tokenIndex < parser.tokens.size()) {
                            LexerToken nextToken = parser.tokens.get(parser.tokenIndex);
                            if (nextToken.text.equals(">")) {
                                hasHashIndicator |= afterLeadingKey;
                                break;
                            }
                        }

                        // Assign is a block indicator, but be more conservative
                        // Look at the tokens we've seen to determine if this might be a q-string pattern
                        boolean isQStringDelimiter = false;
                        // Look back at the tokens we've processed to see if we recently saw a quote-like operator
                        int searchIndex = parser.tokenIndex - 1;
                        while (searchIndex >= currentIndex && searchIndex < parser.tokens.size()) {
                            LexerToken checkToken = parser.tokens.get(searchIndex);
                            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral checking token '" + checkToken.text + "' at index " + searchIndex);
                            if (checkToken.type == LexerTokenType.IDENTIFIER && ParsePrimary.isIsQuoteLikeOperator(checkToken.text)) {
                                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral found = after quote-like operator '" + checkToken.text + "', treating as q-string delimiter");
                                isQStringDelimiter = true;
                                break;
                            }
                            // If we hit a meaningful token that's not a quote-like operator, stop searching
                            if (checkToken.type != LexerTokenType.OPERATOR || !checkToken.text.equals("=")) {
                                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral stopping search at token '" + checkToken.text + "'");
                                break;
                            }
                            searchIndex--;
                        }

                        // Also check if this looks like an assignment by looking at the next token
                        boolean looksLikeAssignment = false;
                        if (parser.tokenIndex < parser.tokens.size()) {
                            LexerToken nextToken = parser.tokens.get(parser.tokenIndex);
                            // Assignment would be followed by a variable, number, string, or expression
                            if (nextToken.type == LexerTokenType.IDENTIFIER &&
                                    (nextToken.text.startsWith("$") || nextToken.text.startsWith("@") || nextToken.text.startsWith("%"))) {
                                looksLikeAssignment = true;
                            } else if (nextToken.type == LexerTokenType.NUMBER || nextToken.type == LexerTokenType.STRING) {
                                looksLikeAssignment = true;
                            }
                        }

                        if (!isQStringDelimiter && looksLikeAssignment) {
                            // This looks like an assignment
                            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral found = (block indicator)");
                            hasBlockIndicator = true;
                        } else {
                            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral found = but not treating as block indicator (q-string or not assignment-like)");
                        }
                    }
                    case "," -> sawCommaAtDepth1 |= afterLeadingKey;
                    case "for", "while", "if", "unless", "until", "foreach", "my", "our", "say", "print", "local" -> {
                        // Check if this is a hash key (followed by =>) or statement modifier
                        LexerToken nextToken = TokenUtils.peek(parser);
                        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral found keyword '" + token.text + "', next token: '" + nextToken.text + "'");
                        // If we've already seen a fat-comma hash indicator at depth 1,
                        // keep preferring hash interpretation. This avoids false block
                        // classification when keyword-like words leak from quoted payload.
                        if ((!hasHashIndicator || nextToken.text.equals("("))
                                && !nextToken.text.equals("=>") && !nextToken.text.equals(",")) {
                            // Statement modifier - definitive block indicator
                            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral found statement modifier (block indicator)");
                            hasBlockIndicator = true;
                        } else {
                            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral keyword followed by => or , (possible hash key)");
                        }
                    }
                    default -> {
                        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral token '" + token.text + "' not a special indicator");
                    }
                }
            } else if (braceCount == 1) {
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral skipping bracket token '" + token.text + "' at depth 1");
            }

            // Early exit if we have definitive evidence
            if (hasBlockIndicator) {
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral EARLY EXIT - block indicator found, returning FALSE");
                parser.tokenIndex = currentIndex;
                return false;
            }

            if (braceCount == 0) {
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral braceCount reached 0, exiting loop");
            }
        }

        parser.tokenIndex = currentIndex;

        // Decision logic:
        // - A fat comma immediately after the first simple key selects a hash
        // - If we found block indicators, it's a block
        // - Empty {} is a hash ref
        // - If first token is % or @ (sigil) and no block indicators, it's a hash
        //   e.g., { %hash }, { @array }, { %{$ref} }
        // - Otherwise, default to block (safer when parsing is incomplete)
        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral FINAL DECISION - hasHashIndicator:" + hasHashIndicator +
                " hasBlockIndicator:" + hasBlockIndicator + " hasContent:" + hasContent + " firstTokenIsSigil:" + firstTokenIsSigil);

        if (hasHashIndicator) {
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral RESULT: TRUE - hash indicator found");
            return true;
        } else if (hasBlockIndicator) {
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral RESULT: FALSE - block indicator found");
            return false;
        } else if (!hasContent) {
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral RESULT: TRUE - empty {} is hash ref");
            return true; // Empty {} is a hash ref
        } else if (firstTokenIsSigil) {
            // { %hash } or { @array } or { %{$ref} } - treat as hash constructor
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral RESULT: TRUE - starts with sigil (% or @)");
            return true;
        } else if (firstTokenIsKeyLike && sawCommaAtDepth1) {
            // `{ 'a', 'b' }`, `{ 1, 2 }`, `{ foo, 1 }` — first token is a
            // hash-key-shaped thing (string/number/bareword, not a block
            // keyword), followed by a comma.  Real Perl treats this as a
            // hashref constructor.  `;` would have triggered hasBlockIndicator
            // and exited above, so we know there is no statement separator.
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral RESULT: TRUE - first token key-like + comma at depth 1");
            return true;
        } else if (firstTokenIsQword) {
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral RESULT: TRUE - qword list hash constructor");
            return true;
        } else if (parser.insideBracedDereference) {
            // Inside %{...}, inner {} should default to hash constructor, not block.
            // Perl 5 sets PL_expect = XTERM after %{, making the next { a hash constructor.
            // Example: %{ {map { $_ => 1 } @_} } — inner {} is a hashref.
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral RESULT: TRUE - inside braced dereference context");
            return true;
        } else {
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("isHashLiteral RESULT: FALSE - default for ambiguous case (assuming block)");
            return false; // Default: assume block when we can't determine
        }
    }

    public static void parseStatementTerminator(Parser parser) {
        if (parser.deferHeredocAfterCodeReference && peek(parser).text.equals(";")) {
            consume(parser);
            parser.deferHeredocAfterCodeReference = false;
            parser.deferHeredocProcessing = false;
            return;
        }
        LexerToken token = peek(parser);
        if (token.type == LexerTokenType.NEWLINE
                && parser.deferHeredocProcessing
                && !parser.getHeredocNodes().isEmpty()) {
            // A heredoc body starts at this physical newline. Leave it for
            // the next statement's normal whitespace pass after the current
            // expression has finished parsing.
            if (parser.deferHeredocAfterCodeReference) {
                parser.deferHeredocAfterCodeReference = false;
                parser.deferHeredocProcessing = false;
            }
            return;
        }
        if (token.type != LexerTokenType.EOF && !token.text.equals("}") && !token.text.equals(";")) {
            // If the next token starts on a new line, an incomplete expression
            // on the preceding line is the actual syntax error location.
            int errorIndex = parser.tokenIndex;
            if (errorIndex > 1 && parser.tokens.get(errorIndex - 1).type == LexerTokenType.NEWLINE) {
                errorIndex -= 2;
            }
            parser.throwError(errorIndex, "syntax error");
        }
        if (token.text.equals(";")) {
            consume(parser);
        }
    }

    /**
     * If {@code expression} is an assignment whose left side is a `my`
     * declaration (e.g. {@code my $x = EXPR} or {@code my @w = LIST}), return
     * the bare `my` declaration node. Callers use this to hoist the `my` out
     * of a statement-modifier body so the variable is visible in the enclosing
     * scope, matching perl's semantics for
     * {@code my @x = EXPR for LIST} / {@code my $x = EXPR while COND}.
     *
     * Returns null if no hoist is applicable. Does not mutate {@code expression}
     * — the caller is responsible for rewriting it.
     */
    private static Node hoistMyFromAssignment(Node expression) {
        if (expression instanceof BinaryOperatorNode assignNode
                && assignNode.operator.equals("=")
                && assignNode.left instanceof OperatorNode myNode
                && myNode.operator.equals("my")) {
            return myNode;
        }
        return null;
    }

    private static void validateFunctionParametersHint(Parser parser, int tokenIndex) {
        if (parser.getKeywordPlugin("fun") == null) return;
        RuntimeScalar hint = HintHashRegistry.getCompileTimeHintCell(
                "Function::Parameters/config");
        if (hint == null
                || org.perlonjava.runtime.runtimetypes.RuntimeScalarType.isReference(hint)) {
            parser.markMalformedFunctionParametersConfigWarning(null);
            return;
        }
        if (!parser.markMalformedFunctionParametersConfigWarning(hint)) return;
        String message = "Function::Parameters: $^H{'Function::Parameters/config'} is not a reference; skipping: "
                + hint;
        WarnDie.warnWithCategoryFromCode(new RuntimeScalar(message),
                new RuntimeScalar(parser.ctx.errorUtil.warningLocation(tokenIndex)),
                "Function::Parameters", parser.ctx.symbolTable.getWarningBitsString());
    }

    /**
     * Hoist top-level {@code my} assignments out of a foreach statement-modifier
     * list. Perl keeps those lexicals visible in the enclosing scope:
     * {@code s/foo/bar/ for (my $x = $y), (my $z = $w); print $x}.
     */
    private static Node hoistMyAssignmentsFromForeachList(
            Node modifierExpression, List<Node> hoistedMyDecls, int tokenIndex) {
        if (modifierExpression instanceof ListNode listNode) {
            boolean changed = false;
            List<Node> rewrittenElements = new ArrayList<>();
            for (Node element : listNode.elements) {
                Node rewritten = rewriteMyAssignmentForHoist(element, hoistedMyDecls, tokenIndex);
                rewrittenElements.add(rewritten);
                if (rewritten != element) {
                    changed = true;
                }
            }
            if (!changed) {
                return modifierExpression;
            }
            ListNode rewrittenList = new ListNode(rewrittenElements, listNode.getIndex());
            rewrittenList.handle = listNode.handle;
            return rewrittenList;
        }

        return rewriteMyAssignmentForHoist(modifierExpression, hoistedMyDecls, tokenIndex);
    }

    private static Node rewriteMyAssignmentForHoist(
            Node candidate, List<Node> hoistedMyDecls, int tokenIndex) {
        if (candidate instanceof BinaryOperatorNode assignNode
                && assignNode.operator.equals("=")
                && assignNode.left instanceof OperatorNode myNode
                && myNode.operator.equals("my")) {
            hoistedMyDecls.add(myNode);
            return new BinaryOperatorNode("=", myNode.operand, assignNode.right, tokenIndex);
        }
        return candidate;
    }

    /**
     * Handle statement modifiers (if/unless) with my/our/state declarations.
     * For "my $x = EXPR if COND", the variable must be declared even when condition is false.
     * For "our $x = EXPR unless COND", the variable must be declared before evaluating COND.
     * Uses comma operator to declare variable in current scope: (my $x, COND && ($x = EXPR))
     * This avoids creating a new scope (which BlockNode would do).
     *
     * @param expression          The main expression (e.g., my $x = shift)
     * @param modifierExpression  The condition expression
     * @param operator            "&&" for if, "||" for unless
     * @param tokenIndex          Token index for error reporting
     * @return Transformed AST node
     */
    private static Node handleStatementModifierWithMy(Node expression, Node modifierExpression,
                                                       String operator, int tokenIndex) {
        // Check for bare my()/state()/our() in conditional - error since Perl 5.30 (RT #133543)
        // Only error when the condition is a compile-time constant that makes my() never execute.
        // Runtime conditions like "my $x if @_" are valid (unusual but legal Perl).
        if (expression instanceof OperatorNode opNode) {
            String op = opNode.operator;
            if (op.equals("my") || op.equals("state") || op.equals("our")) {
                RuntimeScalar condVal = ConstantFoldingVisitor.getConstantValue(modifierExpression);
                if (condVal != null) {
                    boolean wouldNeverExecute = switch (operator) {
                        case "&&" -> !condVal.getBoolean();  // "my $x if 0" → never executes
                        case "||" -> condVal.getBoolean();    // "my $x unless 1" → never executes
                        default -> false;
                    };
                    if (wouldNeverExecute) {
                        throw new PerlCompilerException(
                                "This use of my() in false conditional is no longer allowed");
                    }
                }
            }
        }

        // Check if expression is an assignment with my/our/state on the left side
        if (expression instanceof BinaryOperatorNode assignNode && assignNode.operator.equals("=")) {
            Node left = assignNode.left;
            // Check if left side is a 'my', 'our', or 'state' declaration
            if (left instanceof OperatorNode myNode &&
                    (myNode.operator.equals("my") || myNode.operator.equals("our") || myNode.operator.equals("state"))) {
                // Keep the state initializer attached to its declaration. The
                // state-init operation owns the once-only guard; splitting it
                // into a declaration and a regular assignment would run the
                // initializer again on every selected call.
                if (myNode.operator.equals("state")) {
                    return new BinaryOperatorNode(operator, modifierExpression, expression, tokenIndex);
                }

                // Transform: my $x = EXPR if COND
                // Into: (my $x, COND && ($x = EXPR))
                // The comma operator evaluates both in the current scope (no new scope created)
                // This ensures $x is declared even when condition is false

                // Extract the variable being declared
                Node variable = myNode.operand;

                // Create the assignment without 'my': $x = EXPR
                Node plainAssignment = new BinaryOperatorNode("=", variable, assignNode.right, tokenIndex);

                // Create the conditional: COND && ($x = EXPR) or COND || ($x = EXPR)
                Node conditional = new BinaryOperatorNode(operator, modifierExpression, plainAssignment, tokenIndex);

                // Use comma operator: (my $x, conditional)
                // ListNode in statement context acts as comma operator
                return new ListNode(List.of(left, conditional), tokenIndex);
            }
        }

        // No 'my' declaration, use simple short-circuit
        return new BinaryOperatorNode(operator, modifierExpression, expression, tokenIndex);
    }

    /** Report Perl's recovery diagnostic for a disabled apostrophe format name. */
    private static void throwDisabledLeadingApostropheFormatError(Parser parser) {
        int quoteIndex = parser.tokenIndex;
        int lineStart = quoteIndex;
        while (lineStart < parser.tokens.size() && parser.tokens.get(lineStart).type != LexerTokenType.NEWLINE) {
            lineStart++;
        }
        if (lineStart >= parser.tokens.size()) {
            return;
        }
        lineStart = Whitespace.skipWhitespace(parser, lineStart + 1, parser.tokens);
        int end = lineStart;
        while (end < parser.tokens.size() && !parser.tokens.get(end).text.equals("'")) {
            end++;
        }
        if (end >= parser.tokens.size()) {
            return;
        }
        StringBuilder near = new StringBuilder();
        for (int i = lineStart; i <= end; i++) {
            near.append(parser.tokens.get(i).text);
        }
        var location = parser.ctx.errorUtil.getSourceLocationAccurate(lineStart);
        var start = parser.ctx.errorUtil.getSourceLocationAccurate(quoteIndex);
        String message = "syntax error at " + location.fileName() + " line " + location.lineNumber()
                + ", near \"" + near + "\"\n"
                + "  (Might be a runaway multi-line '' string starting on line " + start.lineNumber() + ")\n";
        throw new PerlCompilerException(message);
    }
}
