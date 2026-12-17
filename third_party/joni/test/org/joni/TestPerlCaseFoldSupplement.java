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
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.jcodings.CaseFoldCodeItem;
import org.jcodings.Config;
import org.jcodings.Encoding;
import org.jcodings.specific.UTF8Encoding;
import org.junit.Test;

/**
 * The encoding library's Unicode version can lag the pinned Perl fold tables.
 * These tests fail when the two diverge and the supplement does not cover the
 * difference, so a Unicode data bump is checked against every relation.
 */
public class TestPerlCaseFoldSupplement {
    private static final Encoding ENC = UTF8Encoding.INSTANCE;
    private static final int FLAG = Config.INTERNAL_ENC_CASE_FOLD_MULTI_CHAR;

    private static byte[] utf8(int... codePoints) {
        return new String(codePoints, 0, codePoints.length).getBytes(StandardCharsets.UTF_8);
    }

    private static boolean has(CaseFoldCodeItem[] items, int byteLength, int... code) {
        for (CaseFoldCodeItem item : items) {
            if (item.byteLen == byteLength && Arrays.equals(item.code, code)) return true;
        }
        return false;
    }

    private static int search(String pattern, String input) {
        byte[] source = pattern.getBytes(StandardCharsets.UTF_8);
        Regex regex = new Regex(source, 0, source.length, Option.IGNORECASE,
                UTF8Encoding.INSTANCE, Syntax.Perl);
        byte[] target = input.getBytes(StandardCharsets.UTF_8);
        return regex.matcher(target).search(0, target.length, Option.NONE);
    }

    @Test
    public void everySimpleFoldSiblingIsAnItem() {
        for (int classIndex = 0; classIndex < PerlUnicodeCaseFoldData.simpleClassCount();
                classIndex++) {
            int size = PerlUnicodeCaseFoldData.simpleClassLengthAt(classIndex);
            for (int i = 0; i < size; i++) {
                int source = PerlUnicodeCaseFoldData.simpleClassCodePointAt(classIndex, i);
                byte[] bytes = utf8(source);
                CaseFoldCodeItem[] items = PerlCaseFold.caseFoldCodes(
                        ENC, FLAG, bytes, 0, bytes.length);
                for (int j = 0; j < size; j++) {
                    int sibling = PerlUnicodeCaseFoldData.simpleClassCodePointAt(classIndex, j);
                    if (sibling == source) continue;
                    assertTrue(String.format("U+%X lacks U+%X", source, sibling),
                            has(items, bytes.length, sibling));
                }
            }
        }
    }

    @Test
    public void everyMultiCharacterFoldIsReachableBothWays() {
        for (int k = 0; k < PerlCaseFold.fullMappingCount(); k++) {
            int source = PerlCaseFold.fullSourceAt(k);
            int length = PerlCaseFold.fullFoldLength(source);
            if (length < 2) continue;
            int[] fold = new int[length];
            for (int i = 0; i < length; i++) fold[i] = PerlCaseFold.fullFoldCodePoint(source, i);

            byte[] sourceBytes = utf8(source);
            assertTrue(String.format("U+%X forward", source), has(PerlCaseFold.caseFoldCodes(
                    ENC, FLAG, sourceBytes, 0, sourceBytes.length), sourceBytes.length, fold));

            byte[] foldBytes = utf8(fold);
            assertTrue(String.format("U+%X reverse", source), has(PerlCaseFold.caseFoldCodes(
                    ENC, FLAG, foldBytes, 0, foldBytes.length), foldBytes.length, source));

            String sourceText = new String(Character.toChars(source));
            String foldText = new String(fold, 0, fold.length);
            assertEquals(String.format("U+%X pattern", source), 0, search(sourceText, foldText));
            assertEquals(String.format("U+%X subject", source), 0, search(foldText, sourceText));
        }
    }

    @Test
    public void mbcCaseFoldCoversEveryPinnedSimpleFold() {
        for (int k = 0; k < PerlCaseFold.fullMappingCount(); k++) {
            int source = PerlCaseFold.fullSourceAt(k);
            if (PerlCaseFold.fullFoldLength(source) != 1) continue;
            byte[] bytes = utf8(source);
            byte[] out = new byte[Config.ENC_MBC_CASE_FOLD_MAXLEN];
            org.jcodings.IntHolder holder = new org.jcodings.IntHolder();
            int length = PerlCaseFold.mbcCaseFold(ENC, FLAG, bytes, holder, bytes.length, out);
            assertEquals(String.format("U+%X", source),
                    PerlCaseFold.fullFoldCodePoint(source, 0),
                    ENC.mbcToCode(out, 0, length));
        }
    }

    @Test
    public void latinSmallLigatureLongSDescenderSMatchesSs() {
        String ligature = new String(Character.toChars(0x1df95));
        assertEquals(0, search(ligature, "ss"));
        assertEquals(0, search(ligature, "SS"));
        assertEquals(0, search(ligature, "ß"));
        assertEquals(0, search("ss", ligature));
        assertEquals(1, search("ss", "x" + ligature));
        assertEquals(-1, search(ligature, "s"));
        assertEquals(-1, search(ligature, "x"));
    }
}
