package org.perlonjava.frontend.parser;

import org.perlonjava.app.cli.CompilerOptions;

import org.perlonjava.frontend.astnode.ListNode;
import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.astnode.OperatorNode;
import org.perlonjava.frontend.astnode.StringNode;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.PerlParserException;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.perlonjava.frontend.parser.StringParser.parseRawString;
import static org.perlonjava.runtime.perlmodule.Strict.HINT_UTF8;

public class ParseHeredoc {
    static OperatorNode parseHeredoc(Parser parser, String tokenText) {
        // Check if the token is a tilde, indicating heredoc indentation
        boolean indent = false;
        if (tokenText.equals("~")) {
            indent = true;
            parser.tokenIndex++;
        }
        OperatorNode node = new OperatorNode("HEREDOC", null, parser.tokenIndex);
        node.setAnnotation("indent", indent);
        if (SourceByteUtf8.isActive(parser)) node.setAnnotation("heredocByteSourceUtf8", true);

        LexerToken token = TokenUtils.peek(parser);
        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("Heredoc " + token);
        tokenText = token.text;
        String delimiter = "";
        String identifier = "";

        // Check for backslash (which means single-quoted heredoc)
        if (token.type == LexerTokenType.OPERATOR && tokenText.equals("\\")) {
            delimiter = "'";
            TokenUtils.consume(parser); // consume the backslash
            token = TokenUtils.peek(parser); // get the identifier
            if (token.type == LexerTokenType.IDENTIFIER) {
                identifier = token.text;
                TokenUtils.consume(parser);
            } else {
                throw new PerlCompilerException(parser.tokenIndex, "Expecting identifier after \\ in heredoc", parser.ctx.errorUtil);
            }
        } else if (tokenText.length() == 1 && "'`\"".contains(tokenText)) {
            delimiter = tokenText;
            // Lexer tokenizes <<`LABEL` as: ` LABEL ` (opening/closing backticks are separate tokens).
            // parseRawString("q") does not handle a NUMBER in the middle, so grab LABEL here and skip q().
            if ("`".equals(delimiter)
                    && token.type == LexerTokenType.OPERATOR
                    && parser.tokenIndex + 2 < parser.tokens.size()) {
                LexerToken mid = parser.tokens.get(parser.tokenIndex + 1);
                LexerToken end = parser.tokens.get(parser.tokenIndex + 2);
                if ((mid.type == LexerTokenType.IDENTIFIER || mid.type == LexerTokenType.NUMBER)
                        && end.type == LexerTokenType.OPERATOR
                        && "`".equals(end.text)) {
                    TokenUtils.consume(parser);
                    identifier = mid.text;
                    TokenUtils.consume(parser);
                    TokenUtils.consume(parser);
                }
            }
            if ("`".equals(delimiter)
                    && parser.tokenIndex + 1 < parser.tokens.size()
                    && "\\".equals(parser.tokens.get(parser.tokenIndex + 1).text)) {
                throw new PerlCompilerException(parser.tokenIndex,
                        "Unterminated delimiter for here document", parser.ctx.errorUtil);
            }
        } else if (token.type == LexerTokenType.IDENTIFIER || token.type == LexerTokenType.NUMBER) {
            delimiter = "\"";
            identifier = tokenText;
            TokenUtils.consume(parser);
        } else {
            throwBareHeredocDiagnostic(parser);
        }
        node.setAnnotation("delimiter", delimiter);
        if (identifier.isEmpty()) {
            // Consume identifier string using `q()`
            Node identifierNode;
            try {
                identifierNode = parseRawString(parser, "q");
            } catch (PerlCompilerException e) {
                if (e.getMessage() != null && e.getMessage().startsWith("Can't find string terminator")) {
                    throw PerlCompilerException.withSourceLocation(parser.tokenIndex,
                            "Unterminated delimiter for here document", parser.ctx.errorUtil);
                }
                throw e;
            }
            if (identifierNode instanceof StringNode stringNode) {
                identifier = stringNode.value;
            } else {
                throwBareHeredocDiagnostic(parser);
            }
        }
        node.setAnnotation("identifier", identifier);

        // Perl diagnoses `0<<<<""0` as a number immediately following an
        // empty here-doc delimiter, rather than reducing the expression to a
        // generic syntax error.  Preserve that diagnostic before the normal
        // parser attempts to consume the trailing numeric token.
        if (identifier.isEmpty()
                && parser.tokenIndex < parser.tokens.size()
                && parser.tokens.get(parser.tokenIndex).type == LexerTokenType.NUMBER) {
            int numberIndex = parser.tokenIndex;
            var location = parser.ctx.errorUtil.getSourceLocationAccurate(numberIndex);
            throw new PerlCompilerException(
                    "Number found where operator expected (Missing operator before \""
                            + parser.tokens.get(numberIndex).text + "\"?) at "
                            + location.fileName() + " line " + location.lineNumber()
                            + ", near \"<<\"\"" + parser.tokens.get(numberIndex).text + "\"");
        }

        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("Heredoc " + node);
        parser.getHeredocNodes().add(node);
        return node;
    }

    /** Perl reports a bare heredoc marker without a generic parser excerpt. */
    private static void throwBareHeredocDiagnostic(Parser parser) {
        var location = parser.ctx.errorUtil.getSourceLocationAccurate(parser.tokenIndex);
        throw new PerlParserException("Use of bare << to mean <<\"\" is forbidden at "
                + location.fileName() + " line " + location.lineNumber() + ".\n");
    }

    static void heredocError(Parser parser) {
        // Try to get heredoc info if available, otherwise use generic message
        if (!parser.getHeredocNodes().isEmpty()) {
            OperatorNode heredoc = parser.getHeredocNodes().getLast();
            heredocError(parser, heredoc);
        } else {
            // Generic error when we don't have heredoc info
            throw new PerlCompilerException(parser.tokenIndex, "Can't find string terminator anywhere before EOF", parser.ctx.errorUtil);
        }
    }

    static void heredocError(Parser parser, OperatorNode heredoc) {
        throw PerlCompilerException.withSourceLocation(
                heredoc.tokenIndex,
                "Can't find string terminator \"" + heredoc.getAnnotation("identifier") + "\" anywhere before EOF",
                parser.ctx.errorUtil);
    }

    public static void parseHeredocAfterNewline(Parser parser) {
        parser.debugHeredocState("HEREDOC_PROCESSING_START");
        List<OperatorNode> heredocNodes = parser.getHeredocNodes();
        List<LexerToken> tokens = parser.tokens;
        int newlineIndex = parser.tokenIndex;
        int triggeringNewlineIndex = newlineIndex;

        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("ParseHeredoc.parseHeredocAfterNewline: Starting at tokenIndex=" + newlineIndex + ", heredoc count=" + heredocNodes.size() + ", total tokens=" + tokens.size());

        // Create a list to track heredocs we couldn't process
        List<OperatorNode> deferredHeredocs = new ArrayList<>();

        while (!heredocNodes.isEmpty()) {
            OperatorNode heredocNode = heredocNodes.removeFirst(); // Remove immediately

            String delimiter = (String) heredocNode.getAnnotation("delimiter");
            String identifier = (String) heredocNode.getAnnotation("identifier");
            boolean indent = heredocNode.getBooleanAnnotation("indent");

            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("Processing heredoc with identifier: " + identifier + ", delimiter: " + delimiter);

            // Check if we have enough tokens to potentially find this heredoc
            // If we're near the end of tokens and haven't found content yet, defer this heredoc
            if (newlineIndex + 1 >= tokens.size()) {
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("Deferring heredoc " + identifier + " - not enough tokens in current context");
                deferredHeredocs.add(heredocNode);
                continue;
            }

            // Consume the heredoc content
            List<String> lines = new ArrayList<>();
            int currentIndex = newlineIndex + 1; // Start after the newline
            String indentWhitespace = "";
            StringBuilder currentLine = new StringBuilder();
            boolean foundTerminator = false; // Track if we found the terminator
            boolean lastTokenWasNewline = false; // Track if last token was a newline

            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("  Looking for heredoc content starting at token index: " + currentIndex);

            while (currentIndex < tokens.size()) {
                LexerToken token = tokens.get(currentIndex);

                // A lone carriage return inside a heredoc is data. The lexer
                // emits CR and LF separately, so treat only a CR followed by
                // LF as a line ending.
                boolean carriageReturnData = token.type == LexerTokenType.NEWLINE
                        && "\r".equals(token.text)
                        && (currentIndex + 1 >= tokens.size()
                            || tokens.get(currentIndex + 1).type != LexerTokenType.NEWLINE
                            || !"\n".equals(tokens.get(currentIndex + 1).text));

                // Debug: Log current token
                if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("  Token[" + currentIndex + "]: type=" + token.type + ", text='" + token.text.replace("\n", "\\n") + "'");

                // EOF normally terminates a line only for a nonempty delimiter.
                // The exception is <<~'' with a whitespace-only final line: that
                // line is the indented empty terminator even without a trailing
                // newline.  A plain <<"" followed by data at EOF must still be
                // reported as an unterminated heredoc.
                boolean eofIsIndentedEmptyTerminator = token.type == LexerTokenType.EOF
                        && indent
                        && identifier.isEmpty()
                        && currentLine.chars().allMatch(Character::isWhitespace);
                if (token.type == LexerTokenType.NEWLINE && !carriageReturnData
                        || (!identifier.isEmpty() && token.type == LexerTokenType.EOF)
                        || eofIsIndentedEmptyTerminator) {
                    lastTokenWasNewline = (token.type == LexerTokenType.NEWLINE);
                    // End of the current line. CRLF pairs are consumed together above.
                    String line = currentLine.toString();
                    if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("  Completed line: '" + line + "'");
                    lines.add(line);
                    currentLine.setLength(0); // Reset the current line

                    // Check if this line is the end marker
                    String lineToCompare = line;
                    if (indent) {
                        // An indented terminator may itself start with whitespace.
                        // Do not strip all leading whitespace: for <<~' EOF', the
                        // final space before EOF belongs to the delimiter, while
                        // only the preceding whitespace is indentation.
                        int identifierStart = line.length() - identifier.length();
                        if (identifierStart < 0 || !line.endsWith(identifier)) {
                            currentIndex++;
                            continue;
                        }
                        String candidateIndent = line.substring(0, identifierStart);
                        if (!candidateIndent.chars().allMatch(Character::isWhitespace)) {
                            currentIndex++;
                            continue;
                        }
                        lineToCompare = identifier;
                        indentWhitespace = candidateIndent;
                    }

                    if (lineToCompare.equals(identifier)) {
                        // End of heredoc - remove the end marker line from the content
                        lines.removeLast();

                        // Determine the indentation of the end marker
                        if (!indent) {
                            indentWhitespace = line.substring(0, line.length() - lineToCompare.length());
                        }
                        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("Detected end marker indentation: '" + indentWhitespace + "'");
                        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("Found heredoc terminator '" + identifier + "' at token index " + currentIndex);
                        foundTerminator = true; // Mark that we found the terminator
                        break;
                    }

                    currentIndex += "\r".equals(token.text)
                            && currentIndex + 1 < tokens.size()
                            && tokens.get(currentIndex + 1).type == LexerTokenType.NEWLINE
                            && "\n".equals(tokens.get(currentIndex + 1).text) ? 2 : 1;
                } else {
                    // Append the token to the current line
                    if (token.type == LexerTokenType.CONFLICT_MARKER) {
                        // This line is being consumed as heredoc data (or as
                        // its terminator), so it is not a source marker.
                        tokens.set(currentIndex, LexerToken.of(LexerTokenType.STRING, token.text));
                    }
                    currentLine.append(token.text);
                    currentIndex++;
                }
            }

            // Check if we found the terminator
            if (!foundTerminator) {
                // Special case: blank identifier at EOF
                // If identifier is empty and we're at EOF AND the last token was a newline,
                // treat EOF as an implicit blank line terminator
                if (identifier.isEmpty() && lastTokenWasNewline &&
                        (currentIndex >= tokens.size() ||
                                (currentIndex < tokens.size() && tokens.get(currentIndex).type == LexerTokenType.EOF))) {
                    // The last line we collected should be the content
                    // An implicit blank line at EOF terminates the heredoc
                    if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("Blank heredoc terminated by EOF after newline");
                    foundTerminator = true;
                }
                // If we're at EOF and still haven't found the terminator, this is an error
                else if (currentIndex >= tokens.size() ||
                        (currentIndex < tokens.size() && tokens.get(currentIndex).type == LexerTokenType.EOF)) {
                    // This is a real error - the terminator is missing
                    heredocError(parser, heredocNode);
                } else {
                    // Otherwise, if we're in a nested context, defer for parent to handle
                    if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("Heredoc " + identifier + " terminator not found in current context - deferring");
                    deferredHeredocs.add(heredocNode);
                    continue;
                }
            }

            // Handle indentation
            if (indent) {
                // Strip the end marker's indentation from each line
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i);
                    if (line.startsWith(indentWhitespace)) {
                        lines.set(i, line.substring(indentWhitespace.length()));
                    } else if (!line.trim().isEmpty()) {
                        // If the line doesn't start with the expected indentation, throw an error
                        throw PerlCompilerException.withSourceLocation(
                                heredocNode.tokenIndex,
                                "Indentation on line " + (i + 1) + " of here-doc doesn't match delimiter",
                                parser.ctx.errorUtil);
                    }
                }
            }

            // Reconstruct the content
            StringBuilder content = new StringBuilder();
            for (String line : lines) {
                content.append(line).append("\n");
            }

            String string = content.toString();
            if (heredocNode.getBooleanAnnotation("heredocByteSourceUtf8")) {
                for (int i = newlineIndex + 1; i < currentIndex; i++) {
                    SourceByteUtf8.validateActiveToken(parser, i);
                }
                string = SourceByteUtf8.decodeValidated(string);
            }
            if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("Final heredoc content: <<" + string + ">>");

            // Without `use utf8`, convert Unicode chars back to UTF-8 byte values,
            // matching Perl 5's treatment of source bytes as Latin-1/octets.
            // Skip if source is already ISO-8859-1 (isByteStringSource) — chars already
            // represent raw byte values and need no conversion.
            if (!parser.ctx.symbolTable.isStrictOptionEnabled(HINT_UTF8)
                    && !parser.ctx.compilerOptions.isUnicodeSource
                    && !parser.ctx.compilerOptions.isByteStringSource) {
                string = convertToOctets(string);
            }

            // Rewrite the heredoc node, according to the delimiter
            Node operand = null;
            switch (delimiter) {
                case "'":
                    operand = new StringNode(string, newlineIndex);
                    break;
                case "\"":
                    operand = interpolateString(parser, string, newlineIndex, true);
                    break;
                case "`":
                    Node interpolated = interpolateString(parser, string, newlineIndex, false);
                    List<Node> elements = new ArrayList<>();
                    elements.add(interpolated);
                    ListNode list = new ListNode(elements, newlineIndex);
                    operand = new OperatorNode("qx", list, newlineIndex);
                    break;
                default:
                    throw new PerlCompilerException(newlineIndex, "Unsupported delimiter in heredoc", parser.ctx.errorUtil);
            }

            heredocNode.operator = "scalar";
            heredocNode.operand = operand;
            heredocNode.annotations.clear();

            // Update the token index to skip the heredoc content
            newlineIndex = currentIndex;
        }

        // Re-add deferred heredocs back to the queue for processing in outer context
        heredocNodes.addAll(deferredHeredocs);
        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("ParseHeredoc.parseHeredocAfterNewline: Deferred " + deferredHeredocs.size() + " heredocs back to queue");

        // A quote-like parser can collect a heredoc before its enclosing
        // parser resumes at the triggering newline.  Retain the consumed span
        // so Whitespace.skipWhitespace() skips it instead of interpreting the
        // body a second time.  Do not mutate lexer tokens: their content and
        // newlines are still needed for nested heredocs and source locations.
        if (newlineIndex > triggeringNewlineIndex) {
            parser.heredocNewlineIndex = triggeringNewlineIndex;
            parser.heredocSkipToIndex = newlineIndex;
        }

        parser.debugHeredocState("HEREDOC_AFTER_CLEAR");
        parser.tokenIndex = newlineIndex;
    }

    private static Node interpolateString(Parser parser, String string, int newlineIndex, boolean preprocessBracedBackslashQuotes) {
        ArrayList<String> buffers = new ArrayList<>();
        buffers.add(string);
        int sourceLine = parser.ctx.errorUtil.getSourceLocationAccurate(newlineIndex).lineNumber();
        StringParser.ParsedString rawStr = new StringParser.ParsedString(newlineIndex, sourceLine, buffers, ' ', ' ', ' ', ' ');
        // The constructor's second argument is the next token index, not a
        // logical source line. The interpolated token stream itself begins
        // after this newline, so its first token advances the base line.
        rawStr.sourceLine = sourceLine;

        // When interpolating heredoc content, create a new heredoc context
        // to avoid processing parent heredocs in the wrong context
        List<OperatorNode> heredocContext = new ArrayList<>();

        // Parse the string with the new context, preserving the original parser context
        Node result = StringDoubleQuoted.parseDoubleQuotedString(parser.ctx, rawStr, true, true, false, heredocContext, parser,
                preprocessBracedBackslashQuotes);

        // After parsing, any heredocs declared in this context need to be added to the parent
        parser.getHeredocNodes().addAll(heredocContext);

        return result;
    }

    /**
     * Save the current heredoc state (deep copy of all heredoc nodes)
     */
    public static List<OperatorNode> saveHeredocState(Parser parser) {
        List<OperatorNode> savedHeredocNodes = new ArrayList<>();
        for (OperatorNode node : parser.getHeredocNodes()) {
            // Create a deep copy of the OperatorNode with its annotations
            OperatorNode copy = new OperatorNode(node.operator, node.operand, node.getIndex());
            if (node.annotations != null) {
                copy.annotations = new java.util.HashMap<>(node.annotations);
            }
            savedHeredocNodes.add(copy);
        }
        return savedHeredocNodes;
    }

    /**
     * Restore heredoc state if backtracking consumed processed heredocs
     */
    public static void restoreHeredocStateIfNeeded(Parser parser, List<OperatorNode> savedHeredocNodes) {
        if (savedHeredocNodes.size() > parser.getHeredocNodes().size()) {
            // We had heredocs before but they got processed during look-ahead
            // Restore them since we're backtracking
            parser.getHeredocNodes().clear();
            parser.getHeredocNodes().addAll(savedHeredocNodes);
        }
    }

    /**
     * Convert a Unicode string back to UTF-8 byte values.
     * Without `use utf8`, Perl treats source bytes as Latin-1/octets.
     * Since Java reads source files as UTF-8 and decodes multi-byte sequences
     * into single characters, we need to reverse this for Perl compatibility.
     */
    private static String convertToOctets(String str) {
        byte[] utf8Bytes = str.getBytes(StandardCharsets.UTF_8);
        StringBuilder octetString = new StringBuilder(utf8Bytes.length);
        for (byte b : utf8Bytes) {
            octetString.append((char) (b & 0xFF));
        }
        return octetString.toString();
    }
}
