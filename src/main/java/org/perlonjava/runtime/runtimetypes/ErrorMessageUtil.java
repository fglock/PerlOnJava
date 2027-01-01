package org.perlonjava.runtime.runtimetypes;

import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;

import java.util.ArrayList;
import java.util.List;

import static org.perlonjava.runtime.runtimetypes.ExceptionFormatter.findInnermostCause;

/**
 * Utility class for generating error messages with context from a list of tokens.
 */
public class ErrorMessageUtil {
    private static final int DEPARSE_SOURCE_TEXT_LIMIT = 64 * 1024;

    private List<LexerToken> tokens;
    private final String originalFileName;
    private String fileName;
    private int tokenIndex;
    /** Raw source text (set for eval strings to avoid token reconstruction). */
    private String rawSourceText;
    private boolean deparseTokensStable;
    private boolean deparseSourceComputed;
    private String deparseSourceText;
    private int lastLineNumber;
    private volatile int[] physicalLineNumbers;
    private volatile int physicalLineNumbersTokenCount = -1;
    private volatile SourceDirectiveIndex sourceDirectiveIndex;
    // Round 25: lazy – allocated only when a literal quote range is actually added.
    // Most eval strings contain no heredocs or qw/qq constructs, so the list is
    // never populated; allocating it on every ErrorMessageUtil construction was
    // wasting one ArrayList per warm-path eval call.
    private List<int[]> literalQuoteRanges;

    /**
     * Constructs an ErrorMessageUtil with the specified file name and list of tokens.
     *
     * @param fileName the name of the file
     * @param tokens   the list of tokens
     */
    public ErrorMessageUtil(String fileName, List<LexerToken> tokens) {
        this.originalFileName = fileName;
        this.fileName = fileName;
        this.tokens = tokens;
        this.tokenIndex = -1;
        this.lastLineNumber = 1;
    }

    /** Constructor that also stores the raw source text for fast deparse extraction. */
    public ErrorMessageUtil(String fileName, List<LexerToken> tokens, String rawSourceText) {
        this(fileName, tokens);
        this.rawSourceText = rawSourceText;
        // Skip O(n_tokens) #line directive scan when the source contains no #line directive at all.
        if (rawSourceText != null && !sourceCouldHaveLineDirectives(rawSourceText)) {
            sourceDirectiveIndex = EMPTY_SOURCE_DIRECTIVE_INDEX;
        }
    }

    private static final SourceDirectiveIndex EMPTY_SOURCE_DIRECTIVE_INDEX =
            new SourceDirectiveIndex(new int[0], new int[0], new long[0], new String[0]);

    /**
     * Fast O(n_chars) pre-check: returns true only when the raw source could contain
     * a {@code #line} directive (a {@code #} at start-of-line, optional spaces/tabs,
     * then the word {@code line}).  A false return guarantees no directive exists.
     */
    private static boolean sourceCouldHaveLineDirectives(String source) {
        int len = source.length();
        int i = 0;
        boolean atBol = true;
        while (i < len) {
            char c = source.charAt(i);
            if (c == '\n') {
                atBol = true;
                i++;
            } else if (atBol && c == '#') {
                int j = i + 1;
                while (j < len && (source.charAt(j) == ' ' || source.charAt(j) == '\t')) j++;
                if (j + 4 <= len
                        && source.charAt(j)     == 'l'
                        && source.charAt(j + 1) == 'i'
                        && source.charAt(j + 2) == 'n'
                        && source.charAt(j + 3) == 'e'
                        && (j + 4 >= len || !Character.isLetterOrDigit(source.charAt(j + 4))
                                && source.charAt(j + 4) != '_')) {
                    return true;
                }
                atBol = false;
                i++;
            } else if (c != ' ' && c != '\t') {
                atBol = false;
                i++;
            } else {
                i++;
            }
        }
        return false;
    }

    /** Returns the raw source text, or null if not available. */
    public String getRawSourceText() {
        return rawSourceText;
    }

    /** Register a literal quote body whose apparent #line comments are data, not directives. */
    public void addLiteralQuoteRange(int startInclusive, int endExclusive) {
        if (literalQuoteRanges == null) literalQuoteRanges = new ArrayList<>();
        literalQuoteRanges.add(new int[]{startInclusive, endExclusive});
        // Rebuilding the directive index is O(n_tokens); invalidating it for
        // every quote literal makes parsing large generated sources (such as
        // Parse::RecDescent grammars, which carry #line directives) quadratic.
        if (literalQuoteRangeCanAffectDirectives(startInclusive, endExclusive)) {
            sourceDirectiveIndex = null;
        }
    }

    /**
     * A newly appended literal range only changes how tokens inside its own span
     * are scanned: they stop contributing directives and stop updating the
     * beginning-of-line state.  The directive index is therefore unchanged when
     * the span holds no {@code #} token and the first non-whitespace token after
     * it is not {@code #}: any beginning-of-line difference left by the span is
     * resolved by that token (or, if it is itself inside a later literal range,
     * by the same check applied when that range is added).
     */
    private boolean literalQuoteRangeCanAffectDirectives(int startInclusive, int endExclusive) {
        if (sourceDirectiveIndex == null || tokens == null) return false;
        int size = tokens.size();
        int end = Math.min(endExclusive, size);
        for (int i = Math.max(0, startInclusive); i < end; i++) {
            if (isHashOperator(tokens.get(i))) return true;
        }
        for (int i = Math.max(end, 0); i < size; i++) {
            LexerToken token = tokens.get(i);
            if (token.type == LexerTokenType.WHITESPACE) continue;
            return isHashOperator(token);
        }
        return false;
    }

    private static boolean isHashOperator(LexerToken token) {
        return token.type == LexerTokenType.OPERATOR && token.text.equals("#");
    }

    /** Preserve parser-identified literal spans when code generation resets locations. */
    public void copyLiteralQuoteRangesTo(ErrorMessageUtil target) {
        if (literalQuoteRanges == null) return;
        for (int[] range : literalQuoteRanges) {
            target.addLiteralQuoteRange(range[0], range[1]);
        }
    }

    /**
     * Updates the token list after source filtering has modified the source.
     * This is called when a source filter is applied after the initial tokenization.
     *
     * @param newTokens the new list of tokens after filtering
     */
    public synchronized void updateTokens(List<LexerToken> newTokens) {
        deparseTokensStable = false;
        deparseSourceComputed = false;
        deparseSourceText = null;
        this.tokens = newTokens;
        this.physicalLineNumbers = null;
        this.physicalLineNumbersTokenCount = -1;
        this.sourceDirectiveIndex = null;
    }

    /**
     * Quotes the specified string for inclusion in an error message.
     * Escapes special characters such as newlines, tabs, and backslashes.
     *
     * @param str the string to quote
     * @return the quoted and escaped string
     */
    private static String errorMessageQuote(String str) {
        StringBuilder escaped = new StringBuilder();
        for (char c : str.toCharArray()) {
            switch (c) {
                case '\n':
                    escaped.append("\\n");
                    break;
                case '\t':
                    escaped.append("\\t");
                    break;
                case '\\':
                    escaped.append("\\\\");
                    break;
                case '\"':
                    escaped.append("\\\"");
                    break;
                default:
                    escaped.append(c);
            }
        }
        return "\"" + escaped + "\"";
    }

    /**
     * Stringifies a runtime exception
     *
     * @param e the Exception object
     */
    public static String stringifyException(Exception e) {
        return stringifyException((Throwable) e);
    }

    public static String stringifyException(Throwable t) {
        return stringifyException(t, 0);
    }

    /**
     * Convert a Java throwable to the value exposed by Perl's catch parameter.
     * A reference passed to {@code die} must remain the same blessed Perl value;
     * stringifying it breaks exception-class checks such as {@code $e->isa(...)}.
     */
    public static RuntimeScalar exceptionValue(Throwable t) {
        Throwable current = t;
        while (current != null) {
            if (current instanceof PerlDieException pde && pde.getPayload() != null) {
                RuntimeScalar first = pde.getPayload().getFirst();
                if (first != null) {
                    return first;
                }
                break;
            }
            Throwable cause = current.getCause();
            if (cause == null || cause == current) {
                break;
            }
            current = cause;
        }
        return new RuntimeScalar(stringifyException(t));
    }

    /**
     * Regex matching a leading Java exception class name followed by ": ", e.g.
     * "java.lang.NullPointerException: foo" or "org.perlonjava.runtime.RuntimeException: bar".
     * Matches fully-qualified class names composed of dot-separated identifier segments,
     * with at least two segments to avoid stripping legitimate "Foo: bar" Perl messages.
     */
    private static final java.util.regex.Pattern JAVA_EXCEPTION_PREFIX =
            java.util.regex.Pattern.compile("^([a-zA-Z_$][\\w$]*\\.)+([A-Z][\\w$]*(?:Exception|Error|Throwable))" +
                    "(?::\\s*|\\s+-\\s+)");

    /**
     * Strip a leading Java-style exception class prefix from a message. For example,
     * "java.lang.NullPointerException: Cannot invoke ..." becomes "Cannot invoke ...".
     * If no such prefix is present, the message is returned unchanged.
     * <p>
     * This keeps our error output readable for end users, who should not need to know
     * about JVM internals when their Perl code fails.
     */
    public static String stripJavaExceptionPrefix(String message) {
        if (message == null) return null;
        var m = JAVA_EXCEPTION_PREFIX.matcher(message);
        if (m.find()) {
            String remainder = message.substring(m.end());
            // If what's left is still something useful, return it; otherwise keep original.
            if (!remainder.isEmpty()) return remainder;
        }
        return message;
    }

    /**
     * Returns true when {@code outer} is effectively the result of calling
     * {@code Throwable.toString()} on {@code inner} (or one of its ancestors in the
     * cause chain) — i.e. it is a re-wrapping that adds no information beyond the
     * Java class name and the inner message. In that case we suppress it so the
     * user only sees the real message.
     * <p>
     * Also treats the slashed vs dotted representations of the same class name as
     * equivalent — the JVM uses slashes for class-loading errors
     * ({@code NoClassDefFoundError}) and dots for {@code ClassNotFoundException},
     * which frequently wrap one another.
     */
    public static boolean isJavaToStringOf(String outer, Throwable inner) {
        if (outer == null || inner == null) return false;
        String outerDotted = outer.replace('/', '.');
        Throwable cur = inner;
        while (cur != null) {
            if (outer.equals(cur.toString()) || outerDotted.equals(cur.toString())) return true;
            String innerMsg = cur.getMessage();
            if (innerMsg != null) {
                String asToString = cur.getClass().getName() + ": " + innerMsg;
                if (outer.equals(asToString) || outerDotted.equals(asToString)) return true;
                // NoClassDefFoundError uses '/' while ClassNotFoundException uses '.'
                // for the same class name; treat them as equivalent.
                if (outerDotted.equals(innerMsg.replace('/', '.'))) return true;
            }
            Throwable next = cur.getCause();
            if (next == cur || next == null) break;
            cur = next;
        }
        return false;
    }

    public static String stringifyException(Throwable t, int skipLevels) {
        // Check if this is a PerlParserException that should have clean output
        if (t instanceof PerlParserException) {
            String message = t.getMessage();
            if (message != null && !message.endsWith("\n")) {
                message += "\n";
            }
            return message != null ? message : "\n";
        }

        // Check if the innermost cause is a PerlCompilerException — these already
        // contain fully-formatted error messages with file/line/near context and
        // never have Perl stack frames, so they'd get JVM stack traces appended.
        Throwable innermostCause = findInnermostCause(t);
        if (innermostCause instanceof PerlCompilerException) {
            String message = innermostCause.getMessage();
            if (message != null && !message.endsWith("\n")) {
                message += "\n";
            }
            return message != null ? message : "\n";
        }

        // Use the custom formatter to print the Perl message and stack trace
        StringBuilder sb = new StringBuilder();

        String perlDiePayloadMessage = null;
        boolean regexDiePayload = false;
        if (innermostCause instanceof PerlDieException pde && pde.getPayload() != null) {
            RuntimeScalar first = pde.getPayload().getFirst();
            if (first != null && (RuntimeScalarType.isReference(first)
                    || first.type == RuntimeScalarType.REGEX)) {
                perlDiePayloadMessage = first.toString();
                regexDiePayload = first.type == RuntimeScalarType.REGEX;
            }
        }

        String message = perlDiePayloadMessage != null
                ? perlDiePayloadMessage
                : innermostCause.getMessage();

        // Use this for debugging
        // t.printStackTrace();

        String message1 = perlDiePayloadMessage != null ? message : t.getMessage();
        // Check if the original message ends with \n - Perl skips stack trace in that case
        boolean suppressStackTrace = (message != null && message.endsWith("\n"))
                || (message1 != null && message1.endsWith("\n"))
                // Perl prints a regex die payload verbatim, without either
                // an automatic source suffix or a stack trace.
                || regexDiePayload;

        // Avoid printing the outer message when it is just a re-wrapping of the
        // innermost cause. This commonly happens when the wrapping exception's
        // message was built from Throwable.toString() of the inner exception —
        // which surfaces cryptic Java class names (e.g. "java.lang.NoClassDefFoundError:
        // org/perlonjava/runtime/operators/KillOperator") above the real message.
        if (message1 != null && !message1.equals(message) && !isJavaToStringOf(message1, innermostCause)) {
            sb.append(stripJavaExceptionPrefix(message1));
            if (!message1.endsWith("\n")) {
                sb.append("\n");
            }
        }

        // Handle null or empty messages
        if (message == null || message.isEmpty()) {
            // Use the exception class name as a fallback
            message = innermostCause.getClass().getSimpleName();
        }

        sb.append(stripJavaExceptionPrefix(message));
        if (!message.endsWith("\n")) {
            sb.append("\n");
        }

        // When die message ends with \n, Perl doesn't print stack trace
        if (suppressStackTrace) {
            return sb.toString();
        }

        ArrayList<ArrayList<String>> formattedLines = ExceptionFormatter.formatException(t);

        // If no Perl stack trace information is available, include JVM stack trace
        if (formattedLines.isEmpty()) {
            sb.append("JVM Stack Trace:\n");

            // Find the root cause
            Throwable rootCause = t;
            while (rootCause.getCause() != null && rootCause.getCause() != rootCause) {
                rootCause = rootCause.getCause();
            }

            StackTraceElement[] stackTrace = rootCause.getStackTrace();
            int firstPerlOnJava = -1;
            for (int i = 0; i < stackTrace.length; i++) {
                if (stackTrace[i] != null && stackTrace[i].getClassName().startsWith("org.perlonjava")) {
                    firstPerlOnJava = i;
                    break;
                }
            }

            int start = 0;
            int end = Math.min(stackTrace.length, 80);
            if (firstPerlOnJava >= 0) {
                start = Math.max(0, firstPerlOnJava - 10);
                end = Math.min(stackTrace.length, firstPerlOnJava + 80);
            }

            for (int i = start; i < end; i++) {
                StackTraceElement element = stackTrace[i];
                sb.append("        ")
                        .append(element.getClassName())
                        .append(".")
                        .append(element.getMethodName())
                        .append(" at ")
                        .append(element.getFileName())
                        .append(" line ")
                        .append(element.getLineNumber())
                        .append("\n");
            }
        } else {
            int level = 0;
            for (ArrayList<String> line : formattedLines) {
                if (level >= skipLevels) {
                    sb.append("        ").append(line.get(0)).append(" at ").append(line.get(1)).append(" line ").append(line.get(2)).append("\n");
                }
                level++;
            }
        }

        return sb.toString();
    }

    public String getFileName() {
        return fileName;
    }

    public void setFileName(String fileName) {
        this.fileName = fileName;
    }

    public void setLineNumber(int lineNumber) {
        this.lastLineNumber = lineNumber;
    }

    public void setTokenIndex(int index) {
        this.tokenIndex = index;
    }

    /**
     * Generates an error message with context from the token list.
     *
     * @param index   the index of the token where the error occurred
     * @param message the error message
     * @return the formatted error message with context
     */
    public String errorMessage(int index, String message) {
        return errorMessage(index, message, true, 3, false);
    }

    /**
     * Formats a syntax error whose source context must include a mismatched
     * collection delimiter.  Most syntax excerpts stop before braces so that
     * enclosing blocks do not leak into the diagnostic; Perl retains the
     * mismatched delimiter for errors such as {@code near "[ }"}.
     */
    public String errorMessageIncludingDelimiter(int index, String message) {
        return errorMessage(index, message, true, 3, true);
    }

    /**
     * Formats an error whose index intentionally identifies the first token
     * in its source context, including when that token follows a newline.
     */
    public String errorMessageAtToken(int index, String message) {
        return errorMessage(index, message, false, 2, false);
    }

    private String errorMessage(int index, String message, boolean rewindAfterNewline,
                                int maxContextTokens, boolean includeDelimiters) {
        int effectiveIndex = index;
        if (rewindAfterNewline && "syntax error".equals(message) && index > 1
                && tokens.get(index - 1).type == LexerTokenType.NEWLINE) {
            effectiveIndex = index - 2;
        }
        SourceLocation loc = getSourceLocationAccurate(effectiveIndex);

        if (message.startsWith("Bareword \"")
                && message.endsWith("not allowed while \"strict subs\" in use")) {
            return message + " at " + loc.fileName() + " line " + loc.lineNumber() + ".\n";
        }

        String nearString = buildNearString(effectiveIndex, message, maxContextTokens, includeDelimiters);

        // An incomplete expression at the end of the compilation unit has no
        // source excerpt to quote.  Perl identifies that boundary explicitly;
        // `near ""` is both less useful and prevents compile-time __DIE__
        // handlers from recognizing the standard diagnostic.
        int boundedIndex = Math.min(Math.max(effectiveIndex, 0), tokens.size() - 1);
        if ("syntax error".equals(message)
                && nearString.isEmpty()
                && tokens.get(boundedIndex).type == LexerTokenType.EOF) {
            int sourceIndex = boundedIndex - 1;
            while (sourceIndex > 0
                    && (tokens.get(sourceIndex).type == LexerTokenType.EOF
                    || tokens.get(sourceIndex).type == LexerTokenType.NEWLINE
                    || tokens.get(sourceIndex).type == LexerTokenType.WHITESPACE)) {
                sourceIndex--;
            }
            SourceLocation eofLoc = getSourceLocationAccurate(sourceIndex);
            return message + " at " + eofLoc.fileName() + " line " + eofLoc.lineNumber() + ", at EOF\n";
        }

        String quotedNear = errorMessageQuote(nearString);
        // Perl prints a malformed quoted-string escape verbatim in its
        // syntax context (near "\L\L"), rather than re-escaping the
        // backslashes for a second level of quoting.
        if ("syntax error".equals(message) && nearString.startsWith("\\")) {
            quotedNear = "\"" + nearString + "\"";
        }
        return message + " at " + loc.fileName() + " line " + loc.lineNumber() + ", near " + quotedNear + "\n";
    }

    /**
     * Gets a simple warning location string in the format " at filename line N".
     * This matches system Perl's warning format without the ", near" suffix.
     *
     * @param index the index of the token where the warning occurred
     * @return the location string (e.g., " at script.pl line 42")
     */
    public String warningLocation(int index) {
        SourceLocation loc = getSourceLocationAccurate(index);
        return " at " + loc.fileName() + " line " + loc.lineNumber();
    }

    private String buildNearString(int index, String message, int maxContextTokens,
                                   boolean includeDelimiters) {
        if ("syntax error".equals(message)) {
            String previousContext = buildPreviousNotContext(index);
            if (previousContext != null) {
                return previousContext;
            }
        }

        // Perl includes the completed operand immediately before a stray
        // colon in its syntax context (for example, `near "2:"`), rather
        // than starting the excerpt at the unexpected punctuation.
        int start = index;
        boolean trimTrailingWhitespace = false;
        if ("syntax error".equals(message)
                && index > 0
                && ":".equals(tokens.get(index).text)) {
            int previous = index - 1;
            while (previous >= 0
                    && tokens.get(previous).type == LexerTokenType.WHITESPACE) {
                previous--;
            }
            if (previous >= 0
                && tokens.get(previous).type != LexerTokenType.NEWLINE) {
                start = previous;
                trimTrailingWhitespace = true;
            }
        }

        int end = Math.min(tokens.size() - 1, index + 5);
        StringBuilder sb = new StringBuilder();
        int nonWsCount = 0;
        // A double-quoted escape such as \L\L is tokenized as four
        // non-whitespace tokens.  Keep the complete repeated escape in the
        // diagnostic rather than truncating it after the historical generic
        // three-token excerpt limit.
        int maxNonWhitespaceTokens = maxContextTokens;
        if (start + 2 < tokens.size()
                && "\\".equals(tokens.get(start).text)
                && "\\".equals(tokens.get(start + 2).text)) {
            maxNonWhitespaceTokens = Math.max(maxNonWhitespaceTokens, 4);
        }
        // A named signature parameter starts with three significant tokens
        // (':', '$', and its name).  Keep its terminating ')' in a slurpy
        // ordering diagnostic, matching Perl's `near ":$name) "` excerpt.
        if (("Slurpy parameter not last".equals(message)
                || "Duplicated subroutine parameter name".equals(message)
                || "Mandatory parameter follows optional parameter".equals(message))
                && start < tokens.size() && ":".equals(tokens.get(start).text)) {
            maxNonWhitespaceTokens = Math.max(maxNonWhitespaceTokens, 4);
        }
        for (int i = start; i <= end; i++) {
            LexerToken tok = tokens.get(i);
            if (tok.type == LexerTokenType.EOF || tok.type == LexerTokenType.NEWLINE) break;
            if (!includeDelimiters && (tok.text.equals("{") || tok.text.equals("}"))) break;
            if (tok.type != LexerTokenType.WHITESPACE) {
                nonWsCount++;
                if (nonWsCount > maxNonWhitespaceTokens) break;
            }
            sb.append(tok.text);
        }
        String near = sb.toString();
        near = near.replaceAll("^\\s+", "");
        // Signature validation stops an excerpt at a parameter separator.
        // Do not retain the space after that comma: Perl says `near "$c,"`.
        if ("Mandatory parameter follows optional parameter".equals(message)
                && near.matches(".*,[\\s]+$")) {
            near = near.replaceFirst("\\s+$", "");
        }
        // A leading comma in a signature is reported by Perl as `near "(,"`;
        // the whitespace that follows the comma is not part of that syntax
        // excerpt.
        if ("syntax error".equals(message) && near.matches("^\\(,[\\s]+$")) {
            near = near.replaceFirst("\\s+$", "");
        }
        if (trimTrailingWhitespace) {
            near = near.replaceAll("\\s+$", "");
        }
        return near;
    }

    // Perl reports `program not perl`-style parse errors before the operand of
    // `not`, e.g. near "program not ", not near the operand token itself.
    private String buildPreviousNotContext(int index) {
        if (index <= 0 || tokens.isEmpty()) {
            return null;
        }

        int searchStart = index;
        while (searchStart > 0 && tokens.get(searchStart - 1).type != LexerTokenType.NEWLINE) {
            searchStart--;
        }

        int searchEnd = Math.min(index, tokens.size() - 1);
        while (searchEnd + 1 < tokens.size()
                && tokens.get(searchEnd + 1).type != LexerTokenType.NEWLINE
                && tokens.get(searchEnd + 1).type != LexerTokenType.EOF) {
            searchEnd++;
        }
        for (int notIndex = searchEnd; notIndex >= 0; notIndex--) {
            if (notIndex < searchStart) {
                break;
            }
            LexerToken notToken = tokens.get(notIndex);
            if (!"not".equals(notToken.text)) {
                continue;
            }

            int beforeNot = previousNonWhitespaceToken(notIndex - 1);
            int operand = nextNonWhitespaceToken(notIndex + 1);
            if (beforeNot < searchStart || operand < 0 || operand > searchEnd) {
                continue;
            }
            if (tokens.get(beforeNot).type != LexerTokenType.IDENTIFIER
                    || tokens.get(operand).type != LexerTokenType.IDENTIFIER) {
                continue;
            }

            StringBuilder sb = new StringBuilder();
            for (int i = beforeNot; i < operand; i++) {
                LexerToken tok = tokens.get(i);
                if (tok.type == LexerTokenType.EOF || tok.type == LexerTokenType.NEWLINE) {
                    break;
                }
                sb.append(tok.text);
            }
            return sb.toString().replaceAll("^\\s+", "");
        }
        return null;
    }

    private int previousNonWhitespaceToken(int index) {
        for (int i = index; i >= 0; i--) {
            if (tokens.get(i).type != LexerTokenType.WHITESPACE) {
                return i;
            }
        }
        return -1;
    }

    private int nextNonWhitespaceToken(int index) {
        for (int i = index; i < tokens.size(); i++) {
            if (tokens.get(i).type != LexerTokenType.WHITESPACE) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Retrieves the line number by counting newlines up to the specified index.
     * Uses a simple cache to avoid recalculating line numbers for previously processed indexes.
     *
     * @param index the index of the token
     * @return the line number
     */
    public int getLineNumber(int index) {
        // Start from the last processed index and line number

        if (index <= tokenIndex) {
            return lastLineNumber;
        }

        // Count newlines from the last processed index to the current index
        for (int i = tokenIndex + 1; i <= index; i++) {
            LexerToken tok = tokens.get(i);
            if (tok.type == LexerTokenType.EOF) {
                break;
            }
            if (tok.type == LexerTokenType.NEWLINE) {
                lastLineNumber++;
            }
        }

        // Update the cache with the current index and line number
        tokenIndex = index;
        return lastLineNumber;
    }

    /**
     * Get line number without relying on cache.
     * Always counts from the beginning of the file.
     * Safe for random access (used by debugger for lazily compiled subroutines).
     *
     * @param index the index of the token
     * @return the line number
     */
    public int getLineNumberAccurate(int index) {
        if (index < 0 || tokens == null || tokens.isEmpty()) {
            return 1;
        }
        int tokenCount = tokens.size();
        int[] lineNumbers = physicalLineNumbers;
        if (lineNumbers == null || physicalLineNumbersTokenCount != tokenCount) {
            synchronized (this) {
                lineNumbers = physicalLineNumbers;
                tokenCount = tokens.size();
                if (lineNumbers == null || physicalLineNumbersTokenCount != tokenCount) {
                    lineNumbers = buildPhysicalLineNumbers();
                    physicalLineNumbers = lineNumbers;
                    physicalLineNumbersTokenCount = tokens.size();
                    sourceDirectiveIndex = null;
                }
            }
        }
        return lineNumbers[Math.min(index, lineNumbers.length - 1)];
    }

    /** Round 35: inject pre-computed array to skip buildPhysicalLineNumbers() on warm eval path. */
    public void injectPhysicalLineNumbers(int[] arr) {
        this.physicalLineNumbers = arr;
        this.physicalLineNumbersTokenCount = arr == null ? -1 : arr.length;
    }

    /** Round 35: return the cached array (null if not yet computed). */
    public int[] peekPhysicalLineNumbers() {
        return physicalLineNumbers;
    }

    private int[] buildPhysicalLineNumbers() {
        int[] lineNumbers = new int[tokens.size()];
        int lineNumber = 1;
        boolean reachedEof = false;
        for (int i = 0; i < tokens.size(); i++) {
            LexerToken tok = tokens.get(i);
            if (!reachedEof && tok.type == LexerTokenType.EOF) {
                reachedEof = true;
            } else if (!reachedEof && tok.type == LexerTokenType.NEWLINE) {
                lineNumber++;
            }
            lineNumbers[i] = lineNumber;
        }
        return lineNumbers;
    }

    public SourceLocation getSourceLocationAccurate(int index) {
        if (index < 0 || tokens == null || tokens.isEmpty()) {
            return new SourceLocation(originalFileName, 1);
        }

        int boundedIndex = Math.min(index, tokens.size() - 1);
        int physicalLine = getLineNumberAccurate(boundedIndex);
        SourceDirectiveIndex directives = sourceDirectiveIndex();
        int directive = directives.floor(boundedIndex);
        if (directive < 0) {
            return new SourceLocation(originalFileName, physicalLine);
        }
        long logicalLine = directives.logicalLines[directive]
                + physicalLine - directives.physicalLines[directive];
        // JVM line tables use ints, but caller() must retain Perl's full
        // #line coordinate. Consumers which require an int retain the
        // historical bounded representation; caller() uses the text helper.
        int boundedLine = logicalLine > Integer.MAX_VALUE ? Integer.MAX_VALUE
                : (int) logicalLine;
        return new SourceLocation(directives.fileNames[directive], boundedLine);
    }

    /** Full logical source-line text, including #line values above Integer.MAX_VALUE. */
    public String getSourceLocationLineTextAccurate(int index) {
        if (index < 0 || tokens == null || tokens.isEmpty()) return "1";
        int boundedIndex = Math.min(index, tokens.size() - 1);
        int physicalLine = getLineNumberAccurate(boundedIndex);
        SourceDirectiveIndex directives = sourceDirectiveIndex();
        int directive = directives.floor(boundedIndex);
        if (directive < 0) return Integer.toString(physicalLine);
        long logicalLine = directives.logicalLines[directive]
                + physicalLine - directives.physicalLines[directive];
        return Long.toString(logicalLine);
    }

    private SourceDirectiveIndex sourceDirectiveIndex() {
        SourceDirectiveIndex result = sourceDirectiveIndex;
        if (result == null) {
            synchronized (this) {
                result = sourceDirectiveIndex;
                if (result == null) {
                    result = buildSourceDirectiveIndex();
                    sourceDirectiveIndex = result;
                }
            }
        }
        return result;
    }

    private SourceDirectiveIndex buildSourceDirectiveIndex() {
        ArrayList<Integer> tokenIndexes = new ArrayList<>();
        ArrayList<Integer> physicalLines = new ArrayList<>();
        ArrayList<Long> logicalLines = new ArrayList<>();
        ArrayList<String> fileNames = new ArrayList<>();
        String currentFileName = originalFileName;
        int physicalLine = 1;
        boolean atBeginningOfLine = true;
        int literalQuoteRangeIndex = 0;

        for (int i = 0; i < tokens.size(); i++) {
            LexerToken token = tokens.get(i);
            if (token.type == LexerTokenType.EOF) break;
            while (literalQuoteRanges != null && literalQuoteRangeIndex < literalQuoteRanges.size()
                    && literalQuoteRanges.get(literalQuoteRangeIndex)[1] <= i) {
                literalQuoteRangeIndex++;
            }
            boolean insideLiteralQuote = literalQuoteRanges != null && literalQuoteRangeIndex < literalQuoteRanges.size()
                    && literalQuoteRanges.get(literalQuoteRangeIndex)[0] <= i;
            if (insideLiteralQuote) {
                if (token.type == LexerTokenType.NEWLINE) physicalLine++;
                continue;
            }
            if (token.type == LexerTokenType.NEWLINE) {
                physicalLine++;
                atBeginningOfLine = true;
                continue;
            }
            if (atBeginningOfLine && token.type == LexerTokenType.OPERATOR
                    && token.text.equals("#")) {
                ParsedLineDirective directive = parseLineDirective(i);
                if (directive != null) {
                    if (directive.fileName != null) {
                        currentFileName = directive.fileName;
                    }
                    tokenIndexes.add(i);
                    physicalLines.add(physicalLine);
                    // A directive applies to the following source line. The
                    // tokens on the directive line itself retain the legacy
                    // mapping to one less than the requested logical line.
                    logicalLines.add(directive.lineNumber - 1);
                    fileNames.add(currentFileName);
                }
            }
            if (token.type != LexerTokenType.WHITESPACE) {
                atBeginningOfLine = false;
            }
        }
        return new SourceDirectiveIndex(
                tokenIndexes.stream().mapToInt(Integer::intValue).toArray(),
                physicalLines.stream().mapToInt(Integer::intValue).toArray(),
                logicalLines.stream().mapToLong(Long::longValue).toArray(),
                fileNames.toArray(String[]::new));
    }

    private ParsedLineDirective parseLineDirective(int hashIndex) {
        int index = hashIndex + 1;
        while (index < tokens.size()
                && tokens.get(index).type == LexerTokenType.WHITESPACE) {
            index++;
        }
        if (index >= tokens.size()
                || tokens.get(index).type != LexerTokenType.IDENTIFIER
                || !tokens.get(index).text.equals("line")) {
            return null;
        }
        index++;
        while (index < tokens.size()
                && tokens.get(index).type == LexerTokenType.WHITESPACE) {
            index++;
        }
        if (index >= tokens.size()
                || tokens.get(index).type != LexerTokenType.NUMBER) {
            return null;
        }
        final long lineNumber;
        try {
            lineNumber = Long.parseLong(tokens.get(index).text);
        } catch (NumberFormatException invalidLine) {
            return null;
        }
        if (lineNumber < 0) return null;

        index++;
        boolean separatedFromLineNumber = index < tokens.size()
                && tokens.get(index).type == LexerTokenType.WHITESPACE;
        while (index < tokens.size()
                && tokens.get(index).type == LexerTokenType.WHITESPACE) {
            index++;
        }
        String directiveFile = null;
        if (index < tokens.size()
                && tokens.get(index).type == LexerTokenType.OPERATOR
                && tokens.get(index).text.equals("\"")) {
            index++;
            StringBuilder filename = new StringBuilder();
            while (index < tokens.size()
                    && tokens.get(index).type != LexerTokenType.NEWLINE
                    && !(tokens.get(index).type == LexerTokenType.OPERATOR
                    && tokens.get(index).text.equals("\""))) {
                filename.append(tokens.get(index).text);
                index++;
            }
            if (index < tokens.size()
                    && tokens.get(index).type == LexerTokenType.OPERATOR
                    && tokens.get(index).text.equals("\"")
                    && !filename.isEmpty()) {
                directiveFile = filename.toString();
            } else if (!filename.isEmpty()) {
                // Perl accepts a missing closing quote as part of the logical
                // filename rather than scanning into a following source line.
                directiveFile = "\"" + filename;
            }
        } else if (separatedFromLineNumber && index < tokens.size()
                && isUnquotedLineFilenameToken(tokens.get(index))) {
            StringBuilder filename = new StringBuilder();
            while (index < tokens.size()
                    && isUnquotedLineFilenameToken(tokens.get(index))) {
                filename.append(tokens.get(index).text);
                index++;
            }
            if (!filename.isEmpty()) directiveFile = filename.toString();
            // A bare filename consumes the directive's entire remainder.  A
            // second word makes the directive malformed rather than silently
            // changing the logical file to its first word.
            while (index < tokens.size()
                    && tokens.get(index).type == LexerTokenType.WHITESPACE) {
                index++;
            }
            if (index < tokens.size()
                    && tokens.get(index).type != LexerTokenType.NEWLINE
                    && tokens.get(index).type != LexerTokenType.EOF) {
                return null;
            }
        } else if (!separatedFromLineNumber && index < tokens.size()
                && tokens.get(index).type != LexerTokenType.NEWLINE
                && tokens.get(index).type != LexerTokenType.EOF) {
            return null;
        }
        return new ParsedLineDirective(lineNumber, directiveFile);
    }

    private record ParsedLineDirective(long lineNumber, String fileName) {
    }

    private record SourceDirectiveIndex(
            int[] tokenIndexes,
            int[] physicalLines,
            long[] logicalLines,
            String[] fileNames) {
        private int floor(int tokenIndex) {
            int low = 0;
            int high = tokenIndexes.length - 1;
            while (low <= high) {
                int middle = (low + high) >>> 1;
                if (tokenIndexes[middle] <= tokenIndex) {
                    low = middle + 1;
                } else {
                    high = middle - 1;
                }
            }
            return high;
        }
    }

    public int getSourceOffset(int index) {
        if (index < 0 || tokens == null) {
            return -1;
        }
        int offset = 0;
        int limit = Math.min(index, tokens.size());
        for (int i = 0; i < limit; i++) {
            LexerToken tok = tokens.get(i);
            if (tok.type == LexerTokenType.EOF) {
                break;
            }
            offset += tok.text.length();
        }
        return offset;
    }

    /** Resolve ascending token indices in one pass over the original token stream. */
    public int[] getSortedSourceOffsets(int[] indices) {
        int[] offsets = new int[indices.length];
        int offset = 0;
        int current = 0;
        for (int i = 0; i < indices.length; i++) {
            int target = indices[i];
            if (target < 0 || tokens == null) {
                offsets[i] = -1;
                continue;
            }
            while (current < target && current < tokens.size()) {
                LexerToken token = tokens.get(current++);
                if (token.type == LexerTokenType.EOF) {
                    current = tokens.size();
                } else {
                    offset += token.text.length();
                }
            }
            offsets[i] = offset;
        }
        return offsets;
    }

    private static boolean isUnquotedLineFilenameToken(LexerToken token) {
        return token.type != LexerTokenType.WHITESPACE
                && token.type != LexerTokenType.NEWLINE
                && token.type != LexerTokenType.EOF;
    }

    public record SourceLocation(String fileName, int lineNumber) {
    }

    /** Enable source reuse once the parser no longer edits the tokens in place. */
    public synchronized void markDeparseTokensStable() {
        deparseTokensStable = true;
    }

    /** Source visible to deparse, limited to a small compilation unit. */
    public synchronized String getDeparseSourceText() {
        if (rawSourceText != null) {
            return rawSourceText.length() <= DEPARSE_SOURCE_TEXT_LIMIT ? rawSourceText : null;
        }
        if (!deparseTokensStable) {
            return reconstructDeparseSourceText();
        }
        if (!deparseSourceComputed) {
            deparseSourceText = reconstructDeparseSourceText();
            deparseSourceComputed = true;
        }
        return deparseSourceText;
    }

    private String reconstructDeparseSourceText() {
        if (tokens == null || tokens.isEmpty()) return null;

        StringBuilder source = new StringBuilder();
        boolean pendingLineBreak = false;
        for (LexerToken token : tokens) {
            if (token.type == LexerTokenType.EOF) break;
            if (token.type == LexerTokenType.NEWLINE) {
                if (pendingLineBreak) {
                    if (source.length() == DEPARSE_SOURCE_TEXT_LIMIT) return null;
                    source.append('\n');
                }
                pendingLineBreak = true;
            } else if (!token.text.isEmpty()) {
                int available = DEPARSE_SOURCE_TEXT_LIMIT - source.length()
                        - (pendingLineBreak ? 1 : 0);
                if (token.text.length() > available) return null;
                if (pendingLineBreak) source.append('\n');
                pendingLineBreak = false;
                source.append(token.text);
            }
        }
        // The extracted-line representation omits the final line terminator.
        return source.isEmpty() && !pendingLineBreak ? null : source.toString();
    }

    /**
     * Extract source lines from tokens.
     * Reconstructs source code by concatenating token texts, splitting on NEWLINE tokens.
     *
     * @return Array of source lines (1-based indexing, index 0 is empty)
     */
    public String[] extractSourceLines() {
        if (tokens == null || tokens.isEmpty()) {
            return new String[0];
        }

        java.util.List<String> lines = new java.util.ArrayList<>();
        lines.add("");  // Index 0 unused (1-based line numbers)

        StringBuilder currentLine = new StringBuilder();
        for (LexerToken tok : tokens) {
            if (tok.type == LexerTokenType.EOF) {
                break;
            }
            if (tok.type == LexerTokenType.NEWLINE) {
                lines.add(currentLine.toString());
                currentLine.setLength(0);
            } else {
                currentLine.append(tok.text);
            }
        }
        // Add last line if not empty
        if (currentLine.length() > 0) {
            lines.add(currentLine.toString());
        }

        return lines.toArray(new String[0]);
    }
}
