package org.perlonjava;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.perlonjava.frontend.lexer.Lexer;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.runtime.runtimetypes.ErrorMessageUtil;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Quote literals registered while parsing must not force an O(n_tokens)
 * rebuild of the #line directive index unless they can change it; otherwise
 * parsing large generated sources with #line directives is quadratic.
 */
@Tag("unit")
public class ErrorMessageUtilLiteralRangeIndexTest {
    @Test
    void literalWithoutHashKeepsCachedDirectiveIndex() throws Exception {
        String source = "#line 50 \"gen.pl\"\nmy $x = \"a\nb\";\nwarn 'w';\n";
        List<LexerToken> tokens = new Lexer(source).tokenize();
        ErrorMessageUtil util = new ErrorMessageUtil("physical.pl", tokens, source);
        int warn = tokenIndex(tokens, "warn");
        assertEquals(new ErrorMessageUtil.SourceLocation("gen.pl", 52),
                util.getSourceLocationAccurate(warn));
        Object index = sourceIndex(util);

        int open = tokenIndex(tokens, "\"", 1);
        util.addLiteralQuoteRange(open + 1, tokenIndex(tokens, "\"", 2));
        assertSame(index, sourceIndex(util));
        assertEquals(new ErrorMessageUtil.SourceLocation("gen.pl", 52),
                util.getSourceLocationAccurate(warn));
    }

    @Test
    void literalHidingDirectiveInvalidatesCachedIndex() throws Exception {
        String source = "my $x = \"\n#line 90 \"x.pl\"\n\";\nwarn 'w';\n";
        List<LexerToken> tokens = new Lexer(source).tokenize();
        ErrorMessageUtil util = new ErrorMessageUtil("physical.pl", tokens, source);
        int warn = tokenIndex(tokens, "warn");
        assertEquals(new ErrorMessageUtil.SourceLocation("x.pl", 91),
                util.getSourceLocationAccurate(warn));
        Object index = sourceIndex(util);

        int open = tokenIndex(tokens, "\"", 0);
        util.addLiteralQuoteRange(open + 1, tokenIndex(tokens, "\"", 3));
        assertNotSame(index, sourceIndex(util));
        assertEquals(new ErrorMessageUtil.SourceLocation("physical.pl", 4),
                util.getSourceLocationAccurate(warn));
    }

    @Test
    void incrementalRangesMatchFullRebuild() {
        String[] lines = {
                "#line 40 \"a.pl\"", "# line 7", "#line 3 b.pl", "x \"#\";",
                "y 'q';", "", "  # comment", "z \"s t\";", "#line 12 \"c d.pl\""
        };
        Random random = new Random(2627);
        for (int round = 0; round < 300; round++) {
            StringBuilder source = new StringBuilder();
            int lineCount = 1 + random.nextInt(14);
            for (int i = 0; i < lineCount; i++) {
                source.append(lines[random.nextInt(lines.length)]).append('\n');
            }
            String text = source.toString();
            List<LexerToken> tokens = new Lexer(text).tokenize();
            List<int[]> ranges = new ArrayList<>();
            int cursor = 0;
            while (cursor < tokens.size() && random.nextInt(4) != 0) {
                int start = cursor + random.nextInt(4);
                int end = start + random.nextInt(6);
                if (end > tokens.size()) break;
                ranges.add(new int[]{start, end});
                cursor = end;
            }

            ErrorMessageUtil incremental = new ErrorMessageUtil("p.pl", tokens, text);
            for (int[] range : ranges) {
                incremental.getSourceLocationAccurate(random.nextInt(tokens.size()));
                incremental.addLiteralQuoteRange(range[0], range[1]);
            }
            ErrorMessageUtil fresh = new ErrorMessageUtil("p.pl", tokens, text);
            for (int[] range : ranges) {
                fresh.addLiteralQuoteRange(range[0], range[1]);
            }
            for (int i = 0; i < tokens.size(); i++) {
                assertEquals(fresh.getSourceLocationAccurate(i),
                        incremental.getSourceLocationAccurate(i),
                        "round " + round + " token " + i + " in:\n" + text);
            }
        }
    }

    private static int tokenIndex(List<LexerToken> tokens, String text) {
        return tokenIndex(tokens, text, 0);
    }

    private static int tokenIndex(List<LexerToken> tokens, String text, int occurrence) {
        for (int index = 0; index < tokens.size(); index++) {
            if (tokens.get(index).text.equals(text) && occurrence-- == 0) {
                return index;
            }
        }
        throw new AssertionError("Missing token: " + text);
    }

    private static Object sourceIndex(ErrorMessageUtil util) throws Exception {
        Field field = ErrorMessageUtil.class.getDeclaredField("sourceDirectiveIndex");
        field.setAccessible(true);
        return field.get(util);
    }
}
