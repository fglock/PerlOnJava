package org.perlonjava.frontend.parser;

import org.perlonjava.app.cli.CompilerOptions;

import org.perlonjava.backend.jvm.EmitterContext;
import org.perlonjava.frontend.astnode.*;
import org.perlonjava.frontend.lexer.Lexer;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.perlmodule.Warnings;
import org.perlonjava.runtime.regex.RegexMarkers;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

import java.util.ArrayList;
import java.util.List;
import java.util.Stack;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Parser for double-quoted strings with case modification and quotemeta support.
 *
 * <p>This class extends StringSegmentParser to handle Perl's double-quoted string syntax,
 * which includes variable interpolation, escape sequences, and case modification operators.
 * Double-quoted strings in Perl support several advanced features:</p>
 *
 * <ul>
 *   <li><strong>Variable interpolation:</strong> $var, @array, ${expr}, @{expr}</li>
 *   <li><strong>Escape sequences:</strong> \n, \t, \x{hex}, \N{unicode_name}</li>
 *   <li><strong>Case modification:</strong> \U...\E (uppercase), \L...\E (lowercase)</li>
 *   <li><strong>Single character case:</strong> \\u (next char upper), \l (next char lower)</li>
 *   <li><strong>Quote metacharacters:</strong> \Q...\E (escape regex metacharacters)</li>
 * </ul>
 *
 * <h3>Case Modification System</h3>
 * <p>The parser maintains a stack of active case modifiers. When a case modifier like \U
 * is encountered, all subsequent text and interpolated variables are wrapped in the
 * appropriate case conversion function. Modifiers can be nested, but conflicting
 * modifiers (like \L inside \U) will terminate the previous modifier.</p>
 *
 * <h3>Examples</h3>
 * <pre>
 * "Hello \U$name\E"        # uc($name)
 * "Hello \\u$name"          # ucfirst($name)
 * "\L\U$text\E\E"          # lc(uc($text))
 * "Value: \Q$special\E"    # quotemeta($special)
 * </pre>
 *
 * @see StringSegmentParser
 * @see StringParser
 */
public class StringDoubleQuoted extends StringSegmentParser {

    /**
     * Stack of active case modifiers.
     *
     * <p>Case modifiers can be nested, so we use a stack to track them.
     * When \E is encountered, we pop and apply the most recent modifier.
     * The stack allows complex nesting like \L outer \U inner \E \E.
     */
    private final Stack<CaseModifier> caseModifiers = new Stack<>();

    @Override
    protected boolean regexCodeBlocksAreActive() {
        // Text inside \Q, \U, \L, and the other interpolation modifiers is
        // transformed before it becomes regex source. Perl therefore treats an
        // executable-looking group there as runtime-generated source, not as a
        // literal callback visible to the quote lexer.
        return caseModifiers.isEmpty() && super.regexCodeBlocksAreActive();
    }

    /**
     * Private constructor for StringDoubleQuoted parser.
     *
     * <p>Use {@link #parseDoubleQuotedString} factory method to create instances.
     *
     * @param ctx          The emitter context for error reporting
     * @param tokens       The tokenized string content
     * @param parser       The parser instance for complex expressions
     * @param tokenIndex   The starting token position
     * @param isRegex      True if parsing regex pattern (affects interpolation)
     * @param parseEscapes True to process escape sequences, false to preserve them
     */
    private StringDoubleQuoted(EmitterContext ctx, List<LexerToken> tokens,
                               Parser parser, int tokenIndex, boolean isRegex,
                               boolean parseEscapes, boolean interpolateVariable,
                               boolean isRegexReplacement,
                               boolean isRegexQuoteConstruction,
                               boolean deferNamedCharacterDiagnosticsToRegex) {
        super(ctx, tokens, parser, tokenIndex, isRegex, parseEscapes,
                interpolateVariable, isRegexReplacement,
                isRegexQuoteConstruction, deferNamedCharacterDiagnosticsToRegex);
    }

    /**
     * Parses a double-quoted string, handling escape sequences and variable interpolation.
     *
     * <p>This is the main entry point for parsing double-quoted strings. It handles:
     * <ul>
     *   <li>Creating a lexer for the string content</li>
     *   <li>Tokenizing the content</li>
     *   <li>Creating a parser instance</li>
     *   <li>Delegating to the StringDoubleQuoted parser</li>
     * </ul>
     *
     * @param ctx                 The emitter context for logging and error handling
     * @param rawStr              The parsed string data containing the string content and position info
     * @param parseEscapes        Whether to process escape sequences or preserve them literally
     * @param interpolateVariable Whether to interpolate variables
     * @param isRegexReplacement  Whether this is in a regex replacement context
     * @return An AST node representing the parsed string
     */
    static Node parseDoubleQuotedString(EmitterContext ctx, StringParser.ParsedString rawStr, boolean parseEscapes, boolean interpolateVariable, boolean isRegexReplacement) {
        return parseDoubleQuotedString(ctx, rawStr, parseEscapes, interpolateVariable, isRegexReplacement, null, null, true);
    }

    /**
     * Parses a double-quoted string with optional shared heredoc state.
     *
     * <p>This overloaded version allows sharing heredoc nodes with a parent parser,
     * enabling proper handling of heredocs within string interpolation contexts.
     *
     * @param ctx                 The emitter context for logging and error handling
     * @param rawStr              The parsed string data containing the string content and position info
     * @param parseEscapes        Whether to process escape sequences or preserve them literally
     * @param interpolateVariable Whether to interpolate variables
     * @param isRegexReplacement  Whether this is in a regex replacement context
     * @param sharedHeredocNodes  Optional list of heredoc nodes to share with parent parser
     * @return An AST node representing the parsed string
     */
    static Node parseDoubleQuotedString(EmitterContext ctx, StringParser.ParsedString rawStr, boolean parseEscapes, boolean interpolateVariable, boolean isRegexReplacement, List<OperatorNode> sharedHeredocNodes) {
        return parseDoubleQuotedString(ctx, rawStr, parseEscapes, interpolateVariable, isRegexReplacement, sharedHeredocNodes, null, true);
    }

    /**
     * Parses a double-quoted string with optional shared heredoc state and original parser context.
     *
     * @param ctx                 The emitter context for logging and error handling
     * @param rawStr              The parsed string data containing the string content and position info
     * @param parseEscapes        Whether to process escape sequences or preserve them literally
     * @param interpolateVariable Whether to interpolate variables
     * @param isRegexReplacement  Whether this is in a regex replacement context
     * @param sharedHeredocNodes  Optional list of heredoc nodes to share with parent parser
     * @param originalParser      Optional original parser to preserve context flags (e.g., isInMethod)
     * @return An AST node representing the parsed string
     */
    static Node parseDoubleQuotedString(EmitterContext ctx, StringParser.ParsedString rawStr, boolean parseEscapes, boolean interpolateVariable, boolean isRegexReplacement, List<OperatorNode> sharedHeredocNodes, Parser originalParser) {
        return parseDoubleQuotedString(ctx, rawStr, parseEscapes, interpolateVariable, isRegexReplacement,
                sharedHeredocNodes, originalParser, true);
    }

    /**
     * @param preprocessBracedBackslashQuotes See {@link Parser#preprocessBracedBackslashQuotesInInterpolation}.
     */
    static Node parseDoubleQuotedString(EmitterContext ctx, StringParser.ParsedString rawStr, boolean parseEscapes, boolean interpolateVariable, boolean isRegexReplacement, List<OperatorNode> sharedHeredocNodes, Parser originalParser, boolean preprocessBracedBackslashQuotes) {
        return parseDoubleQuotedString(ctx, rawStr, parseEscapes, interpolateVariable, isRegexReplacement,
                sharedHeredocNodes, originalParser, preprocessBracedBackslashQuotes, false);
    }

    static Node parseDoubleQuotedString(EmitterContext ctx, StringParser.ParsedString rawStr, boolean parseEscapes, boolean interpolateVariable, boolean isRegexReplacement, List<OperatorNode> sharedHeredocNodes, Parser originalParser, boolean preprocessBracedBackslashQuotes, boolean isRegexQuoteConstruction) {
        return parseDoubleQuotedString(ctx, rawStr, parseEscapes, interpolateVariable,
                isRegexReplacement, sharedHeredocNodes, originalParser,
                preprocessBracedBackslashQuotes, isRegexQuoteConstruction, false);
    }

    static Node parseDoubleQuotedString(EmitterContext ctx, StringParser.ParsedString rawStr,
                                        boolean parseEscapes, boolean interpolateVariable,
                                        boolean isRegexReplacement,
                                        List<OperatorNode> sharedHeredocNodes,
                                        Parser originalParser,
                                        boolean preprocessBracedBackslashQuotes,
                                        boolean isRegexQuoteConstruction,
                                        boolean regexExtended) {
        return parseDoubleQuotedString(ctx, rawStr, parseEscapes,
                interpolateVariable, isRegexReplacement, sharedHeredocNodes,
                originalParser, preprocessBracedBackslashQuotes,
                isRegexQuoteConstruction, regexExtended, false);
    }

    static Node parseDoubleQuotedString(EmitterContext ctx, StringParser.ParsedString rawStr,
                                        boolean parseEscapes, boolean interpolateVariable,
                                        boolean isRegexReplacement,
                                        List<OperatorNode> sharedHeredocNodes,
                                        Parser originalParser,
                                        boolean preprocessBracedBackslashQuotes,
                                        boolean isRegexQuoteConstruction,
                                        boolean regexExtended,
                                        boolean deferNamedCharacterDiagnosticsToRegex) {
        // Extract the first buffer (double-quoted strings don't have multiple parts like here-docs)
        var input = rawStr.buffers.getFirst();
        // Diagnostics inside a quoted string begin immediately after its
        // opening delimiter. `next` is the first token *after* the complete
        // string and consequently produced an empty `near ""` excerpt.
        var tokenIndex = rawStr.index + 1;

        // In regex context, we preserve escapes for the regex engine
        var isRegex = !parseEscapes;
        if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("parseDoubleQuotedString isRegex:" + isRegex);

        // StringParser represents non-utf8 source text as UTF-8 octets stored in
        // Java chars. Decode those octets while tokenizing interpolation syntax;
        // otherwise continuation bytes (for example 0x80 in a curly quote) are
        // interpreted as source tokens and rejected. Literal segments are encoded
        // back to octets by StringSegmentParser.flushCurrentSegment().
        if (!ctx.symbolTable.isStrictOptionEnabled(org.perlonjava.runtime.perlmodule.Strict.HINT_UTF8)
                && !ctx.compilerOptions.isUnicodeSource
                && !ctx.compilerOptions.isByteStringSource) {
            byte[] octets = new byte[input.length()];
            boolean allOctets = true;
            for (int i = 0; i < input.length(); i++) {
                char ch = input.charAt(i);
                if (ch > 0xff) {
                    allOctets = false;
                    break;
                }
                octets[i] = (byte) ch;
            }
            if (allOctets) {
                try {
                    input = StandardCharsets.UTF_8.newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(octets)).toString();
                } catch (CharacterCodingException ignored) {
                    // This buffer can already contain decoded source characters
                    // rather than UTF-8 octets. Leave it intact; the literal
                    // segment encoder below will turn those characters into
                    // source bytes once interpolation has been tokenized.
                }
            }
        }

        // Tokenize the string content
        var lexer = new Lexer(input);
        var tokens = lexer.tokenize();

        // Create parser with shared heredoc nodes if provided
        var parser = sharedHeredocNodes != null ?
                new Parser(ctx, tokens, sharedHeredocNodes) :
                new Parser(ctx, tokens);

        parser.preprocessBracedBackslashQuotesInInterpolation = preprocessBracedBackslashQuotes;

        // Preserve context flags from original parser if provided
        if (originalParser != null) {
            parser.isInMethod = originalParser.isInMethod;
            parser.isInClassBlock = originalParser.isInClassBlock;
            // Copy any other relevant context flags as needed
        }

        // Set base line number so __LINE__ inside @{[...]} interpolation
        // returns the correct line from the original source, not the inner token list.
        // Use rawStr.index (position of opening delimiter in outer token list).
        parser.baseLineNumber = rawStr.sourceLine;
        parser.baseSourceFileName = ctx.errorUtil
                .getSourceLocationAccurate(rawStr.index).fileName();

        // Create and run the double-quoted string parser with original token offset tracking
        var doubleQuotedParser = new StringDoubleQuoted(ctx, tokens, parser,
                tokenIndex, isRegex, parseEscapes, interpolateVariable,
                isRegexReplacement, isRegexQuoteConstruction,
                deferNamedCharacterDiagnosticsToRegex);
        doubleQuotedParser.setRegexExtended(regexExtended);

        // Set up offset tracking and original string content for proper error reporting
        doubleQuotedParser.setOriginalTokenOffset(tokenIndex);
        doubleQuotedParser.setOriginalStringContent(input);

        return doubleQuotedParser.parse();
    }

    /**
     * Adds a string segment and tracks it for active case modifiers.
     *
     * <p>This override ensures that all segments (both literal text and interpolated
     * variables) are tracked by active case modifiers. This allows modifiers like
     * \U to affect both literal text and variable values.
     *
     * <p>After adding a segment, we check if any single-character modifiers (\\u, \l)
     * should be deactivated, as they only affect one character.
     *
     * @param node The AST node to add as a segment
     */
    @Override
    protected void addStringSegment(Node node) {
        node = prepareStringSegment(node);
        // Add to main segments list
        segments.add(node);

        // Track this segment in all active case modifiers
        // This allows nested modifiers to all track the same content
        for (CaseModifier modifier : caseModifiers) {
            modifier.addSegment(node);
        }

        // Check if any single-char modifiers should be deactivated
        // This happens after they've affected at least one character
        checkSingleCharModifiers();
    }

    /**
     * Override to handle literal text appending with case modifier tracking.
     *
     * <p>When literal text is appended, we need to track whether single-character
     * modifiers (\\u, \l) have affected any content. Once they have, they should
     * be deactivated after the current segment is complete.
     *
     * @param text The literal text to append
     */
    @Override
    protected void appendToCurrentSegment(String text) {
        super.appendToCurrentSegment(text);

        // Mark single-char modifiers as having affected content
        // This is important because \\u and \l only affect the next character
        if (!text.isEmpty() && !caseModifiers.isEmpty() && caseModifiers.peek().isSingleChar) {
            caseModifiers.peek().hasAffectedContent = true;
        }
    }

    /**
     * Parses the string and applies any remaining case modifications.
     *
     * <p>This override ensures that any unclosed case modifiers (missing \E)
     * are still applied to their content. This matches Perl's behavior where
     * a missing \E is implicitly added at the end of the string.
     *
     * @return The final AST node representing the parsed string
     */
    @Override
    public Node parse() {
        // Parse the string content using the base class
        var result = super.parse();

        // Apply any unclosed case modifications
        // This handles cases like "text \U more text" without \E
        while (!caseModifiers.isEmpty()) {
            applyCaseModifier(caseModifiers.pop());
        }

        return needsStructuredRegexTemplate() ? buildResult() : createJoinNode(segments);
    }

    /**
     * Checks and deactivates single-character modifiers after they've affected content.
     *
     * <p>Single-character modifiers (\\u and \l) only affect the next character.
     * Once they've modified something, they should be removed from the stack
     * and their accumulated content should be wrapped in the appropriate function.
     */
    private void checkSingleCharModifiers() {
        // Process all single-char modifiers that have affected content
        while (!caseModifiers.isEmpty() &&
                caseModifiers.peek().isSingleChar &&
                caseModifiers.peek().hasAffectedContent) {
            applyCaseModifier(caseModifiers.pop());
        }
    }

    /**
     * Applies a case modification to its associated segments.
     *
     * <p>This method:
     * <ol>
     *   <li>Determines the appropriate Perl function for the modifier</li>
     *   <li>Creates a joined node from all segments affected by the modifier</li>
     *   <li>Wraps the content in the case function (uc, lc, ucfirst, lcfirst, quotemeta)</li>
     *   <li>Replaces the original segments with the case-modified node</li>
     *   <li>Updates parent modifiers to reference the new node</li>
     * </ol>
     *
     * @param modifier The case modifier to apply
     */
    private void applyCaseModifier(CaseModifier modifier) {
        if (modifier.segments.isEmpty()) {
            return;
        }

        // Map modifier type to Perl function name
        String operator = switch (modifier.type) {
            case "U" -> "uc";       // \U - uppercase
            case "L" -> "lc";       // \L - lowercase
            case "F" -> "fc";       // \F - foldcase
            case "u" -> "ucfirst";  // \\u - uppercase first
            case "l" -> "lcfirst";  // \l - lowercase first
            case "Q" -> "quotemeta"; // \Q - quote metacharacters
            default -> null;
        };

        if (operator == null) {
            return;
        }

        // Create case-modified node
        var contentNode = createJoinNode(modifier.segments);

        // Single-char modifiers (backslash-u, backslash-l) inside a region modifier
        // (backslash-L/U/F) need the region's case function applied FIRST,
        // then the single-char on top.  Otherwise a `\L` region followed
        // by an inner single-char modifier becomes lc(ucfirst(...)) —
        // which lowercases the freshly-uppercased
        // first char and produces the wrong result.  Real Perl applies
        // the modifiers per-character left-to-right: at the first char
        // both `\L` and the single-char are active and the single-char
        // (the more recent one) wins; for the rest only `\L` is active.
        // Equivalent expression: ucfirst(lc($1)).
        if (modifier.isSingleChar && !caseModifiers.isEmpty()) {
            CaseModifier outer = caseModifiers.peek();
            String outerOp = switch (outer.type) {
                case "U" -> "uc";
                case "L" -> "lc";
                case "F" -> "fc";
                case "Q" -> "quotemeta";
                default -> null;
            };
            // Only apply the pre-wrap if the outer modifier is a region
            // type (\L/\U/\F/\Q) AND it actually tracks these same
            // segments — otherwise we'd double-wrap segments owned by
            // a different modifier.
            if (outerOp != null && outer.segments.containsAll(modifier.segments)) {
                contentNode = new OperatorNode(outerOp, contentNode, parser.tokenIndex);
            }
        }

        var caseModifiedNode = new OperatorNode(operator, contentNode, parser.tokenIndex);

        // Replace segments with case-modified node
        int firstIndex = segments.indexOf(modifier.segments.getFirst());
        if (firstIndex >= 0) {
            // Remove all segments of this modifier
            segments.removeAll(modifier.segments);
            // Insert the case-modified node at the original position
            segments.add(firstIndex, caseModifiedNode);

            // Update parent modifiers to reference the new node instead of the old segments
            // This maintains proper nesting when modifiers are nested.
            //
            // For single-char modifiers that already pre-wrapped with the
            // outer's operator above, REMOVE the segments from the outer's
            // tracking entirely — we don't want the outer to wrap again.
            for (CaseModifier parent : caseModifiers) {
                boolean removed = parent.segments.removeAll(modifier.segments);
                if (!removed) continue;
                if (modifier.isSingleChar && parent == caseModifiers.peek()) {
                    // pre-wrapped by outer's op above; do not re-add so
                    // the outer modifier won't wrap with lc/uc/fc again
                    // for these segments. (Other ancestors still wrap.)
                    continue;
                }
                parent.segments.add(caseModifiedNode);
            }
        }
    }

    /**
     * Creates an interpolation node from string segments.
     *
     * <p>This utility method handles Perl's double-quoted string context:
     * <ul>
     *   <li>Empty list: returns empty string node</li>
     *   <li>Single string segment: returns it directly</li>
     *   <li>Single non-string segment: stringifies it</li>
     *   <li>Multiple segments: concatenates left-to-right so {@code .}
     *       overload is preserved</li>
     * </ul>
     *
     * <p>Do not lower multiple interpolation segments to
     * {@code join("", ...)}. System Perl stringifies a single {@code "$obj"},
     * but multi-segment interpolation such as {@code "$obj suffix"} behaves
     * like concatenation and dispatches {@code .} overload. {@code join}
     * would bypass that overload and force plain stringification. Array
     * interpolation still arrives here as its own {@code join($", @array)}
     * segment, so the special list separator behavior is preserved.
     *
     * @param nodes The list of interpolation segments
     * @return A single node representing the interpolated content
     */
    private Node createJoinNode(List<Node> nodes) {
        return switch (nodes.size()) {
            case 0 -> new StringNode("", parser.tokenIndex);
            case 1 -> {
                var result = nodes.getFirst();
                if (result instanceof StringNode) {
                    yield result;
                }
                // In regex context, return the variable directly so qr overload can work
                if (isRegex) {
                    yield result;
                }
                // Single non-string segment needs to be converted to string
                // This ensures overloaded objects are properly stringified in string context
                var listNode = new ListNode(parser.tokenIndex);
                listNode.elements.add(result);
                yield new BinaryOperatorNode("join_interpolation", new StringNode("", parser.tokenIndex), listNode, parser.tokenIndex);
            }
            default -> {
                Node result = nodes.getFirst();
                for (int i = 1; i < nodes.size(); i++) {
                    result = new BinaryOperatorNode(".", result, nodes.get(i), parser.tokenIndex);
                }
                yield result;
            }
        };
    }

    /**
     * Parses escape sequences based on context.
     *
     * <p>Delegates to different escape handling based on the parseEscapes flag:
     * <ul>
     *   <li>parseEscapes=true: Process escapes like \n to actual newline</li>
     *   <li>parseEscapes=false: Preserve escapes for regex engine</li>
     * </ul>
     *
     * <p>Note: \Q...\E quotemeta regions are handled via the case-modifier stack
     * (pushing a "Q" modifier in the \Q handler and applying it in \E), so no
     * special in-string state is needed. Inside \Q, escape sequences and variable
     * interpolation continue to work normally; the accumulated content is wrapped
     * in quotemeta() at the point where \E is encountered.
     */
    @Override
    protected void parseEscapeSequence() {
        if (parseEscapes) {
            parseDoubleQuotedEscapes();
        } else {
            parseDoubleQuotedEscapesRegex();
        }
    }

    private void parseDoubleQuotedEscapesRegex() {
        // In regex context, preserve almost all escape sequences literally
        // The regex engine will process them

        // Consume the character after the backslash
        var escape = TokenUtils.consumeChar(parser);

        switch (escape) {
            // Case modification end marker
            case "E" -> {
                // Flush any pending literal text
                flushCurrentSegment();
                // Pop and apply the most recent case modifier
                if (!caseModifiers.isEmpty()) {
                    applyCaseModifier(caseModifiers.pop());
                } else {
                    appendToCurrentSegment(RegexMarkers.LITERAL_USELESS_CASE_ESCAPE);
                }
            }

            // Case modifiers
            case "U" -> startCaseModifier("U", false);  // Uppercase until \E
            case "L" -> startCaseModifier("L", false);  // Lowercase until \E
            case "F" -> startCaseModifier("F", false);  // Foldcase until \E
            case "u" -> startCaseModifier("u", true);   // Uppercase next char
            case "l" -> startCaseModifier("l", true);   // Lowercase next char

            // Quotemeta modifier
            case "Q" -> {
                flushCurrentSegment();
                caseModifiers.push(new CaseModifier("Q", false));
            }

            // A regex control escape consumes its operand before normal string
            // interpolation sees it. In particular, the '@' in \c@ is not the
            // start of @- when used in a range such as [\c@-\c_].
            case "c" -> appendToCurrentSegment("\\c" + TokenUtils.consumeChar(parser));

            // Resolve lexical charnames while their compile-time %^H scope is
            // still active. Multi-character and empty results are encoded as
            // private regex tokens for Joni; ordinary names retain their
            // original spelling for qr// stringification and diagnostics.
            case "N" -> handleUnicodeNameEscape();

            // Preserve Unicode property escapes for the regex backend, but
            // diagnose deprecated property names here while their original
            // spelling, lexical warning scope, and source location are intact.
            case "p", "P" -> preserveUnicodePropertyEscape(escape);

            // Unknown escape - treat as literal character
            default -> appendLiteralToCurrentSegment("\\" + escape);
        }
    }

    private void preserveUnicodePropertyEscape(String escape) {
        appendToCurrentSegment("\\" + escape);
        String remaining = TokenUtils.toText(
                tokens, parser.tokenIndex, tokens.size() - 1);
        if (!remaining.startsWith("{")) {
            return;
        }

        int close = remaining.indexOf('}', 1);
        if (close >= 0) {
            warnDeprecatedUnicodeProperty(remaining.substring(1, close));
        }
    }

    private void warnDeprecatedUnicodeProperty(String sourceProperty) {
        String sourceWithoutNegation = sourceProperty.replaceFirst("^\\^?", "");
        String spelling = sourceWithoutNegation.replaceFirst("^\\s*", "");
        String[] assignment = spelling.split("[=:]", 2);
        String property = normalizeUnicodePropertyPart(assignment[0]);
        String value = assignment.length == 2
                ? normalizeUnicodePropertyPart(assignment[1]) : null;
        String reason = null;

        if (property.equals("hyphen") || property.equals("ishyphen")) {
            boolean canonicalIsAlias = assignment.length == 1
                    && (sourceWithoutNegation.equals("IsHyphen")
                        || sourceWithoutNegation.equals("Is_Hyphen"));
            if (!canonicalIsAlias) {
                reason = "Supplanted by Line_Break property values; "
                        + "see www.unicode.org/reports/tr14";
            }
        } else if (value != null
                && (value.equals("surrogate") || value.equals("sg"))
                && (property.equals("linebreak")
                    || property.equals("islinebreak")
                    || property.equals("lb")
                    || property.equals("islb"))) {
            reason = "Surrogates should never appear in well-formed text, "
                    + "and therefore shouldn't be the basis for line breaking";
        }
        if (reason == null) {
            return;
        }

        String category = "deprecated::unicode_property_name";
        if (ctx.symbolTable.isWarningCategoryDisabled(category)) {
            return;
        }
        String message = "Use of '" + spelling
                + "' in \\p{} or \\P{} is deprecated because: " + reason;
        RuntimeScalar text = new RuntimeScalar(message);
        RuntimeScalar location = new RuntimeScalar(
                ctx.errorUtil.warningLocation(tokenIndex));
        if (ctx.symbolTable.isWarningCategoryEnabled(category)) {
            if (ctx.symbolTable.isFatalWarningCategory(category)) {
                WarnDie.die(text, location);
            } else {
                WarnDie.warn(text, location);
            }
        } else {
            Warnings.warnWithCategory(category, message, location.toString());
        }
    }

    private static String normalizeUnicodePropertyPart(String part) {
        return part.replaceAll("[\\s_-]", "")
                .toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * Processes escape sequences for double-quoted strings.
     *
     * <p>This method handles all escape sequences valid in double-quoted strings:
     * <ul>
     *   <li>Standard escapes: \n, \t, \r, etc.</li>
     *   <li>Literal escapes: \\, \"</li>
     *   <li>Octal escapes: \123</li>
     *   <li>Hex escapes: \x41, \x{263A}</li>
     *   <li>Control chars: \cA</li>
     *   <li>Unicode names: \N{LATIN SMALL LETTER A}</li>
     *   <li>Case modifiers: \U, \L, \\u, \l, \E</li>
     *   <li>Quotemeta: \Q...\E</li>
     * </ul>
     */
    private void parseDoubleQuotedEscapes() {
        var token = tokens.get(parser.tokenIndex);

        // In an s/// replacement, \1 through \9 are capture references, not
        // octal character escapes.  Keeping them as ordinary quoted-string
        // escapes turns `s/(x)/\1/` into a control character and breaks
        // substitutions that retain a delimiter through a backreference.
        if (isRegexReplacement && token.type == LexerTokenType.NUMBER
                && token.text.length() == 1
                && token.text.charAt(0) >= '1' && token.text.charAt(0) <= '9') {
            flushCurrentSegment();
            hasRuntimeInterpolation = true;
            String group = TokenUtils.consumeChar(parser);
            addStringSegment(new OperatorNode("$", new IdentifierNode(group, tokenIndex), tokenIndex));
            return;
        }

        // Handle octal escapes (\123)
        // Octal escapes start with a digit 0-7
        if (token.type == LexerTokenType.NUMBER) {
            var octalStr = new StringBuilder(TokenUtils.consumeChar(parser));
            var chr = TokenUtils.peekChar(parser);
            // Collect up to 3 octal digits
            while (octalStr.length() < 3 && chr.compareTo("0") >= 0 && chr.compareTo("7") <= 0) {
                octalStr.append(TokenUtils.consumeChar(parser));
                chr = TokenUtils.peekChar(parser);
            }
            // Convert octal to character
            appendToCurrentSegment(String.valueOf((char) Integer.parseInt(octalStr.toString(), 8)));
            return;
        }

        // Consume the character after the backslash
        var escape = TokenUtils.consumeChar(parser);

        // Trailing backslash at end of string content — treat as literal \
        // This happens when $\ consumes a \ for the variable name, leaving
        // a lone \ before end-of-string with no escape partner.
        if (escape.isEmpty()) {
            appendToCurrentSegment("\\");
            return;
        }

        switch (escape) {
            // Standard escapes - convert to actual characters
            case "\\" -> appendToCurrentSegment("\\");
            case "\"" -> appendToCurrentSegment("\"");
            case "n" -> appendToCurrentSegment("\n");
            case "t" -> appendToCurrentSegment("\t");
            case "r" -> appendToCurrentSegment("\r");
            case "f" -> appendToCurrentSegment("\f");
            case "b" -> appendToCurrentSegment("\b");
            case "a" -> appendToCurrentSegment(String.valueOf((char) 7));  // ASCII bell
            case "e" -> appendToCurrentSegment(String.valueOf((char) 27)); // ASCII escape
            case "$" -> appendToCurrentSegment("$");

            // Control character: \cX
            case "c" -> {
                var controlChar = TokenUtils.consumeChar(parser);
                appendToCurrentSegment(controlCharacterValue(controlChar));
            }

            // Case modification end marker
            case "E" -> {
                // Flush any pending literal text
                flushCurrentSegment();
                // Pop and apply the most recent case modifier
                if (!caseModifiers.isEmpty()) {
                    applyCaseModifier(caseModifiers.pop());
                }
            }

            // Case modifiers
            case "U" -> startCaseModifier("U", false);  // Uppercase until \E
            case "L" -> startCaseModifier("L", false);  // Lowercase until \E
            case "F" -> startCaseModifier("F", false);  // Foldcase until \E
            case "u" -> startCaseModifier("u", true);   // Uppercase next char
            case "l" -> startCaseModifier("l", true);   // Lowercase next char

            // Quotemeta modifier
            case "Q" -> {
                flushCurrentSegment();
                caseModifiers.push(new CaseModifier("Q", false));
            }

            // Other escape sequences
            case "x" -> handleHexEscape();           // \x41 or \x{263A}
            case "o" -> handleOctalEscape();         // \o{100}
            case "N" -> handleUnicodeNameEscape();   // \N{UNICODE NAME}

            // Unknown escape - treat as literal character
            default -> appendToCurrentSegment(escape);
        }
    }

    /**
     * Starts a new case modifier.
     *
     * <p>This method handles the complex interaction between case modifiers:
     * <ul>
     *   <li>Flushes pending literal text before starting modifier</li>
     *   <li>Handles conflicts between \L and \U (they cancel each other)</li>
     *   <li>Pushes new modifier onto the stack</li>
     *   <li>Validates that conflicting modifiers have content between them</li>
     * </ul>
     *
     * @param type         The modifier type ("U", "L", "u", or "l")
     * @param isSingleChar True for \\u and \l (affect only next character)
     */
    private void startCaseModifier(String type, boolean isSingleChar) {
        // Flush any pending literal text
        flushCurrentSegment();

        // Handle conflicting modifiers
        // \L and \U cancel each other out when they meet
        if (!caseModifiers.isEmpty()) {
            var top = caseModifiers.peek();
            if (!top.isSingleChar && !isSingleChar && top.type.equals(type)
                    && top.segments.isEmpty() && currentSegment.isEmpty()) {
                // Perl rejects a repeated range modifier with no intervening
                // content, for example "\\L\\L".  Treating it as a nested
                // no-op incorrectly accepts malformed quoted strings.
                var location = ctx.errorUtil.getSourceLocationAccurate(tokenIndex);
                throw new PerlCompilerException(
                        ctx.errorUtil.errorMessage(tokenIndex, "syntax error")
                                + "Execution of " + location.fileName()
                                + " aborted due to compilation errors.\n");
            }
            if ((top.type.equals("L") && type.equals("U")) ||
                    (top.type.equals("U") && type.equals("L"))) {
                // Check if there's no content between the modifiers
                if (top.segments.isEmpty() && currentSegment.isEmpty()) {
                    // Perl doesn't allow \L\U or \U\L with no content between
                    throw new RuntimeException("syntax error: \\" + top.type + "\\" + type + " is not allowed");
                }
                // Apply the previous modifier before starting the new one
                applyCaseModifier(caseModifiers.pop());
            }
        }

        // Push the new modifier onto the stack
        caseModifiers.push(new CaseModifier(type, isSingleChar));
    }

    /**
     * Simple case modifier tracking class.
     *
     * <p>This class tracks:
     * <ul>
     *   <li>The type of modifier (U, L, u, l, Q)</li>
     *   <li>Whether it's single-character (u, l) or range-based (U, L, Q)</li>
     *   <li>All segments affected by this modifier</li>
     *   <li>Whether single-char modifiers have affected any content</li>
     * </ul>
     */
    private static class CaseModifier {
        /**
         * The modifier type: "U", "L", "u", "l", or "Q"
         */
        final String type;

        /**
         * True for \\u and \l (single character), false for \U, \L, and \Q (ranges)
         */
        final boolean isSingleChar;

        /**
         * List of segments affected by this modifier
         */
        final List<Node> segments = new ArrayList<>();

        /**
         * For single-char modifiers, tracks if they've modified anything yet
         */
        boolean hasAffectedContent = false;

        /**
         * Creates a new case modifier.
         *
         * @param type         The modifier type
         * @param isSingleChar Whether this is a single-character modifier
         */
        CaseModifier(String type, boolean isSingleChar) {
            this.type = type;
            this.isSingleChar = isSingleChar;
        }

        /**
         * Adds a segment to this modifier's scope.
         *
         * @param node The segment to track
         */
        void addSegment(Node node) {
            segments.add(node);
            // Single-char modifiers are immediately marked as having affected content
            if (isSingleChar) {
                hasAffectedContent = true;
            }
        }
    }
}
