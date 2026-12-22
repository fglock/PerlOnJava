/*
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package org.joni;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;

import org.jcodings.specific.UTF8Encoding;
import org.junit.Test;

public class TestPerlUnicodeFullFoldCharacterClass {
    private static Regex compile(String pattern) {
        return compile(pattern, Option.IGNORECASE);
    }

    private static Regex compile(String pattern, int options) {
        byte[] bytes = pattern.getBytes(StandardCharsets.UTF_8);
        return new Regex(bytes, 0, bytes.length, options,
                UTF8Encoding.INSTANCE, Syntax.PerlNG);
    }

    private static boolean matches(Regex regex, String input) {
        byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
        Matcher matcher = regex.matcher(bytes);
        return matcher.match(0, bytes.length, Option.NONE) == bytes.length;
    }

    @Test
    public void expandsUnicodeFullFoldSourcesInsideCharacterClasses() {
        Regex regex = compile("\\A:[\\x{1DF95}_]:\\z");
        assertTrue("U+1DF95 class member matches its full fold", matches(regex, ":ss:"));
        assertTrue("class full fold accepts long-s components", matches(regex, ":\u017f\u017f:"));
        assertTrue("ordinary class member remains available", matches(regex, ":_:"));
        assertFalse("partial fold must not match", matches(regex, ":sx:"));
    }

    @Test
    public void matchesReverseFullFoldsAcrossLiteralsAndBackreferences() {
        int[] sharpSFullFold = {'s', 's'};
        assertEquals(2, PerlCaseFold.fullFoldLength(0x1DF95));
        assertTrue(PerlCaseFold.reverseFullFoldSourceCount(
                sharpSFullFold, 0, sharpSFullFold.length) > 0);
        assertTrue("literal ss matches U+1DF95",
                matches(compile("\\A:ss:\\z"), ":\uD837\uDF95:"));
        assertTrue("ASCII-strict literal matches a non-ASCII full-fold peer",
                matches(compile("\\A\\x{1DF95}\\z",
                                Option.IGNORECASE | Option.PERL_ASCII_STRICT),
                        "\u00df"));
        assertTrue("ASCII-strict backreference compares non-ASCII full-fold peers",
                matches(compile("\\A(\\x{1DF95})\\1\\z",
                                Option.IGNORECASE | Option.PERL_ASCII_STRICT),
                        "\u00df\uD837\uDF95"));
        assertTrue("Unicode backreference compares folded long-s sequences",
                matches(compile("\\A(\\x{017F}\\x{017F})\\1\\z"),
                        "\uD837\uDF95\u017f\u017f"));
    }
}
