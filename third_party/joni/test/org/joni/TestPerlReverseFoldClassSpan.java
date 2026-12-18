/*
 * Permission is hereby granted, free of charge, to any person obtaining a copy of
 * this software and associated documentation files (the "Software"), to deal in
 * the Software without restriction, including without limitation the rights to
 * use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies
 * of the Software, and to permit persons to whom the Software is furnished to do
 * so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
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

import static org.junit.Assert.assertEquals;

import java.nio.charset.StandardCharsets;

import org.jcodings.specific.UTF8Encoding;
import org.junit.Test;

/**
 * A single character whose full fold is "ss" stands in for two "s" atoms, not
 * for a whole run. A pass that finds adjacent atoms covering such a fold must
 * keep the atoms that lie outside the folded window.
 */
public class TestPerlReverseFoldClassSpan {
    private static final String SHARP_S = "ß";

    private static int search(String pattern, String input) {
        byte[] source = pattern.getBytes(StandardCharsets.UTF_8);
        Regex regex = new Regex(source, 0, source.length, Option.IGNORECASE,
                UTF8Encoding.INSTANCE, Syntax.Perl);
        byte[] target = input.getBytes(StandardCharsets.UTF_8);
        return regex.matcher(target).search(0, target.length, Option.NONE);
    }

    private static void assertMatches(String pattern, String input) {
        assertEquals(pattern + " vs " + input, 0, search(pattern, input));
    }

    private static void assertRejects(String pattern, String input) {
        assertEquals(pattern + " vs " + input, -1, search(pattern, input));
    }

    @Test
    public void oneCharacterDoesNotStandForThreeSeparateAtoms() {
        for (String pattern : new String[] {
                "^sss$", "^(?:s)(?:s)(?:s)$", "^[s][s][s]$", "^s(?:ss)$"}) {
            assertRejects(pattern, SHARP_S);
        }
    }

    @Test
    public void foldedPairMatchesAtEitherEndOfThreeAtoms() {
        for (String pattern : new String[] {
                "^sss$", "^(?:s)(?:s)(?:s)$", "^[s][s][s]$"}) {
            assertMatches(pattern, "s" + SHARP_S);
            assertMatches(pattern, SHARP_S + "s");
        }
        assertMatches("^s(?:ss)$", "s" + SHARP_S);
    }

    @Test
    public void foldedPairsMatchEverywhereInFourLiteralAtoms() {
        assertRejects("^ssss$", SHARP_S);
        assertRejects("^ssss$", "s" + SHARP_S);
        assertRejects("^ssss$", SHARP_S + "s");
        assertMatches("^ssss$", SHARP_S + SHARP_S);
        assertMatches("^ssss$", SHARP_S + "ss");
        assertMatches("^ssss$", "s" + SHARP_S + "s");
        assertMatches("^ssss$", "ss" + SHARP_S);
    }

    @Test
    public void oneCharacterDoesNotStandForFourSeparateAtoms() {
        assertRejects("^(?:s)(?:s)(?:s)(?:s)$", SHARP_S);
        assertRejects("^(?:s)(?:s)(?:s)(?:s)$", "s" + SHARP_S);
        assertRejects("^(?:s)(?:s)(?:s)(?:s)$", SHARP_S + "s");
    }

    @Test
    public void plainLiteralsStillMatch() {
        assertMatches("^sss$", "sss");
        assertMatches("^(?:s)(?:s)(?:s)$", "SsS");
        assertRejects("^sss$", "ss");
    }
}
