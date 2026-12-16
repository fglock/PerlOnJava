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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

import org.jcodings.CaseFoldCodeItem;
import org.jcodings.ApplyAllCaseFoldFunction;
import org.jcodings.Encoding;
import org.jcodings.IntHolder;

/**
 * Bounded access to Perl's pinned Unicode case-fold data.
 *
 * <p>The data deliberately does not decide the Perl {@code /d}, {@code /u},
 * {@code /a}, {@code /aa}, locale, or byte/character-subject policy. Callers
 * must carry those inputs in an immutable {@link Context} before they apply a
 * relation from these tables.</p>
 */
final class PerlCaseFold {
    enum CharacterSetMode {
        DEFAULT,
        UNICODE,
        ASCII,
        ASCII_STRICT,
        LOCALE
    }

    static final class Context {
        private final CharacterSetMode characterSetMode;
        private final boolean bytePattern;
        private final boolean byteSubject;

        Context(CharacterSetMode characterSetMode, boolean bytePattern,
                boolean byteSubject) {
            this.characterSetMode = Objects.requireNonNull(characterSetMode,
                    "characterSetMode");
            this.bytePattern = bytePattern;
            this.byteSubject = byteSubject;
        }

        CharacterSetMode characterSetMode() {
            return characterSetMode;
        }

        boolean bytePattern() {
            return bytePattern;
        }

        boolean byteSubject() {
            return byteSubject;
        }
    }

    /* Preserve source order while omitting mappings that cannot form a
     * multi-character reverse fold. The tables are immutable and shared. */
    private static final class MultiMappings {
        static final int[] SOURCES;
        static final byte[] LENGTHS;

        static {
            int count = 0;
            for (int i = 0; i < fullMappingCount(); i++) {
                int length = fullFoldLength(fullSourceAt(i));
                if (length >= 2 && length <= 3) count++;
            }
            SOURCES = new int[count];
            LENGTHS = new byte[count];
            int next = 0;
            for (int i = 0; i < fullMappingCount(); i++) {
                int source = fullSourceAt(i);
                int length = fullFoldLength(source);
                if (length >= 2 && length <= 3) {
                    SOURCES[next] = source;
                    LENGTHS[next++] = (byte) length;
                }
            }
        }
    }

    static int multiMappingCount() {
        return MultiMappings.SOURCES.length;
    }

    static int multiSourceAt(int index) {
        return MultiMappings.SOURCES[index];
    }

    static int multiLengthAt(int index) {
        return MultiMappings.LENGTHS[index];
    }

    static int fullFoldLength(int source) {
        return PerlUnicodeCaseFoldData.fullFoldLength(source);
    }

    static int fullFoldCodePoint(int source, int index) {
        return PerlUnicodeCaseFoldData.fullFoldCodePoint(source, index);
    }

    static int fullMappingCount() {
        return PerlUnicodeCaseFoldData.fullMappingCount();
    }

    static int fullSourceAt(int mappingIndex) {
        return PerlUnicodeCaseFoldData.fullSourceAt(mappingIndex);
    }

    static int simpleFoldClassLength(int codePoint) {
        return PerlUnicodeCaseFoldData.simpleFoldClassLength(codePoint);
    }

    static int simpleFoldClassCodePoint(int codePoint, int index) {
        return PerlUnicodeCaseFoldData.simpleFoldClassCodePoint(codePoint, index);
    }

    static int reverseFullFoldSourceCount(int[] sequence, int offset, int length) {
        return PerlUnicodeCaseFoldData.reverseFullFoldSourceCount(sequence, offset, length);
    }

    static int reverseFullFoldSourceAt(int[] sequence, int offset, int length,
                                       int sourceIndex) {
        return PerlUnicodeCaseFoldData.reverseFullFoldSourceAt(
                sequence, offset, length, sourceIndex);
    }

    static int reverseFullFoldSequenceCount() {
        return PerlUnicodeCaseFoldData.reverseFullFoldSequenceCount();
    }

    static int reverseFullFoldSequenceLengthAt(int sequenceIndex) {
        return PerlUnicodeCaseFoldData.reverseFullFoldSequenceLengthAt(sequenceIndex);
    }

    static int reverseFullFoldSequenceCodePointAt(int sequenceIndex, int index) {
        return PerlUnicodeCaseFoldData.reverseFullFoldSequenceCodePointAt(
                sequenceIndex, index);
    }

    static int reverseFullFoldSequenceSourceCount(int sequenceIndex) {
        return PerlUnicodeCaseFoldData.reverseSourceCountAt(sequenceIndex);
    }

    static int reverseFullFoldSequenceSourceAt(int sequenceIndex, int sourceIndex) {
        return PerlUnicodeCaseFoldData.reverseSourceAt(sequenceIndex, sourceIndex);
    }

    static boolean isMultiFoldComponent(int codePoint) {
        return PerlUnicodeCaseFoldData.isMultiFoldComponent(codePoint);
    }

    static boolean isTurkicSourceExcluded(int source) {
        return PerlUnicodeCaseFoldData.isTurkicSourceExcluded(source);
    }

    static boolean crossesAscii(int source, int[] target, int offset, int length) {
        if (source >= 0 && source < 0x80) return hasNonAscii(target, offset, length);
        return hasAscii(target, offset, length);
    }

    private static boolean hasAscii(int[] codePoints, int offset, int length) {
        checkSlice(codePoints, offset, length);
        for (int index = offset; index < offset + length; index++) {
            if (codePoints[index] >= 0 && codePoints[index] < 0x80) return true;
        }
        return false;
    }

    private static boolean hasNonAscii(int[] codePoints, int offset, int length) {
        checkSlice(codePoints, offset, length);
        for (int index = offset; index < offset + length; index++) {
            if (codePoints[index] < 0 || codePoints[index] >= 0x80) return true;
        }
        return false;
    }

    private static void checkSlice(int[] codePoints, int offset, int length) {
        Objects.requireNonNull(codePoints, "codePoints");
        if (offset < 0 || length < 0 || offset > codePoints.length - length) {
            throw new IndexOutOfBoundsException("Invalid code-point slice");
        }
    }

    /**
     * Case-fold alternatives for the character sequence at {@code p}: the
     * encoding's own items supplemented with the relations in the pinned
     * Perl tables that the encoding's Unicode version does not know. Items the
     * encoding already reports are never duplicated or removed. The result is
     * a new array; the tables and the encoding's arrays are not mutated.
     */
    static CaseFoldCodeItem[] caseFoldCodes(Encoding enc, int flag, byte[] bytes,
                                            int p, int end) {
        CaseFoldCodeItem[] items = enc.caseFoldCodesByString(flag, bytes, p, end);
        if (!enc.isUnicode() || p >= end) return items;

        ArrayList<CaseFoldCodeItem> extra = null;
        int length = Math.min(enc.length(bytes, p, end), end - p);
        int codePoint = enc.mbcToCode(bytes, p, end);
        boolean multi = (flag & org.jcodings.Config.INTERNAL_ENC_CASE_FOLD_MULTI_CHAR) != 0;

        int classLength = simpleFoldClassLength(codePoint);
        for (int index = 0; index < classLength; index++) {
            int member = simpleFoldClassCodePoint(codePoint, index);
            if (member == codePoint) continue;
            extra = addMissing(extra, items, length, new int[] {member});
        }

        if (multi) {
            int fullLength = fullFoldLength(codePoint);
            if (fullLength > 1) {
                int[] fold = new int[fullLength];
                for (int index = 0; index < fullLength; index++) {
                    fold[index] = fullFoldCodePoint(codePoint, index);
                }
                extra = addCombinations(extra, items, length, fold, new int[fullLength],
                        0, true);
            }

            int[] sequence = new int[3];
            int count = 0;
            for (int q = p; q < end && count < 3;) {
                sequence[count++] = enc.mbcToCode(bytes, q, end);
                q = Math.min(q + enc.length(bytes, q, end), end);
                if (count < 2) continue;
                extra = addCombinations(extra, items, q - p,
                        Arrays.copyOf(sequence, count), new int[count], 0, false);
            }
        }

        if (extra == null) return items;
        CaseFoldCodeItem[] result = Arrays.copyOf(items, items.length + extra.size());
        for (int index = 0; index < extra.size(); index++) {
            result[items.length + index] = extra.get(index);
        }
        return result;
    }

    private static final ConcurrentHashMap<Encoding, int[]> ENCODING_GAPS =
            new ConcurrentHashMap<>();

    /**
     * Code points whose fold relations in the pinned Perl tables are not all
     * known to the encoding's own tables, in ascending order. The array is
     * computed once per encoding and never modified.
     */
    static int[] encodingGaps(Encoding enc) {
        if (!enc.isUnicode()) return new int[0];
        return ENCODING_GAPS.computeIfAbsent(enc, PerlCaseFold::computeEncodingGaps);
    }

    private static int[] computeEncodingGaps(Encoding enc) {
        int flag = org.jcodings.Config.INTERNAL_ENC_CASE_FOLD_MULTI_CHAR;
        java.util.TreeSet<Integer> gaps = new java.util.TreeSet<>();
        for (int classIndex = 0; classIndex < PerlUnicodeCaseFoldData.simpleClassCount();
                classIndex++) {
            int classSize = PerlUnicodeCaseFoldData.simpleClassLengthAt(classIndex);
            for (int memberIndex = 0; memberIndex < classSize; memberIndex++) {
                int codePoint = PerlUnicodeCaseFoldData.simpleClassCodePointAt(
                        classIndex, memberIndex);
                byte[] bytes = encode(enc, codePoint);
                CaseFoldCodeItem[] items = enc.caseFoldCodesByString(flag, bytes, 0,
                        bytes.length);
                for (int index = 0; index < classSize; index++) {
                    int member = PerlUnicodeCaseFoldData.simpleClassCodePointAt(
                            classIndex, index);
                    if (member == codePoint) continue;
                    boolean found = false;
                    for (CaseFoldCodeItem item : items) {
                        if (item.byteLen == bytes.length && item.code.length == 1
                                && item.code[0] == member) found = true;
                    }
                    if (!found) gaps.add(codePoint);
                }
            }
        }
        for (int index = 0; index < fullMappingCount(); index++) {
            int source = fullSourceAt(index);
            int length = fullFoldLength(source);
            if (length < 2) continue;
            int[] fold = new int[length];
            for (int i = 0; i < length; i++) fold[i] = fullFoldCodePoint(source, i);
            byte[] bytes = encode(enc, source);
            boolean found = false;
            for (CaseFoldCodeItem item : enc.caseFoldCodesByString(flag, bytes, 0, bytes.length)) {
                if (Arrays.equals(item.code, fold)) found = true;
            }
            if (!found) gaps.add(source);
        }
        int[] result = new int[gaps.size()];
        int next = 0;
        for (int codePoint : gaps) result[next++] = codePoint;
        return result;
    }

    private static byte[] encode(Encoding enc, int codePoint) {
        byte[] buffer = new byte[org.jcodings.Config.ENC_CODE_TO_MBC_MAXLEN];
        int length = enc.codeToMbc(codePoint, buffer, 0);
        return Arrays.copyOf(buffer, length);
    }

    /**
     * Encoding case fold of the character at {@code pp}, with the fold of a
     * character the encoding does not know taken from the pinned Perl tables.
     * Returns the number of bytes written to {@code to}.
     */
    static int mbcCaseFold(Encoding enc, int flag, byte[] bytes, IntHolder pp,
                           int end, byte[] to) {
        int start = pp.value;
        int length = enc.mbcCaseFold(flag, bytes, pp, end, to);
        if (start >= end || (bytes[start] & 0x80) == 0 || !enc.isUnicode()) return length;
        int consumed = pp.value - start;
        if (length != consumed) return length;
        for (int index = 0; index < length; index++) {
            if (to[index] != bytes[start + index]) return length;
        }
        int codePoint = enc.mbcToCode(bytes, start, end);
        if (Arrays.binarySearch(encodingGaps(enc), codePoint) < 0) return length;

        int[] fold = null;
        int fullLength = fullFoldLength(codePoint);
        /* The encoding expands multi-character folds here whatever the flag says. */
        if (fullLength > 1) {
            fold = new int[fullLength];
            for (int index = 0; index < fullLength; index++) {
                fold[index] = fullFoldCodePoint(codePoint, index);
            }
        } else if (fullLength == 1) {
            fold = new int[] {fullFoldCodePoint(codePoint, 0)};
        } else {
            int noMulti = flag & ~org.jcodings.Config.INTERNAL_ENC_CASE_FOLD_MULTI_CHAR;
            int classLength = simpleFoldClassLength(codePoint);
            for (int index = 0; index < classLength && fold == null; index++) {
                int member = simpleFoldClassCodePoint(codePoint, index);
                if (member == codePoint) continue;
                byte[] memberBytes = encode(enc, member);
                byte[] folded = new byte[org.jcodings.Config.ENC_MBC_CASE_FOLD_MAXLEN];
                IntHolder holder = new IntHolder();
                holder.value = 0;
                int foldedLength = enc.mbcCaseFold(noMulti, memberBytes, holder,
                        memberBytes.length, folded);
                if (foldedLength > 0 && enc.strLength(folded, 0, foldedLength) == 1) {
                    int target = enc.mbcToCode(folded, 0, foldedLength);
                    if (target != member && target != codePoint) fold = new int[] {target};
                }
            }
        }
        if (fold == null) return length;
        int written = 0;
        for (int target : fold) written += enc.codeToMbc(target, to, written);
        return written;
    }

    /**
     * Applies every case-fold relation of the encoding, then the
     * multi-character relations of the pinned Perl tables that the encoding
     * does not know, each with the case variants of its fold components.
     */
    static void applyAllCaseFold(Encoding enc, int flag, ApplyAllCaseFoldFunction function,
                                 Object arg) {
        enc.applyAllCaseFold(flag, function, arg);
        if ((flag & org.jcodings.Config.INTERNAL_ENC_CASE_FOLD_MULTI_CHAR) == 0) return;
        for (int source : encodingGaps(enc)) {
            int length = fullFoldLength(source);
            if (length < 2) continue;
            int[] fold = new int[length];
            for (int index = 0; index < length; index++) {
                fold[index] = fullFoldCodePoint(source, index);
            }
            applyFoldCombinations(source, fold, new int[length], 0, function, arg);
        }
    }

    private static void applyFoldCombinations(int source, int[] base, int[] current,
            int position, ApplyAllCaseFoldFunction function, Object arg) {
        if (position == base.length) {
            function.apply(source, current.clone(), current.length, arg);
            return;
        }
        int classLength = simpleFoldClassLength(base[position]);
        if (classLength == 0) {
            current[position] = base[position];
            applyFoldCombinations(source, base, current, position + 1, function, arg);
            return;
        }
        for (int index = 0; index < classLength; index++) {
            current[position] = simpleFoldClassCodePoint(base[position], index);
            applyFoldCombinations(source, base, current, position + 1, function, arg);
        }
    }

    /* Expands each position to the members of its simple-fold class, as the
     * encoding's own tables do. With forward set, every combination becomes an
     * item; otherwise each combination that is a pinned multi-character fold
     * contributes its source characters. */
    private static ArrayList<CaseFoldCodeItem> addCombinations(
            ArrayList<CaseFoldCodeItem> extra, CaseFoldCodeItem[] items,
            int byteLength, int[] base, int[] current, int position, boolean forward) {
        if (position == base.length) {
            if (forward) return addMissing(extra, items, byteLength, current.clone());
            int sources = reverseFullFoldSourceCount(current, 0, current.length);
            for (int index = 0; index < sources; index++) {
                extra = addMissing(extra, items, byteLength,
                        new int[] {reverseFullFoldSourceAt(current, 0, current.length, index)});
            }
            return extra;
        }
        int classLength = simpleFoldClassLength(base[position]);
        if (classLength == 0) {
            current[position] = base[position];
            return addCombinations(extra, items, byteLength, base, current,
                    position + 1, forward);
        }
        for (int index = 0; index < classLength; index++) {
            current[position] = simpleFoldClassCodePoint(base[position], index);
            extra = addCombinations(extra, items, byteLength, base, current,
                    position + 1, forward);
        }
        return extra;
    }

    private static ArrayList<CaseFoldCodeItem> addMissing(ArrayList<CaseFoldCodeItem> extra,
            CaseFoldCodeItem[] items, int byteLength, int[] code) {
        for (CaseFoldCodeItem item : items) {
            if (item.byteLen == byteLength && Arrays.equals(item.code, code)) return extra;
        }
        if (extra != null) {
            for (CaseFoldCodeItem item : extra) {
                if (item.byteLen == byteLength && Arrays.equals(item.code, code)) return extra;
            }
        }
        if (extra == null) extra = new ArrayList<>();
        extra.add(code.length == 1 ? CaseFoldCodeItem.create(byteLength, code[0])
                : code.length == 2 ? CaseFoldCodeItem.create(byteLength, code[0], code[1])
                : CaseFoldCodeItem.create(byteLength, code[0], code[1], code[2]));
        return extra;
    }

    private PerlCaseFold() {
    }
}
