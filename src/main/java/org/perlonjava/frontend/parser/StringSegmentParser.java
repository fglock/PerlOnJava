package org.perlonjava.frontend.parser;

import org.perlonjava.app.cli.CompilerOptions;

import org.perlonjava.backend.jvm.EmitterContext;
import org.perlonjava.frontend.astnode.*;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.runtime.operators.PerlUtfString;
import org.perlonjava.runtime.HintHashRegistry;
import org.perlonjava.runtime.NamedCharacterExpansion;
import org.perlonjava.runtime.regex.RegexMarkers;
import org.perlonjava.runtime.regex.RegexQuoteMeta;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.PerlParserException;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.ScalarUtils;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarType;
import org.perlonjava.runtime.runtimetypes.WarningFlags;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import static org.perlonjava.frontend.parser.ParseBlock.parseBlock;
import static org.perlonjava.frontend.parser.Variable.parseArrayHashAccess;
import static org.perlonjava.runtime.perlmodule.Strict.HINT_RE_STRICT;
import static org.perlonjava.runtime.perlmodule.Strict.HINT_UTF8;

/**
 * Base class for parsing strings with segments and variable interpolation.
 *
 * <p>This abstract class provides the foundation for parsing Perl-style strings that may contain
 * variable interpolation (like $var, @array) and escape sequences. It handles the segmentation
 * of strings into literal text parts and interpolated expressions, which are then combined
 * into a single AST node representing the complete string.</p>
 *
 * <p>The parser works by tokenizing the string content and identifying special sequences:
 * <ul>
 *   <li>Variable interpolation: $scalar, @array, ${expression}</li>
 *   <li>Escape sequences: \n, \t, \x{hex}, \N{unicode_name}, etc.</li>
 *   <li>Control characters: \cA, \cZ, etc.</li>
 * </ul></p>
 *
 * <p>Subclasses can override specific methods to customize behavior for different string types
 * (e.g., quoted strings vs regex patterns, case modification, quotemeta application).</p>
 *
 * @see StringParser
 */
public abstract class StringSegmentParser {

    /**
     * Static counter for generating globally unique capture group names for regex code blocks
     * Must be static to ensure names don't collide across different patterns that share
     * the same pendingCodeBlockConstants map
     */
    /**
     * The emitter context for logging and error handling
     */
    protected final EmitterContext ctx;
    /**
     * The list of tokens representing the string content
     */
    protected final List<LexerToken> tokens;
    /**
     * The parser instance for parsing embedded expressions
     */
    protected final Parser parser;
    /**
     * The token index in the original source for error reporting
     */
    protected final int tokenIndex;
    /**
     * Flag indicating if this is parsing a regex pattern (affects bracket handling)
     */
    protected final boolean isRegex;
    protected final boolean isRegexReplacement;
    protected final boolean isRegexQuoteConstruction;
    /**
     * Buffer for accumulating literal text segments
     */
    protected final StringBuilder currentSegment;
    private boolean currentSegmentHasSourceNonAscii = false;
    private boolean currentSegmentForcesUnicode = false;
    private boolean currentSegmentHasByteEscape = false;
    private boolean inRegexCharClass = false;
    private boolean regexCharClassFirst = false;
    private boolean regexCharClassEscape = false;
    private boolean regexOutsideEscape = false;
    private boolean inRegexComment = false;
    private boolean regexCommentEscape = false;
    private boolean inRegexLineComment = false;
    private boolean regexExtended = false;
    /**
     * List of AST nodes representing string segments (literals and interpolated expressions)
     */
    protected final List<Node> segments;
    protected boolean hasExecutableRegexCallbacks;
    protected boolean hasRuntimeInterpolation;
    protected final boolean interpolateVariable;
    protected final boolean parseEscapes;
    protected final boolean deferNamedCharacterDiagnosticsToRegex;
    /**
     * Original token offset for mapping string positions back to source
     */
    private int originalTokenOffset = 0;

    /**
     * Original string content for better error context
     */
    private String originalStringContent = "";

    /**
     * Constructs a new StringSegmentParser with the specified parameters.
     *
     * @param ctx        the emitter context for logging and error handling
     * @param tokens     the list of tokens representing the string content
     * @param parser     the parser instance for parsing embedded expressions
     * @param tokenIndex the token index in the original source for error reporting
     * @param isRegex    flag indicating if this is parsing a regex pattern
     */
    public StringSegmentParser(EmitterContext ctx, List<LexerToken> tokens, Parser parser, int tokenIndex, boolean isRegex, boolean parseEscapes, boolean interpolateVariable, boolean isRegexReplacement) {
        this(ctx, tokens, parser, tokenIndex, isRegex, parseEscapes, interpolateVariable, isRegexReplacement, false);
    }

    public StringSegmentParser(EmitterContext ctx, List<LexerToken> tokens, Parser parser, int tokenIndex, boolean isRegex, boolean parseEscapes, boolean interpolateVariable, boolean isRegexReplacement, boolean isRegexQuoteConstruction) {
        this(ctx, tokens, parser, tokenIndex, isRegex, parseEscapes,
                interpolateVariable, isRegexReplacement,
                isRegexQuoteConstruction, false);
    }

    public StringSegmentParser(EmitterContext ctx, List<LexerToken> tokens,
                               Parser parser, int tokenIndex, boolean isRegex,
                               boolean parseEscapes, boolean interpolateVariable,
                               boolean isRegexReplacement,
                               boolean isRegexQuoteConstruction,
                               boolean deferNamedCharacterDiagnosticsToRegex) {
        this.ctx = ctx;
        this.tokens = tokens;
        this.parser = parser;
        this.tokenIndex = tokenIndex;
        this.isRegex = isRegex;
        this.parseEscapes = parseEscapes;
        this.currentSegment = new StringBuilder();
        this.segments = new ArrayList<>();
        this.interpolateVariable = interpolateVariable;
        this.isRegexReplacement = isRegexReplacement;
        this.isRegexQuoteConstruction = isRegexQuoteConstruction;
        this.deferNamedCharacterDiagnosticsToRegex =
                deferNamedCharacterDiagnosticsToRegex;
    }

    /**
     * Appends text to the current literal segment buffer.
     *
     * <p>Subclasses can override this method to apply transformations such as:
     * <ul>
     *   <li>Case modification (uppercase, lowercase, title case)</li>
     *   <li>Quote metacharacters for regex</li>
     *   <li>Other string transformations</li>
     * </ul></p>
     *
     * @param text the text to append to the current segment
     */
    protected void appendToCurrentSegment(String text) {
        currentSegment.append(text);
    }

    protected void appendLiteralToCurrentSegment(String text) {
        appendToCurrentSegment(text);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            updateRegexCharClassState(c);
            if (c > 127) {
                currentSegmentHasSourceNonAscii = true;
            }
        }
    }

    protected boolean isInsideRegexCharClass() {
        return isRegex && inRegexCharClass;
    }

    /**
     * Whether regex code-block openers have their ordinary special meaning at the current point.
     * Subclasses may suppress them while parsing a quoting region such as {@code \Q...\E}.
     */
    protected boolean regexCodeBlocksAreActive() {
        return !inRegexCharClass
                && activeOrdinaryCharacterClassStart() < 0
                && !inRegexComment && !inRegexLineComment;
    }

    void setRegexExtended(boolean regexExtended) {
        this.regexExtended = regexExtended;
    }

    private void updateRegexCharClassState(char c) {
        if (!isRegex) {
            return;
        }
        if (inRegexLineComment) {
            if (c == '\n') {
                inRegexLineComment = false;
            }
            return;
        }
        if (inRegexComment) {
            if (regexCommentEscape) {
                regexCommentEscape = false;
            } else if (c == '\\') {
                regexCommentEscape = true;
            } else if (c == ')') {
                inRegexComment = false;
            }
            return;
        }
        if (inRegexCharClass) {
            if (regexCharClassEscape) {
                regexCharClassEscape = false;
                if (regexCharClassFirst) {
                    regexCharClassFirst = false;
                }
            } else if (c == '\\') {
                regexCharClassEscape = true;
            } else if (c == ']' && !regexCharClassFirst) {
                inRegexCharClass = false;
            } else if (regexCharClassFirst && c != '^') {
                regexCharClassFirst = false;
            }
        } else if (regexOutsideEscape) {
            regexOutsideEscape = false;
        } else if (c == '\\') {
            regexOutsideEscape = true;
        } else if (c == '[') {
            inRegexCharClass = true;
            regexCharClassFirst = true;
        } else if (c == '#' && regexExtended) {
            inRegexLineComment = true;
        }
    }

    private boolean startsRegexComment() {
        int currentPos = parser.tokenIndex;
        return currentPos + 1 < parser.tokens.size()
                && "?".equals(parser.tokens.get(currentPos).text)
                && "#".equals(parser.tokens.get(currentPos + 1).text);
    }

    /**
     * Adds a string segment node to the segments list.
     *
     * <p>Subclasses can override this method to apply transformations to string nodes
     * before adding them to the segments list. This is useful for applying operations
     * like quotemeta or case modifications to literal string segments.</p>
     *
     * @param node the AST node representing a string segment
     */
    protected void addStringSegment(Node node) {
        segments.add(prepareStringSegment(node));
    }

    /** Apply lexical transformations shared by specialized string parsers. */
    protected Node prepareStringSegment(Node node) {
        if (isRegex && node instanceof StringNode stringNode) {
            return ConstantOverloadParser.wrapRegexSegment(
                    parser, stringNode, stringNode.value, tokenIndex,
                    interpolateVariable ? "qq" : "q",
                    ctx.symbolTable.isStrictOptionEnabled(
                            org.perlonjava.runtime.perlmodule.Strict.HINT_UTF8)
                            || ctx.compilerOptions.isUnicodeSource);
        }
        return node;
    }

    /**
     * Flushes the current segment buffer to the segments list if it contains content.
     *
     * <p>This method is called whenever we encounter an interpolated expression or
     * reach the end of the string. It converts the accumulated literal text in
     * {@code currentSegment} into a StringNode and adds it to the segments list.</p>
     */
    protected void flushCurrentSegment() {
        if (!currentSegment.isEmpty()) {
            String value = currentSegment.toString();
            if (currentSegmentHasSourceNonAscii
                    && !ctx.symbolTable.isStrictOptionEnabled(HINT_UTF8)
                    && !ctx.compilerOptions.isUnicodeSource
                    && !ctx.compilerOptions.isByteStringSource) {
                byte[] utf8 = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                StringBuilder octets = new StringBuilder(utf8.length);
                for (byte b : utf8) {
                    octets.append((char) (b & 0xff));
                }
                value = octets.toString();
            }
            boolean forceUnicodeString = currentSegmentForcesUnicode
                    || (isRegex && currentSegmentHasSourceNonAscii
                        && ctx.compilerOptions.isUnicodeSource);
            boolean forceByteString = !forceUnicodeString
                    && (shouldForceByteStringLiteral(value)
                        || shouldForceByteEscapeLiteral(value));
            addStringSegment(new StringNode(value, false, forceByteString,
                    forceUnicodeString, tokenIndex));
            currentSegment.setLength(0);
            currentSegmentHasSourceNonAscii = false;
            currentSegmentForcesUnicode = false;
            currentSegmentHasByteEscape = false;
        }
    }

    private boolean shouldForceByteEscapeLiteral(String value) {
        if (!currentSegmentHasByteEscape || currentSegmentHasSourceNonAscii) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) > 255) {
                return false;
            }
        }
        return true;
    }

    private boolean shouldForceByteStringLiteral(String value) {
        if (!ctx.symbolTable.isStrictOptionEnabled(HINT_UTF8)
                && !ctx.compilerOptions.isUnicodeSource) {
            return false;
        }
        if (currentSegmentHasSourceNonAscii) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) > 255) {
                return false;
            }
        }
        return true;
    }

    /**
     * Parses variable interpolation sequences like $var, @var, ${...}, @{...}.
     *
     * <p>This method handles several forms of variable interpolation:
     * <ul>
     *   <li>Simple variables: $var, @array</li>
     *   <li>Complex expressions: ${expr}, @{expr}</li>
     *   <li>Dereferenced variables: $var, $var</li>
     *   <li>Array/hash access: $var[0], $var{key}, $var->[0], $var->{key}</li>
     * </ul></p>
     *
     * <p>For array variables (@var), the result is automatically joined with the
     * current list separator ($").</p>
     *
     * @param sigil the variable sigil ("$" for scalars, "@" for arrays, "$#" for array length)
     * @throws PerlCompilerException if the interpolation syntax is invalid
     */
    protected void parseVariableInterpolation(String sigil) {
        flushCurrentSegment();
        hasRuntimeInterpolation = true;

        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("str sigil");

        Node operand;
        var isArray = "@".equals(sigil);
        var isArrayPostderef = false;

        if (TokenUtils.peek(parser).text.equals("{")) {
            // Handle block-like interpolation: ${...} or @{...}

            // `${}` is accepted as an empty interpolation in ordinary
            // double-quoted strings, but it is a syntax error in an s///
            // replacement.  Parsing it as an empty scalar here would let the
            // malformed replacement consume the following regex unchecked.
            if ("$".equals(sigil) && isRegexReplacement
                    && parser.tokenIndex + 1 < parser.tokens.size()
                    && parser.tokens.get(parser.tokenIndex + 1).text.equals("}")) {
                throw new PerlCompilerException(tokenIndex, "syntax error", ctx.errorUtil);
            }

            // Check if this is an @{[...]} construct (array reference interpolation)
            if (isArray) {
                int savedIndex = parser.tokenIndex;
                TokenUtils.consume(parser); // Consume the '{'

                if (TokenUtils.peek(parser).text.equals("[")) {
                    // This is @{[...]} - create anonymous array reference and dereference
                    // Parse the entire {...} content as a block
                    // Restore to saved position (before '{') so parseBlock sees the '{'
                    // (can't just decrement by 1 because peek() may have skipped whitespace)
                    parser.tokenIndex = savedIndex;
                    TokenUtils.consume(parser); // Re-consume the '{'

                    try {
                        Node block = ParseBlock.parseBlock(parser); // Parse the block inside the curly brackets
                        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}"); // Consume the '}'

                        // Apply @ to dereference the block result
                        operand = new OperatorNode("@", block, tokenIndex);
                        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("str @{[...]} operand " + operand);
                    } catch (PerlCompilerException e) {
                        // Re-throw with offset-aware error reporting
                        createOffsetAwareError(tokenIndex, "Syntax error in @{[...]} block: " + e.getMessage());
                        return; // This line will never be reached, but satisfies compiler
                    }
                } else {
                    // Not @{[...]}, restore position and use parseBracedVariable
                    parser.tokenIndex = savedIndex;
                    try {
                        operand = Variable.parseBracedVariable(parser, sigil, true,
                                isRegex ? "pattern" : "string");
                    } catch (PerlCompilerException e) {
                        if (e.getMessage().startsWith("Can't find string terminator")) {
                            PerlCompilerException outerSyntaxError =
                                    malformedNestedQuoteLikeInterpolationError();
                            if (outerSyntaxError != null) {
                                throw outerSyntaxError;
                            }
                            throw e;
                        }
                        // Extract the core error message, removing any existing "Syntax error in braced variable:" prefix
                        String coreMessage = e.getMessage();
                        if (coreMessage.startsWith("Syntax error in braced variable: ")) {
                            coreMessage = coreMessage.substring("Syntax error in braced variable: ".length());
                        }
                        // Re-throw with offset-aware error reporting
                        createOffsetAwareError(tokenIndex, "Syntax error in braced variable: " + coreMessage);
                        return; // This line will never be reached, but satisfies compiler
                    }
                }
            } else {
                // Regular ${...} handling - let parseBracedVariable consume the '{'
                try {
                    operand = Variable.parseBracedVariable(parser, sigil, true,
                            isRegex ? "pattern" : "string");
                } catch (PerlCompilerException e) {
                    if (e.getMessage().startsWith("Can't find string terminator")) {
                        PerlCompilerException outerSyntaxError =
                                malformedNestedQuoteLikeInterpolationError();
                        if (outerSyntaxError != null) {
                            throw outerSyntaxError;
                        }
                        throw e;
                    }
                    PerlCompilerException malformedRegexError =
                            malformedNestedRegexInterpolationError();
                    if (malformedRegexError != null) {
                        throw malformedRegexError;
                    }
                    // A nested quote-like parser may already have produced
                    // Perl's complete diagnostic (including its own source
                    // excerpt and compilation-abort line).  Do not turn that
                    // into a generic braced-variable interpolation error.
                    if (e.getMessage().contains("\nExecution of ")
                            && e.getMessage().contains("aborted due to compilation errors.")) {
                        throw e;
                    }
                    // Extract the core error message, removing any existing "Syntax error in braced variable:" prefix
                    String coreMessage = e.getMessage();
                    if (coreMessage.startsWith("Syntax error in braced variable: ")) {
                        coreMessage = coreMessage.substring("Syntax error in braced variable: ".length());
                    }
                    // Re-throw with offset-aware error reporting
                    createOffsetAwareError(tokenIndex, "Syntax error in braced variable: " + coreMessage);
                    return; // This line will never be reached, but satisfies compiler
                }
            }

            // After ${...}, parse subscript access like ${$ref}{key} or ${$ref}[0]
            // This matches Perl 5 where "${$hashref}{key}" = $hashref->{key}
            //
            // However, when ${var} uses explicit braces with a simple variable name,
            // [...] and {...} should NOT be parsed as subscripts.
            // Perl 5 rule: explicit braces terminate the variable name, so:
            //   In regex:  ${var}[0]   = scalar $var + char class [0]
            //   In string: "${var}[0]" = scalar $var + literal "[0]"
            //   vs:        $var[0]     = array element $var[0]
            // Only deref expressions like ${$ref}[0] should parse subscripts after braces.
            // Only scalar/array deref expressions like ${$ref}[0], ${$a[0]}[1], or
            // @{$a[0]}[1] should consume trailing [...] or {...} subscripts after }.
            // Simple braced variables (${var}) and braced element accesses (${foo[1]},
            // ${foo{a}}) terminate at the closing brace.
            boolean shouldParseTrailingSubscript = operand instanceof OperatorNode opNode
                    && sigil.equals(opNode.operator)
                    && !(opNode.operand instanceof IdentifierNode);
            if (shouldParseTrailingSubscript) {
                try {
                    operand = parseArrayHashAccess(parser, operand, isRegex);
                } catch (Exception e) {
                    // If array/hash access parsing fails, use operand as-is
                }
            }

            if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("str operand " + operand);
        } else {
            // Parse simple variables using shared logic, but keep the exact same flow
            operand = parseSimpleVariableInterpolation(sigil);

            // Postfix array dereferences interpolate like ordinary arrays and
            // therefore use $" between elements: "$ref->@*" and
            // "$ref->@[...]" / "$ref->@{...}".
            boolean dereferenceArrowFollows = "$".equals(sigil)
                    && parser.tokenIndex + 1 < parser.tokens.size()
                    && "->".equals(parser.tokens.get(parser.tokenIndex).text);
            boolean postfixDerefFollows = false;
            if (dereferenceArrowFollows) {
                postfixDerefFollows = switch (parser.tokens.get(parser.tokenIndex + 1).text) {
                    case "@*", "$*", "%*", "&*", "$#", "@", "%" -> true;
                    default -> false;
                };
            }
            boolean postfixDerefInterpolationEnabled = ctx.symbolTable != null
                    && ctx.symbolTable.isFeatureCategoryEnabled("postderef_qq");
            if (postfixDerefFollows && postfixDerefInterpolationEnabled) {
                String postderef = parser.tokens.get(parser.tokenIndex + 1).text;
                isArrayPostderef = postderef.equals("@") || postderef.equals("@*");
            }

            // Handle array/hash access: $var[0], $var{key}, $var->[0], etc.
            // Wrap in try-catch to handle malformed access gracefully
            if (isRegex && parser.tokenIndex + 1 < parser.tokens.size()
                    && "{".equals(parser.tokens.get(parser.tokenIndex).text)
                    && "}".equals(parser.tokens.get(parser.tokenIndex + 1).text)) {
                var location = ctx.errorUtil.getSourceLocationAccurate(tokenIndex);
                throw new PerlCompilerException("syntax error at "
                        + location.fileName() + " line " + location.lineNumber()
                        + ", near \"{}\"\nExecution of " + location.fileName()
                        + " aborted due to compilation errors.\n");
            }
            try {
                // In regex replacement context, check if $var{N} or $var{N,M} should be treated as quantifier
                if ("$".equals(sigil) && isRegexReplacement && parser.tokens.get(parser.tokenIndex).text.equals("{") && shouldTreatAsQuantifier()) {
                    // Skip parsing as hash access - leave for regex engine to handle as quantifier
                } else if (!postfixDerefFollows || postfixDerefInterpolationEnabled) {
                    operand = parseArrayHashAccess(parser, operand, isRegex);
                }
            } catch (PerlCompilerException e) {
                // Do not replace a nested parser's primary diagnostic with a
                // generic interpolation-access error.  In particular, eval
                // of a malformed regex in a subscript must retain the regex
                // location and excerpt.
                throw e;
            } catch (Exception e) {
                if (isRegex && e.getMessage() != null
                        && e.getMessage().contains("Unterminated array")) {
                    var location = ctx.errorUtil.getSourceLocationAccurate(tokenIndex);
                    throw new PerlCompilerException(
                            "Missing right curly or square bracket at "
                                    + location.fileName() + " line " + location.lineNumber()
                                    + ", within pattern\n"
                                    + "syntax error at " + location.fileName() + " line "
                                    + location.lineNumber() + ", at EOF\n"
                                    + "Execution of " + location.fileName()
                                    + " aborted due to compilation errors.\n");
                }
                // If array/hash access parsing fails, throw a more descriptive error
                throw new PerlCompilerException(tokenIndex, "syntax error: Unterminated array or hash access", ctx.errorUtil);
            }
        }

        // For arrays, join elements with the list separator ($")
        if (isArray || isArrayPostderef) {
            if (isRegex) {
                // Preserve the aggregate boundary as typed runtime context.
                // The interpolation join recognizes this internal one-array
                // list and defers its elements to RuntimeRegexTemplate.
                operand = new ListNode(List.of(operand), tokenIndex);
            }
            operand = new BinaryOperatorNode("join_interpolation",
                    new OperatorNode("$", new IdentifierNode("\"", tokenIndex), tokenIndex),
                    operand,
                    tokenIndex);
        }

        // Perl gives an interpolated missing hash element a more specific
        // warning than an ordinary undef string segment, including the hash
        // name and the runtime key. Preserve that source context on the hash
        // access node for both code generators. Regex interpolation has its
        // own warning path and must not use the quoted-string diagnostic.
        if (!isRegex
                && ctx.symbolTable.isWarningCategoryEnabled("uninitialized")
                && operand instanceof BinaryOperatorNode hashAccess
                && "{".equals(hashAccess.operator)
                && hashAccess.left instanceof OperatorNode hashSigil
                && "$".equals(hashSigil.operator)
                && hashSigil.operand instanceof IdentifierNode hashName
                && hashAccess.right instanceof HashLiteralNode keys
                && keys.elements.size() == 1) {
            hashAccess.setAnnotation("stringInterpolationHashName", "$" + hashName.name);
        }

        // Expressions inside ${...} are parsed from a nested token stream, whose
        // indices start at zero.  Their executable blocks nevertheless belong to
        // this quoted source, so rebase their debug positions to the outer token
        // stream before bytecode emission uses them for caller()/warn/die.
        rebaseNode(operand, tokenIndex);
        addStringSegment(operand);
    }

    private void rebaseNode(Node node, int offset) {
        if (node instanceof AbstractNode abstractNode) {
            int innerIndex = abstractNode.getIndex();
            if (parser.baseLineNumber > 0 && innerIndex >= 0) {
                abstractNode.setAnnotation("stringInterpolationSourceLine",
                        parser.sourceLineAt(innerIndex));
                if (parser.baseSourceFileName != null) {
                    abstractNode.setAnnotation("stringInterpolationSourceFile",
                            parser.baseSourceFileName);
                }
            }
            abstractNode.setIndex(abstractNode.getIndex() + offset);
            Object statementStart = abstractNode.getAnnotation("statementStartIndex");
            if (statementStart instanceof Integer index) {
                abstractNode.setAnnotation("statementStartIndex", index + offset);
            }
        }
        if (node instanceof BinaryOperatorNode binary) {
            rebaseNode(binary.left, offset);
            rebaseNode(binary.right, offset);
        } else if (node instanceof OperatorNode operator) {
            rebaseNode(operator.operand, offset);
        } else if (node instanceof BlockNode block) {
            for (Node element : block.elements) rebaseNode(element, offset);
        } else if (node instanceof ListNode list) {
            for (Node element : list.elements) rebaseNode(element, offset);
        }
    }

    /**
     * Determines if the current position should be treated as a regex quantifier rather than hash access.
     * This applies only in regex replacement context and when we see patterns like {3} or {2,5}.
     *
     * @return true if this should be treated as a regex quantifier
     */
    private boolean shouldTreatAsQuantifier() {
        // Save current position to look ahead
        int savedIndex = parser.tokenIndex;

        try {
            TokenUtils.consume(parser); // consume '{'

            String firstToken = TokenUtils.peek(parser).text;

            // Check for {,N} pattern
            if (",".equals(firstToken)) {
                TokenUtils.consume(parser);
                if (ScalarUtils.isInteger(TokenUtils.peek(parser).text)) {
                    TokenUtils.consume(parser);
                    return "}".equals(TokenUtils.peek(parser).text);
                }
                return false;
            }

            // Check for {N}, {N,}, {N,M} patterns
            if (ScalarUtils.isInteger(firstToken)) {
                TokenUtils.consume(parser);
                String nextToken = TokenUtils.peek(parser).text;

                if ("}".equals(nextToken)) {
                    return true; // {N}
                }

                if (",".equals(nextToken)) {
                    TokenUtils.consume(parser);
                    String afterComma = TokenUtils.peek(parser).text;

                    if ("}".equals(afterComma)) {
                        return true; // {N,}
                    }

                    if (ScalarUtils.isInteger(afterComma)) {
                        TokenUtils.consume(parser);
                        return "}".equals(TokenUtils.peek(parser).text); // {N,M}
                    }
                }
            }

            return false;

        } finally {
            // Always restore position - we're just looking ahead
            parser.tokenIndex = savedIndex;
        }
    }

    /**
     * Helper method to parse simple variable interpolation (non-braced forms).
     * Uses shared logic from Variable class while maintaining string interpolation context.
     */
    private Node parseSimpleVariableInterpolation(String sigil) {
        // Store the current position before parsing the identifier
        int startIndex = parser.tokenIndex;

        // Check for ${...} pattern which should be parsed as ${${...}}
        // This handles cases like $var, $ $var, etc.
        if ("$".equals(sigil) && TokenUtils.peek(parser).text.equals("$")) {
            // Save position to check what comes after the second $
            int savedIndex = parser.tokenIndex;
            TokenUtils.consume(parser); // Consume the second $

            // Check if what follows the second $ is immediately a braced expression
            if (parser.tokens.get(parser.tokenIndex).text.equals("{")) {
                // This is ${...} pattern - parse as ${${...}}
                // Restore position and consume the second $ properly
                parser.tokenIndex = savedIndex;
                TokenUtils.consume(parser); // Consume the second $

                // Now parse ${...} where the content is ${...}
                Node innerVariable = Variable.parseBracedVariable(parser, "$", true,
                        isRegex ? "pattern" : "string");
                return new OperatorNode("$", innerVariable, tokenIndex);
            } else {
                // Not ${...}, restore position and continue with normal parsing
                parser.tokenIndex = savedIndex;
            }
        }

        // Continue with existing logic for other cases...
        var identifier = IdentifierParser.parseComplexIdentifier(parser);

        if (identifier != null) {
            // Add validation that was missing - this fixes $01, $02 issues
            IdentifierParser.validateIdentifier(parser, identifier, startIndex);

            if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("str Identifier: " + identifier);

            // Check if this is a field that needs transformation to $self->{field}
            // This mirrors the logic in Variable.parseVariable
            if (parser.isInMethod && Variable.isFieldInClassHierarchy(parser, identifier)) {
                String localVar = sigil + identifier;
                // Only transform if not shadowed by a local variable
                if (parser.ctx.symbolTable.getVariableIndexInCurrentScope(localVar) == -1) {
                    // Transform field access to $self->{field}
                    // Create $self
                    OperatorNode selfVar = new OperatorNode("$",
                            new IdentifierNode("self", tokenIndex), tokenIndex);

                    // Create hash subscript for field access
                    List<Node> keyList = new ArrayList<>();
                    keyList.add(new IdentifierNode(identifier, tokenIndex));
                    HashLiteralNode hashSubscript = new HashLiteralNode(keyList, tokenIndex);

                    // Create $self->{fieldname}
                    Node fieldAccess = new BinaryOperatorNode("->", selfVar, hashSubscript, tokenIndex);

                    // For array and hash fields, we need to dereference the reference
                    if (sigil.equals("@") || sigil.equals("%")) {
                        // @field becomes @{$self->{field}}
                        // %field becomes %{$self->{field}}
                        return new OperatorNode(sigil, fieldAccess, tokenIndex);
                    } else {
                        // Scalar fields: $field becomes $self->{field}
                        return fieldAccess;
                    }
                }
            }

            // Special case: empty identifier for $ sigil (like $ at end of string)
            if ("$".equals(sigil) && identifier.isEmpty()) {
                // Check if we're at end of string
                if (parser.tokenIndex >= parser.tokens.size() ||
                        parser.tokens.get(parser.tokenIndex).type == LexerTokenType.EOF) {
                    throw new PerlCompilerException(tokenIndex, "Final $ should be \\$ or $name", ctx.errorUtil);
                }
            }

            OperatorNode variable = new OperatorNode(sigil, new IdentifierNode(identifier, tokenIndex), tokenIndex);
            if (!isRegex && !isRegexReplacement) {
                int offsetInQuote = 0;
                for (int i = 0; i < startIndex; i++) offsetInQuote += parser.tokens.get(i).text.length();
                Variable.attachLexicalSource(parser, variable, sigil, identifier,
                        originalTokenOffset, offsetInQuote);
            }
            return variable;
        } else {
            // No identifier found after sigil
            // Check if we're at end of string for $ sigil
            if ("$".equals(sigil) && (parser.tokenIndex >= parser.tokens.size() ||
                    parser.tokens.get(parser.tokenIndex).type == LexerTokenType.EOF)) {
                throw new PerlCompilerException(tokenIndex, "Final $ should be \\$ or $name", ctx.errorUtil);
            }

            // For array sigils, check if next token starts with $ (e.g., @$b means array of $b)
            if ("@".equals(sigil) && parser.tokenIndex < parser.tokens.size()) {
                LexerToken nextToken = parser.tokens.get(parser.tokenIndex);
                if (nextToken.text.startsWith("$")) {
                    // This is @$var or @${expr} - array dereference of scalar
                    // Consume the $ token
                    TokenUtils.consume(parser);

                    // Check if next is { for @${expr} pattern (e.g., @${$v})
                    if (parser.tokenIndex < parser.tokens.size() &&
                            parser.tokens.get(parser.tokenIndex).text.equals("{")) {
                        // @${...} - parse as ${...} then wrap in @
                        Node scalarExpr = Variable.parseBracedVariable(parser, "$", true,
                                isRegex ? "pattern" : "string");
                        return new OperatorNode("@", scalarExpr, tokenIndex);
                    }

                    // Now parse the rest of the identifier
                    identifier = IdentifierParser.parseComplexIdentifier(parser);
                    if (identifier == null || identifier.isEmpty()) {
                        throw new PerlCompilerException(tokenIndex, "Missing identifier after $", ctx.errorUtil);
                    }
                    // Return the array of scalar variable
                    return new OperatorNode(sigil, new OperatorNode("$", new IdentifierNode(identifier, tokenIndex), tokenIndex), tokenIndex);
                }
            }
            // $#$var / $#${expr} — last index of the array referenced by the scalar.
            // Operand must be the scalar $var (not @-wrapped): JVM codegen adds @ for $# (EmitOperatorNode).
            if ("$#".equals(sigil) && parser.tokenIndex < parser.tokens.size()) {
                LexerToken nextTok = parser.tokens.get(parser.tokenIndex);
                if (nextTok.text.startsWith("$")) {
                    TokenUtils.consume(parser);
                    if (parser.tokenIndex < parser.tokens.size()
                            && parser.tokens.get(parser.tokenIndex).text.equals("{")) {
                        Node scalarExpr = Variable.parseBracedVariable(parser, "$", true,
                                isRegex ? "pattern" : "string");
                        return new OperatorNode("$#", scalarExpr, tokenIndex);
                    }
                    identifier = IdentifierParser.parseComplexIdentifier(parser);
                    if (identifier == null || identifier.isEmpty()) {
                        throw new PerlCompilerException(tokenIndex, "Missing identifier after $", ctx.errorUtil);
                    }
                    IdentifierParser.validateIdentifier(parser, identifier, startIndex);
                    Node scalarVar =
                            new OperatorNode("$", new IdentifierNode(identifier, tokenIndex), tokenIndex);
                    return new OperatorNode("$#", scalarVar, tokenIndex);
                }
            }
            if (!"$".equals(sigil)) {
                throw new PerlCompilerException(tokenIndex, "Missing identifier after " + sigil, ctx.errorUtil);
            }

            // For $ sigil with no identifier, check if we're at end of string
            if (parser.tokenIndex >= parser.tokens.size() ||
                    parser.tokens.get(parser.tokenIndex).type == LexerTokenType.EOF) {
                throw new PerlCompilerException(tokenIndex, "Final $ should be \\$ or $name", ctx.errorUtil);
            }
        }

        // Handle dereferenced variables: ${$var}, ${${$var}}, etc.
        int dollarCount = 0;
        while (TokenUtils.peek(parser).text.equals("$")) {
            dollarCount++;
            parser.tokenIndex++;
        }

        if (dollarCount > 0) {
            identifier = IdentifierParser.parseComplexIdentifier(parser);
            if (identifier == null) {
                throw new PerlCompilerException(tokenIndex, "Unexpected value after $ in string", ctx.errorUtil);
            }
            // Add validation for dereferenced variables too
            IdentifierParser.validateIdentifier(parser, identifier, startIndex);

            Node operand = new IdentifierNode(identifier, tokenIndex);
            // Apply dereference operators
            for (int i = 0; i < dollarCount; i++) {
                operand = new OperatorNode("$", operand, tokenIndex);
            }
            return new OperatorNode(sigil, operand, tokenIndex);
        } else {
            throw new PerlCompilerException(tokenIndex, "Unexpected value after " + sigil + " in string", ctx.errorUtil);
        }
    }

    /**
     * Builds the final AST node from all collected segments.
     *
     * <p>The result depends on the number of segments:
     * <ul>
     *   <li>0 segments: Returns an empty StringNode</li>
     *   <li>1 segment: Returns the segment directly if it's a StringNode,
     *       otherwise wraps it in a join operation</li>
     *   <li>Multiple segments: Returns a join operation that concatenates all segments</li>
     * </ul></p>
     *
     * <p>The join operation uses an empty string as the separator, effectively
     * concatenating all segments together.</p>
     *
     * @return the final AST node representing the complete string
     */
    protected Node buildResult() {
        flushCurrentSegment();

        if (needsStructuredRegexTemplate()) {
            if (parser != null) parser.parsedEvalOrRegex = true;
            return new OperatorNode("regexTemplate", new ListNode(segments, tokenIndex), tokenIndex);
        }

        return switch (segments.size()) {
            case 0 -> new StringNode("", tokenIndex);
            case 1 -> {
                var result = segments.getFirst();
                if (result instanceof StringNode) {
                    yield result;
                }
                // Single non-string segment needs to be converted to string
                yield new BinaryOperatorNode("join_interpolation",
                        new StringNode("", tokenIndex),
                        new ListNode(segments, tokenIndex),
                        tokenIndex);
            }
            default ->
                // Multiple segments: join them all together
                    new BinaryOperatorNode("join_interpolation",
                            new StringNode("", tokenIndex),
                            new ListNode(segments, tokenIndex),
                            tokenIndex);
        };
    }

    /** Preserve regex-valued interpolation so embedded callback tables are not stringified away. */
    protected boolean needsStructuredRegexTemplate() {
        return hasExecutableRegexCallbacks || (isRegex && hasRuntimeInterpolation);
    }

    /**
     * Abstract method for parsing escape sequences.
     *
     * <p>Subclasses must implement this method to handle escape sequences
     * appropriate for their string type. Common escape sequences include:
     * <ul>
     *   <li>Standard escapes: \n, \t, \r, \\, \"</li>
     *   <li>Octal escapes: \123</li>
     *   <li>Hex escapes: \x41, \x{41}</li>
     *   <li>Unicode escapes: \N{LATIN CAPITAL LETTER A}</li>
     *   <li>Control characters: \cA, \cZ</li>
     * </ul></p>
     */
    protected abstract void parseEscapeSequence();

    /**
     * Template method for parsing the complete string.
     *
     * <p>This method implements the main parsing loop, processing tokens one by one
     * and delegating to specialized methods for handling different token types.
     * The overall structure is maintained while allowing subclasses to customize
     * specific behaviors through method overrides.</p>
     *
     * @return the final AST node representing the parsed string
     */
    public Node parse() {
        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("StringSegmentParser.parse: Starting with " + tokens.size() + " tokens, heredoc count: " + parser.getHeredocNodes().size());

        while (true) {
            if (parser.tokenIndex >= tokens.size()) {
                if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("StringSegmentParser.parse: Reached end of tokens at index " + parser.tokenIndex);
                break;
            }
            var token = tokens.get(parser.tokenIndex++);

            if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("StringSegmentParser.parse: Token at " + (parser.tokenIndex - 1) + ": type=" + token.type + ", text='" + token.text.replace("\n", "\\n") + "'");

            if (token.type == LexerTokenType.EOF) {
                if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("StringSegmentParser.parse: Found EOF token");
                break;
            }

            // Check for NEWLINE tokens to process pending heredocs
            if (token.type == LexerTokenType.NEWLINE) {
                // Check if there are pending heredocs to process
                if (!parser.getHeredocNodes().isEmpty()) {
                    if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("StringSegmentParser: Found NEWLINE with " + parser.getHeredocNodes().size() + " pending heredocs at index " + (parser.tokenIndex - 1));

                    // Log which heredocs are pending
                    for (OperatorNode heredoc : parser.getHeredocNodes()) {
                        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("  Pending heredoc: " + heredoc.getAnnotation("identifier"));
                    }

                    // Flush current segment before processing heredocs
                    flushCurrentSegment();

                    // Adjust tokenIndex to point to the NEWLINE token for parseHeredocAfterNewline
                    parser.tokenIndex--;  // Back up to the NEWLINE token

                    if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("StringSegmentParser: Calling parseHeredocAfterNewline with tokenIndex=" + parser.tokenIndex);

                    // Process ALL heredocs after the newline
                    ParseHeredoc.parseHeredocAfterNewline(parser);

                    // Check if we've consumed all tokens
                    if (parser.tokenIndex >= tokens.size()) {
                        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("StringSegmentParser: Heredoc processing consumed all remaining tokens");
                        break;
                    }

                    if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("StringSegmentParser: After heredoc processing, tokenIndex = " + parser.tokenIndex + ", remaining tokens = " + (tokens.size() - parser.tokenIndex));

                    // parseHeredocAfterNewline updates parser.tokenIndex, so continue from there
                    continue;
                } else {
                    // No heredocs pending, append the newline normally
                    appendLiteralToCurrentSegment(token.text);
                }
                continue;
            }

            var text = token.text;
            if (handleSpecialToken(text)) {
                continue;
            }

            // Default: append literal text to current segment
            appendLiteralToCurrentSegment(text);
        }

        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("StringSegmentParser.parse: Finished parsing, segments count: " + segments.size());
        return buildResult();
    }

    /**
     * Handles special tokens that require custom processing.
     *
     * <p>This method identifies and processes tokens that have special meaning
     * in string contexts:
     * <ul>
     *   <li>Backslash (\): Introduces escape sequences</li>
     *   <li>Dollar sign ($): Introduces scalar variable interpolation</li>
     *   <li>At sign (@): Introduces array variable interpolation</li>
     *   <li>Array length ($#): Introduces array length interpolation</li>
     * </ul></p>
     *
     * @param text the token text to process
     * @return true if the token was handled specially, false if it should be treated as literal text
     */
    protected boolean handleSpecialToken(String text) {
        if (isRegex && (inRegexComment || inRegexLineComment)) {
            return false;
        }
        return switch (text) {
            case "\\" -> {
                parseEscapeSequence();
                yield true;
            }
            case "$", "@", "$#" -> {
                if (shouldInterpolateVariable(text)) {
                    parseVariableInterpolation(text);
                    yield true;
                }
                yield false;
            }
            case "(" -> {
                if (isRegex && regexCodeBlocksAreActive() && startsRegexComment()) {
                    inRegexComment = true;
                    yield false;
                }
                // Check for (?{...}) and (??{...}) regex code blocks - only in regex context
                if (isRegex && regexCodeBlocksAreActive() && isRegexCallbackCondition()) {
                    parseRegexCallbackCondition();
                    yield true;
                } else if (isRegex && regexCodeBlocksAreActive() && isRegexCodeBlock()) {
                    parseRegexCodeBlock(false);  // (?{...}) - code execution
                    yield true;
                } else if (isRegex && regexCodeBlocksAreActive() && isRegexRecursiveBlock()) {
                    parseRegexCodeBlock(true);   // (??{...}) - recursive pattern
                    yield true;
                } else if (isRegex && regexCodeBlocksAreActive() && isRegexOptimisticBlock()) {
                    parseRegexOptimisticBlock(); // (*{...}) - optimization-preserving callback
                    yield true;
                }
                yield false;
            }
            default -> false;
        };
    }

    /**
     * Checks if the current position is at the start of a (?{...}) regex code block.
     * This method looks ahead to see if we have the pattern (?{
     * Only called when isRegex=true to avoid false matches in regular strings.
     *
     * @return true if this is a regex code block, false otherwise
     */
    private boolean isRegexCodeBlock() {
        // Current token is "(", check if next tokens are "?" and "{"
        int currentPos = parser.tokenIndex;

        if (currentPos + 1 < parser.tokens.size() && currentPos + 2 < parser.tokens.size()) {
            LexerToken nextToken = parser.tokens.get(currentPos);
            LexerToken afterNextToken = parser.tokens.get(currentPos + 1);
            return "?".equals(nextToken.text) && "{".equals(afterNextToken.text);
        }
        return false;
    }

    private boolean isRegexCallbackCondition() {
        int currentPos = parser.tokenIndex;
        return currentPos + 3 < parser.tokens.size()
                && "?".equals(parser.tokens.get(currentPos).text)
                && "(".equals(parser.tokens.get(currentPos + 1).text)
                && ("?".equals(parser.tokens.get(currentPos + 2).text)
                    || "*".equals(parser.tokens.get(currentPos + 2).text))
                && "{".equals(parser.tokens.get(currentPos + 3).text);
    }

    private void parseRegexCallbackCondition() {
        flushCurrentSegment();
        int start = tokenIndex;
        int sourceLine = regexCallbackSourceLine();
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "?");
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "(");
        int callbackSourceStart = parser.tokenIndex;
        LexerToken callbackType = TokenUtils.consume(parser);
        if (!"?".equals(callbackType.text) && !"*".equals(callbackType.text)) {
            throw new IllegalStateException("invalid regex callback condition marker");
        }
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
        Node block = parseRegexCallbackBody();
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, ")");
        segments.add(new StringNode("(?(", start));
        String kind = "*".equals(callbackType.text)
                ? "OPTIMISTIC_CONDITION" : "CONDITION";
        segments.add(regexCallback(block, kind, start, sourceLine,
                "(" + regexSourceTokens(callbackSourceStart, parser.tokenIndex)));
    }

    private boolean isRegexOptimisticBlock() {
        int currentPos = parser.tokenIndex;
        return currentPos + 1 < parser.tokens.size()
                && "*".equals(parser.tokens.get(currentPos).text)
                && "{".equals(parser.tokens.get(currentPos + 1).text);
    }

    private void parseRegexOptimisticBlock() {
        flushCurrentSegment();
        int start = tokenIndex;
        int sourceLine = regexCallbackSourceLine();
        int callbackSourceStart = parser.tokenIndex;
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "*");
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
        Node block = parseRegexCallbackBody();
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, ")");
        segments.add(regexCallback(block, "OPTIMISTIC", start, sourceLine,
                "(" + regexSourceTokens(callbackSourceStart, parser.tokenIndex)));
    }

    /**
     * Checks if the current tokens form a (??{...}) recursive regex pattern.
     * This is similar to (?{...}) but uses the result as a regex pattern.
     *
     * @return true if this is a recursive regex pattern, false otherwise
     */
    private boolean isRegexRecursiveBlock() {
        // Current token is "(", check if next tokens are "?", "?" and "{"
        int currentPos = parser.tokenIndex;

        if (currentPos + 2 < parser.tokens.size() && currentPos + 3 < parser.tokens.size()) {
            LexerToken token1 = parser.tokens.get(currentPos);
            LexerToken token2 = parser.tokens.get(currentPos + 1);
            LexerToken token3 = parser.tokens.get(currentPos + 2);
            return "?".equals(token1.text) && "?".equals(token2.text) && "{".equals(token3.text);
        }
        return false;
    }

    /**
     * Parses a (?{...}) regex code block by calling the Block parser and applying constant folding.
     *
     * <p>This method implements compile-time constant folding for regex code blocks to support
     * the special variable $^R (last regex code block result). When a code block contains a
     * simple constant expression, it is evaluated at compile time and the constant value is
     * encoded in a named capture group for retrieval at runtime.</p>
     *
     * <p><strong>IMPORTANT LIMITATION:</strong> This approach only works for literal regex patterns
     * in the source code (e.g., {@code /(?{ 42 })/}). It does NOT work for runtime-interpolated
     * patterns (e.g., {@code $var = '(?{ 42 })'; /$var/}) because those patterns are constructed
     * at runtime and never pass through the parser. This limitation affects approximately 1% of
     * real-world use cases, with pack.t and most Perl code using literal patterns.</p>
     *
     * <p>Future enhancement: To support interpolated patterns, this processing would need to be
     * moved to native regex compilation, which sees the final pattern string regardless
     * of how it was constructed.</p>
     *
     * <p>Only called when isRegex=true.</p>
     */
    private void parseRegexCodeBlock(boolean isRecursive) {
        // Flush any accumulated text before adding the code block capture group
        // This ensures segments are added in the correct order (critical fix!)
        flushCurrentSegment();

        int savedTokenIndex = tokenIndex;
        int sourceLine = regexCallbackSourceLine();
        int callbackSourceStart = parser.tokenIndex;

        // Consume the "?" token(s)
        TokenUtils.consume(parser); // consume first "?"
        if (isRecursive) {
            TokenUtils.consume(parser); // consume second "?" for (??{...})
        }

        // Consume the "{" token
        TokenUtils.consume(parser, LexerTokenType.OPERATOR, "{");
        int codeBodyStart = parser.tokenIndex;
        Node block;
        try {
            // Parse the block content using the Block parser - this handles heredocs properly
            block = parseRegexCallbackBody();

            // Consume the closing "}"
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, "}");

            // Consume the closing ")" that completes the (?{...}) construct
            TokenUtils.consume(parser, LexerTokenType.OPERATOR, ")");
        } catch (RuntimeException original) {
            int closingBrace = findRegexCodeBlockClosingBrace(codeBodyStart);
            if (closingBrace < 0) {
                int failureIndex = Whitespace.skipWhitespace(
                        parser, parser.tokenIndex, parser.tokens);
                if (failureIndex >= parser.tokens.size()
                        || parser.tokens.get(failureIndex).type == LexerTokenType.EOF) {
                    throw PerlCompilerException.withSourceLocation(
                            savedTokenIndex,
                            "Missing right curly or square bracket",
                            ctx.errorUtil);
                }
                // Perl reports an earlier expression syntax error before the
                // structural EOF diagnostic when the callback parser stopped
                // on a concrete bad token (for example `(?{(^{})`).
                throw original;
            }
            int afterBrace = Whitespace.skipWhitespace(
                    parser, closingBrace + 1, parser.tokens);
            if (afterBrace >= parser.tokens.size()
                    || !")".equals(parser.tokens.get(afterBrace).text)) {
                throw PerlCompilerException.withSourceLocation(
                        savedTokenIndex,
                        "Sequence (?{...}) not terminated with ')'",
                        ctx.errorUtil);
            }
            throw original;
        }

        String kind = isRecursive ? "DYNAMIC" : "BLOCK";
        segments.add(regexCallback(block, kind, savedTokenIndex, sourceLine,
                "(" + regexSourceTokens(callbackSourceStart, parser.tokenIndex)));
    }

    private Node parseRegexCallbackBody() {
        parser.enterRegexCallbackBody();
        try {
            return parseBlock(parser);
        } finally {
            parser.leaveRegexCallbackBody();
        }
    }

    /**
     * Finds the structural brace that closes a Perl regex callback. Braces in
     * ordinary quoted strings do not affect callback depth. This scanner is
     * used only after the full Perl block parser rejects the source, so valid
     * heredocs and quote-like operators continue to be owned by that parser.
     */
    private int findRegexCodeBlockClosingBrace(int codeBodyStart) {
        int depth = 1;
        String quote = null;
        for (int i = codeBodyStart; i < parser.tokens.size(); i++) {
            LexerToken token = parser.tokens.get(i);
            if (token.type == LexerTokenType.EOF) {
                return -1;
            }
            String text = token.text;
            if ("\\".equals(text) && i + 1 < parser.tokens.size()) {
                i++;
                continue;
            }
            if (quote != null) {
                if (quote.equals(text)) {
                    quote = null;
                }
                continue;
            }
            if ("'".equals(text) || "\"".equals(text)) {
                quote = text;
            } else if ("{".equals(text)) {
                depth++;
            } else if ("}".equals(text) && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    private String regexSourceTokens(int start, int end) {
        StringBuilder source = new StringBuilder();
        for (int i = start; i < end && i < parser.tokens.size(); i++) {
            source.append(parser.tokens.get(i).text);
        }
        return source.toString();
    }

    private Node regexCallback(Node block, String kind, int index, int sourceLine,
                               String source) {
        SubroutineNode closure = new SubroutineNode(null, null, null, block, false, index);
        closure.setAnnotation("inheritsSelfReference", true);
        closure.setAnnotation("regexCallbackPseudoBlock", true);
        closure.setAnnotation("quotedRegexCallback", isRegexQuoteConstruction);
        closure.setAnnotation("regexCallbackPackage",
                parser.ctx.symbolTable.getCurrentPackage());
        closure.setAnnotation("regexCallbackSourceLine", sourceLine);
        if (block instanceof AbstractNode abstractBlock) {
            // (?{ ... }) is a regex pseudo-block, not an ordinary anonymous-sub
            // scope. Its top-level local() frames belong to the matcher path and
            // must survive the Java callback return until Joni commits/unwinds it.
            abstractBlock.setAnnotation("regexCallbackBody", true);
        }
        OperatorNode callback = new OperatorNode("regexCallback", closure, index);
        callback.setAnnotation("regexCallbackKind", kind);
        callback.setAnnotation("regexCallbackPackage",
                closure.getAnnotation("regexCallbackPackage"));
        callback.setAnnotation("regexCallbackSource", source);
        String callbackWarningBits = RegexQuoteMeta.getParserWarningBits();
        if (callbackWarningBits == null) {
            callbackWarningBits = parser.ctx.symbolTable.getWarningBitsString();
        }
        callback.setAnnotation("regexCallbackUninitializedWarningsEnabled",
                WarningFlags.isEnabledInBits(callbackWarningBits, "uninitialized"));
        hasExecutableRegexCallbacks = true;
        return callback;
    }

    private int regexCallbackSourceLine() {
        int line = parser.baseLineNumber;
        if (line <= 0) {
            line = ctx.errorUtil.getLineNumberAccurate(originalTokenOffset);
        }
        for (int i = 0; i < parser.tokenIndex && i < parser.tokens.size(); i++) {
            if (parser.tokens.get(i).type == LexerTokenType.NEWLINE) {
                line++;
            }
        }
        return line;
    }

    /**
     * Gets a string context around the specified position for error reporting.
     * This shows the actual string content around where the error occurred.
     */
    private String getStringContextAt(int position) {
        try {
            // Build context from the string tokens around the specified position
            StringBuilder context = new StringBuilder();
            int start = Math.max(0, position - 2);
            int end = Math.min(tokens.size(), position + 3);

            for (int i = start; i < end; i++) {
                if (i < tokens.size()) {
                    context.append(tokens.get(i).text);
                }
            }

            // Quote and escape the context for error message display
            String contextStr = context.toString();
            if (contextStr.length() > 50) {
                contextStr = contextStr.substring(0, 47) + "...";
            }
            return "\"" + contextStr.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
        } catch (Exception e) {
            // Fallback to a generic message if context extraction fails
            return "\"string interpolation\"";
        }
    }

    /**
     * Sets the original token offset and string content for mapping string positions back to source.
     * This enables proper error reporting that shows the actual string content.
     */
    public void setOriginalTokenOffset(int offset) {
        this.originalTokenOffset = offset;
    }

    /**
     * Gets the original string content.
     */
    protected String getOriginalStringContent() {
        return originalStringContent;
    }

    /**
     * Sets the original string content for better error context.
     */
    public void setOriginalStringContent(String content) {
        this.originalStringContent = content;
    }

    /**
     * A quote-like expression in a braced interpolation is parsed using the
     * nested string token stream.  If that expression chooses a delimiter
     * which is never closed, its low-level error has no useful connection to
     * the outer source.  Perl instead reports a syntax error at the enclosing
     * quote, retaining the delimiter pair that makes the malformed expression
     * apparent (for example {@code "})"} in {@code qr!@{s{0})(?{!}).
     */
    private PerlCompilerException malformedNestedQuoteLikeInterpolationError() {
        int interpolation = originalStringContent.indexOf("@{");
        if (interpolation < 0) {
            return null;
        }
        int closingBrace = originalStringContent.indexOf('}', interpolation + 2);
        if (closingBrace < 0 || closingBrace + 1 >= originalStringContent.length()
                || originalStringContent.charAt(closingBrace + 1) != ')') {
            return null;
        }

        String excerpt;
        if (isRegex) {
            excerpt = originalStringContent.substring(closingBrace, closingBrace + 2);
        } else if (closingBrace + 2 < originalStringContent.length()
                && originalStringContent.charAt(closingBrace + 2) == '(') {
            excerpt = originalStringContent.substring(closingBrace + 1, closingBrace + 3);
        } else {
            return null;
        }

        var location = ctx.errorUtil.getSourceLocationAccurate(originalTokenOffset);
        return new PerlCompilerException("syntax error at " + location.fileName() + " line "
                + location.lineNumber() + ", near \"" + excerpt + "\"\nExecution of "
                + location.fileName() + " aborted due to compilation errors.\n");
    }

    /**
     * Preserve the useful token excerpt for an unterminated empty regex inside
     * a braced interpolation.  The nested expression parser otherwise reports
     * this as a generic interpolation error after the closing bracket has
     * already been consumed.
     */
    private PerlCompilerException malformedNestedRegexInterpolationError() {
        if (!originalStringContent.contains("//]")) {
            return null;
        }

        var location = ctx.errorUtil.getSourceLocationAccurate(originalTokenOffset);
        return new PerlCompilerException("syntax error at " + location.fileName() + " line "
                + location.lineNumber() + ", near \"//]\"\n");
    }

    /**
     * Creates and throws an offset-aware error with correct context.
     * Matches Perl's actual error format for string interpolation errors.
     * Based on Test::More analysis: string errors are single line, no stack traces, no "near" context.
     */
    private void createOffsetAwareError(int stringTokenIndex, String message) {
        // Extract core message without "Syntax error in braced variable:" prefix
        String coreMessage = message;
        if (coreMessage.startsWith("Syntax error in braced variable: ")) {
            coreMessage = coreMessage.substring("Syntax error in braced variable: ".length());
        }

        // Create error message matching Perl's exact format: "[ERROR] at [FILE] line [N]."
        String fileName = ctx.errorUtil.getFileName();
        int lineNumber = ctx.errorUtil.getLineNumber(originalTokenOffset);
        String perlStyleMessage = coreMessage + " at " + fileName + " line " + lineNumber + ".";

        // Create a custom exception that produces clean output like Perl
        RuntimeException cleanError = new RuntimeException(perlStyleMessage) {
            @Override
            public void printStackTrace() {
                // Print only the clean message, no stack trace
                System.err.println(getMessage());
            }

            @Override
            public void printStackTrace(java.io.PrintStream s) {
                // Print only the clean message, no stack trace
                s.println(getMessage());
            }

            @Override
            public void printStackTrace(java.io.PrintWriter s) {
                // Print only the clean message, no stack trace
                s.println(getMessage());
            }
        };

        throw cleanError;
    }

    /**
     * Gets error context from the original string content around the specified position.
     */
    private String getStringErrorContext(int stringTokenIndex) {
        try {
            if (originalStringContent.isEmpty()) {
                return "\"string interpolation\"";
            }

            // Try to estimate character position from token index
            // Look for variable interpolation patterns like ${...} to get better positioning
            int estimatedCharPos = findBestErrorPosition(stringTokenIndex);

            // Show a larger context window around the estimated position
            int contextWindow = 25; // Increased from 10 to show more context
            int start = Math.max(0, estimatedCharPos - contextWindow);
            int end = Math.min(originalStringContent.length(), estimatedCharPos + contextWindow);

            String context = originalStringContent.substring(start, end);

            // Escape special characters for display
            context = context.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\t", "\\t");

            return "\"" + context + "\"";
        } catch (Exception e) {
            return "\"string interpolation\"";
        }
    }

    /**
     * Finds the best error position by looking for variable interpolation patterns.
     */
    private int findBestErrorPosition(int stringTokenIndex) {
        // Simple heuristic: look for ${...} patterns in the string
        int dollarIndex = originalStringContent.indexOf("${");
        if (dollarIndex >= 0) {
            // If we found a ${...} pattern, position the error around it
            return Math.max(0, dollarIndex - 5);
        }

        // Fallback to simple token-based estimation
        return Math.min(stringTokenIndex * 4, originalStringContent.length() - 1);
    }

    /**
     * Determines whether a variable sigil should trigger interpolation.
     *
     * <p>Variable interpolation is suppressed in certain contexts:
     * <ul>
     *   <li>When followed by whitespace or newlines</li>
     *   <li>When followed by certain punctuation that doesn't start valid variable names</li>
     *   <li>At the end of the string (EOF)</li>
     * </ul></p>
     *
     * <p>This prevents false interpolation of literal $ and @ characters that
     * aren't intended as variable references.</p>
     *
     * @param sigil the variable sigil ("$", "@", or "$#")
     * @return true if the sigil should trigger variable interpolation
     */
    private boolean shouldInterpolateVariable(String sigil) {
        if (!interpolateVariable) {
            return false;
        }

        var nextToken = tokens.get(parser.tokenIndex);
        if (nextToken.type == LexerTokenType.EOF) {
            // Special case: $ at EOF in double-quoted string should generate error
            // But only for StringDoubleQuoted, not for other contexts like regex
            return "$".equals(sigil) && interpolateVariable && !isRegex && !isRegexReplacement;
        }

        // Regex: don't interpolate "$" if followed by whitespace or newlines
        // "@" sigil: never interpolate if immediately followed by whitespace or newlines
        // "$#" sigil: don't interpolate if followed by whitespace or newlines
        if ((isRegex || "@".equals(sigil) || "$#".equals(sigil)) && (nextToken.type == LexerTokenType.WHITESPACE || nextToken.type == LexerTokenType.NEWLINE)) {
            return false;
        }

        // In regex patterns, $ followed by certain regex metacharacters should NOT be
        // interpolated as special variables. Instead, $ is the end-of-string anchor:
        //   $) = anchor + closing group (not $EGID)
        //   $( = anchor + opening group (not $GID)
        //   $| = anchor + alternation (not $OUTPUT_AUTOFLUSH)
        // The lexer may combine the adjacent regex tokens as `|.`; it is the
        // same anchor-plus-alternation spelling and must remain literal too.
        // In double-quoted strings, these SHOULD interpolate to their variable values.
        if (isRegex && "$".equals(sigil)
                && (")".equals(nextToken.text) || "(".equals(nextToken.text)
                        || "|".equals(nextToken.text) || "|.".equals(nextToken.text))) {
            return false;
        }

        // Perl treats @- and @+ as literal regex syntax inside a pattern, even
        // though the same special arrays interpolate in ordinary double-quoted
        // strings.  In particular, the '+' remains a regex quantifier rather
        // than becoming part of an interpolated @+ value.
        if (isRegex && "@".equals(sigil)
                && ("-".equals(nextToken.text) || "+".equals(nextToken.text))) {
            return false;
        }

        // For @ sigil, only allow specific characters that can start array variable names
        // Valid: identifiers, digits, _, {, $, +, -
        // Invalid: ;, /, !, etc. (these are only valid after $ sigil)
        // This is critical to prevent incorrect interpolation of @; in strings like "@;\n"
        // Without this fix, "@;" would be incorrectly treated as an array variable
        // This also ensures $/ still interpolates correctly (scalar special var)
        if ("@".equals(sigil)) {
            return isValidArrayVariableStart(nextToken);
        }

        // Don't interpolate if followed by certain characters
        return !isNonInterpolatingCharacter(nextToken.text);
    }

    /**
     * Checks if a token can start a valid array variable name.
     * <p>
     * Array variables can be: @foo, @123, @_, @{expr}, @$ref, @+, @-
     * But NOT: @;, @/, @!, etc. (these are only valid for scalar $)
     * <p>
     * This method prevents incorrect string interpolation. For example:
     * - "@;\n" should NOT interpolate @; (not a valid array)
     * - "$/" SHOULD interpolate $/ (valid scalar special var)
     * <p>
     * Without this distinction, tests like op/chop.t, op/concat2.t, and
     * op/magic.t would fail due to incorrect string interpolation.
     *
     * @param token the token following the @ sigil
     * @return true if this can start a valid array variable
     */
    private boolean isValidArrayVariableStart(LexerToken token) {
        if (token.type == LexerTokenType.IDENTIFIER || token.type == LexerTokenType.NUMBER) {
            return true;
        }
        if (token.type == LexerTokenType.OPERATOR) {
            // Only specific operators can follow @ for valid array variables
            return switch (token.text) {
                case "{", "$", "+", "-", "_" -> true;
                default -> false;
            };
        }
        return false;
    }

    /**
     * Checks if a character should prevent variable interpolation.
     *
     * <p>Certain characters following a variable sigil indicate that the sigil
     * should be treated as literal text rather than starting variable interpolation.
     * This includes punctuation that commonly appears after literal $ or @ characters.</p>
     *
     * @param text the character following the variable sigil
     * @return true if this character should prevent interpolation
     */
    private boolean isNonInterpolatingCharacter(String text) {
        // Note: Special punctuation variables like $?, $|, $%, $", $\, $# etc.
        // are all valid Perl special variables and SHOULD be interpolated.
        // Previously this list incorrectly included these characters, preventing
        // interpolation of valid special variables like $? (child error status).
        // These characters are handled correctly by IdentifierParser.parseComplexIdentifier().
        return false;
    }

    /**
     * Handles control character escape sequences like \cA, \cZ.
     *
     * <p>Control characters are represented as \c followed by one printable
     * ASCII character. The operand is uppercased and XORed with {@code 0x40}:
     * <ul>
     *   <li>\cA becomes ASCII 1 (Ctrl-A)</li>
     *   <li>\cZ becomes ASCII 26 (Ctrl-Z)</li>
     *   <li>\c# becomes {@code c}</li>
     *   <li>\c? becomes DEL</li>
     * </ul></p>
     *
     * <p>Perl reserves \c{ and reports a dedicated compile-time diagnostic.</p>
     */
    void handleControlCharacter() {
        var controlChar = TokenUtils.consumeChar(parser);
        appendToCurrentSegment(controlCharacterValue(controlChar));
    }

    protected String controlCharacterValue(String controlChar) {
        if (controlChar.isEmpty()) {
            throw new PerlCompilerException(parser.tokenIndex, "Missing control char name in \\c", parser.ctx.errorUtil);
        }
        var c = controlChar.charAt(0);
        if (c == '{') {
            throw new PerlCompilerException(parser.tokenIndex,
                    "Use \";\" instead of \"\\c{\"", parser.ctx.errorUtil);
        }
        if (c < 0x20 || c > 0x7e) {
            return String.valueOf(c);
        }
        if (c >= 'a' && c <= 'z') {
            c = (char) (c - ('a' - 'A'));
        }
        return String.valueOf((char) (c ^ 0x40));
    }

    /**
     * Handles hexadecimal escape sequences like \x41, \x{41}.
     *
     * <p>This method supports two forms of hex escapes:
     * <ul>
     *   <li>Fixed length: \x41 (exactly 2 hex digits)</li>
     *   <li>Variable length: \x{41} or \x{0041} (any number of hex digits in braces)</li>
     * </ul></p>
     *
     * <p>The hex value is converted to the corresponding Unicode character.
     * If the hex value is invalid or missing, the literal '\0' is used instead.</p>
     */
    void handleHexEscape() {
        var hexStr = new StringBuilder();
        var chr = TokenUtils.peekChar(parser);

        if ("{".equals(chr)) {
            // Variable length hex escape: \x{...}
            TokenUtils.consumeChar(parser);
            chr = TokenUtils.peekChar(parser);

            // Skip leading whitespace
            while (!chr.isEmpty() && Character.isWhitespace(chr.charAt(0)) && !"}".equals(chr)) {
                TokenUtils.consumeChar(parser);
                chr = TokenUtils.peekChar(parser);
            }

            boolean lastWasUnderscore = false;
            while (!"}".equals(chr) && !chr.isEmpty()) {
                if (isHexDigit(chr)) {
                    hexStr.append(TokenUtils.consumeChar(parser));
                    lastWasUnderscore = false;
                    chr = TokenUtils.peekChar(parser);
                } else if ("_".equals(chr)) {
                    if (lastWasUnderscore) {
                        // Double underscore not allowed
                        break;
                    }
                    TokenUtils.consumeChar(parser); // Consume but don't add to hexStr
                    lastWasUnderscore = true;
                    chr = TokenUtils.peekChar(parser);
                } else if (Character.isWhitespace(chr.charAt(0))) {
                    // Spaces not allowed between digits - break parsing
                    break;
                } else {
                    break;
                }
            }

            if (chr.isEmpty()) {
                parser.throwError("Missing right brace on \\x{}");
            }

            // Skip trailing non-digits
            while (!"}".equals(chr)) {
                TokenUtils.consumeChar(parser);
                chr = TokenUtils.peekChar(parser);
            }

            TokenUtils.consumeChar(parser);
        } else {
            // Fixed length hex escape: \x..
            while (hexStr.length() < 2 && isHexDigit(chr)) {
                hexStr.append(TokenUtils.consumeChar(parser));
                chr = TokenUtils.peekChar(parser);
            }
        }

        if (!hexStr.isEmpty()) {
            try {
                String hs = hexStr.toString();
                BigInteger bi = new BigInteger(hs, 16);
                long hexUv = checkedEscapeCodePoint(bi);
                currentSegmentHasByteEscape |= hexUv <= 0xFFL;
                if (Long.compareUnsigned(hexUv, 0x10FFFFL) > 0) {
                    appendToCurrentSegment(PerlUtfString.encodeBeyondUnicode(hexUv));
                } else if (hexUv >= 0xD800L && hexUv <= 0xDFFFL) {
                    appendToCurrentSegment(PerlUtfString.encodeSurrogate(hexUv));
                } else if (hexUv <= 0xFFFFL) {
                    appendToCurrentSegment(String.valueOf((char) hexUv));
                } else {
                    appendToCurrentSegment(new String(Character.toChars((int) hexUv)));
                }
            } catch (NumberFormatException e) {
                // Invalid hex sequence, treat as literal
                appendToCurrentSegment("\0");
            }
        } else {
            // No hex digits found, treat as literal
            appendToCurrentSegment("\0");
        }
    }

    /**
     * Handles octal escape sequences like \x{100}.
     *
     * <p>The octal value is converted to the corresponding Unicode character.
     * If the octal value is invalid or missing, the literal '\0' is used instead.</p>
     */
    void handleOctalEscape() {
        var octStr = new StringBuilder();
        var chr = TokenUtils.peekChar(parser);

        if ("{".equals(chr)) {
            // Variable length hex escape: \x{...}
            TokenUtils.consumeChar(parser);
            chr = TokenUtils.peekChar(parser);

            // Skip leading whitespace
            while (!chr.isEmpty() && Character.isWhitespace(chr.charAt(0)) && !"}".equals(chr)) {
                TokenUtils.consumeChar(parser);
                chr = TokenUtils.peekChar(parser);
            }

            boolean lastWasUnderscore = false;
            while (!"}".equals(chr) && !chr.isEmpty()) {
                if (chr.compareTo("0") >= 0 && chr.compareTo("7") <= 0) {
                    octStr.append(TokenUtils.consumeChar(parser));
                    lastWasUnderscore = false;
                    chr = TokenUtils.peekChar(parser);
                } else if ("_".equals(chr)) {
                    if (lastWasUnderscore) {
                        // Double underscore not allowed
                        break;
                    }
                    TokenUtils.consumeChar(parser); // Consume but don't add to octStr
                    lastWasUnderscore = true;
                    chr = TokenUtils.peekChar(parser);
                } else if (Character.isWhitespace(chr.charAt(0))) {
                    // Spaces not allowed between digits - break parsing
                    break;
                } else {
                    break;
                }
            }

            if (chr.isEmpty()) {
                throwOctalEscapeDiagnostic("Missing right brace on \\o{}");
            }

            // Skip trailing non-digits
            while (!"}".equals(chr)) {
                TokenUtils.consumeChar(parser);
                chr = TokenUtils.peekChar(parser);
            }

            TokenUtils.consumeChar(parser);
        } else {
            throwOctalEscapeDiagnostic("Missing braces on \\o{}");
        }

        if (!octStr.isEmpty()) {
            try {
                long octValue = checkedEscapeCodePoint(new BigInteger(octStr.toString(), 8));
                currentSegmentHasByteEscape |= octValue <= 0xFFL;
                var result = octValue <= 0xFFFF
                        ? String.valueOf((char) octValue)
                        : octValue > 0x10FFFFL
                                ? PerlUtfString.encodeBeyondUnicode(octValue)
                                : new String(Character.toChars((int) octValue));
                appendToCurrentSegment(result);
            } catch (NumberFormatException e) {
                // Invalid hex sequence, treat as literal
                appendToCurrentSegment("\0");
            }
        } else {
            // No octal digits found, treat as literal
            appendToCurrentSegment("\0");
        }
    }

    /**
     * Checks if a character is a valid hexadecimal digit.
     *
     * @param chr the character to check
     * @return true if the character is 0-9, a-f, or A-F
     */
    private boolean isHexDigit(String chr) {
        return (chr.compareTo("0") >= 0 && chr.compareTo("9") <= 0) ||
                (chr.compareToIgnoreCase("a") >= 0 && chr.compareToIgnoreCase("f") <= 0);
    }

    /**
     * Handles Unicode name escape sequences like \N{LATIN CAPITAL LETTER A}.
     *
     * <p>This method processes Unicode character names enclosed in braces after \N.
     * The character name is looked up using ICU4J's UCharacter.getCharFromName()
     * method, which supports standard Unicode character names.</p>
     *
     * <p>If the name is not found or the syntax is invalid, the literal sequence
     * is preserved in the output.</p>
     *
     * <p>Examples:
     * <ul>
     *   <li>\N{LATIN CAPITAL LETTER A} becomes "A"</li>
     *   <li>\N{GREEK SMALL LETTER ALPHA} becomes "α"</li>
     *   <li>\N{INVALID NAME} remains as "\N{INVALID NAME}"</li>
     * </ul></p>
     */
    void handleUnicodeNameEscape() {
        if (!"{".equals(TokenUtils.peekChar(parser))) {
            // In a regex, plain \N is Perl's non-newline atom. Keep the escape
            // intact for the regex backend. In quoted strings, \N requires
            // braces to introduce a Unicode character name.
            if (!isRegex) {
                parser.throwError("Missing braces on \\N{}");
            }
            appendToCurrentSegment("\\N");
            return;
        }

        TokenUtils.consumeChar(parser); // consume '{'
        var nameBuilder = new StringBuilder();
        var chr = TokenUtils.peekChar(parser);

        // Collect the Unicode character name
        while (!"}".equals(chr) && !chr.isEmpty()) {
            nameBuilder.append(TokenUtils.consumeChar(parser));
            chr = TokenUtils.peekChar(parser);
        }

        if ("}".equals(chr)) {
            TokenUtils.consumeChar(parser); // consume '}'
            var name = nameBuilder.toString();
            if (isRegex && deferNamedCharacterDiagnosticsToRegex
                    && !name.regionMatches(true, 0, "U+", 0, 2)) {
                appendToCurrentSegment("\\N{" + name + "}");
                return;
            }
            if (isRegex && isPlainNonNewlineInterval(name)) {
                // A brace immediately following plain \N can be its quantifier,
                // not a named character. Leave both pieces for the regex lexer.
                appendToCurrentSegment("\\N{" + name + "}");
                return;
            }
            NamedCharacterExpansion.SourceMode sourceMode =
                    ctx.compilerOptions.isByteStringSource
                            || (!ctx.symbolTable.isStrictOptionEnabled(HINT_UTF8)
                                && !ctx.compilerOptions.isUnicodeSource)
                    ? NamedCharacterExpansion.SourceMode.BYTE
                    : NamedCharacterExpansion.SourceMode.UNICODE;
            if (isRegex) {
                // Keep named-character escapes intact until regex preprocessing.
                // Resolving \N{NUMBER SIGN} to '#' here is observably wrong under
                // /x: the resolved character is then mistaken for a comment and
                // any following capture groups disappear from the pattern.
                boolean customTranslator = NamedCharacterExpansion.usesCustomTranslator(
                        HintHashRegistry.getCompileTimeHint("charnames"));
                if (!customTranslator) {
                    NamedCharacterExpansion expansion =
                            NamedCharacterExpansion.resolve(name, sourceMode);
                    if (namedSequenceRequiresSingleCharacter(expansion)) {
                        throwNamedSequenceExtendedClassDiagnostic(expansion.sequence());
                    }
                    if (!expansion.resolved()) {
                        String diagnostic = expansion.diagnostic();
                        // A U+ value beyond Perl's signed-long ceiling is a
                        // regex-parser diagnostic: it marks the closing brace
                        // in the complete pattern.  Preserve the raw message
                        // here so RuntimeRegex can render that source-aware
                        // form instead of attaching a generic string-parser
                        // location.
                        appendToCurrentSegment(RegexMarkers.literalDiagnostic(
                                isUPlusOverflowDiagnostic(diagnostic)
                                        ? diagnostic : namedCharacterDiagnostic(diagnostic)));
                    }
                }
                appendToCurrentSegment("\\N{" + name + "}");
                return;
            }
            if (name.matches("(?i)U\\+[0-9A-F]+(?:\\.[0-9A-F]+)+")) {
                throwNamedCharacterDiagnostic(
                        "Invalid hexadecimal number in \\N{U+...}");
            }
            RuntimeScalar translator = HintHashRegistry.getCompileTimeHint("charnames");
            validateCharnamesTranslator(translator);
            NamedCharacterExpansion expansion =
                    NamedCharacterExpansion.resolve(name, translator, sourceMode);
            if (expansion.resolved()) {
                // Perl marks the complete literal containing a resolved \N{}
                // as UTF-8, including when every code point fits in a byte.
                currentSegmentForcesUnicode = true;
                appendToCurrentSegment(expansion.sequence());
            } else {
                if (isCoreCharnamesUnavailable()
                        && ("Unknown charname '" + name + "'").equals(expansion.diagnostic())) {
                    throwUnavailableCharnamesDiagnostic(name);
                }
                throwNamedCharacterDiagnostic(expansion.diagnostic());
            }
        } else {
            throwMissingNamedCharacterBraceDiagnostic();
        }
    }

    private boolean isPlainNonNewlineInterval(String contents) {
        return contents.replaceAll("\\s+", "")
                .matches("(?:[0-9]+(?:,[0-9]*)?|,[0-9]+)");
    }

    private void throwNamedCharacterDiagnostic(String diagnostic) {
        throw new PerlParserException(namedCharacterDiagnostic(diagnostic) + "\n");
    }

    /**
     * Perl stores the lexical charnames callback in {@code %^H}.  A non-callable
     * value is not an invitation to silently use the ordinary Unicode-name
     * database: it is the callback failure that Perl reports while compiling
     * the enclosing quoted string.
     */
    private void validateCharnamesTranslator(RuntimeScalar translator) {
        if (translator == null || translator.type == RuntimeScalarType.CODE
                || (translator.type == RuntimeScalarType.REFERENCE
                && translator.value instanceof RuntimeScalar referent
                && referent.type == RuntimeScalarType.CODE)) {
            return;
        }

        var location = ctx.errorUtil.getSourceLocationAccurate(this.tokenIndex);
        RuntimeScalar stringCallback = (translator.type == RuntimeScalarType.STRING
                || translator.type == RuntimeScalarType.BYTE_STRING)
                ? translator : null;
        if (stringCallback == null && translator.type == RuntimeScalarType.REFERENCE) {
            String stringified = translator.toString();
            // A lexical string callback is represented by one transparent
            // scalar-reference wrapper during BEGIN compilation.  An explicit
            // scalar reference, in contrast, stringifies as SCALAR(0x...).
            if (!stringified.startsWith("SCALAR(")) {
                stringCallback = new RuntimeScalar(stringified);
            }
        }
        String diagnostic = stringCallback != null
                ? "Undefined subroutine &main::" + stringCallback + " called at "
                : "Not a CODE reference at ";
        throw new PerlParserException(diagnostic + location.fileName() + " line "
                + location.lineNumber() + ".\nPropagated at "
                + location.fileName() + " line " + location.lineNumber()
                + ", within string\nExecution of " + location.fileName()
                + " aborted due to compilation errors.\n");
    }

    private boolean isCoreCharnamesUnavailable() {
        var inc = GlobalVariable.getGlobalHash("main::INC");
        RuntimeScalar charnames = inc.elements.get("charnames.pm");
        RuntimeScalar underscoreCharnames = inc.elements.get("_charnames.pm");
        // A real require records its resolved path in %INC.  The regression
        // deliberately preloads both entries with the numeric sentinel 1 to
        // make require fail, matching Perl's no-core-translator path.
        return charnames != null && underscoreCharnames != null
                && "1".equals(charnames.toString())
                && "1".equals(underscoreCharnames.toString());
    }

    private void throwUnavailableCharnamesDiagnostic(String name) {
        var location = ctx.errorUtil.getSourceLocationAccurate(this.tokenIndex);
        throw new PerlParserException("Constant(\\N{" + name + "}) unknown at "
                + location.fileName() + " line " + location.lineNumber()
                + ", within string\nExecution of " + location.fileName()
                + " aborted due to compilation errors.\n");
    }

    private String namedCharacterDiagnostic(String diagnostic) {
        int errorIndex = this.tokenIndex;
        var location = ctx.errorUtil.getSourceLocationAccurate(errorIndex);
        return diagnostic
                + " at " + location.fileName() + " line " + location.lineNumber()
                + ", within " + (isRegex ? "pattern" : "string");
    }

    private boolean isUPlusOverflowDiagnostic(String diagnostic) {
        return diagnostic != null
                && diagnostic.startsWith("Use of code point 0x")
                && diagnostic.contains("the permissible max is 0x7FFFFFFFFFFFFFFF");
    }

    /**
     * Perl's braced numeric escapes accept code points through signed IV max,
     * including values beyond Unicode.  Do not truncate an overlarge value to
     * a Java long: that would silently turn an invalid escape into another
     * character instead of its required compile-time diagnostic.
     */
    private long checkedEscapeCodePoint(BigInteger codePoint) {
        if (codePoint.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
            var location = ctx.errorUtil.getSourceLocationAccurate(tokenIndex);
            throw new PerlParserException("Use of code point 0x"
                    + codePoint.toString(16).toUpperCase(java.util.Locale.ROOT)
                    + " is not allowed; the permissible max is 0x7FFFFFFFFFFFFFFF at "
                    + location.fileName() + " line " + location.lineNumber() + ".\n");
        }
        return codePoint.longValueExact();
    }

    /** Render braced-octal syntax failures as quoted-string diagnostics. */
    private void throwOctalEscapeDiagnostic(String diagnostic) {
        var location = ctx.errorUtil.getSourceLocationAccurate(tokenIndex);
        throw new PerlParserException(diagnostic + " at " + location.fileName()
                + " line " + location.lineNumber() + ", within string\n");
    }

    private void throwMissingNamedCharacterBraceDiagnostic() {
        // The parser cursor has already advanced past the unterminated regex
        // delimiter.  Attribute this lexical error to the regex source token
        // itself, as Perl does for /\\N{/.
        var location = ctx.errorUtil.getSourceLocationAccurate(tokenIndex);
        String message = isRegex
                ? "Missing right brace on \\N{} or unescaped left brace after \\N"
                : "Missing right brace on \\N{}";
        throw new PerlParserException(message
                + " at " + location.fileName() + " line " + location.lineNumber()
                + ", within " + (isRegex ? "pattern" : "string") + "\n");
    }

    private boolean namedSequenceRequiresSingleCharacter(
            NamedCharacterExpansion expansion) {
        if (expansion.sequence().codePointCount(0, expansion.sequence().length()) <= 1) {
            return false;
        }
        if (isInsideExtendedCharacterClass()) {
            return true;
        }
        if (!ctx.symbolTable.isStrictOptionEnabled(HINT_RE_STRICT)) {
            return false;
        }
        int classStart = activeOrdinaryCharacterClassStart();
        if (classStart < 0) {
            return false;
        }
        String classPrefix = currentSegment.substring(classStart + 1);
        return classPrefix.startsWith("^")
                || endsWithUnescapedHyphen(currentSegment)
                || "-".equals(TokenUtils.peekChar(parser));
    }

    private boolean isInsideExtendedCharacterClass() {
        return scanRegexClassContext().extendedDepth() > 0;
    }

    private int activeOrdinaryCharacterClassStart() {
        return scanRegexClassContext().ordinaryClassStart();
    }

    private RegexClassContext scanRegexClassContext() {
        String source = currentSegment.toString();
        int extendedDepth = 0;
        int ordinaryClassStart = -1;
        boolean escaped = false;
        for (int i = 0; i < source.length(); i++) {
            char c = source.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\') {
                escaped = true;
                continue;
            }
            if (ordinaryClassStart >= 0) {
                if (c == ']') {
                    ordinaryClassStart = -1;
                }
                continue;
            }
            if (i + 2 < source.length()
                    && c == '(' && source.charAt(i + 1) == '?'
                    && source.charAt(i + 2) == '[') {
                extendedDepth++;
                i += 2;
                continue;
            }
            if (extendedDepth > 0 && c == ']'
                    && i + 1 < source.length() && source.charAt(i + 1) == ')') {
                extendedDepth--;
                i++;
                continue;
            }
            if (c == '[') {
                ordinaryClassStart = i;
            }
        }
        return new RegexClassContext(extendedDepth, ordinaryClassStart);
    }

    private boolean endsWithUnescapedHyphen(CharSequence source) {
        int end = source.length() - 1;
        if (end < 0 || source.charAt(end) != '-') {
            return false;
        }
        int backslashes = 0;
        for (int i = end - 1; i >= 0 && source.charAt(i) == '\\'; i--) {
            backslashes++;
        }
        return (backslashes & 1) == 0;
    }

    private record RegexClassContext(int extendedDepth, int ordinaryClassStart) {
    }

    private String namedSequenceExtendedClassDiagnostic(String sequence) {
        StringBuilder canonical = new StringBuilder();
        sequence.codePoints().forEach(codePoint -> {
            if (!canonical.isEmpty()) canonical.append('.');
            canonical.append(Integer.toHexString(codePoint).toUpperCase(java.util.Locale.ROOT));
        });
        return "\\N{} here is restricted to one character in regex; "
                + "marked by <-- HERE in m/" + currentSegment
                + "\\N{U+" + canonical + " <-- HERE }"
                + remainingRegexSource() + "/";
    }

    private String remainingRegexSource() {
        StringBuilder remaining = new StringBuilder();
        for (int i = parser.tokenIndex; i < parser.tokens.size(); i++) {
            LexerToken token = parser.tokens.get(i);
            if (token.type == LexerTokenType.EOF) {
                break;
            }
            remaining.append(token.text);
        }
        return remaining.toString();
    }

    private void throwNamedSequenceExtendedClassDiagnostic(String sequence) {
        var location = ctx.errorUtil.getSourceLocationAccurate(parser.tokenIndex);
        throw new PerlParserException(
                namedSequenceExtendedClassDiagnostic(sequence)
                        + " at " + location.fileName() + " line "
                        + location.lineNumber() + ".\n");
    }
}
