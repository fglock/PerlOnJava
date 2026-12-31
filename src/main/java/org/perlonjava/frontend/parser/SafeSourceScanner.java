package org.perlonjava.frontend.parser;

import org.perlonjava.frontend.lexer.Lexer;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Proves inert spans within unambiguous source scanned by the Safe compatibility mask. */
public final class SafeSourceScanner {
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z_0-9]*");
    private static final Pattern INTERPOLATION = Pattern.compile("[$@][A-Za-z_][A-Za-z_0-9]*");
    private static final String SIMPLE_ESCAPES = "\\'\"{[(<}])>/!|$@nrtfae";
    private static final Set<String> SIMPLE_KEYWORDS = Set.of(
            "my", "sub", "if", "elsif", "else", "unless", "return", "undef");
    private static final Set<String> TERM_PREFIXES = Set.of(
            "=", "=>", ",", ";", "(", "[", "{", "+", "-",
            ".", "..", "==", "!=", "&&", "||", "!");
    private static final String QUOTE_DELIMITERS = "'\"{[(</!|";

    private SafeSourceScanner() {}

    /**
     * Returns source with proven inert spans blanked for inspection only.
     * If any token is outside the verified syntax, preserve the original scan.
     */
    public static String maskText(String source) {
        if (!source.chars().allMatch(c -> c == '\n' || c == '\t' || c >= 32 && c < 127)) {
            return source;
        }

        List<LexerToken> original = new Lexer(source).tokenize();
        List<LexerToken> tokens = new ArrayList<>(original);
        int[] starts = new int[tokens.size()];
        for (int i = 1; i < starts.length; i++) {
            LexerToken previous = tokens.get(i - 1);
            starts[i] = starts[i - 1] + (previous.type == LexerTokenType.EOF ? 0 : previous.text.length());
        }
        if (starts[starts.length - 1] != source.length()) return source;

        char[] masked = source.toCharArray();
        boolean expectsTerm = true;
        for (int i = 0; i < tokens.size(); ) {
            LexerToken token = tokens.get(i);
            String text = token.text;
            if (token.type == LexerTokenType.EOF) return new String(masked);
            if (token.type == LexerTokenType.WHITESPACE || token.type == LexerTokenType.NEWLINE) {
                i++;
                continue;
            }

            if (text.equals("#")) {
                int next = i + 1;
                while (next < tokens.size()
                        && tokens.get(next).type != LexerTokenType.NEWLINE
                        && tokens.get(next).type != LexerTokenType.EOF) next++;
                Arrays.fill(masked, starts[i], starts[next], ' ');
                i = next;
                continue;
            }

            boolean quoteOperator = text.equals("q") || text.equals("qq");
            if (quoteOperator || text.equals("'") || text.equals("\"")) {
                if (!expectsTerm) return source;
                int delimiter = i;
                if (quoteOperator) {
                    delimiter++;
                    while (tokens.get(delimiter).type == LexerTokenType.WHITESPACE) delimiter++;
                }
                int next = quotedEnd(source, original, tokens, starts, delimiter,
                        text.equals("qq") || text.equals("\""));
                if (next < 0) return source;
                Arrays.fill(masked, starts[delimiter], starts[next], ' ');
                i = next;
                expectsTerm = false;
                continue;
            }

            if (text.equals("$") || text.equals("@") || text.equals("%")) {
                LexerToken name = tokens.get(i + 1);
                if (name.type != LexerTokenType.IDENTIFIER || !NAME.matcher(name.text).matches()) {
                    return source;
                }
                i += 2;
                expectsTerm = false;
                continue;
            }

            if (token.type == LexerTokenType.NUMBER || text.equals("undef")
                    || text.equals(")") || text.equals("]") || text.equals("}")) {
                expectsTerm = false;
            } else if (SIMPLE_KEYWORDS.contains(text) || TERM_PREFIXES.contains(text)) {
                expectsTerm = true;
            } else {
                // In particular, do not interpret quotes or comments once
                // regex, indirect calls or compile-time syntax is in play.
                return source;
            }
            i++;
        }

        return source;
    }

    private static int quotedEnd(String source, List<LexerToken> original, List<LexerToken> tokens,
            int[] starts, int delimiter, boolean interpolating) {
        String opener = tokens.get(delimiter).text;
        if (opener.length() != 1 || QUOTE_DELIMITERS.indexOf(opener.charAt(0)) < 0) return -1;

        StringParser.ParsedString literal;
        try {
            literal = StringParser.scanRawLiteral(tokens, delimiter);
        } catch (PerlCompilerException exception) {
            return -1;
        }

        // Raw quote parsing may split a combined token after its closing
        // delimiter. Do not mask a span ending partway through such a token.
        int next = literal.next;
        if (tokens.get(next) != original.get(next)) return -1;
        if (interpolating && !simpleInterpolation(source, starts[delimiter] + 1, starts[next] - 1)) {
            return -1;
        }
        return next;
    }

    private static boolean simpleInterpolation(String source, int start, int end) {
        var variable = INTERPOLATION.matcher(source);
        for (int i = start; i < end; i++) {
            char ch = source.charAt(i);
            if (ch == '\\') {
                if (++i == end || SIMPLE_ESCAPES.indexOf(source.charAt(i)) < 0) return false;
            } else if (ch == '$' || ch == '@') {
                variable.region(i, end);
                if (!variable.lookingAt()) return false;
                int next = variable.end();
                if (next < end && ("[{:'".indexOf(source.charAt(next)) >= 0
                        || source.startsWith("->", next))) return false;
                i = next - 1;
            }
        }
        return true;
    }
}
