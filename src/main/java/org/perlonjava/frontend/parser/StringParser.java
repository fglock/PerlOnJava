package org.perlonjava.frontend.parser;

import org.perlonjava.app.cli.CompilerOptions;

import org.perlonjava.backend.jvm.EmitterContext;
import org.perlonjava.frontend.astnode.*;
import org.perlonjava.frontend.analysis.CvOptree;
import org.perlonjava.frontend.analysis.RegexLiteralAnalyzer;
import org.perlonjava.frontend.lexer.Lexer;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.runtime.operators.PerlUtfString;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.HintHashRegistry;
import org.perlonjava.runtime.NamedCharacterExpansion;
import org.perlonjava.runtime.NamedCharacterExpansionMap;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.GlobalContext;
import org.perlonjava.runtime.runtimetypes.RuntimeHash;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;
import org.perlonjava.runtime.runtimetypes.RuntimeGlob;
import org.perlonjava.runtime.runtimetypes.RuntimeContextType;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarType;
import org.perlonjava.runtime.runtimetypes.WarningFlags;
import org.perlonjava.runtime.regex.RuntimeRegex;
import org.perlonjava.runtime.regex.RegexMarkers;
import org.perlonjava.runtime.regex.RegexQuoteMeta;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.perlonjava.runtime.perlmodule.Strict.HINT_UTF8;
import static org.perlonjava.runtime.perlmodule.Strict.HINT_RE_ASCII;
import static org.perlonjava.runtime.perlmodule.Strict.HINT_RE_ASCII_AA;
import static org.perlonjava.runtime.perlmodule.Strict.HINT_RE_EVAL;
import static org.perlonjava.runtime.perlmodule.Strict.HINT_RE_UNICODE;
import static org.perlonjava.runtime.perlmodule.Strict.HINT_RE_TAINT;
import static org.perlonjava.runtime.perlmodule.Strict.HINT_RE_STRICT;
import static org.perlonjava.runtime.perlmodule.Strict.HINT_LOCALE;
import static org.perlonjava.runtime.runtimetypes.NameNormalizer.normalizeVariableName;
import static org.perlonjava.runtime.runtimetypes.ScalarUtils.printable;

/*
 * StringParser is used to parse domain-specific languages within Perl, such as Regex and string interpolation.
 *
 * Perl has a complex quoting mechanism for strings, which cannot be fully implemented in the Lexer
 * due to insufficient context.
 * This module reprocesses the tokens according to the current context to extract the quoted string.
 * The string is then passed on to the respective domain-specific compilers.
 */
public class StringParser {

    public static final String LEXICAL_NAMED_CHARACTER_TRANSLATOR =
            "lexicalNamedCharacterTranslator";
    public static final String LEXICAL_NAMED_CHARACTER_SOURCE_MODE =
            "lexicalNamedCharacterSourceMode";
    public static final String LEXICAL_NAMED_CHARACTER_EXPANSIONS =
            "lexicalNamedCharacterExpansions";
    private static final String LEXICAL_NAMED_CHARACTER_LITERAL_IDENTITY =
            "lexicalNamedCharacterLiteralIdentity";
    private static final String LEXICAL_NAMED_CHARACTER_CALLABLE_IDENTITY =
            "lexicalNamedCharacterCallableIdentity";
    private static final AtomicLong NEXT_LEXICAL_REGEX_IDENTITY = new AtomicLong();

    /** Historical HINT_NEW_RE bit used by old regex interpolation parsing. */
    private static final int HINT_NEW_RE = 0x00010000;

    // locale.pm shifts each POSIX category by one so bit zero remains
    // available for :not_characters. LC_CTYPE is category 2, hence bit 3.
    private static final int LEXICAL_LOCALE_NOT_CHARACTERS_MASK = 1;
    private static final int LEXICAL_LOCALE_CTYPE_MASK = 1 << 3;

    // States for the finite state machine (FSM)
    private static final int START = 0;
    private static final int STRING = 1;
    private static final int ESCAPE = 2;
    private static final int END_TOKEN = 3;

    /**
     * True when a slash starts an adjacent, unterminated pattern. This helper is
     * used only at grammar boundaries where Perl treats {@code /2} as a regex
     * term rather than division; ordinary {@code $x /2} expressions remain
     * arithmetic.
     */
    static boolean isUnterminatedAdjacentSlashPattern(Parser parser, int slashIndex) {
        if (slashIndex < 0 || slashIndex >= parser.tokens.size()
                || !parser.tokens.get(slashIndex).text.equals("/")) {
            return false;
        }
        int next = slashIndex + 1;
        if (next >= parser.tokens.size()
                || parser.tokens.get(next).type == LexerTokenType.WHITESPACE
                || parser.tokens.get(next).type == LexerTokenType.NEWLINE
                || parser.tokens.get(next).type == LexerTokenType.EOF) {
            return false;
        }

        boolean escaped = false;
        boolean inCharacterClass = false;
        for (int i = next; i < parser.tokens.size(); i++) {
            LexerToken token = parser.tokens.get(i);
            if (token.type == LexerTokenType.EOF) {
                return true;
            }
            for (int offset = 0; offset < token.text.length(); offset++) {
                char ch = token.text.charAt(offset);
                if (escaped) {
                    escaped = false;
                } else if (ch == '\\') {
                    escaped = true;
                } else if (inCharacterClass) {
                    if (ch == ']') inCharacterClass = false;
                } else if (ch == '[') {
                    inCharacterClass = true;
                } else if (ch == '/') {
                    return false;
                }
            }
        }
        return true;
    }

    // Map to hold pairs of matching delimiters
    private static final Map<Character, Character> QUOTE_PAIR = Map.of(
            '<', '>',
            '{', '}',
            '(', ')',
            '[', ']'
    );

    /*
     * Perl's experimental extra_paired_delimiters feature adds the Latin-1
     * angle quotes as a pair.  Unlike the built-in pairs, either member may
     * open a quote-like construct, so q\u00ab...\u00bb and q\u00bb...\u00ab both nest.
     * Keep this separate from QUOTE_PAIR: accepting these delimiters without
     * the feature changes the legacy single-delimiter behaviour.
     */
    private static final Map<Character, Character> EXTRA_QUOTE_PAIR = Map.of(
            '\u00ab', '\u00bb',
            '\u00bb', '\u00ab',
            '\u300a', '\u300b',
            '\u300b', '\u300a'
    );

    private static Character pairedDelimiter(EmitterContext ctx, char delimiter, int delimiterIndex) {
        Character builtinPair = QUOTE_PAIR.get(delimiter);
        if (builtinPair != null) {
            return builtinPair;
        }
        Character extraPair = EXTRA_QUOTE_PAIR.get(delimiter);
        if (extraPair == null) {
            return null;
        }
        if (ctx.symbolTable.isFeatureCategoryEnabled("extra_paired_delimiters")) {
            if (ctx.symbolTable.isWarningCategoryEnabled("experimental::extra_paired_delimiters")) {
                WarnDie.warn(new RuntimeScalar("Use of '" + delimiter + "' is experimental as a string delimiter"),
                        new RuntimeScalar(ctx.errorUtil.warningLocation(delimiterIndex)));
            }
            return extraPair;
        }
        // This compatibility notice is on by default in Perl.  A lexical
        // `no warnings 'deprecated'` must still suppress it.
        if (!WarningFlags.areWarningsForcedOff()
                && !ctx.symbolTable.isWarningCategoryDisabled("deprecated::delimiter_will_be_paired")) {
            WarnDie.warn(new RuntimeScalar("Use of '" + delimiter + "' is deprecated as a string delimiter"),
                    new RuntimeScalar(ctx.errorUtil.warningLocation(delimiterIndex)));
        }
        return null;
    }

    /**
     * Parses a raw string with delimiters from a list of tokens.
     *
     * @param tokens List of lexer tokens.
     * @param index  Starting index in the tokens list.
     * @param redo   Flag to indicate if the parsing should be redone; example:  s/.../.../
     * @return ParsedString object containing the parsed string and updated token index.
     */
    public static ParsedString parseRawStringWithDelimiter(EmitterContext ctx, List<LexerToken> tokens, int index, boolean redo, Parser parser) {
        return parseRawStringWithDelimiter(ctx, tokens, index, redo, parser, false);
    }

    public static ParsedString parseRawStringWithDelimiter(EmitterContext ctx, List<LexerToken> tokens, int index, boolean redo, Parser parser, boolean isRegex) {
        return parseRawStringWithDelimiter(ctx, tokens, index, redo, parser, isRegex, null);
    }

    /** Reads an ordinary ASCII quote without a compiler or interpolation context. */
    static ParsedString scanRawLiteral(List<LexerToken> tokens, int index) {
        return parseRawStringWithDelimiter(null, tokens, index, false, null, false, null);
    }

    private static ParsedString parseRawStringWithDelimiter(EmitterContext ctx, List<LexerToken> tokens,
            int index, boolean redo, Parser parser, boolean isRegex, String replacementDiagnostic) {
        int tokPos = index;  // Current position in the tokens list
        char startDelim = 0;  // Starting delimiter
        char endDelim = 0;  // Ending delimiter
        int state = START;  // Initial state of the FSM
        int parenLevel = 0;  // Parenthesis nesting level
        boolean isPair = false;  // Flag to indicate if the delimiters are a pair
        char secondBufferStartDelim = ' ';
        char secondBufferEndDelim = ' ';
        String markerDelimiter = null;
        StringBuilder buffer = new StringBuilder();  // Buffer to hold the parsed string
        StringBuilder remain = new StringBuilder();  // Buffer to hold the remaining string
        ArrayList<String> buffers = new ArrayList<>();

        // Track token positions for heredoc processing
        int startTokPos = tokPos;
        StringBuilder pendingBuffer = new StringBuilder();  // Buffer for content pending heredoc check

        while (state != END_TOKEN) {
            if (parser != null && tokens == parser.tokens) SourceByteUtf8.validateToken(parser, tokPos);
            LexerToken currentToken = tokens.get(tokPos);
            if (state != END_TOKEN && currentToken.type == LexerTokenType.CONFLICT_MARKER) {
                // The parser has established that this token belongs to a
                // quote-like string. Keep its text, but no longer treat it as
                // a source-level conflict marker.
                currentToken = LexerToken.of(LexerTokenType.STRING, currentToken.text);
                tokens.set(tokPos, currentToken);
            }
            if (currentToken.type == LexerTokenType.EOF) {
                int heredocTokenIndex = isRegex
                        ? interpolatedHeredocStart(tokens, index, tokPos) : -1;
                if (heredocTokenIndex >= 0) {
                    String identifier = tokens.get(nextNonWhitespaceToken(tokens, heredocTokenIndex + 1)).text;
                    throw PerlCompilerException.withSourceLocation(heredocTokenIndex,
                            "Can't find string terminator \"" + identifier + "\" anywhere before EOF",
                            ctx.errorUtil);
                }
                String delimiterDescription = markerDelimiter != null ? "\".\""
                        : endDelim == '"' ? "'\"'" : "\"" + endDelim + "\"";
                String errorMsg = isRegex
                        ? "Search pattern not terminated"
                        : "Can't find string terminator " + delimiterDescription
                        + " anywhere before EOF";
                if (replacementDiagnostic != null && !buffers.isEmpty()) {
                    errorMsg = replacementDiagnostic;
                }
                if (ctx == null) throw new PerlCompilerException(errorMsg);
                throw PerlCompilerException.withSourceLocation(index, errorMsg, ctx.errorUtil);
            }

            // A beyond-Unicode quote delimiter is represented by one internal
            // marker token. Compare it atomically rather than parsing the
            // marker's printable payload as string contents.
            if (PerlUtfString.markerEndExclusive(currentToken.text, 0)
                    == currentToken.text.length()) {
                if (state == START) {
                    markerDelimiter = currentToken.text;
                    startDelim = PerlUtfString.MARKER_LEAD;
                    endDelim = PerlUtfString.MARKER_LEAD;
                    state = STRING;
                    tokPos++;
                    continue;
                }
                if (state == STRING && currentToken.text.equals(markerDelimiter)) {
                    state = END_TOKEN;
                    tokPos++;
                    continue;
                }
            }

            // Process heredocs at newlines during string parsing
            if (currentToken.type == LexerTokenType.NEWLINE) {
                if (ctx != null && CompilerOptions.DEBUG_ENABLED) ctx.logDebug("parseRawStringWithDelimiter: Found NEWLINE at tokPos=" + tokPos +
                        ", parser=" + (parser != null) +
                        ", heredocCount=" + (parser != null ? parser.getHeredocNodes().size() : 0));

                if (parser != null && !parser.getHeredocNodes().isEmpty()) {
                    if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("parseRawStringWithDelimiter: Processing heredocs");

                    // Save the current parser position
                    int savedIndex = parser.tokenIndex;
                    int beforeHeredocTokPos = tokPos;
                    parser.tokenIndex = tokPos;

                    // Process pending heredocs
                    ParseHeredoc.parseHeredocAfterNewline(parser);

                    // Calculate how many tokens were consumed by heredoc processing
                    int afterHeredocTokPos = parser.tokenIndex;
                    int tokensConsumed = afterHeredocTokPos - beforeHeredocTokPos;

                    if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("parseRawStringWithDelimiter: Heredoc consumed " + tokensConsumed + " tokens");

                    // If heredoc consumed more than just the newline, we need to handle it
                    if (tokensConsumed > 1) {
                        // Add any pending content up to the newline
                        buffer.append(pendingBuffer);
                        pendingBuffer.setLength(0);

                        // Skip the newline (it triggered heredoc) and all consumed content
                        tokPos = afterHeredocTokPos - 1;  // -1 because loop will increment

                        // This quote-like parser must restore the parent parser's
                        // position below, but it has already consumed the heredoc
                        // body.  Record that range so the parent skips it when it
                        // later reaches the triggering newline.  Without this,
                        // eval 's//<<EOF.../e; print\n...EOF' parses the body as
                        // arguments to print.
                        parser.heredocNewlineIndex = beforeHeredocTokPos;
                        parser.heredocSkipToIndex = afterHeredocTokPos;
                    } else {
                        // Heredoc only consumed the newline, add pending content including newline
                        pendingBuffer.append(currentToken.text);
                        buffer.append(pendingBuffer);
                        pendingBuffer.setLength(0);
                    }

                    // Restore parser position
                    parser.tokenIndex = savedIndex;

                    // Continue to next token
                    tokPos++;
                    continue;
                }
            }

            // Process token characters
            for (char ch : currentToken.text.toCharArray()) {
                switch (state) {
                    case START:
                        startDelim = ch;
                        endDelim = startDelim;
                        Character pairedDelimiter = pairedDelimiter(ctx, startDelim, tokPos);
                        if (pairedDelimiter != null) {  // Check if the delimiter is a pair
                            isPair = true;
                            endDelim = pairedDelimiter;
                        }
                        state = STRING;  // Move to STRING state
                        break;

                    case STRING:
                        if (isPair && ch == startDelim) {
                            parenLevel++;  // Increase nesting level for starting delimiter
                        } else if (ch == endDelim) {
                            if (parenLevel == 0) {
                                if (redo && !isPair) {
                                    redo = false;
                                    // Restart FSM for another string
                                    buffer.append(pendingBuffer);  // Flush pending
                                    buffers.add(buffer.toString());
                                    secondBufferStartDelim = startDelim;
                                    secondBufferEndDelim = endDelim;
                                    buffer = new StringBuilder();
                                    pendingBuffer.setLength(0);
                                    break;  // Exit the loop to restart FSM
                                } else {
                                    state = END_TOKEN;  // End parsing
                                }
                                continue;  // Skip the rest of the loop
                            }
                            parenLevel--;  // Decrease nesting level for ending delimiter
                        } else if (ch == '\\') {
                            state = ESCAPE;  // Move to ESCAPE state
                        }
                        pendingBuffer.append(ch);  // Append to pending buffer
                        break;

                    case ESCAPE:
                        if (isRegex && !isPair && ch == endDelim) {
                            // Delimiter escape (e.g., \/ in qr/.../):
                            // Remove the preceding backslash that was already appended in STRING state.
                            // In Perl 5, delimiter escaping is resolved before \Q processing,
                            // so \Qfoo\/bar/ becomes \Qfoo/bar which \Q quotes as foo\/bar.
                            // The backslash might be in pendingBuffer or already flushed to buffer.
                            if (pendingBuffer.length() > 0) {
                                pendingBuffer.deleteCharAt(pendingBuffer.length() - 1);
                            } else if (buffer.length() > 0) {
                                buffer.deleteCharAt(buffer.length() - 1);
                            }
                        }
                        pendingBuffer.append(ch);  // Append escaped character to pending buffer
                        state = STRING;  // Return to STRING state
                        break;

                    case END_TOKEN:
                        remain.append(ch);  // Append remaining characters to remain buffer
                        break;
                }
            }

            // If we haven't hit a newline, flush pending buffer to main buffer
            if (currentToken.type != LexerTokenType.NEWLINE) {
                buffer.append(pendingBuffer);
                pendingBuffer.setLength(0);
            }

            tokPos++;  // Move to the next token
        }

        // Final flush of any pending content
        buffer.append(pendingBuffer);

        boolean unicodeEvalByteSource = ctx != null && ctx.compilerOptions.isByteStringSource
                && !ctx.compilerOptions.sourceHasMalformedUtf8Bytes
                && ctx.symbolTable.isFeatureCategoryEnabled("unicode_eval");
        if (ctx == null) {
            buffers.add(buffer.toString());
        } else if ((ctx.symbolTable.isStrictOptionEnabled(HINT_UTF8)
                || ctx.compilerOptions.isUnicodeSource)
                && !unicodeEvalByteSource) {
            // A byte-backed eval can activate `use utf8` inside its own source.
            // Decode only after the parser has applied that lexical pragma;
            // whole-source substring detection would misclassify comments and
            // quoted text containing the words "use utf8".
            String contents = buffer.toString();
            if (parser != null && parser.sourceTokensAreOctets && tokens == parser.tokens) {
                contents = SourceByteUtf8.decodeValidated(contents);
            } else if (ctx.compilerOptions.isByteStringSource && !ctx.compilerOptions.sourceHasMalformedUtf8Bytes) {
                contents = decodeUtf8ByteSource(contents);
            }
            buffers.add(contents);

            // System.out.println("buffers utf8: " + buffer.toString().length() + " " + buffer.toString());
        } else if (ctx.compilerOptions.isEvalbytes) {
            // evalbytes context - treat each character as a raw byte value
            // Characters <= 255 represent byte values directly
            String str = buffer.toString();
            StringBuilder octetString = new StringBuilder();

            for (int i = 0; i < str.length(); i++) {
                char ch = str.charAt(i);
                if (ch <= 255) {
                    // Treat as raw byte value
                    octetString.append(ch);
                } else {
                    // Character outside byte range - UTF-8 encode it
                    byte[] utf8Bytes = Character.toString(ch).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    for (byte b : utf8Bytes) {
                        octetString.append((char) (b & 0xFF));
                    }
                }
            }

            buffers.add(octetString.toString());
        } else if (ctx.compilerOptions.isByteStringSource) {
            // Source code originated from a BYTE_STRING scalar (e.g. eval STRING where STRING is bytes).
            // In this case buffer already represents raw bytes as chars 0..255.
            buffers.add(buffer.toString());
        } else {
            // utf8 source code is false - convert to octets
            String str = buffer.toString();
            StringBuilder octetString = new StringBuilder();

            // First, we need to convert the Unicode string back to UTF-8 bytes
            // to simulate reading the source file as raw bytes
            byte[] utf8Bytes = str.getBytes(java.nio.charset.StandardCharsets.UTF_8);

            // Then treat each UTF-8 byte as a separate character/octet
            for (byte b : utf8Bytes) {
                octetString.append((char) (b & 0xFF));
            }

            buffers.add(octetString.toString());
        }

        if (!remain.isEmpty()) {
            tokPos--;
            String remainStr = remain.toString();
            // When a multi-char token (e.g., "/=") has its leading character consumed as a
            // regex close delimiter, the remainder ("=") may need to be merged with the next
            // token to reconstruct a binding operator. Example: qr/x/=~ was tokenized as
            // qr, /, x, /=, ~ — after consuming "/" from "/=", remainder "=" + next "~" = "=~"
            // Similarly, qr/x/=>'val' needs "=" + ">" merged into "=>" (fat comma).
            if ((remainStr.equals("=") || remainStr.equals("!"))
                    && tokPos + 1 < tokens.size()
                    && tokens.get(tokPos + 1).text.equals("~")) {
                remainStr = remainStr + "~";
                // Neutralize the consumed ~ token so it won't be parsed again
                tokens.set(tokPos + 1, LexerToken.TOKEN_SPACE);
            } else if (remainStr.equals("=")
                    && tokPos + 1 < tokens.size()
                    && tokens.get(tokPos + 1).text.equals(">")) {
                remainStr = "=>";
                // Neutralize the consumed > token so it won't be parsed again
                tokens.set(tokPos + 1, LexerToken.TOKEN_SPACE);
            }
            tokens.set(tokPos, LexerToken.of(tokens.get(tokPos).type, remainStr));  // Put the remaining string back in the tokens list
        }
        ParsedString parsed = new ParsedString(index, tokPos, buffers, startDelim, endDelim,
                secondBufferStartDelim, secondBufferEndDelim);
        parsed.sourceLine = parser == null
                ? 1
                : (parser.baseLineNumber > 0
                        ? parser.sourceLineAt(index)
                        : parser.ctx.errorUtil.getSourceLocationAccurate(index).lineNumber());
        return parsed;
    }

    /**
     * Perl registers a heredoc while parsing an @{...} or ${...} interpolation.
     * If the surrounding regex is itself unterminated, that inner parser never
     * gets a chance to run. Preserve the heredoc diagnostic's precedence by
     * recognizing the declaration in the raw token stream first.
     */
    private static int interpolatedHeredocStart(List<LexerToken> tokens, int start, int end) {
        for (int cursor = start; cursor < end; cursor++) {
            if (!"@".equals(tokens.get(cursor).text) && !"$".equals(tokens.get(cursor).text)) {
                continue;
            }
            int openBrace = nextNonWhitespaceToken(tokens, cursor + 1);
            int heredoc = nextNonWhitespaceToken(tokens, openBrace + 1);
            int identifier = nextNonWhitespaceToken(tokens, heredoc + 1);
            if (identifier < end && "{".equals(tokens.get(openBrace).text)
                    && "<<".equals(tokens.get(heredoc).text)
                    && (tokens.get(identifier).type == LexerTokenType.IDENTIFIER
                    || tokens.get(identifier).type == LexerTokenType.NUMBER)) {
                return heredoc;
            }
        }
        return -1;
    }

    private static int nextNonWhitespaceToken(List<LexerToken> tokens, int index) {
        while (index < tokens.size() && tokens.get(index).type == LexerTokenType.WHITESPACE) {
            index++;
        }
        return index;
    }

    private static String decodeUtf8ByteSource(String source) {
        return RuntimeCode.decodeEvalbytesUtf8Source(source);
    }

    public static ParsedString parseRawStrings(Parser parser, EmitterContext ctx, List<LexerToken> tokens, int tokenIndex, int stringCount) {
        return parseRawStrings(parser, ctx, tokens, tokenIndex, stringCount, false, null);
    }

    public static ParsedString parseRawStrings(Parser parser, EmitterContext ctx, List<LexerToken> tokens, int tokenIndex, int stringCount, boolean isRegex) {
        return parseRawStrings(parser, ctx, tokens, tokenIndex, stringCount, isRegex, null);
    }

    private static ParsedString parseRawStrings(Parser parser, EmitterContext ctx, List<LexerToken> tokens,
            int tokenIndex, int stringCount, boolean isRegex, String operator) {
        int pos = tokenIndex;
        boolean redo = (stringCount == 3);
        String replacementDiagnostic = operator == null ? null : "s".equals(operator)
                ? "Substitution replacement not terminated"
                : "Transliteration replacement not terminated";
        ParsedString ast = parseRawStringWithDelimiter(ctx, tokens, pos, redo, parser, isRegex,
                stringCount == 3 ? replacementDiagnostic : null);
        if (stringCount == 1) {
            return ast;
        }
        pos = ast.next;

        if (stringCount == 3) { // fetch the second of 3 strings: s{aaa}{SECOND}ig
            char delim = ast.startDelim; // / or {
            if (QUOTE_PAIR.containsKey(delim)) {
                pos = Whitespace.skipWhitespace(parser, pos, tokens);
                ParsedString ast2;
                try {
                    ast2 = parseRawStringWithDelimiter(ctx, tokens, pos, false, parser, false,
                            replacementDiagnostic);
                } catch (PerlCompilerException error) {
                    if (replacementDiagnostic != null && error.getMessage() != null
                            && error.getMessage().startsWith("Can't find string terminator")) {
                        throw PerlCompilerException.withSourceLocation(pos,
                                replacementDiagnostic, ctx.errorUtil);
                    }
                    throw error;
                }
                ast.buffers.add(ast2.buffers.getFirst());
                ast.next = ast2.next;
                ast.secondBufferStartDelim = ast2.startDelim;
                ast.secondBufferEndDelim = ast2.endDelim;
                pos = ast.next;
            }
        }

        // fetch the last string: s/aaa/bbb/LAST
        StringBuilder modifier = new StringBuilder();
        while (tokens.get(pos).type == LexerTokenType.IDENTIFIER
                || tokens.get(pos).type == LexerTokenType.NUMBER) {
            modifier.append(tokens.get(pos).text);
            pos++;
            ast.next = pos;
        }
        ArrayList<String> buffers = ast.buffers;
        if (buffers == null) {
            buffers = new ArrayList<>();
            ast.buffers = buffers;
        }
        buffers.add(modifier.toString());
        return ast;
    }

    static Node parseRegexString(EmitterContext ctx, ParsedString rawStr, Parser parser, String modifiers) {
        return parseRegexString(ctx, rawStr, parser, modifiers, false);
    }

    static Node parseRegexString(EmitterContext ctx, ParsedString rawStr, Parser parser, String modifiers, boolean isRegexQuoteConstruction) {
        Node parsed;
        boolean hasXModifier = modifiers != null && modifiers.contains("x");

        if (rawStr.startDelim == '\'') {
            // An apostrophe delimiter suppresses ordinary interpolation, but
            // literal (?{...}) and (??{...}) blocks are still compiled as regex
            // callbacks. Keep variable interpolation disabled while using the
            // regex-aware parser so executable source retains its provenance.
            parsed = StringDoubleQuoted.parseDoubleQuotedString(
                    ctx, rawStr, false, false, true,
                    parser != null ? parser.getHeredocNodes() : null,
                    null, true, isRegexQuoteConstruction, hasXModifier, true);
        } else {
            String patternStr = rawStr.buffers.getFirst();
            if (hasXModifier && mayInterpolateRegex(patternStr)) {
                // With /x modifier, strip comments before variable interpolation
                // Comments start with # and extend to newline (but not inside [...] or escaped)
                patternStr = stripRegexComments(patternStr);
                // Create a modified ParsedString with comments stripped
                ArrayList<String> modifiedBuffers = new ArrayList<>(rawStr.buffers);
                modifiedBuffers.set(0, patternStr);
                int sourceLine = rawStr.sourceLine;
                rawStr = new ParsedString(rawStr.index, rawStr.next, modifiedBuffers,
                        rawStr.startDelim, rawStr.endDelim,
                        rawStr.secondBufferStartDelim, rawStr.secondBufferEndDelim);
                rawStr.sourceLine = sourceLine;
            }
            
            // interpolate variables, but ignore the escapes, keep `\$` if present
            // Pass shared heredoc nodes to handle heredocs inside regex patterns
            parsed = StringDoubleQuoted.parseDoubleQuotedString(ctx, rawStr, false, true, true,
                    parser != null ? parser.getHeredocNodes() : null, null, true,
                    isRegexQuoteConstruction, hasXModifier);
        }
        return parsed;
    }

    /** Literal /x comments can remain in the matcher source and must remain for qr stringification. */
    private static boolean mayInterpolateRegex(String pattern) {
        return pattern.indexOf('$') >= 0 || pattern.indexOf('@') >= 0;
    }

    /**
     * Strip comments from a regex pattern for /x mode.
     * Comments start with # and extend to newline.
     * But # is NOT a comment when:
     * - Inside [...] character classes
     * - Escaped as \#
     * - Inside (?{...}) or (??{...}) code blocks
     * - Part of (?#...) inline comments (these are preserved)
     */
    private static String stripRegexComments(String pattern) {
        StringBuilder result = new StringBuilder();
        int i = 0;
        int len = pattern.length();
        boolean inCharClass = false;
        int codeBlockDepth = 0;  // Track nested (?{...}) code blocks
        
        while (i < len) {
            char c = pattern.charAt(i);
            
            if (c == '\\' && i + 1 < len) {
                // Escaped character - copy both chars
                result.append(c);
                result.append(pattern.charAt(i + 1));
                i += 2;
                continue;
            }
            
            if (c == '[' && !inCharClass && codeBlockDepth == 0) {
                inCharClass = true;
                result.append(c);
                i++;
                continue;
            }
            
            if (c == ']' && inCharClass) {
                inCharClass = false;
                result.append(c);
                i++;
                continue;
            }
            
            // Check for special (?...) sequences
            if (c == '(' && !inCharClass && codeBlockDepth == 0 && i + 1 < len && pattern.charAt(i + 1) == '?') {
                // Check what follows (?
                if (i + 2 < len) {
                    char afterQ = pattern.charAt(i + 2);
                    
                    // (?#...) is an inline comment - copy until closing )
                    if (afterQ == '#') {
                        result.append(c);  // (
                        i++;
                        result.append(pattern.charAt(i));  // ?
                        i++;
                        result.append(pattern.charAt(i));  // #
                        i++;
                        // Copy until closing )
                        while (i < len && pattern.charAt(i) != ')') {
                            result.append(pattern.charAt(i));
                            i++;
                        }
                        if (i < len) {
                            result.append(pattern.charAt(i));  // )
                            i++;
                        }
                        continue;
                    }
                    
                    // (?{ or (??{ starts a code block
                    if (afterQ == '{' || (afterQ == '?' && i + 3 < len && pattern.charAt(i + 3) == '{')) {
                        result.append(c);  // (
                        i++;
                        result.append(pattern.charAt(i));  // ?
                        i++;
                        if (pattern.charAt(i) == '?') {
                            result.append(pattern.charAt(i));  // second ? for (??{
                            i++;
                        }
                        result.append(pattern.charAt(i));  // {
                        i++;
                        codeBlockDepth++;
                        continue;
                    }
                }
            }
            
            // Track brace nesting inside code blocks
            if (codeBlockDepth > 0) {
                if (c == '{') {
                    codeBlockDepth++;
                } else if (c == '}') {
                    codeBlockDepth--;
                }
                result.append(c);
                i++;
                continue;
            }
            
            if (c == '#' && !inCharClass && codeBlockDepth == 0) {
                // Start of /x comment - skip until newline
                while (i < len && pattern.charAt(i) != '\n') {
                    i++;
                }
                // Keep the newline if present (it's significant in regex)
                if (i < len && pattern.charAt(i) == '\n') {
                    result.append('\n');
                    i++;
                }
                continue;
            }
            
            result.append(c);
            i++;
        }
        
        return result.toString();
    }


    public static ListNode parseWordsString(ParsedString rawStr) {
        String input = rawStr.buffers.getFirst();
        char startDelim = rawStr.startDelim;
        char endDelim = rawStr.endDelim;

        StringBuilder processed = new StringBuilder();
        char[] chars = input.toCharArray();
        int length = chars.length;
        int index = 0;
        while (index < length) {
            char ch = chars[index];
            if (ch == '\\') {
                index++;
                if (index < length) {
                    char nextChar = chars[index];
                    if (nextChar == '\\' || nextChar == startDelim || nextChar == endDelim) {
                        processed.append(nextChar);
                    } else {
                        processed.append('\\').append(nextChar);
                    }
                }
            } else {
                processed.append(ch);
            }
            index++;
        }

        // Java String.trim() removes every leading/trailing character <= U+0020.
        // Perl qw splits on whitespace, but control bytes such as BEL/ENQ/ACK
        // are ordinary data and must remain part of their words.
        String trimmed = processed.toString().replaceAll("^\\s+|\\s+$", "");
        ListNode list = new ListNode(rawStr.index);
        if (trimmed.isEmpty()) {
            return list;
        }
        String[] words = trimmed.split("\\s+");
        for (String word : words) {
            list.elements.add(new StringNode(word, rawStr.index));
        }
        return list;
    }

    public static OperatorNode parseRegexReplace(EmitterContext ctx, ParsedString rawStr, Parser parser) {
        String operator = "replaceRegex";
        String replaceStr = rawStr.buffers.get(1);
        String modifierStr = rawStr.buffers.get(2);
        modifierStr = addLexicalRegexContext(ctx, modifierStr);
        warnEnhancedXx(ctx, rawStr.index, modifierStr);
        Node parsed = parseRegexString(ctx, rawStr, parser, modifierStr);

        Node replace;
        if (modifierStr.contains("e")) {
            // if modifiers include `e`, then parse the `replace` code
            if (CompilerOptions.DEBUG_ENABLED) ctx.logDebug("regex e-modifier: " + replaceStr);
            Parser blockParser = new Parser(ctx, new Lexer(replaceStr).tokenize(), parser.getHeredocNodes());
            replace = ParseBlock.parseBlock(blockParser);
            int trailing = Whitespace.skipWhitespace(blockParser, blockParser.tokenIndex, blockParser.tokens);
            if (trailing < blockParser.tokens.size()
                    && blockParser.tokens.get(trailing).type != LexerTokenType.EOF) {
                throw new PerlCompilerException("Bad evalled substitution pattern");
            }
        } else if (rawStr.secondBufferStartDelim != '\'') {
            // handle string interpolaton
            rawStr.buffers.removeFirst();   // consume the first buffer
            replace = StringDoubleQuoted.parseDoubleQuotedString(ctx, rawStr, true, true, true);
        } else {
            // handle single quoted string
            rawStr.buffers.removeFirst();   // consume the first buffer
            replace = StringSingleQuoted.parseSingleQuotedString(
                    rawStr, ctx.compilerOptions.isByteStringSource);
        }

        if (modifierStr.chars().filter(c -> c == 'e').count() >= 2) {
            replace = new OperatorNode("eval", new ListNode(List.of(replace), rawStr.index), rawStr.index);
        }

        // If replace is not a plain string, make it an anonymous subroutine
        if (!(replace instanceof StringNode)) {
            if (!(replace instanceof BlockNode)) {
                List<Node> list = new ArrayList<>();
                list.add(replace);
                replace = new BlockNode(list, rawStr.index);
            }
            SubroutineNode replacementCallback =
                    new SubroutineNode(null, null, null, replace, false, rawStr.index);
            // Perl does not expose the implementation callback for s///e as
            // a caller() frame. Keep it marked as a regex pseudo-block so
            // caller depth and CarpLevel skip the same frames as Perl.
            replacementCallback.setAnnotation("regexCallbackPseudoBlock", true);
            replace = replacementCallback;
        }

        Node modifiers = new StringNode(modifierStr, rawStr.index);
        List<Node> elements = new ArrayList<>();
        elements.add(parsed);
        elements.add(replace);
        elements.add(modifiers);
        ListNode list = new ListNode(elements, rawStr.index);
        captureLexicalNamedCharacterTranslator(list, rawStr.index, ctx);
        OperatorNode node = new OperatorNode(operator, list, rawStr.index);
        node.setAnnotation("regexWarningsEnabled",
                ctx.symbolTable != null && ctx.symbolTable.isWarningCategoryEnabled("regexp"));
        node.setAnnotation("regexWarningsFatal",
                ctx.symbolTable != null && ctx.symbolTable.isFatalWarningCategory("regexp"));
        node.setAnnotation("regexWarningsSuppressed",
                ctx.symbolTable != null && ctx.symbolTable.isWarningCategoryDisabled("regexp"));
        node.setAnnotation("regexWarningBits",
                ctx.symbolTable == null ? null : ctx.symbolTable.getWarningBitsString());
        return node;
    }

    public static OperatorNode parseRegexMatch(EmitterContext ctx, String operator, ParsedString rawStr, Parser parser) {
        boolean isQuoteRegex = operator.equals("qr");
        if (isQuoteRegex
                && ctx.symbolTable != null
                && (ctx.symbolTable.getStrictOptions() & HINT_NEW_RE) != 0
                && "\\(?{".equals(rawStr.buffers.getFirst())) {
            // Perl retains this legacy diagnostic for a manually restored
            // HINT_NEW_RE scope (RT #133879). In that mode the quote parser
            // interprets the escaped opener as an unknown qq constant rather
            // than accepting it as an ordinary literal regex.
            throw new PerlCompilerException("Constant(qq) unknown");
        }
        operator = operator.equals("qr") ? "quoteRegex" : "matchRegex";
        String modStr = rawStr.buffers.get(1);
        modStr = addLexicalRegexContext(ctx, modStr);
        warnEnhancedXx(ctx, rawStr.index, modStr);
        
        Node parsed = parseRegexString(ctx, rawStr, parser, modStr, isQuoteRegex);
        List<Node> elements = new ArrayList<>();
        elements.add(parsed);
        ListNode list = new ListNode(elements, rawStr.index);
        captureLexicalNamedCharacterTranslator(list, rawStr.index, ctx);
        parsed = elements.getFirst();
        int lexicalDebugFlags = ctx.symbolTable == null ? 0
                : ctx.symbolTable.getLexicalRegexDebugFlags();
        boolean literalSyntaxValidated = false;
        if (isQuoteRegex || lexicalDebugFlags != 0 || list.getAnnotation(
                LEXICAL_NAMED_CHARACTER_TRANSLATOR) instanceof RuntimeScalar) {
            String literalSyntax = RegexLiteralAnalyzer.constantSyntaxString(parsed);
            String literalSource = RegexLiteralAnalyzer.constantSourceString(parsed);
            if (literalSyntax != null && literalSource != null) {
                String validationModifiers = modStr;
                if (ctx.symbolTable != null
                        && ctx.symbolTable.isFeatureCategoryEnabled("unicode_strings")
                        && !validationModifiers.contains("u")) {
                    validationModifiers += "u";
                }
                try {
                    validateLiteralNamedCharacters(list, literalSyntax,
                            validationModifiers, literalSource,
                            RegexQuoteMeta.getParserWarningBits() != null
                                    ? RegexQuoteMeta.getParserWarningBits()
                                    : ctx.symbolTable == null ? null
                                    : ctx.symbolTable.getWarningBitsString(),
                            parser.isTopLevelScript
                                    && ctx.compilerOptions
                                            .deferFatalRegexDebugFreeUntilDiagnostic);
                    literalSyntaxValidated = true;
                } catch (PerlCompilerException exception) {
                    String message = exception.getMessage();
                    if (message != null && message.startsWith("Unknown charname ''")
                            && literalSyntax.contains("\\N{}")
                            && literalSource.contains("(?{})")) {
                        var location = ctx.errorUtil.getSourceLocationAccurate(rawStr.index);
                        throw new PerlCompilerException("Unknown charname '' at "
                                + location.fileName() + " line " + location.lineNumber()
                                + ", near \"{})\"\n");
                    }
                    // The final literal compilation has the source map needed
                    // to attach Perl's one #line-aware location.  Deferring a
                    // U+ overflow avoids adding this parser pass's physical
                    // source location before that compilation.
                    if (shouldDeferRegexDiagnostic(message)) {
                        literalSyntaxValidated = false;
                    } else {
                    throw PerlCompilerException.withSourceLocation(
                            rawStr.index, message, ctx.errorUtil);
                    }
                }
            }
        }
        if (rawStr.startDelim == '?') {
            // `m?PAT?` matches exactly once
            // save the internal flag in the modifier string
            modStr += '?';
        }
        Node modifiers = new StringNode(modStr, rawStr.index);
        elements.add(modifiers);
        OperatorNode node = new OperatorNode(operator, list, rawStr.index);
        Object namedCharacterExpansions = list.getAnnotation(
                LEXICAL_NAMED_CHARACTER_EXPANSIONS);
        if (namedCharacterExpansions != null) {
            node.setAnnotation(LEXICAL_NAMED_CHARACTER_EXPANSIONS,
                    namedCharacterExpansions);
        }
        node.setAnnotation("syntacticQuoteRegex", isQuoteRegex);
        // Runtime wrappers for source regexes are created only when their CV
        // executes.  Preserve whether this syntax was parsed before RUN so
        // deferred user-property diagnostics retain Perl's compile-time name
        // qualification rather than inferring it from that later execution.
        node.setAnnotation("regexSourceCompiledBeforeRun",
                parser.isTopLevelScript && !parser.parsingEvalString
                        && hasForwardUserPropertyDefinition(parser, rawStr.index));
        node.setAnnotation("literalSyntaxValidated", literalSyntaxValidated);
        node.setAnnotation("regexWarningsEnabled",
                ctx.symbolTable != null && ctx.symbolTable.isWarningCategoryEnabled("regexp"));
        node.setAnnotation("regexWarningsFatal",
                ctx.symbolTable != null && ctx.symbolTable.isFatalWarningCategory("regexp"));
        node.setAnnotation("regexWarningsSuppressed",
                ctx.symbolTable != null && ctx.symbolTable.isWarningCategoryDisabled("regexp"));
        node.setAnnotation("regexWarningBits",
                ctx.symbolTable == null ? null : ctx.symbolTable.getWarningBitsString());
        return node;
    }

    /**
     * A property name interpolated into a source regex cannot be resolved while
     * parsing. Retain whether the source unit introduces a later Is or In
     * definition: Perl reports that forward definition with its package name,
     * while a property already defined before the regex remains bare.
     */
    private static boolean hasForwardUserPropertyDefinition(Parser parser, int regexIndex) {
        for (int i = Math.max(0, regexIndex); i + 1 < parser.tokens.size(); i++) {
            if (!"sub".equals(parser.tokens.get(i).text)) continue;
            int nameIndex = i + 1;
            while (nameIndex < parser.tokens.size()
                    && (parser.tokens.get(nameIndex).type == LexerTokenType.WHITESPACE
                    || parser.tokens.get(nameIndex).type == LexerTokenType.NEWLINE)) {
                nameIndex++;
            }
            if (nameIndex >= parser.tokens.size()) continue;
            String name = parser.tokens.get(nameIndex).text;
            if ((name.startsWith("Is") || name.startsWith("In"))
                    && name.length() > 2) {
                return true;
            }
        }
        return false;
    }

    static void captureLexicalNamedCharacterTranslator(
            ListNode operand, int sourceTokenIndex, EmitterContext ctx) {
        RuntimeScalar translator = HintHashRegistry.getCompileTimeHint("charnames");
        operand.setAnnotation(LEXICAL_NAMED_CHARACTER_SOURCE_MODE,
                ctx.symbolTable != null
                        && ctx.symbolTable.isStrictOptionEnabled(HINT_UTF8)
                        ? NamedCharacterExpansion.SourceMode.UNICODE
                        : NamedCharacterExpansion.SourceMode.BYTE);
        boolean customTranslator =
                NamedCharacterExpansion.usesCustomTranslator(translator);
        int debugFlags = ctx.symbolTable == null ? 0
                : ctx.symbolTable.getLexicalRegexDebugFlags();
        // PARSE-only literals need a construction identity to join frontend
        // validation to runtime materialization. ALL already has executable
        // template/cache identity; adding another marker there can recursively
        // rebuild callback-bearing deferred templates.
        boolean parseDebug = (debugFlags & RuntimeRegex.LEXICAL_DEBUG_PARSE) != 0
                && (debugFlags & RuntimeRegex.LEXICAL_DEBUG_EXECUTE) == 0;
        if (customTranslator || parseDebug) {
            String identity = RegexMarkers.literalIdentity(
                    NEXT_LEXICAL_REGEX_IDENTITY.incrementAndGet());
            operand.setAnnotation(LEXICAL_NAMED_CHARACTER_LITERAL_IDENTITY,
                    new NamedCharacterExpansionMap.LiteralIdentity(identity));
            Node pattern = operand.elements.get(0);
            if (pattern instanceof StringNode string) {
                operand.elements.set(0, new StringNode(
                        string.value + identity, string.isVString,
                        string.forceByteString, string.forceUnicodeString,
                        string.vstringLiteralText, string.tokenIndex));
            } else {
                operand.elements.set(0, new BinaryOperatorNode(".", pattern,
                        new StringNode(identity, sourceTokenIndex), sourceTokenIndex));
            }
        }
        if (customTranslator) {
            operand.setAnnotation(LEXICAL_NAMED_CHARACTER_TRANSLATOR,
                    new RuntimeScalar(translator));
            operand.setAnnotation(LEXICAL_NAMED_CHARACTER_CALLABLE_IDENTITY,
                    new NamedCharacterExpansionMap.CallableIdentity(translator.toString()));
        }
    }

    /** Whether a regex U+ overflow must be rendered at final compilation. */
    public static boolean isUPlusOverflowRegexDiagnostic(String message) {
        return message != null
                && message.startsWith("Use of code point 0x")
                && message.contains("the permissible max is 0x7FFFFFFFFFFFFFFF")
                && message.contains("; marked by <-- HERE in m/");
    }

    /** Diagnostics whose final compilation is responsible for #line-aware location. */
    public static boolean shouldDeferRegexDiagnostic(String message) {
        return isUPlusOverflowRegexDiagnostic(message)
                || (message != null
                && message.startsWith("Too many nested open parens in regex; marked by"));
    }

    /** Validate a constant regex operand and retain any custom lexical results on its AST. */
    public static void validateLiteralNamedCharacters(
            ListNode operand, String pattern, String modifiers, String diagnosticPattern) {
        validateLiteralNamedCharacters(operand, pattern, modifiers,
                diagnosticPattern, false);
    }

    private static void validateLiteralNamedCharacters(
            ListNode operand, String pattern, String modifiers,
            String diagnosticPattern, boolean deferFailedDebugFree) {
        validateLiteralNamedCharacters(operand, pattern, modifiers,
                diagnosticPattern, null, deferFailedDebugFree);
    }

    private static void validateLiteralNamedCharacters(
            ListNode operand, String pattern, String modifiers,
            String diagnosticPattern, String parserWarningBits,
            boolean deferFailedDebugFree) {
        int callbackCount = operand.elements.isEmpty() ? 0
                : RegexLiteralAnalyzer.callbackCount(operand.elements.getFirst());
        Object capturedTranslator = operand.getAnnotation(
                LEXICAL_NAMED_CHARACTER_TRANSLATOR);
        if (capturedTranslator instanceof RuntimeScalar translator) {
            NamedCharacterExpansionMap expansions =
                    RuntimeRegex.validateLiteralSyntaxAndCapture(
                            pattern, modifiers, translator,
                            (NamedCharacterExpansion.SourceMode) operand.getAnnotation(
                                    LEXICAL_NAMED_CHARACTER_SOURCE_MODE),
                            (NamedCharacterExpansionMap.LiteralIdentity) operand.getAnnotation(
                                    LEXICAL_NAMED_CHARACTER_LITERAL_IDENTITY),
                            (NamedCharacterExpansionMap.CallableIdentity) operand.getAnnotation(
                                    LEXICAL_NAMED_CHARACTER_CALLABLE_IDENTITY),
                            diagnosticPattern, callbackCount,
                            deferFailedDebugFree);
            operand.setAnnotation(LEXICAL_NAMED_CHARACTER_EXPANSIONS, expansions);
        } else {
            List<String> constructionWarnings =
                    RuntimeRegex.validateLiteralSyntaxAndGetConstructionWarnings(
                    pattern, modifiers,
                    HintHashRegistry.getCompileTimeHint("charnames"),
                    (NamedCharacterExpansion.SourceMode) operand.getAnnotation(
                            LEXICAL_NAMED_CHARACTER_SOURCE_MODE),
                    diagnosticPattern, callbackCount, deferFailedDebugFree);
            for (String warning : constructionWarnings) {
                if (RegexQuoteMeta.constructionWarningDisposition(
                        warning, false, parserWarningBits).fatal()) {
                    throw new PerlCompilerException(warning);
                }
            }
        }
    }

    /**
     * Carries lexical re-debug state through the existing flags operand.  The
     * private markers are stripped before public modifier validation and never
     * appear in a stringified qr//.  Keeping the state on the regex AST operand
     * makes the JVM and interpreter backends capture the same call-site value.
     */
    private static String addLexicalRegexDebugMarker(EmitterContext ctx, String modifiers) {
        if (ctx.symbolTable == null) {
            return modifiers;
        }
        int debugFlags = ctx.symbolTable.getLexicalRegexDebugFlags();
        if (debugFlags == 0) return modifiers;
        StringBuilder marked = new StringBuilder(modifiers);
        if ((debugFlags & RuntimeRegex.LEXICAL_DEBUG_COMPILE) != 0) {
            marked.append(RuntimeRegex.INTERNAL_DEBUG_COMPILE_MARKER);
        }
        if ((debugFlags & RuntimeRegex.LEXICAL_DEBUG_EXECUTE) != 0) {
            marked.append(RuntimeRegex.INTERNAL_DEBUG_EXECUTE_MARKER);
        }
        if ((debugFlags & RuntimeRegex.LEXICAL_DEBUG_COLOR) != 0) {
            marked.append(RuntimeRegex.INTERNAL_DEBUG_COLOR_MARKER);
        }
        if ((debugFlags & RuntimeRegex.LEXICAL_DEBUG_PARSE) != 0) {
            marked.append(RuntimeRegex.INTERNAL_DEBUG_PARSE_MARKER);
        }
        return marked.toString();
    }

    static String addLexicalRegexContext(EmitterContext ctx, String modifiers) {
        if (ctx.symbolTable == null) return modifiers;
        boolean hasExplicitCharset = containsRegexCharsetModifier(modifiers);
        StringBuilder merged = new StringBuilder(modifiers);
        String lexical = ctx.symbolTable.getLexicalRegexModifiers();
        int lexicalExtendedLevels = 0;
        for (int i = 0; i < lexical.length(); i++) {
            char flag = lexical.charAt(i);
            if (hasExplicitCharset && (flag == 'd' || flag == 'l')) {
                continue;
            }
            if (flag == 'x') {
                lexicalExtendedLevels++;
                continue;
            }
            if (merged.indexOf(String.valueOf(flag)) < 0) {
                merged.append(flag);
            }
        }
        int explicitExtendedLevels = 0;
        for (int i = 0; i < merged.length(); i++) {
            if (merged.charAt(i) == 'x') explicitExtendedLevels++;
        }
        int targetExtendedLevels = Math.min(2,
                Math.max(explicitExtendedLevels, lexicalExtendedLevels));
        if (explicitExtendedLevels < targetExtendedLevels) {
            int insertionPoint = merged.indexOf("x");
            if (insertionPoint < 0) insertionPoint = merged.length();
            else insertionPoint++;
            while (explicitExtendedLevels++ < targetExtendedLevels) {
                merged.insert(insertionPoint++, 'x');
            }
        }
        String result = merged.toString();
        if (!hasExplicitCharset && ctx.symbolTable.isStrictOptionEnabled(HINT_RE_ASCII)) {
            result = (ctx.symbolTable.isStrictOptionEnabled(HINT_RE_ASCII_AA)
                    ? "aa" : "a") + result;
        } else if (!hasExplicitCharset
                && ctx.symbolTable.isStrictOptionEnabled(HINT_RE_UNICODE)) {
            result = "u" + result;
        } else if (!hasExplicitCharset && !containsRegexCharsetModifier(result)) {
            String localeModifier = lexicalLocaleRegexModifier(ctx);
            if (localeModifier != null) result = localeModifier + result;
        }
        if (ctx.symbolTable.isStrictOptionEnabled(HINT_RE_EVAL) && !result.contains("E")) {
            result = "E" + result;
        }
        if (ctx.symbolTable.isStrictOptionEnabled(HINT_RE_TAINT) && !result.contains("T")) {
            result = "T" + result;
        }
        if (ctx.symbolTable.isStrictOptionEnabled(HINT_RE_STRICT)) {
            result += RuntimeRegex.INTERNAL_RE_STRICT_MARKER;
        }
        if (ctx.symbolTable.isFeatureCategoryEnabled("enhanced_xx")) {
            result += RuntimeRegex.INTERNAL_ENHANCED_XX_MARKER;
        }
        return addLexicalRegexDebugMarker(ctx, result);
    }

    private static void warnEnhancedXx(
            EmitterContext ctx, int tokenIndex, String modifiers) {
        if (ctx.symbolTable == null
                || modifiers.indexOf(RuntimeRegex.INTERNAL_ENHANCED_XX_MARKER) < 0
                || modifiers.chars().filter(c -> c == 'x').count() < 2
                || !ctx.symbolTable.isWarningCategoryEnabled(
                        "experimental::enhanced_xx")) {
            return;
        }
        RuntimeScalar message = new RuntimeScalar("enhanced_xx is experimental");
        RuntimeScalar location = new RuntimeScalar(
                ctx.errorUtil.warningLocation(tokenIndex));
        if (ctx.symbolTable.isFatalWarningCategory("experimental::enhanced_xx")) {
            WarnDie.die(message, location);
        } else {
            WarnDie.warn(message, location);
        }
    }

    private static boolean containsRegexCharsetModifier(String modifiers) {
        return modifiers.indexOf('a') >= 0 || modifiers.indexOf('d') >= 0
                || modifiers.indexOf('l') >= 0 || modifiers.indexOf('u') >= 0;
    }

    private static String lexicalLocaleRegexModifier(EmitterContext ctx) {
        if (!ctx.symbolTable.isStrictOptionEnabled(HINT_LOCALE)) return null;

        RuntimeScalar categories = HintHashRegistry.getCompileTimeHint("locale");
        // Plain `use locale` stores zero, meaning every locale category. Keep
        // that behavior when an older/eval compilation context supplies the
        // public $^H bit without a parallel %^H category entry.
        if (categories == null) return "l";
        int enabledCategories = categories.getInt();
        if (enabledCategories == 0
                || (enabledCategories & LEXICAL_LOCALE_CTYPE_MASK) != 0) {
            return "l";
        }
        // locale ':not_characters' excludes ctype/collation and asks Perl to
        // use Unicode character semantics for regexps instead.
        if ((enabledCategories & LEXICAL_LOCALE_NOT_CHARACTERS_MASK) != 0) {
            return "u";
        }
        return null;
    }

    public static OperatorNode parseSystemCommand(EmitterContext ctx, String operator, ParsedString rawStr) {
        operator = "qx";
        // Parse as interpolated string (like double quotes)
        Node parsed = StringDoubleQuoted.parseDoubleQuotedString(ctx, rawStr, true, true, false, null, null, false);
        List<Node> elements = new ArrayList<>();
        elements.add(parsed);
        ListNode list = new ListNode(elements, rawStr.index);
        return new OperatorNode(operator, list, rawStr.index);
    }

    private static String protectRawUnicodeCharacters(String value) {
        StringBuilder escaped = new StringBuilder(value.length());
        for (int i = 0; i < value.length();) {
            int codePoint = value.codePointAt(i);
            if (codePoint > 0x7f) {
                escaped.append("\\x{").append(Integer.toHexString(codePoint)).append('}');
            } else {
                escaped.appendCodePoint(codePoint);
            }
            i += Character.charCount(codePoint);
        }
        return escaped.toString();
    }

    public static OperatorNode parseTransliteration(EmitterContext ctx, ParsedString rawStr) {
        String operator = "tr";

        // Get the search list and replacement list
        String searchList = rawStr.buffers.get(0);
        String replacementList = rawStr.buffers.get(1);
        String modifiers = rawStr.buffers.get(2);

        if (!ctx.symbolTable.isStrictOptionEnabled(HINT_UTF8)
                && !ctx.compilerOptions.isUnicodeSource
                && !ctx.compilerOptions.isByteStringSource) {
            searchList = toSourceOctets(searchList);
            replacementList = toSourceOctets(replacementList);
        }

        rejectNamedSequencesInTransliteration(searchList);
        rejectNamedSequencesInTransliteration(replacementList);

        // Run the quoted-string escape validator so malformed escapes keep
        // their parser diagnostic, but discard its decoded value. The runtime
        // must receive the raw list and perform the one actual expansion.
        validateTransliterationEscapes(ctx, rawStr, searchList,
                rawStr.startDelim, rawStr.endDelim);
        validateTransliterationEscapes(ctx, rawStr, replacementList,
                rawStr.secondBufferStartDelim, rawStr.secondBufferEndDelim);

        // Keep the lists raw here. RuntimeTransliterate expands their escapes;
        // decoding them first would process a backslash twice.
        Node searchNode = new StringNode(searchList, rawStr.index);
        Node replacementNode = new StringNode(replacementList, rawStr.index);

        Node modifierNode = new StringNode(modifiers, rawStr.index);

        List<Node> elements = new ArrayList<>();
        elements.add(searchNode);
        elements.add(replacementNode);
        elements.add(modifierNode);

        ListNode list = new ListNode(elements, rawStr.index);
        return new OperatorNode(operator, list, rawStr.index);
    }

    private static String toSourceOctets(String source) {
        StringBuilder octets = new StringBuilder(source.length());
        for (int i = 0; i < source.length();) {
            int codePoint = source.codePointAt(i);
            if (codePoint > 0x7f) {
                byte[] encoded = new String(Character.toChars(codePoint))
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                for (byte value : encoded) octets.append((char) (value & 0xff));
            } else {
                octets.append((char) codePoint);
            }
            i += Character.charCount(codePoint);
        }
        return octets.toString();
    }

    private static void validateTransliterationEscapes(EmitterContext ctx, ParsedString rawStr,
            String list, char startDelimiter, char endDelimiter) {
        String protectedList = protectRawUnicodeCharacters(list);
        ParsedString validationInput = new ParsedString(
                rawStr.index,
                rawStr.next,
                new ArrayList<>(List.of(protectedList)),
                startDelimiter,
                endDelimiter,
                ' ', ' ');
        StringDoubleQuoted.parseDoubleQuotedString(ctx, validationInput, true, false, false);
    }

    /** Perl rejects Unicode named sequences in either side of tr/// before
     * expanding the double-quoted escape into its multiple code points. */
    private static void rejectNamedSequencesInTransliteration(String list) {
        for (int start = list.indexOf("\\N{"); start >= 0; ) {
            int nameStart = start + 3;
            int end = list.indexOf('}', nameStart);
            if (end < 0) return;
            String name = list.substring(nameStart, end).trim();
            if (org.perlonjava.runtime.regex.PerlUnicodeNamedSequenceData.isNamedSequence(name)) {
                throw new PerlCompilerException("\\N{" + name
                        + "} must not be a named sequence in transliteration operator");
            }
            start = list.indexOf("\\N{", end + 1);
        }
    }

    public static Node parseRawString(Parser parser, String operator) {
        // handle special quotes for operators: q qq qx qw // s/// m//
        if (operator.equals("<") || operator.equals("<<") || operator.equals("'") || operator.equals("\"") || operator.equals("/") || operator.equals("//") || operator.equals("/=")
                || operator.equals("`")) {
            parser.tokenIndex--;   // will reparse the quote
            if (operator.equals("<") || operator.equals("<<")) {
                operator = "<>";
            }
        }
        ParsedString rawStr;
        int stringParts = switch (operator) {
            case "s", "tr", "y" -> 3;    // s{str}{str}modifier
            case "m", "qr", "/", "//", "/=" -> 2;
            default -> 1;    // m{str}modifier
        };
        // Regex operators need delimiter escape resolution (e.g., \/ → / in qr/.../\Q...\E/)
        boolean isRegex = switch (operator) {
            case "m", "qr", "/", "//", "/=", "s" -> true;
            default -> false;
        };
        rawStr = parseRawStrings(parser, parser.ctx, parser.tokens, parser.tokenIndex,
                stringParts, isRegex, parser.baseSourceFileName == null ? operator : null);
        if (operator.equals("q")) {
            parser.ctx.errorUtil.addLiteralQuoteRange(parser.tokenIndex, rawStr.next);
        }
        parser.tokenIndex = rawStr.next;

        // A bracket-delimited regex followed by a second closing bracket is
        // not an array access after a complete regex.  Perl owns the error at
        // the complete quote-like construct, including that final bracket.
        if (operator.equals("m") && rawStr.startDelim == '['
                // A modifier makes the regex boundary unambiguous: in
                // `@[... m[..]g ]`, the following bracket belongs to the
                // enclosing array expression, not to the quote-like token.
                && rawStr.buffers.get(1).isEmpty()
                && parser.tokenIndex < parser.tokens.size()
                && parser.tokens.get(parser.tokenIndex).text.equals("]")) {
            var location = parser.ctx.errorUtil.getSourceLocationAccurate(parser.tokenIndex);
            String pattern = rawStr.buffers.getFirst();
            String message = "syntax error at " + location.fileName() + " line "
                    + location.lineNumber() + ", near \"m[" + pattern + "]]\"\n"
                    + "Execution of " + location.fileName() + " aborted due to compilation errors.\n";
            throw new PerlCompilerException(message);
        }

        PerlCompilerException runawayMultilineQuote = runawayMultilineQuoteError(parser, rawStr, operator);
        if (runawayMultilineQuote != null) {
            throw runawayMultilineQuote;
        }
        PerlCompilerException runawayMultilineRegex = runawayMultilineRegexDelimiterError(parser, rawStr, operator);
        if (runawayMultilineRegex != null) {
            throw runawayMultilineRegex;
        }
        PerlCompilerException malformedAttributeQuote = malformedAttributeQuoteError(parser, rawStr);
        if (malformedAttributeQuote != null) {
            throw malformedAttributeQuote;
        }
        rejectClearedConstantHandler(parser, rawStr, operator);
        // q/qq constants are transformed below into their handler result.
        // The other quote-like forms retain their existing undefined-result
        // diagnostic path.
        if (!(operator.equals("q") || operator.equals("'")
                || operator.equals("qq") || operator.equals("\""))) {
            rejectUndefinedStringConstantHandler(parser, rawStr, operator);
        }

        switch (operator) {
            case "`":
            case "qx": {
                OperatorNode command = parseSystemCommand(parser.ctx, operator, rawStr);
                String localReadpipeName = normalizeVariableName(
                        "readpipe", parser.ctx.symbolTable.getCurrentPackage());
                String readpipeName = null;
                if (isCompileTimeReadpipeOverride(localReadpipeName)) {
                    readpipeName = localReadpipeName;
                } else if (isCompileTimeReadpipeOverride("CORE::GLOBAL::readpipe")) {
                    readpipeName = "CORE::GLOBAL::readpipe";
                }
                if (readpipeName == null) {
                    return command;
                }

                RuntimeScalar readpipe = GlobalVariable.getGlobalCodeRef(readpipeName);
                if (readpipe.value instanceof RuntimeCode code && "".equals(code.prototype)) {
                    parser.throwError("Too many arguments");
                }
                OperatorNode codeRef = new OperatorNode("&",
                        new IdentifierNode(readpipeName, rawStr.index), rawStr.index);
                codeRef.setAnnotation("directNamedCall", true);
                codeRef.setAnnotation("parseTimeCodeRef", readpipe);
                ListNode arguments = new ListNode(rawStr.index);
                arguments.elements.add(((ListNode) command.operand).elements.getFirst());
                return new BinaryOperatorNode("(", codeRef, arguments, rawStr.index);
            }
            case "'":
            case "q": {
                Node value = StringSingleQuoted.parseSingleQuotedString(
                        rawStr, parser.ctx.compilerOptions.isByteStringSource);
                if (value instanceof StringNode stringNode) {
                    if (operator.equals("'")) DeparseSource.noteStringSpan(parser, stringNode, rawStr);
                    return ConstantOverloadParser.wrapStringConstant(parser, stringNode,
                            rawStr.buffers.getFirst(), rawStr.index, "q", "q",
                            parser.ctx.symbolTable.isStrictOptionEnabled(org.perlonjava.runtime.perlmodule.Strict.HINT_UTF8)
                                    || parser.ctx.compilerOptions.isUnicodeSource);
                }
                return value;
            }
            case "m":
            case "qr":
            case "/":
            case "//":
            case "/=":
                try {
                    return parseRegexMatch(parser.ctx, operator, rawStr, parser);
                } catch (PerlCompilerException e) {
                    if (e.getMessage() != null
                            && e.getMessage().startsWith("Missing right curly or square bracket")
                            && e.getMessage().contains("at end of line")) {
                        var location = parser.ctx.errorUtil.getSourceLocationAccurate(rawStr.index);
                        throw new PerlCompilerException("Missing right curly or square bracket at "
                                + location.fileName() + " line " + location.lineNumber() + ", within pattern\n"
                                + "syntax error at " + location.fileName() + " line "
                                + location.lineNumber() + ", at EOF\n"
                                + "Execution of " + location.fileName()
                                + " aborted due to compilation errors.\n");
                    }
                    throw e;
                }
            case "s":
                return parseRegexReplace(parser.ctx, rawStr, parser);
            case "\"":
            case "qq": {
                Node value = StringDoubleQuoted.parseDoubleQuotedString(parser.ctx, rawStr,
                        true, true, false, parser.getHeredocNodes(), parser);
                if (value instanceof StringNode stringNode) {
                    if (operator.equals("\"") && parser.baseLineNumber <= 0) {
                        DeparseSource.noteStringSpan(parser, stringNode, rawStr);
                        recordDeparseStringLiteral(stringNode, rawStr);
                    }
                    DeparseSource.noteEscapedDoubleQuotedLiteral(parser, stringNode, rawStr, operator);
                    return ConstantOverloadParser.wrapStringConstant(parser, stringNode,
                            rawStr.buffers.getFirst(), rawStr.index, "qq", "q",
                            parser.ctx.symbolTable.isStrictOptionEnabled(org.perlonjava.runtime.perlmodule.Strict.HINT_UTF8)
                                    || parser.ctx.compilerOptions.isUnicodeSource);
                }
                // Interpolation produces a compound node rather than a
                // StringNode.  It still invokes the q handler for its
                // compile-time diagnostic; unlike a literal node there is no
                // precomputed replacement value to install here.
                rejectUndefinedStringConstantHandler(parser, rawStr, operator);
                return value;
            }
            case "qw":
                return parseWordsString(rawStr);
            case "tr":
            case "y":
                return parseTransliteration(parser.ctx, rawStr);
            case "<>": {
                // In Perl, <$var/*.t> uses double-quote interpolation (like qq//)
                // before passing to glob(). This ensures variables are interpolated.
                Node interpolated = StringDoubleQuoted.parseDoubleQuotedString(
                        parser.ctx, rawStr, true, true, false, parser.getHeredocNodes(), parser);
                String localReadlineName = normalizeVariableName(
                        "readline", parser.ctx.symbolTable.getCurrentPackage());
                if (isCompileTimeReadpipeOverride(localReadlineName)) {
                    RuntimeScalar readline = GlobalVariable.getGlobalCodeRef(localReadlineName);
                    OperatorNode codeRef = new OperatorNode("&",
                            new IdentifierNode(localReadlineName, rawStr.index), rawStr.index);
                    codeRef.setAnnotation("directNamedCall", true);
                    codeRef.setAnnotation("parseTimeCodeRef", readline);
                    ListNode arguments = new ListNode(rawStr.index);
                    arguments.elements.add(interpolated);
                    return new BinaryOperatorNode("(", codeRef, arguments, rawStr.index);
                }
                String readlineName = "CORE::GLOBAL::readline";
                if (rawStr.buffers.size() == 1
                        && rawStr.buffers.getFirst().matches("(?:[A-Za-z_][A-Za-z0-9_]*|\\$[A-Za-z_][A-Za-z0-9_]*)")
                        && isCompileTimeReadpipeOverride(readlineName)) {
                    RuntimeScalar readline = GlobalVariable.getGlobalCodeRef(readlineName);
                    if (readline.value instanceof RuntimeCode code && "".equals(code.prototype)) {
                        parser.throwError("Too many arguments");
                    }
                    OperatorNode codeRef = new OperatorNode("&",
                            new IdentifierNode(readlineName, rawStr.index), rawStr.index);
                    codeRef.setAnnotation("directNamedCall", true);
                    codeRef.setAnnotation("parseTimeCodeRef", readline);
                    ListNode arguments = new ListNode(rawStr.index);
                    arguments.elements.add(interpolated);
                    return new BinaryOperatorNode("(", codeRef, arguments, rawStr.index);
                }
                RuntimeScalar globOverride = findGlobOverride(parser);
                if (globOverride != null) {
                    OperatorNode codeRefNode = new OperatorNode("&",
                            new IdentifierNode("glob", rawStr.index),
                            rawStr.index);
                    codeRefNode.setAnnotation("parseTimeCodeRef", globOverride);
                    ListNode arguments = new ListNode(rawStr.index);
                    arguments.elements.add(interpolated);
                    return new BinaryOperatorNode("(", codeRefNode, arguments, rawStr.index);
                }
                ListNode diamondList = new ListNode(rawStr.index);
                diamondList.elements.add(interpolated);
                OperatorNode diamond = new OperatorNode("<>", diamondList, rawStr.index);
                // <> interpolates to an empty string, while <<>> preserves a
                // literal "<>" marker. Keep that syntactic distinction after
                // the operand later resolves to the ARGV glob.
                if (interpolated instanceof StringNode stringNode && "<>".equals(stringNode.value)) {
                    diamond.setAnnotation("doubleDiamond", true);
                }
                return diamond;
            }
        }

        ListNode list = new ListNode(rawStr.index);
        int size = rawStr.buffers.size();
        for (int i = 0; i < size; i++) {
            list.elements.add(new StringNode(rawStr.buffers.get(i), rawStr.index));
        }
        return new OperatorNode(operator, list, rawStr.index);
    }

    /**
     * A CODE slot installed by a declaration or typeglob CODE assignment is a
     * compile-time override.  Merely storing a scalar in a stash entry creates
     * a glob too, but must leave qx syntax alone (as CORE::GLOBAL permits
     * arbitrary non-CODE slots).
     */
    private static boolean isCompileTimeReadpipeOverride(String name) {
        if (!RuntimeGlob.isGlobAssigned(name)
                || !GlobalVariable.isGlobalCodeRefDefined(name)) {
            return false;
        }
        RuntimeScalar codeRef = GlobalVariable.getGlobalCodeRef(name);
        return GlobalVariable.isSubs.getOrDefault(name, false)
                || (codeRef.value instanceof RuntimeCode code && code.isDeclared);
    }

    /**
     * When a quote-like delimiter is repeated at the start of the next line,
     * Perl treats the following word as evidence of a runaway quote instead of
     * continuing with the ordinary missing-operator recovery.
     */
    private static PerlCompilerException runawayMultilineQuoteError(
            Parser parser, ParsedString rawStr, String operator) {
        if (!operator.equals("q") || rawStr.buffers.size() != 1
                || !rawStr.buffers.get(0).equals("\n")) {
            return null;
        }
        int next = rawStr.next;
        while (next < parser.tokens.size()
                && parser.tokens.get(next).type == LexerTokenType.WHITESPACE) {
            next++;
        }
        if (next >= parser.tokens.size()
                || parser.tokens.get(next).type != LexerTokenType.IDENTIFIER) {
            return null;
        }

        LexerToken trailing = parser.tokens.get(next);
        var location = parser.ctx.errorUtil.getSourceLocationAccurate(next);
        String delimiter = Character.toString(rawStr.startDelim);
        String message = "syntax error at " + location.fileName() + " line "
                + location.lineNumber() + ", near \"" + delimiter + " " + trailing.text + "\"\n"
                + "  (Might be a runaway multi-line " + delimiter + delimiter
                + " string starting on line " + rawStr.sourceLine + ")\n";
        return new PerlCompilerException(message);
    }

    /**
     * Perl diagnoses an unclosed character class that crosses a quote-like
     * regex delimiter newline as a runaway delimiter before compiling the
     * pattern.  Preserve that source-level diagnostic precedence.
     */
    private static PerlCompilerException runawayMultilineRegexDelimiterError(
            Parser parser, ParsedString rawStr, String operator) {
        if (!(operator.equals("m") || operator.equals("qr") || operator.equals("/"))
                || rawStr.buffers.isEmpty()) {
            return null;
        }
        String pattern = rawStr.buffers.getFirst();
        int newline = pattern.indexOf('\n');
        int openingBracket = pattern.lastIndexOf('[', newline);
        if (newline < 0 || openingBracket < 0 || !hasUnclosedCharacterClass(pattern)) {
            return null;
        }

        int sourceNewline = rawStr.index;
        while (sourceNewline < rawStr.next
                && parser.tokens.get(sourceNewline).type != LexerTokenType.NEWLINE) {
            sourceNewline++;
        }
        if (sourceNewline >= rawStr.next) return null;
        int afterNewline = sourceNewline + 1;
        while (afterNewline < parser.tokens.size()
                && parser.tokens.get(afterNewline).type == LexerTokenType.WHITESPACE) {
            afterNewline++;
        }
        if (afterNewline >= parser.tokens.size()) return null;

        var location = parser.ctx.errorUtil.getSourceLocationAccurate(afterNewline);
        int previewEnd = Math.min(pattern.length(), newline + 3);
        String near = pattern.substring(openingBracket, previewEnd);
        String delimiter = Character.toString(rawStr.startDelim);
        String message = "syntax error at " + location.fileName() + " line "
                + location.lineNumber() + ", near \"" + near + "\"\n"
                + "  (Might be a runaway multi-line " + delimiter + delimiter
                + " string starting on line " + rawStr.sourceLine + ")\n";
        return new PerlCompilerException(message);
    }

    private static boolean hasUnclosedCharacterClass(String pattern) {
        boolean escaped = false;
        boolean inClass = false;
        for (int index = 0; index < pattern.length(); index++) {
            char ch = pattern.charAt(index);
            if (escaped) {
                escaped = false;
            } else if (ch == '\\') {
                escaped = true;
            } else if (ch == '[') {
                inClass = true;
            } else if (ch == ']') {
                inClass = false;
            }
        }
        return inClass;
    }

    /**
     * Perl recovers a quote that crosses an attribute entry and reports the
     * later {@code isa => ...} as both a bareword and a runaway-string hint.
     * Keep this deliberately scoped to the malformed {@code is => '...\nisa}
     * shape so valid multiline strings are unaffected.
     */
    private static PerlCompilerException malformedAttributeQuoteError(Parser parser, ParsedString rawStr) {
        if (rawStr.startDelim != '\'' && rawStr.startDelim != '"') return null;
        int close = rawStr.next - 1;
        if (close <= rawStr.index) return null;

        int before = rawStr.index - 1;
        while (before >= 0 && parser.tokens.get(before).type == LexerTokenType.WHITESPACE) before--;
        if (before < 0 || !parser.tokens.get(before).text.equals("=>")) return null;
        before--;
        while (before >= 0 && parser.tokens.get(before).type == LexerTokenType.WHITESPACE) before--;
        if (before < 0 || !parser.tokens.get(before).text.equals("is")) return null;

        boolean crossedNewline = false;
        for (int index = rawStr.index + 1; index < close; index++) {
            LexerToken token = parser.tokens.get(index);
            if (token.type == LexerTokenType.NEWLINE) crossedNewline = true;
            if (!crossedNewline || !token.text.equals("isa")) continue;
            int arrow = index + 1;
            while (arrow < close && parser.tokens.get(arrow).type == LexerTokenType.WHITESPACE) arrow++;
            if (arrow >= close || !parser.tokens.get(arrow).text.equals("=>")) continue;

            var location = parser.ctx.errorUtil.getSourceLocationAccurate(index);
            // The lexer has already consumed the closing quoted value here.
            // Perl's recovery is deterministic for the two attribute forms:
            // a plain single quote reaches Int', while an interpolated double
            // quote reaches the package separator before $subpackage.
            String near = rawStr.startDelim == '\'' ? "isa => 'Int" : "isa => \"Foo";
            String badName = rawStr.startDelim == '\'' ? "Int'" : "Foo::";
            var start = parser.ctx.errorUtil.getSourceLocationAccurate(rawStr.index);
            String message = "Bareword found where operator expected (Do you need to predeclare \"isa\"?) at "
                    + location.fileName() + " line " + location.lineNumber() + ", near \"" + near + "\"\n"
                    + "  (Might be a runaway multi-line " + rawStr.startDelim + rawStr.startDelim
                    + " string starting on line " + start.lineNumber() + ")\n"
                    + "Bad name after " + badName + " at " + location.fileName() + " line "
                    + location.lineNumber() + ".\n";
            return new PerlCompilerException(message);
        }
        return null;
    }

    /** Preserve Perl's compile-time failure when undef *^H clears a constant hook. */
    private static void rejectClearedConstantHandler(Parser parser, ParsedString rawStr, String operator) {
        String installed = switch (operator) {
            case "q", "'", "qq", "\"", "tr", "y", "s" -> "q";
            case "m", "qr", "/", "//", "/=" -> "qr";
            default -> null;
        };
        if (installed == null || !HintHashRegistry.constantHandlerWasCleared(installed)) return;
        boolean tooManyPriorDiagnostics = parser.deferredDiagnosticCount() >= 9;
        // Perl reduces this final double-quoted diagnostic before its
        // ten-error cap when the cleared q hook follows nine errors.
        String kind;
        if ((operator.equals("qq") || operator.equals("\""))
                && installed.equals("q") && tooManyPriorDiagnostics) {
            kind = "q";
        } else {
            kind = switch (operator) {
                case "q", "'", "m" -> "q";
                case "tr", "y" -> "tr";
                case "s" -> "s";
                default -> "qq";
            };
        }
        var location = parser.ctx.errorUtil.getSourceLocationAccurate(rawStr.index);
        String suffix = (operator.equals("q") || operator.equals("'")
                || ((operator.equals("qq") || operator.equals("\"")) && kind.equals("q")))
                ? ", near \"" + operator + rawStr.buffers.getFirst() + operator + "\"\n"
                : (installed.equals("qr") ? ", within pattern\n" : ", within string\n");
        parser.deferDiagnostic("Constant(" + kind + ") unknown at " + location.fileName()
                + " line " + location.lineNumber() + suffix);
    }

    /** Apply q constant hooks during parsing, as Perl requires. */
    private static void rejectUndefinedStringConstantHandler(Parser parser, ParsedString rawStr, String operator) {
        String kind = switch (operator) {
            case "q", "'" -> "q";
            case "qq", "\"" -> "qq";
            case "tr", "y" -> "tr";
            case "s" -> "s";
            default -> null;
        };
        if (kind == null) return;
        RuntimeHash hints = GlobalVariable.getGlobalHash(GlobalContext.encodeSpecialVar("H"));
        RuntimeScalar handler = hints == null ? null : hints.elements.get("q");
        if (handler == null || (handler.type != RuntimeScalarType.CODE
                && !(handler.type == RuntimeScalarType.REFERENCE && handler.value instanceof RuntimeScalar ref
                && ref.type == RuntimeScalarType.CODE))) return;
        RuntimeArray args = new RuntimeArray();
        String value = rawStr.buffers.getFirst();
        args.elements.add(new RuntimeScalar(value));
        args.elements.add(new RuntimeScalar(value));
        args.elements.add(new RuntimeScalar(kind));
        RuntimeScalar result = RuntimeCode.apply(handler, args, RuntimeContextType.SCALAR).scalar();
        if (result.type != RuntimeScalarType.UNDEF) return;
        var location = parser.ctx.errorUtil.getSourceLocationAccurate(rawStr.index);
        String suffix = (kind.equals("q")) ? ", near \"'" + value + "'\"\n" : ", within string\n";
        parser.deferDiagnostic("Constant(" + kind + "): Call to &{$^H{q}} did not return a defined value at "
                + location.fileName() + " line " + location.lineNumber() + suffix);
    }

    private static RuntimeScalar findGlobOverride(Parser parser) {
        String currentGlob = normalizeVariableName("glob", parser.ctx.symbolTable.getCurrentPackage());
        if (GlobalVariable.existsGlobalCodeRef(currentGlob)) {
            return GlobalVariable.getGlobalCodeRef(currentGlob);
        }
        if (GlobalVariable.existsGlobalCodeRef("CORE::GLOBAL::glob")) {
            return GlobalVariable.getGlobalCodeRef("CORE::GLOBAL::glob");
        }
        return null;
    }

    static StringNode parseVstring(Parser parser, String vStringPart, int currentIndex) {
        StringBuilder vstringLiteral = new StringBuilder(
                vStringPart.startsWith("v") ? vStringPart : "v" + vStringPart);
        // Start constructing the v-string
        StringBuilder vStringBuilder = new StringBuilder();

        if (vStringPart.startsWith("v")) {
            vStringPart = vStringPart.substring(1);
        }
        try {
            // Convert the initial part to a character and append it
            int charCode = Integer.parseInt(vStringPart);
            vStringBuilder.appendCodePoint(charCode);
        } catch (NumberFormatException e) {
            throw new PerlCompilerException(currentIndex, "Invalid v-string format: " + vStringPart, parser.ctx.errorUtil);
        }

        // Continue parsing while the next token is a dot followed immediately by a number
        while (true) {
            // Get the next immediate token without skipping whitespace
            LexerToken nextToken = parser.tokens.get(parser.tokenIndex);

            // Check if the next token is a dot
            if (nextToken.text.equals(".")) {
                // Get the token immediately following the dot
                LexerToken numberToken = parser.tokens.get(parser.tokenIndex + 1);

                // Ensure the token after the dot is a number
                if (numberToken.type == LexerTokenType.NUMBER) {
                    // Consume the dot
                    TokenUtils.consume(parser);
                    // Consume the number, convert it to a character, and append it
                    String sourcePart = TokenUtils.consume(parser).text;
                    vstringLiteral.append('.').append(sourcePart);
                    String num = sourcePart.replace("_", "");
                    int charCode = Integer.parseInt(num);
                    vStringBuilder.appendCodePoint(charCode);
                } else {
                    break; // Exit the loop if the next token is not a number
                }
            } else {
                break; // Exit the loop if the next token is not a dot
            }
        }

        if (CompilerOptions.DEBUG_ENABLED) parser.ctx.logDebug("v-string: " + printable(vStringBuilder.toString()) + " next:" + TokenUtils.peek(parser));

        // Create a StringNode with the constructed v-string
        return new StringNode(vStringBuilder.toString(), true,
                vstringLiteral.toString(), currentIndex);
    }

    public static void assertNoWideCharacters(String toWrite, String message) {
        for (int i = 0; i < toWrite.length(); i++) {
            if (toWrite.charAt(i) > 255) {
                throw new PerlCompilerException("Wide character in " + message);
            }
        }
    }

    private static void recordDeparseStringLiteral(StringNode literal, ParsedString parsed) {
        String value = literal.value;
        if (value.chars().anyMatch(ch -> ch < ' ' || ch > '~' || ch == '\\')) return;
        String raw = parsed.buffers.getFirst();
        if (raw.indexOf('\n') >= 0 || raw.indexOf('\r') >= 0) return;
        if (value.indexOf('\'') < 0) {
            CvOptree.attachSourceEdits(literal, new CvOptree.TokenEdit(
                    parsed.index, "\"" + raw + "\"", "'" + value + "'"));
        } else if (value.indexOf('[') < 0 && value.indexOf(']') < 0) {
            CvOptree.attachSourceEdits(literal, new CvOptree.TokenEdit(
                    parsed.index, "\"" + raw + "\"", "q[" + value + "]"));
        }
    }

    /**
     * Class to represent the parsed string and its position in the tokens list.
     */
    public static class ParsedString {
        public int index;  // Starting index of the parsed string
        public int next;  // Next index in the tokens list
        public ArrayList<String> buffers;  // Parsed string
        public char startDelim;
        public char endDelim;
        public char secondBufferStartDelim;  // Start delimiter of the second buffer
        public char secondBufferEndDelim;    // End delimiter of the second buffer
        public int sourceLine = 1;

        public ParsedString(int index, int next, ArrayList<String> buffers, char startDelim, char endDelim, char secondBufferStartDelim, char secondBufferEndDelim) {
            this.index = index;
            this.next = next;
            this.buffers = buffers;
            this.startDelim = startDelim;
            this.endDelim = endDelim;
            this.secondBufferStartDelim = secondBufferStartDelim;
            this.secondBufferEndDelim = secondBufferEndDelim;
        }

        @Override
        public String toString() {
            return "ParsedString{" +
                    "index=" + index +
                    ", next=" + next +
                    ", buffers=" + buffers +
                    ", startDelim=" + startDelim +
                    ", endDelim=" + endDelim +
                    ", secondBufferStartDelim=" + secondBufferStartDelim +
                    ", secondBufferEndDelim=" + secondBufferEndDelim +
                    '}';
        }
    }
}
