package org.perlonjava.runtime.operators;

import com.ibm.icu.lang.UCharacter;
import com.ibm.icu.lang.UProperty;
import com.ibm.icu.text.CaseMap;
import org.perlonjava.frontend.parser.NumberParser;
import org.perlonjava.runtime.WarningBitsRegistry;
import org.perlonjava.runtime.perlmodule.Strict;
import org.perlonjava.runtime.regex.RuntimeRegexTemplate;
import org.perlonjava.runtime.regex.RuntimeRegex;
import org.perlonjava.runtime.runtimetypes.*;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Iterator;

import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalVariable;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.getScalarInt;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarType.BYTE_STRING;

/**
 * A utility class that provides various string operations on {@link RuntimeScalar} objects.
 */
public class StringOperators {
    /**
     * Perl 5.28+ compiles concatenation chains, including two-operand
     * {@code .} and {@code .=}, to multiconcat, whose diagnostic name is this.
     */
    private static final String CONCAT_OPERATION = "concatenation (.) or string";
    private static final BigInteger MAX_PERL_CODE_POINT = BigInteger.valueOf(Long.MAX_VALUE);
    private static final BigInteger MAX_PERL_UV = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

    private static boolean bytesHintActive() {
        return (WarningBitsRegistry.getCallSiteHints() & Strict.HINT_BYTES) != 0;
    }

    /** Emits Perl's diagnostic for the compile-time lexical-array length form. */
    public static void warnLengthOnLexicalArray(String name) {
        WarnDie.warn(new RuntimeScalar("length() used on @" + name
                + " (did you mean \"scalar(@" + name + ")\"?)\n"), new RuntimeScalar());
    }

    /**
     * Returns the length of the string representation of the given {@link RuntimeScalar}.
     *
     * @param runtimeScalar the {@link RuntimeScalar} whose length is to be calculated
     * @return a {@link RuntimeScalar} containing the length of the input as an integer
     */
    public static RuntimeScalar length(RuntimeScalar runtimeScalar) {
        return lengthUnpropagated(runtimeScalar).propagateTaint(runtimeScalar);
    }

    private static RuntimeScalar lengthUnpropagated(RuntimeScalar runtimeScalar) {
        // If the scalar is undefined, return undef
        if (!runtimeScalar.getDefinedBoolean()) {
            return RuntimeScalarCache.scalarUndef;
        }
        // Convert the RuntimeScalar to a string and return its length in codepoints
        String str = runtimeScalar.toString();
        return getScalarInt(PerlUtfString.codePointCountPerl(str));
    }

    /**
     * Returns the byte length of the string representation of the given {@link RuntimeScalar}.
     * This is used when 'use bytes' pragma is in effect.
     *
     * @param runtimeScalar the {@link RuntimeScalar} whose byte length is to be calculated
     * @return a {@link RuntimeScalar} containing the byte length of the input
     */
    public static RuntimeScalar lengthBytes(RuntimeScalar runtimeScalar) {
        return lengthBytesUnpropagated(runtimeScalar).propagateTaint(runtimeScalar);
    }

    private static RuntimeScalar lengthBytesUnpropagated(RuntimeScalar runtimeScalar) {
        runtimeScalar = stringifyForStringContext(resolveTiedStringOperand(runtimeScalar));
        // If the scalar is undefined, return undef
        if (!runtimeScalar.getDefinedBoolean()) {
            return RuntimeScalarCache.scalarUndef;
        }
        // In Perl 5, `use bytes; length(...)` returns the internal byte count:
        // - BYTE_STRING (SvUTF8=0 in Perl 5): stored as Latin-1, byte count == char count
        // - STRING (SvUTF8=1 in Perl 5): stored as UTF-8, byte count may be > char count
        //
        // In PerlOnJava:
        // - BYTE_STRING: string literals with chars <= 0xFF, byte data from pack("A",...), etc.
        // - STRING: pack("U",...), utf8::upgrade, literals with chars > 0xFF
        String str = runtimeScalar.toString();
        if (runtimeScalar.type == RuntimeScalarType.BYTE_STRING) {
            // Latin-1: 1 byte per character
            return getScalarInt(str.length());
        }
        // STRING type: return UTF-8 byte count
        try {
            return getScalarInt(str.getBytes(StandardCharsets.UTF_8).length);
        } catch (Exception e) {
            return getScalarInt(str.codePointCount(0, str.length()));
        }
    }

    /**
     * Converts a string to its UTF-8 byte representation.
     * Each byte becomes a separate character in the range 0x00-0xFF.
     * This is used when 'use bytes' pragma is in effect for regex matching.
     *
     * @param runtimeScalar the {@link RuntimeScalar} to convert
     * @return a {@link RuntimeScalar} containing the byte-level string
     */
    public static RuntimeScalar toBytesString(RuntimeScalar runtimeScalar) {
        runtimeScalar = stringifyForStringContext(resolveTiedStringOperand(runtimeScalar));
        String str = runtimeScalar.toString();
        // An SvUTF8-off value already exposes one Java character per byte.
        // An SvUTF8-on value must be encoded even when every code point fits
        // in Latin-1: U+00CA, for example, is the two bytes C3 8A under
        // lexical `use bytes`.
        if (runtimeScalar.type == RuntimeScalarType.BYTE_STRING) {
            return runtimeScalar;
        }
        // Convert to UTF-8 bytes. RuntimeScalar(byte[]) preserves the byte-string
        // type, so regex captures and replacements retain Perl's SvUTF8-off view.
        byte[] bytes = str.getBytes(StandardCharsets.UTF_8);
        RuntimeScalar result = new RuntimeScalar(bytes);
        result.tainted = runtimeScalar.tainted;
        return result;
    }

    /**
     * Helper to create a string result that preserves BYTE_STRING type from the source.
     */
    private static RuntimeScalar makeStringResult(String value, RuntimeScalar source) {
        RuntimeScalar result = new RuntimeScalar(value);
        if (source.type == RuntimeScalarType.BYTE_STRING && canRepresentAsByteString(value)) {
            result.type = RuntimeScalarType.BYTE_STRING;
        }
        return result;
    }

    private static boolean canRepresentAsByteString(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) > 0xFF) {
                return false;
            }
        }
        return true;
    }

    /**
     * Perl's {@code quotemeta} / {@code \Q...\E}: ASCII non-word characters are backslashed;
     * {@code _} is never escaped. UTF-8 strings follow Perl 5.16+ (Unicode TR31-style): only
     * Pattern_Syntax, Pattern_White_Space, White_Space, Default_Ignorable_Code_Point, and controls
     * are escaped among non-ASCII code points. Non-UTF-8 ({@link RuntimeScalarType#BYTE_STRING})
     * values quote every character in the upper Latin-1 range (128–255), like Perl without the
     * utf8 flag.
     */
    public static RuntimeScalar quotemeta(RuntimeScalar runtimeScalar) {
        return quotemeta(runtimeScalar, false);
    }

    /** Perl's quotemeta under the lexically enabled unicode_strings feature. */
    public static RuntimeScalar quotemetaUnicode(RuntimeScalar runtimeScalar) {
        return quotemeta(runtimeScalar, true);
    }

    private static RuntimeScalar quotemeta(RuntimeScalar runtimeScalar, boolean unicodeStrings) {
        StringBuilder quoted = new StringBuilder();
        String str = runtimeScalar.toString();
        int len = str.length();
        for (int i = 0; i < len; ) {
            int cp = str.codePointAt(i);
            if (perlQuotemetaMustQuote(cp, runtimeScalar, unicodeStrings)) {
                quoted.append('\\');
            }
            quoted.appendCodePoint(cp);
            i += Character.charCount(cp);
        }
        return makeStringResult(quoted.toString(), runtimeScalar);
    }

    /** Perl word character in ASCII only: {@code [A-Za-z0-9_]} */
    private static boolean isPerlAsciiWord(int cp) {
        return (cp >= 'A' && cp <= 'Z')
                || (cp >= 'a' && cp <= 'z')
                || (cp >= '0' && cp <= '9')
                || cp == '_';
    }

    /**
     * Whether {@code quotemeta} must prefix this code point with backslash (Perl 5.38 rules).
     */
    private static boolean perlQuotemetaMustQuote(
            int cp, RuntimeScalar runtimeScalar, boolean unicodeStrings) {
        if (cp <= 0x7F) {
            return !isPerlAsciiWord(cp);
        }
        if (!unicodeStrings && runtimeScalar.type == BYTE_STRING && cp <= 0xFF) {
            return true;
        }
        return UCharacter.hasBinaryProperty(cp, UProperty.PATTERN_SYNTAX)
                || UCharacter.hasBinaryProperty(cp, UProperty.PATTERN_WHITE_SPACE)
                || UCharacter.hasBinaryProperty(cp, UProperty.WHITE_SPACE)
                || UCharacter.hasBinaryProperty(cp, UProperty.DEFAULT_IGNORABLE_CODE_POINT)
                || UCharacter.getType(cp) == UCharacter.CONTROL;
    }

    /**
     * Performs full Unicode case folding on the string representation of the given {@link RuntimeScalar}.
     *
     * @param runtimeScalar the {@link RuntimeScalar} to be case folded
     * @return a {@link RuntimeScalar} with the case-folded string
     */
    public static RuntimeScalar fc(RuntimeScalar runtimeScalar) {
        return fcUnpropagated(runtimeScalar).propagateTaint(runtimeScalar);
    }

    private static RuntimeScalar fcUnpropagated(RuntimeScalar runtimeScalar) {
        if (runtimeScalar.type == RuntimeScalarType.BYTE_STRING) {
            return caseFoldBytesAsciiOnly(runtimeScalar);
        }
        return fcUnicode(runtimeScalar);
    }

    /**
     * Performs full Unicode case folding, including Latin-1 byte strings.
     * This is used under the unicode_strings feature.
     */
    public static RuntimeScalar fcUnicode(RuntimeScalar runtimeScalar) {
        return fcUnicodeUnpropagated(runtimeScalar).propagateTaint(runtimeScalar);
    }

    private static RuntimeScalar fcUnicodeUnpropagated(RuntimeScalar runtimeScalar) {
        RuntimeScalar stringValue = stringifyForStringContext(runtimeScalar);
        if (stringValue.type == RuntimeScalarType.UNDEF) {
            String lexicalName = RuntimeCode.findActiveLexicalName(runtimeScalar);
            WarnDie.warnWithCategory(new RuntimeScalar("Use of uninitialized value"
                            + (lexicalName == null ? "" : " " + lexicalName)
                            + " in fc"),
                    RuntimeScalarCache.scalarEmptyString, "uninitialized");
        }
        String str = stringValue.toString();
        // Perform full Unicode case folding using ICU4J CaseMap
        // Note: We do NOT use NFKC normalization because Perl's fc() preserves
        // composed characters like ⅷ (U+2177), ⓚ (U+24DA), ǳ (U+01F3), ĳ (U+0133)
        // NFKC would decompose these to their ASCII equivalents, which is wrong.
        str = CaseMap.fold().apply(str);

        return makeStringResult(str, runtimeScalar);
    }

    /**
     * Performs full Unicode case folding under 'use bytes' pragma.
     * Under 'use bytes', operates on the UTF-8 bytes of the input, only folding ASCII bytes.
     *
     * @param runtimeScalar the {@link RuntimeScalar} to be case folded
     * @return a {@link RuntimeScalar} with the case-folded bytes
     */
    public static RuntimeScalar fcBytes(RuntimeScalar runtimeScalar) {
        return fcBytesUnpropagated(runtimeScalar).propagateTaint(runtimeScalar);
    }

    private static RuntimeScalar fcBytesUnpropagated(RuntimeScalar runtimeScalar) {
        // Under 'use bytes', we operate on the UTF-8 bytes of the input
        RuntimeScalar asBytes = toUtf8Bytes(runtimeScalar);
        // Case-fold only ASCII bytes (A-Z -> a-z), leave others unchanged
        return caseFoldBytesAsciiOnly(asBytes);
    }

    /**
     * Converts the string representation of the given {@link RuntimeScalar} to lowercase.
     * Uses ICU4J for full Unicode support.
     *
     * @param runtimeScalar the {@link RuntimeScalar} to be converted to lowercase
     * @return a {@link RuntimeScalar} with the lowercase string
     */
    public static RuntimeScalar lc(RuntimeScalar runtimeScalar) {
        return lcUnpropagated(runtimeScalar).propagateTaint(runtimeScalar);
    }

    private static RuntimeScalar lcUnpropagated(RuntimeScalar runtimeScalar) {
        runtimeScalar = stringifyForStringContext(runtimeScalar);
        // Regex captures such as $1 are live special-variable scalars.  Inspect
        // their current value rather than the placeholder object's own type so
        // byte captures remain byte strings through lc.
        if (runtimeScalar instanceof ScalarSpecialVariable) {
            runtimeScalar = new RuntimeScalar(runtimeScalar);
        }
        if (runtimeScalar.type == RuntimeScalarType.BYTE_STRING) {
            return caseFoldBytesAsciiOnly(runtimeScalar);
        }
        return lcUnicode(runtimeScalar);
    }

    /**
     * Converts to lowercase using Unicode semantics, including Latin-1 byte strings.
     * This is used under the unicode_strings feature.
     */
    public static RuntimeScalar lcUnicode(RuntimeScalar runtimeScalar) {
        return lcUnicodeUnpropagated(runtimeScalar).propagateTaint(runtimeScalar);
    }

    private static RuntimeScalar lcUnicodeUnpropagated(RuntimeScalar runtimeScalar) {
        // Convert the string to lowercase using ICU4J for proper Unicode handling
        String source = runtimeScalar.toString();
        // Perl lc() uses the simple lowercase mapping for capital sigma rather
        // than ICU's context-sensitive final-sigma substitution.  Substitute
        // it in the source so pre-existing final sigmas remain unchanged.
        if (source.indexOf('\u03a3') >= 0) {
            source = source.replace('\u03a3', '\u03c3');
        }
        String str = UCharacter.toLowerCase(source);
        return makeStringResult(str, runtimeScalar);
    }

    /**
     * Converts to lowercase under 'use bytes' pragma.
     * Operates on the UTF-8 bytes of the input, only affecting ASCII.
     */
    public static RuntimeScalar lcBytes(RuntimeScalar runtimeScalar) {
        return lcBytesUnpropagated(runtimeScalar).propagateTaint(runtimeScalar);
    }

    private static RuntimeScalar lcBytesUnpropagated(RuntimeScalar runtimeScalar) {
        RuntimeScalar asBytes = toUtf8Bytes(runtimeScalar);
        return caseFoldBytesAsciiOnly(asBytes);
    }

    /**
     * Converts the first character of the string representation of the given {@link RuntimeScalar} to lowercase.
     * Uses ICU4J for full Unicode support.
     *
     * @param runtimeScalar the {@link RuntimeScalar} whose first character is to be converted to lowercase
     * @return a {@link RuntimeScalar} with the first character in lowercase
     */
    public static RuntimeScalar lcfirst(RuntimeScalar runtimeScalar) {
        return lcfirstUnpropagated(runtimeScalar).propagateTaint(runtimeScalar);
    }

    private static RuntimeScalar lcfirstUnpropagated(RuntimeScalar runtimeScalar) {
        runtimeScalar = stringifyForStringContext(runtimeScalar);
        if (runtimeScalar instanceof ScalarSpecialVariable) {
            runtimeScalar = new RuntimeScalar(runtimeScalar);
        }
        if (runtimeScalar.type == RuntimeScalarType.BYTE_STRING) {
            return lcfirstBytes(runtimeScalar);
        }
        return lcfirstUnicode(runtimeScalar);
    }

    /**
     * Converts the first character to lowercase using Unicode semantics.
     * This is used under the unicode_strings feature.
     */
    public static RuntimeScalar lcfirstUnicode(RuntimeScalar runtimeScalar) {
        return lcfirstUnicodeUnpropagated(runtimeScalar).propagateTaint(runtimeScalar);
    }

    private static RuntimeScalar lcfirstUnicodeUnpropagated(RuntimeScalar runtimeScalar) {
        String str = runtimeScalar.toString();
        // Check if the string is empty
        if (str.isEmpty()) {
            return makeStringResult(str, runtimeScalar);
        }
        // Get the first code point and convert it to lowercase using ICU4J
        int firstCodePoint = str.codePointAt(0);
        int charCount = Character.charCount(firstCodePoint);
        String firstChar = str.substring(0, charCount);
        String rest = str.substring(charCount);
        String lowerFirst = UCharacter.toLowerCase(firstChar);
        return makeStringResult(lowerFirst + rest, runtimeScalar);
    }

    /**
     * Converts the string representation of the given {@link RuntimeScalar} to uppercase.
     * Uses ICU4J for full Unicode support.
     *
     * @param runtimeScalar the {@link RuntimeScalar} to be converted to uppercase
     * @return a {@link RuntimeScalar} with the uppercase string
     */
    public static RuntimeScalar uc(RuntimeScalar runtimeScalar) {
        return ucUnpropagated(runtimeScalar).propagateTaint(runtimeScalar);
    }

    private static RuntimeScalar ucUnpropagated(RuntimeScalar runtimeScalar) {
        runtimeScalar = stringifyForStringContext(runtimeScalar);
        if (runtimeScalar instanceof ScalarSpecialVariable) {
            runtimeScalar = new RuntimeScalar(runtimeScalar);
        }
        if (runtimeScalar.type == RuntimeScalarType.BYTE_STRING) {
            return uppercaseBytesAsciiOnly(runtimeScalar);
        }
        return ucUnicode(runtimeScalar);
    }

    /**
     * Converts to uppercase using Unicode semantics, including Latin-1 byte strings.
     * This is used under the unicode_strings feature.
     */
    public static RuntimeScalar ucUnicode(RuntimeScalar runtimeScalar) {
        return ucUnicodeUnpropagated(runtimeScalar).propagateTaint(runtimeScalar);
    }

    private static RuntimeScalar ucUnicodeUnpropagated(RuntimeScalar runtimeScalar) {
        // U+0345 (COMBINING GREEK YPOGEGRAMMENI) becomes a spacing capital
        // iota when uppercased. Move it after the rest of its combining
        // sequence first, preserving canonical mark order (as Perl does).
        String input = moveYpogegrammeniAfterCombiningMarks(runtimeScalar.toString());
        String str = UCharacter.toUpperCase(input);
        return makeStringResult(str, runtimeScalar);
    }

    private static String moveYpogegrammeniAfterCombiningMarks(String input) {
        StringBuilder reordered = new StringBuilder(input.length());
        for (int offset = 0; offset < input.length();) {
            int codePoint = input.codePointAt(offset);
            int nextOffset = offset + Character.charCount(codePoint);
            if (codePoint == 0x0345) {
                int marksEnd = nextOffset;
                while (marksEnd < input.length()) {
                    int following = input.codePointAt(marksEnd);
                    if (UCharacter.getCombiningClass(following) == 0) break;
                    marksEnd += Character.charCount(following);
                }
                if (marksEnd > nextOffset) {
                    reordered.append(input, nextOffset, marksEnd).appendCodePoint(codePoint);
                    offset = marksEnd;
                    continue;
                }
            }
            reordered.appendCodePoint(codePoint);
            offset = nextOffset;
        }
        return reordered.toString();
    }

    /**
     * Converts the first character of the string representation of the given {@link RuntimeScalar} to titlecase.
     * Uses ICU4J for full Unicode support. Note: titlecase is different from uppercase for some characters
     * like digraphs (e.g., DŽ U+01C4 titlecases to Dž U+01C5, not DŽ).
     *
     * @param runtimeScalar the {@link RuntimeScalar} whose first character is to be converted to titlecase
     * @return a {@link RuntimeScalar} with the first character in titlecase
     */
    public static RuntimeScalar ucfirst(RuntimeScalar runtimeScalar) {
        return ucfirstUnpropagated(runtimeScalar).propagateTaint(runtimeScalar);
    }

    private static RuntimeScalar ucfirstUnpropagated(RuntimeScalar runtimeScalar) {
        runtimeScalar = stringifyForStringContext(runtimeScalar);
        if (runtimeScalar instanceof ScalarSpecialVariable) {
            runtimeScalar = new RuntimeScalar(runtimeScalar);
        }
        if (runtimeScalar.type == RuntimeScalarType.BYTE_STRING) {
            return ucfirstBytes(runtimeScalar);
        }
        return ucfirstUnicode(runtimeScalar);
    }

    /**
     * Converts the first character to titlecase using Unicode semantics.
     * This is used under the unicode_strings feature.
     */
    public static RuntimeScalar ucfirstUnicode(RuntimeScalar runtimeScalar) {
        return ucfirstUnicodeUnpropagated(runtimeScalar).propagateTaint(runtimeScalar);
    }

    private static RuntimeScalar ucfirstUnicodeUnpropagated(RuntimeScalar runtimeScalar) {
        String str = runtimeScalar.toString();
        // Check if the string is empty
        if (str.isEmpty()) {
            return makeStringResult(str, runtimeScalar);
        }
        int firstCodePoint = str.codePointAt(0);
        int charCount = Character.charCount(firstCodePoint);
        String firstChar = str.substring(0, charCount);
        String rest = str.substring(charCount);
        // Try string-based API first for one-to-many mappings (e.g., U+0587 → U+0535 U+0582)
        String titleFirst = UCharacter.toTitleCase(Locale.ROOT, firstChar, null);
        if (titleFirst.equals(firstChar)) {
            // String API didn't change it (e.g., combining characters like U+0345).
            // Fall back to code-point API for simple titlecase mapping.
            int titleCodePoint = UCharacter.toTitleCase(firstCodePoint);
            if (titleCodePoint != firstCodePoint) {
                titleFirst = String.valueOf(Character.toChars(titleCodePoint));
            }
        }
        return makeStringResult(titleFirst + rest, runtimeScalar);
    }

    /**
     * Finds the index of the first occurrence of a substring in the string representation of the given {@link RuntimeScalar},
     * starting from a specified position.
     *
     * @param runtimeScalar the {@link RuntimeScalar} in which to search
     * @param substr        the substring to find
     * @param position      the position to start the search from
     * @return a {@link RuntimeScalar} containing the index of the first occurrence, or -1 if not found
     */
    public static RuntimeScalar index(RuntimeScalar runtimeScalar, RuntimeScalar substr, RuntimeScalar position) {
        return indexUnpropagated(runtimeScalar, substr, position)
                .propagateTaint(runtimeScalar, substr, position);
    }

    private static RuntimeScalar indexUnpropagated(RuntimeScalar runtimeScalar, RuntimeScalar substr, RuntimeScalar position) {
        String str = runtimeScalar.toString();
        String sub = substr.toString();
        int pos = position.type == RuntimeScalarType.UNDEF
                ? 0 : position.getInt(); // if position is not provided, start from 0

        // Bound the position to be within the valid range of the string
        if (pos < 0) {
            pos = 0;
        }

        // Special case for empty substring - it can be found at any valid position
        if (sub.isEmpty()) {
            // Empty string can be found at any position up to and including the length
            if (pos > str.length()) {
                return new RuntimeScalarTemporary(str.length());
            }
            return new RuntimeScalarTemporary(pos);
        }

        // For non-empty substring, position beyond string length returns -1
        if (pos >= str.length()) {
            return new RuntimeScalarTemporary(-1);
        }

        // Find the index of the substring starting from the specified position
        boolean hasInternalCharacters = str.indexOf(PerlUtfString.MARKER_LEAD) >= 0;
        int javaPos = hasInternalCharacters
                ? PerlUtfString.offsetByPerlCodePoints(str, 0, pos) : pos;
        int result = str.indexOf(sub, javaPos);
        if (hasInternalCharacters && result >= 0) {
            result = PerlUtfString.codePointCountPerl(str.substring(0, result));
        }

        // Return the index or -1 if not found
        return new RuntimeScalarTemporary(result);
    }

    /**
     * Finds the index of the last occurrence of a substring in the string representation of the given {@link RuntimeScalar},
     * searching backwards from a specified position.
     *
     * @param runtimeScalar the {@link RuntimeScalar} in which to search
     * @param substr        the substring to find
     * @param position      the position to start the search from
     * @return a {@link RuntimeScalar} containing the index of the last occurrence, or -1 if not found
     */
    public static RuntimeScalar rindex(RuntimeScalar runtimeScalar, RuntimeScalar substr, RuntimeScalar position) {
        return rindexUnpropagated(runtimeScalar, substr, position)
                .propagateTaint(runtimeScalar, substr, position);
    }

    private static RuntimeScalar rindexUnpropagated(RuntimeScalar runtimeScalar, RuntimeScalar substr, RuntimeScalar position) {
        String str = runtimeScalar.toString();
        String sub = substr.toString();
        int pos = position.type == RuntimeScalarType.UNDEF
                ? str.length() : position.getInt(); // Default to search from the end of the string

        // Special case for empty substring - it can be found at any valid position
        if (sub.isEmpty()) {
            // For empty string, negative position returns 0
            if (pos < 0) {
                return new RuntimeScalarTemporary(0);
            }
            // Bound position to string length
            if (pos > str.length()) {
                return new RuntimeScalarTemporary(str.length());
            }
            return new RuntimeScalarTemporary(pos);
        }

        // For non-empty substring, negative position returns -1
        if (pos < 0) {
            return new RuntimeScalarTemporary(-1);
        }

        // Bound the position to be within the valid range of the string
        if (pos >= str.length()) {
            pos = str.length() - 1;
        }

        // Find the last index of the substring before or at the specified position
        boolean hasInternalCharacters = str.indexOf(PerlUtfString.MARKER_LEAD) >= 0;
        int javaPos = hasInternalCharacters
                ? PerlUtfString.offsetByPerlCodePoints(str, 0, pos) : pos;
        int result = str.lastIndexOf(sub, javaPos);
        if (hasInternalCharacters && result >= 0) {
            result = PerlUtfString.codePointCountPerl(str.substring(0, result));
        }

        // Return the index or -1 if not found
        return new RuntimeScalarTemporary(result);
    }

    public static RuntimeScalar stringConcat(RuntimeScalar runtimeScalar, RuntimeScalar b) {
        return stringConcat(runtimeScalar, b, true);
    }

    /**
     * Implements {@code .=}. Perl treats an undefined left operand as the empty
     * string without a warning, but still warns when the right operand is
     * undefined. Keep the two warning checks separate from ordinary {@code .}
     * so eval-time warning changes preserve that distinction.
     */
    public static RuntimeScalar stringConcatAssign(RuntimeScalar runtimeScalar, RuntimeScalar b) {
        // Typeglobs stringify when merely observed, but they cannot be used as
        // mutable string scalars.  Reject this before the generic concat path
        // produces a string and the assignment overwrites the glob wrapper.
        if (runtimeScalar instanceof RuntimeGlob) {
            throw new PerlCompilerException("Can't coerce GLOB to string in string context");
        }
        int blessId = RuntimeScalarType.blessedId(runtimeScalar);
        if (blessId < 0) {
            RuntimeScalar result = OverloadContext.tryTwoArgumentAssignmentOverloadDirect(
                    runtimeScalar, b, blessId, "(.=");
            if (result != null) {
                // Assignment overloads return the value Perl assigns back to
                // the lvalue. Preserve that reference instead of stringifying it.
                return result;
            }
        }
        // A Perl parser commonly grows a token one character at a time. Keep
        // its append buffer in the temporary assigned by the normal .= driver,
        // so overload and tied-scalar assignment semantics remain unchanged.
        if (bytesHintActive()
                || runtimeScalar.getClass() != RuntimeScalar.class
                || (b.getClass() != RuntimeScalar.class && !(b instanceof RuntimeScalarReadOnly))
                || (runtimeScalar.type != RuntimeScalarType.STRING
                    && runtimeScalar.type != RuntimeScalarType.BYTE_STRING)
                || (RuntimeScalarType.effectiveType(b) != RuntimeScalarType.STRING
                    && RuntimeScalarType.effectiveType(b) != RuntimeScalarType.BYTE_STRING)) {
            return stringConcat(runtimeScalar, b, false, true);
        }

        String bStr = b.toString();
        int resultType = runtimeScalar.type;
        if (resultType == RuntimeScalarType.BYTE_STRING
                && (RuntimeScalarType.effectiveType(b) == RuntimeScalarType.STRING || !isLatin1(bStr))) {
            resultType = RuntimeScalarType.STRING;
        }
        return runtimeScalar.appendedStringAssignmentResult(bStr, resultType, b);
    }

    private static RuntimeScalar stringConcat(RuntimeScalar runtimeScalar, RuntimeScalar b,
                                              boolean warnUninitialized) {
        return stringConcat(runtimeScalar, b, warnUninitialized, warnUninitialized);
    }

    private static RuntimeScalar stringConcat(RuntimeScalar runtimeScalar, RuntimeScalar b,
                                              boolean warnLeftUninitialized,
                                              boolean warnRightUninitialized) {
        RuntimeScalar aResolved = resolveTiedStringOperand(runtimeScalar);
        RuntimeScalar bResolved = resolveTiedStringOperand(b);
        RuntimeScalar overloaded = tryStringConcatOverload(aResolved, bResolved);
        if (overloaded != null) return overloaded;

        // Most callers select the warning-aware concat at compile time. Eval
        // STRING can change ${^WARNING_BITS} from a BEGIN block, after the
        // enclosing call site was compiled, so retain a cheap undef-only
        // runtime guard here as well. WarnDie performs the lexical category
        // check and dispatches a localized __WARN__ handler when applicable.
        String callSiteWarningBits = WarningBitsRegistry.getCallSiteBits();
        boolean callSiteWarnsUninitialized = callSiteWarningBits == null
                || WarningFlags.areWarningsForcedOn()
                || WarningFlags.isEnabledInBits(callSiteWarningBits, "uninitialized");
        boolean leftIsUndefined = warnLeftUninitialized && !aResolved.getDefinedBoolean();
        boolean rightIsUndefined = warnRightUninitialized && !bResolved.getDefinedBoolean();
        if (callSiteWarnsUninitialized) {
            if (leftIsUndefined) WarnDie.warnUninitialized(runtimeScalar, CONCAT_OPERATION);
            if (rightIsUndefined) WarnDie.warnUninitialized(b, CONCAT_OPERATION);
        }
        aResolved = stringifyForStringContext(aResolved);
        bResolved = stringifyForStringContext(bResolved);
        String bStr = bResolved.toString();
        String aStr = aResolved.toString();

        if (bytesHintActive()) {
            return propagateTaint(stringConcatBytes(aStr, aResolved, bStr, bResolved), aResolved, bResolved);
        }

        // In Perl, concatenation produces a UTF-8 string only if at least one
        // operand has the UTF-8 flag on (STRING type). Non-STRING types
        // (BYTE_STRING, INTEGER, DOUBLE, UNDEF) are all byte-compatible.
        boolean aIsUtf8 = RuntimeScalarType.effectiveType(aResolved) == RuntimeScalarType.STRING;
        boolean bIsUtf8 = RuntimeScalarType.effectiveType(bResolved) == RuntimeScalarType.STRING;

        if (aIsUtf8 || bIsUtf8) {
            return propagateTaint(new RuntimeScalar(aStr + bStr), aResolved, bResolved);
        }

        // Neither operand is UTF-8 — produce BYTE_STRING result
        // Check if all chars fit in a byte (Latin-1)
        boolean safe = true;
        for (int i = 0; safe && i < aStr.length(); i++) {
            if (aStr.charAt(i) > 255) {
                safe = false;
            }
        }
        for (int i = 0; safe && i < bStr.length(); i++) {
            if (bStr.charAt(i) > 255) {
                safe = false;
            }
        }
        if (safe) {
            return propagateTaint(byteStringConcat(aStr, bStr), aResolved, bResolved);
        }

        return propagateTaint(new RuntimeScalar(aStr + bStr), aResolved, bResolved);
    }

    private static RuntimeScalar resolveTiedStringOperand(RuntimeScalar scalar) {
        return scalar.type == RuntimeScalarType.TIED_SCALAR ? scalar.tiedFetch() : scalar;
    }

    private static RuntimeScalar propagateTaint(RuntimeScalar result, RuntimeScalar... inputs) {
        boolean trustedFirstClassRegex = false;
        for (RuntimeScalar input : inputs) {
            if (input != null && input.formatPictureTainted) {
                result.formatPictureTainted = true;
                result.tainted = true;
            }
            if (input != null && input.isTainted()) {
                result.tainted = true;
            }
        }
        if (inputs.length == 2) {
            RuntimeScalar left = inputs[0];
            RuntimeScalar right = inputs[1];
            if (left != null && right != null) {
                trustedFirstClassRegex = left.firstClassRegexScalar
                        && !RuntimeRegex.containsExecutableSource(right.toString())
                        || right.firstClassRegexScalar
                        && !RuntimeRegex.containsExecutableSource(left.toString());
            }
        }
        result.firstClassRegexScalar = trustedFirstClassRegex;
        return result;
    }

    private static RuntimeScalar tryStringConcatOverload(RuntimeScalar runtimeScalar, RuntimeScalar b) {
        int blessId = RuntimeScalarType.blessedId(runtimeScalar);
        int blessId2 = RuntimeScalarType.blessedId(b);
        if (blessId < 0 || blessId2 < 0) {
            RuntimeScalar result = OverloadContext.tryTwoArgumentOverloadDirect(runtimeScalar, b, blessId, blessId2, "(.");
            if (result != null) return result;
        }
        return null;
    }

    public static RuntimeScalar stringConcatWarnUninitialized(RuntimeScalar runtimeScalar, RuntimeScalar b) {
        // For tied variables, we must only FETCH once, then use the result for both
        // the definedness check and the actual concatenation.
        // First, resolve tied variables to get their actual values (triggers FETCH once per tied var)
        // Regex capture proxies recompute their value on every access; take
        // one snapshot for the definedness check and the concatenation.
        RuntimeScalar aResolved = resolveConcatOperand(runtimeScalar);
        RuntimeScalar bResolved = resolveConcatOperand(b);

        // Now check definedness on the resolved values (no additional FETCH)
        if (!aResolved.getDefinedBoolean()) WarnDie.warnUninitialized(runtimeScalar, CONCAT_OPERATION);
        if (!bResolved.getDefinedBoolean()) WarnDie.warnUninitialized(b, CONCAT_OPERATION);

        RuntimeScalar overloaded = tryStringConcatOverload(aResolved, bResolved);
        if (overloaded != null) return overloaded;

        aResolved = stringifyForStringContext(aResolved);
        bResolved = stringifyForStringContext(bResolved);
        
        // Get string values from resolved scalars
        String aStr = aResolved.toString();
        String bStr = bResolved.toString();

        if (bytesHintActive()) {
            return propagateTaint(stringConcatBytes(aStr, aResolved, bStr, bResolved), aResolved, bResolved);
        }

        // Match stringConcat(): the UTF-8 flag propagates only from an
        // explicitly UTF-8 scalar.  Special variables such as $1 are PROXY
        // scalars whose toString() delegates to the current capture; treating
        // every non-BYTE_STRING proxy as UTF-8 upgraded byte captures during
        // s///e replacement evaluation.
        if (RuntimeScalarType.effectiveType(aResolved) == RuntimeScalarType.STRING
                || RuntimeScalarType.effectiveType(bResolved) == RuntimeScalarType.STRING) {
            return propagateTaint(new RuntimeScalar(aStr + bStr), aResolved, bResolved);
        }

        // No operand carries the UTF-8 flag.  Preserve byte semantics whenever
        // both Java strings can be represented as octets.
        boolean safe = true;
        for (int i = 0; safe && i < aStr.length(); i++) {
            if (aStr.charAt(i) > 255) {
                safe = false;
            }
        }
        for (int i = 0; safe && i < bStr.length(); i++) {
            if (bStr.charAt(i) > 255) {
                safe = false;
            }
        }
        if (safe) {
            return propagateTaint(byteStringConcat(aStr, bStr), aResolved, bResolved);
        }

        return propagateTaint(new RuntimeScalar(aStr + bStr), aResolved, bResolved);
    }

    private static RuntimeScalar byteStringConcat(String a, String b) {
        RuntimeScalar result = new RuntimeScalar(a + b);
        result.type = RuntimeScalarType.BYTE_STRING;
        return result;
    }

    public static RuntimeScalar chompScalar(RuntimeScalar runtimeScalar) {
        String str = runtimeScalar.toString();
        if (str.isEmpty()) {
            return getScalarInt(0);
        }

        RuntimeScalar separatorScalar = getGlobalVariable("main::/");
        if (separatorScalar.type == RuntimeScalarType.UNDEF) {
            // Slurp mode: don't remove anything
            return getScalarInt(0);
        }

        String separator = separatorScalar.toString();
        int charsRemoved = 0;
        String originalStr = str;

        if (separator.isEmpty()) {
            // Paragraph mode: remove all trailing newlines
            int endIndex = str.length();
            while (endIndex > 0 && str.charAt(endIndex - 1) == '\n') {
                endIndex--;
                charsRemoved++;
            }
            if (charsRemoved > 0) {
                str = str.substring(0, endIndex);
            }
        } else {
            // A literal NUL is an ordinary record separator for -0.  Only
            // fixed-length mode (represented by a reference) is exempt.
            if (str.endsWith(separator)) {
                str = str.substring(0, str.length() - separator.length());
                charsRemoved = separator.length();
            }
        }
        // Note: In slurp mode ($/ = undef) or fixed-length record mode, we don't remove anything

        // Always update the original scalar if we modified the string
        if (!str.equals(originalStr)) {
            boolean wasByteString = runtimeScalar.type == RuntimeScalarType.BYTE_STRING;
            String malformedUtf8Warning = runtimeScalar.utf8MalformedWarning;
            runtimeScalar.set(str);
            runtimeScalar.utf8MalformedWarning = malformedUtf8Warning;
            if (wasByteString) {
                runtimeScalar.type = RuntimeScalarType.BYTE_STRING;
            }
        }

        return getScalarInt(charsRemoved);
    }

    public static RuntimeScalar chopScalar(RuntimeScalar runtimeScalar) {
        String str = runtimeScalar.toString();
        if (str.isEmpty()) {
            return new RuntimeScalar();
        }

        int lastStart = PerlUtfString.lastLogicalCharacterStart(str);
        String lastChar = str.substring(lastStart);
        String remainingStr = str.substring(0, lastStart);

        boolean wasByteString = runtimeScalar.type == RuntimeScalarType.BYTE_STRING;
        runtimeScalar.set(remainingStr);
        if (wasByteString) {
            runtimeScalar.type = RuntimeScalarType.BYTE_STRING;
        }
        return new RuntimeScalar(lastChar);
    }

    public static RuntimeScalar chr(RuntimeScalar runtimeScalar) {
        // Arithmetic on a string preserves its string channel in a DUALVAR.
        // Use its already-computed numeric view for chr's special-value and
        // range checks; getInt() would otherwise truncate NaN to zero.
        RuntimeScalar numericView = runtimeScalar.type == RuntimeScalarType.DUALVAR
                ? runtimeScalar.getNumber() : runtimeScalar;
        // Numeric operations may preserve the original string channel in a
        // dual scalar. Inspect the numeric view, rather than only its storage
        // tag, so Inf/NaN cannot be truncated through getInt().
        if (numericView.type == RuntimeScalarType.DOUBLE || numericView.value instanceof Double) {
            double numericValue = ((Number) numericView.value).doubleValue();
            if (Double.isInfinite(numericValue) || Double.isNaN(numericValue)) {
                String value = Double.isNaN(numericValue) ? "NaN"
                        : (numericValue > 0 ? "Inf" : "-Inf");
                throw new PerlCompilerException("Cannot chr " + value);
            }
        }
        // Preserve a plain decimal integer string exactly. NumberParser uses an
        // NV for values above signed IV max, which would round the rejected code
        // point before chr can produce Perl's diagnostic.
        BigInteger exactStringInteger = null;
        if (runtimeScalar.isString()) {
            String candidate = runtimeScalar.toString().trim();
            if (candidate.matches("[+-]?\\d+")) {
                try {
                    exactStringInteger = new BigInteger(candidate);
                } catch (NumberFormatException ignored) {
                    // Fall through to Perl's ordinary string numification.
                }
            }
            if (exactStringInteger == null) {
                runtimeScalar = NumberParser.parseNumber(runtimeScalar);
                numericView = runtimeScalar.type == RuntimeScalarType.DUALVAR
                        ? runtimeScalar.getNumber() : runtimeScalar;
            }
        }

        // Check special and negative floating values before integral conversion;
        // truncation would otherwise hide values such as -0.5.
        boolean isNegativeDouble = false;
        if (numericView.type == RuntimeScalarType.DOUBLE || numericView.value instanceof Double) {
            double doubleValue = ((Number) numericView.value).doubleValue();
            if (Double.isInfinite(doubleValue) || Double.isNaN(doubleValue)) {
                String value = Double.isNaN(doubleValue) ? "NaN" :
                        (doubleValue > 0 ? "Inf" : "-Inf");
                throw new PerlCompilerException("Cannot chr " + value);
            }
            isNegativeDouble = doubleValue < 0;
        }

        // Perl accepts executable character values only through signed IV max.
        // Preserve BigInteger-backed UVs until after this check so UV_MAX cannot
        // wrap to -1 and silently turn into U+FFFD.
        BigInteger exactCodePoint;
        if (exactStringInteger != null) {
            exactCodePoint = exactStringInteger;
        } else if (numericView.type == RuntimeScalarType.INTEGER
                || numericView.type == RuntimeScalarType.DOUBLE) {
            exactCodePoint = numericView.getSignedBigint();
        } else {
            exactCodePoint = BigInteger.valueOf(runtimeScalar.getInt());
        }

        if (exactCodePoint.signum() < 0 || isNegativeDouble) {
            String value = runtimeScalar.type == RuntimeScalarType.DOUBLE
                    ? runtimeScalar.toString() : exactCodePoint.toString();
            WarnDie.warnWithCategory(
                    new RuntimeScalar("Invalid negative number (" + value + ") in chr"),
                    new RuntimeScalar(), "utf8");
            exactCodePoint = BigInteger.valueOf(0xFFFD);
        } else if (exactCodePoint.compareTo(MAX_PERL_CODE_POINT) > 0) {
            BigInteger diagnosticValue = exactCodePoint.min(MAX_PERL_UV);
            throw PerlCompilerException.atCurrentExecutionLocation(
                    "Use of code point 0x"
                    + diagnosticValue.toString(16).toUpperCase(Locale.ROOT)
                    + " is not allowed; the permissible max is 0x7FFFFFFFFFFFFFFF");
        }

        long codePoint = exactCodePoint.longValueExact();

        // Perl's chr() accepts signed-IV values even if they are not valid Unicode
        // (surrogates and values beyond 0x10FFFF).
        // Java's Character.isValidCodePoint() rejects these, so we need to handle them.

        // BMP and supplementary scalars (not UTF-16 surrogate halves).
        if (Character.isValidCodePoint((int) codePoint)
                && codePoint <= 0x10FFFF
                && (codePoint < 0xD800 || codePoint > 0xDFFF)) {
            // U+00..U+FF: Perl chr() yields a Latin-1 octet string with the UTF-8 flag off
            // (Text::CSV_PP and other code use utf8::is_utf8 on the *record* to decide whether
            // "binary off" allows high-bit bytes in unquoted fields).
            if (codePoint <= 0xFF) {
                RuntimeScalar res = new RuntimeScalar(String.valueOf((char) codePoint));
                res.type = BYTE_STRING;
                return res;
            }
            // Above Latin-1: UTF-16 string (not BYTE_STRING) so RuntimeRegex uses the Unicode
            // pattern for /u and \\p{} (uni/variables.t, use feature 'unicode_strings').
            return new RuntimeScalar(new String(Character.toChars((int) codePoint)));
        }

        // Surrogate scalars U+D800..U+DFFF are legal Perl characters, but raw Java UTF-16
        // surrogates would combine with an adjacent surrogate into a different code point.
        if (codePoint >= 0xD800 && codePoint <= 0xDFFF) {
            return new RuntimeScalar(PerlUtfString.encodeSurrogate(codePoint));
        }

        // Beyond-Unicode UVs: internal FFFD<hex> marker (Perl distinguishes from valid text).
        RuntimeScalar res = new RuntimeScalar();
        res.type = RuntimeScalarType.STRING;
        res.value = PerlUtfString.encodeBeyondUnicode(codePoint);
        return res;
    }

    /**
     * Returns a character from a code point when 'use bytes' pragma is in effect.
     * This treats the value as a byte value (0-255) and wraps negative values.
     *
     * @param runtimeScalar the {@link RuntimeScalar} containing the code point
     * @return a {@link RuntimeScalar} containing the corresponding character
     */
    public static RuntimeScalar chrBytes(RuntimeScalar runtimeScalar) {
        // Convert string type to number if necessary
        if (runtimeScalar.isString()) {
            runtimeScalar = NumberParser.parseNumber(runtimeScalar);
        }

        // Handle special double values
        if (runtimeScalar.type == RuntimeScalarType.DOUBLE) {
            double doubleValue = runtimeScalar.getDouble();
            if (Double.isInfinite(doubleValue) || Double.isNaN(doubleValue)) {
                String value = Double.isNaN(doubleValue) ? "NaN" :
                        (doubleValue > 0 ? "Inf" : "-Inf");
                throw new PerlCompilerException("Cannot chr " + value);
            }
        }

        // In bytes mode, wrap the value modulo 256.
        // Go through (long) first to avoid Java's int saturation on doubles
        // that exceed Integer.MAX_VALUE (e.g. chr(0x81828384) under bytes
        // must yield ord 0x84, not 0xff).
        int codePoint = (int) (((long) runtimeScalar.getDouble()) & 0xFF);

        // Create character from byte value
        RuntimeScalar res = new RuntimeScalar(String.valueOf((char) codePoint));
        res.type = BYTE_STRING;
        return res;
    }

    public static RuntimeScalar join(RuntimeScalar runtimeScalar, RuntimeBase list) {
        return joinInternal(runtimeScalar, list, true, false);
    }

    private static RuntimeScalar recordJoinTaint(RuntimeScalar result) {
        GlobalContext.setThreadJoinTaint(result.isTainted());
        return result;
    }

    /**
     * Internal join implementation with optional warning control.
     * Used for both explicit join() calls and string interpolation.
     *
     * @param runtimeScalar      The separator
     * @param list               The list to join
     * @param warnOnUndef        Whether to warn about undef values
     * @param isStringInterpolation Whether this is a string interpolation (not an explicit join call)
     * @return The joined string
     */
    private static RuntimeScalar joinInternal(RuntimeScalar runtimeScalar, RuntimeBase list, boolean warnOnUndef,
                                               boolean isStringInterpolation) {
        // TODO - convert octet string back to unicode if needed

        boolean preserveRegexArrayParts = false;
        if (isStringInterpolation && list instanceof RuntimeList interpolationParts
                && interpolationParts.elements.size() == 1
                && interpolationParts.elements.getFirst() instanceof RuntimeArray array) {
            // StringSegmentParser uses this typed aggregate boundary only for
            // regex array interpolation. Unwrap it without inspecting or
            // altering the separator value.
            preserveRegexArrayParts = true;
            list = array;
        }

        // Collect the list elements first so we know the count before evaluating separator.
        // Perl 5 does not FETCH a tied separator when there are fewer than 2 elements.
        java.util.List<RuntimeScalar> elements = new java.util.ArrayList<>();
        Iterator<RuntimeScalar> iterator = list.iterator();
        while (iterator.hasNext()) {
            elements.add(iterator.next());
        }

        // Fast path: 0 elements -> empty string (check undef separator warning first)
        if (elements.isEmpty()) {
            if (warnOnUndef && runtimeScalar.type == RuntimeScalarType.UNDEF) {
                WarnDie.warnWithCategory(new RuntimeScalar("Use of uninitialized value in join or string"),
                        RuntimeScalarCache.scalarEmptyString, "uninitialized");
            }
            return recordJoinTaint(new RuntimeScalar(""));
        }

        // Fast path: 1 element -> return that element (no separator evaluation needed)
        // Preserve BYTE_STRING type: in Perl, join doesn't upgrade to UTF-8 unless
        // an input has the UTF-8 flag on. Non-STRING types (INTEGER, DOUBLE, UNDEF)
        // are byte-compatible and should not trigger UTF-8 upgrade.
        if (elements.size() == 1) {
            RuntimeScalar scalar = elements.get(0);
            if (warnOnUndef && !isStringInterpolation && scalar.type == RuntimeScalarType.UNDEF) {
                WarnDie.warnWithCategory(new RuntimeScalar("Use of uninitialized value in join or string"),
                        RuntimeScalarCache.scalarEmptyString, "uninitialized");
            }
            RuntimeScalar resolved = resolveTiedStringOperand(scalar);
            // A one-element interpolated array must retain a compiled regex's
            // callback template. Stringifying it here turns trusted (??{...})
            // callbacks back into runtime source and incorrectly requires
            // lexical `use re 'eval'`.
            if (isStringInterpolation && list instanceof RuntimeArray
                    && (preserveRegexArrayParts
                    || RuntimeRegexTemplate.hasExecutableValue(resolved))) {
                return recordJoinTaint(RuntimeRegexTemplate.buildJoined(
                        runtimeScalar, java.util.List.of(resolved)));
            }
            resolved = stringifyForStringContext(resolved);
            RuntimeScalar res = new RuntimeScalar(resolved.toString());
            if (RuntimeScalarType.effectiveType(resolved) != RuntimeScalarType.STRING) {
                res.type = BYTE_STRING;
            }
            res.tainted = resolved.isTainted();
            res.firstClassRegexScalar = resolved.firstClassRegexScalar;
            return recordJoinTaint(res);
        }

        // 2+ elements: evaluate the separator
        if (warnOnUndef && runtimeScalar.type == RuntimeScalarType.UNDEF) {
            WarnDie.warnWithCategory(new RuntimeScalar("Use of uninitialized value in join or string"),
                    RuntimeScalarCache.scalarEmptyString, "uninitialized");
        }

        RuntimeScalar separatorResolved = stringifyForStringContext(resolveTiedStringOperand(runtimeScalar));
        String delimiter = separatorResolved.toString();

        // In Perl, join produces a byte-string unless one of the inputs has
        // the UTF-8 flag on. Only STRING type has the flag; INTEGER, DOUBLE,
        // UNDEF, and BYTE_STRING are all byte-compatible.
        boolean hasUtf8 = RuntimeScalarType.effectiveType(separatorResolved) == RuntimeScalarType.STRING;
        boolean tainted = separatorResolved.isTainted();

        // Join the elements
        StringBuilder sb = new StringBuilder();
        java.util.List<RuntimeScalar> resolvedElements = isStringInterpolation
                ? new java.util.ArrayList<>() : null;
        boolean hasBlessedElement = false;
        boolean hasExecutableValue = preserveRegexArrayParts || (isStringInterpolation
                && RuntimeRegexTemplate.hasExecutableValue(separatorResolved));
        boolean start = true;
        for (RuntimeScalar scalar : elements) {
            if (start) {
                start = false;
            } else {
                sb.append(delimiter);
            }

            // Check if value is undef and generate warning (but not for string interpolation)
            if (warnOnUndef && !isStringInterpolation && scalar.type == RuntimeScalarType.UNDEF) {
                WarnDie.warnWithCategory(new RuntimeScalar("Use of uninitialized value in join or string"),
                        RuntimeScalarCache.scalarEmptyString, "uninitialized");
            }

            RuntimeScalar materialized = resolveTiedStringOperand(scalar);
            RuntimeScalar resolved = stringifyForStringContext(materialized);
            if (isStringInterpolation) {
                // If any element carries executable regex callbacks, buildJoined
                // must still see blessed elements so the outer regex-template
                // concatenation can dispatch their `.` overload. Ordinary joins
                // continue to use the stringified value accumulated below.
                resolvedElements.add(materialized);
                hasExecutableValue |= RuntimeRegexTemplate.hasExecutableValue(materialized);
                hasBlessedElement |= RuntimeScalarType.blessedId(materialized) < 0;
            }
            if (RuntimeScalarType.effectiveType(resolved) == RuntimeScalarType.STRING) {
                hasUtf8 = true;
            }
            tainted |= resolved.isTainted();
            sb.append(resolved);
        }
        if (hasExecutableValue) {
            return recordJoinTaint(RuntimeRegexTemplate.buildJoined(
                    separatorResolved, resolvedElements));
        }
        if (isStringInterpolation && hasBlessedElement) {
            // Interpolated strings use Perl's concatenation overload when a
            // blessed value appears among their parts. A join that stringifies
            // each part first loses deferred values returned by tied FETCH.
            RuntimeScalar interpolated = new RuntimeScalar("");
            boolean firstPart = true;
            for (RuntimeScalar part : resolvedElements) {
                if (!firstPart) {
                    interpolated = stringConcat(interpolated, separatorResolved);
                }
                interpolated = stringConcat(interpolated, part);
                firstPart = false;
            }
            return recordJoinTaint(interpolated);
        }
        RuntimeScalar res = new RuntimeScalar(sb.toString());
        if (!hasUtf8) {
            res.type = BYTE_STRING;
        }
        res.tainted = tainted;
        return recordJoinTaint(res);
    }

    private static RuntimeScalar resolveConcatOperand(RuntimeScalar scalar) {
        if (scalar instanceof ScalarSpecialVariable special) {
            return special.getValueAsScalar();
        }
        return scalar.type == RuntimeScalarType.TIED_SCALAR ? scalar.tiedFetch() : scalar;
    }

    private static RuntimeScalar stringifyForStringContext(RuntimeScalar scalar) {
        // Regex captures are live proxy scalars.  String context must
        // materialize their current value before deciding whether a
        // concatenation is byte-backed or UTF-8; otherwise `"$1"` loses the
        // capture's Unicode provenance.
        if (scalar instanceof ScalarSpecialVariable) {
            scalar = new RuntimeScalar(scalar);
        }
        return RuntimeScalarType.blessedId(scalar) != 0 ? Overload.stringify(scalar) : scalar;
    }

    /**
     * Join for string interpolation - doesn't warn about undef values.
     * This is used internally by the compiler for string interpolation.
     *
     * @param runtimeScalar The separator (usually empty string)
     * @param list          The list to join
     * @return The joined string
     */
    public static RuntimeScalar joinForInterpolation(RuntimeScalar runtimeScalar, RuntimeBase list) {
        return joinInternal(runtimeScalar, list, false, true);
    }

    /**
     * Join without overload dispatch - used when {@code no overloading} pragma is active.
     * Calls {@code toStringNoOverload()} on each element instead of {@code toString()}.
     *
     * @param runtimeScalar The separator
     * @param list          The list to join
     * @return The joined string
     */
    public static RuntimeScalar joinNoOverload(RuntimeScalar runtimeScalar, RuntimeBase list) {
        String delimiter = runtimeScalar.toStringNoOverload();
        if (list instanceof RuntimeList interpolationParts
                && interpolationParts.elements.size() == 1
                && interpolationParts.elements.getFirst() instanceof RuntimeArray array) {
            list = array;
        }

        boolean isByteString = runtimeScalar.type == BYTE_STRING || delimiter.isEmpty();

        StringBuilder sb = new StringBuilder();

        Iterator<RuntimeScalar> iterator = list.iterator();
        boolean start = true;
        while (iterator.hasNext()) {
            if (start) {
                start = false;
            } else {
                sb.append(delimiter);
            }
            RuntimeScalar scalar = iterator.next();

            isByteString = isByteString && scalar.type == BYTE_STRING;
            sb.append(scalar.toStringNoOverload());
        }
        RuntimeScalar res = new RuntimeScalar(sb.toString());
        if (isByteString) {
            res.type = BYTE_STRING;
        }
        return res;
    }

    /**
     * String concatenation without overload dispatch - used when {@code no overloading} is active.
     * Calls {@code toStringNoOverload()} on both operands instead of {@code toString()}.
     */
    public static RuntimeScalar stringConcatNoOverload(RuntimeScalar runtimeScalar, RuntimeScalar b) {
        RuntimeScalar aResolved = resolveTiedStringOperand(runtimeScalar);
        RuntimeScalar bResolved = resolveTiedStringOperand(b);
        String aStr = aResolved.toStringNoOverload();
        String bStr = bResolved.toStringNoOverload();

        if (bytesHintActive()) {
            return propagateTaint(stringConcatBytes(aStr, aResolved, bStr, bResolved), aResolved, bResolved);
        }

        if (RuntimeScalarType.effectiveType(aResolved) == RuntimeScalarType.STRING
                || RuntimeScalarType.effectiveType(bResolved) == RuntimeScalarType.STRING) {
            return propagateTaint(new RuntimeScalar(aStr + bStr), aResolved, bResolved);
        }

        int aType = RuntimeScalarType.effectiveType(aResolved);
        int bType = RuntimeScalarType.effectiveType(bResolved);
        if (aType == BYTE_STRING || bType == BYTE_STRING) {
            boolean aIsByte = aType == BYTE_STRING
                    || aType == RuntimeScalarType.UNDEF
                    || (aStr.isEmpty() && aType != RuntimeScalarType.STRING);
            boolean bIsByte = bType == BYTE_STRING
                    || bType == RuntimeScalarType.UNDEF
                    || (bStr.isEmpty() && bType != RuntimeScalarType.STRING);
            if (aIsByte && bIsByte) {
                boolean safe = true;
                for (int i = 0; safe && i < aStr.length(); i++) {
                    if (aStr.charAt(i) > 255) {
                        safe = false;
                        break;
                    }
                }
                for (int i = 0; safe && i < bStr.length(); i++) {
                    if (bStr.charAt(i) > 255) {
                        safe = false;
                        break;
                    }
                }
                if (safe) {
                    byte[] aBytes = aStr.getBytes(StandardCharsets.ISO_8859_1);
                    byte[] bBytes = bStr.getBytes(StandardCharsets.ISO_8859_1);
                    byte[] out = new byte[aBytes.length + bBytes.length];
                    System.arraycopy(aBytes, 0, out, 0, aBytes.length);
                    System.arraycopy(bBytes, 0, out, aBytes.length, bBytes.length);
                    return propagateTaint(new RuntimeScalar(out), aResolved, bResolved);
                }
            }
        }

        return propagateTaint(new RuntimeScalar(aStr + bStr), aResolved, bResolved);
    }

    private static RuntimeScalar stringConcatBytes(String aStr, RuntimeScalar a,
                                                  String bStr, RuntimeScalar b) {
        byte[] aBytes = RuntimeScalarType.effectiveType(a) == RuntimeScalarType.STRING
                ? aStr.getBytes(StandardCharsets.UTF_8) : stringBytesForBytesPragma(aStr);
        byte[] bBytes = RuntimeScalarType.effectiveType(b) == RuntimeScalarType.STRING
                ? bStr.getBytes(StandardCharsets.UTF_8) : stringBytesForBytesPragma(bStr);
        byte[] out = new byte[aBytes.length + bBytes.length];
        System.arraycopy(aBytes, 0, out, 0, aBytes.length);
        System.arraycopy(bBytes, 0, out, aBytes.length, bBytes.length);
        return new RuntimeScalar(out);
    }

    private static byte[] stringBytesForBytesPragma(String value) {
        if (isLatin1(value)) {
            return value.getBytes(StandardCharsets.ISO_8859_1);
        }
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static boolean isLatin1(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) > 255) {
                return false;
            }
        }
        return true;
    }

    /**
     * Helper method to convert a string to UTF-8 bytes representation.
     * Each byte becomes a character in the result string.
     */
    private static RuntimeScalar toUtf8Bytes(RuntimeScalar runtimeScalar) {
        // Under 'use bytes', BYTE_STRING already represents a sequence of octets.
        // Converting it to UTF-8 would expand bytes >= 0x80 into multi-byte sequences,
        // which breaks Perl's byte-semantics for lc/uc/fc/etc.
        if (runtimeScalar.type == BYTE_STRING) {
            return runtimeScalar;
        }

        String str = runtimeScalar.toString();
        byte[] utf8Bytes = str.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return new RuntimeScalar(utf8Bytes);
    }

    /**
     * Case-fold bytes, only affecting ASCII characters (A-Z -> a-z).
     * Non-ASCII bytes are left unchanged.
     */
    private static RuntimeScalar caseFoldBytesAsciiOnly(RuntimeScalar runtimeScalar) {
        String str = runtimeScalar.toString();
        StringBuilder result = new StringBuilder(str.length());

        for (int i = 0; i < str.length(); i++) {
            char c = str.charAt(i);
            // Only lowercase ASCII A-Z (0x41-0x5A)
            if (c >= 'A' && c <= 'Z') {
                result.append((char) (c + 32)); // Convert to lowercase
            } else {
                result.append(c);
            }
        }

        RuntimeScalar out = new RuntimeScalar(result.toString());
        out.type = BYTE_STRING;
        return out;
    }

    /**
     * Uppercase bytes, only affecting ASCII characters (a-z -> A-Z).
     * Non-ASCII bytes are left unchanged.
     */
    private static RuntimeScalar uppercaseBytesAsciiOnly(RuntimeScalar runtimeScalar) {
        String str = runtimeScalar.toString();
        StringBuilder result = new StringBuilder(str.length());

        for (int i = 0; i < str.length(); i++) {
            char c = str.charAt(i);
            // Only uppercase ASCII a-z (0x61-0x7A)
            if (c >= 'a' && c <= 'z') {
                result.append((char) (c - 32)); // Convert to uppercase
            } else {
                result.append(c);
            }
        }

        RuntimeScalar out = new RuntimeScalar(result.toString());
        out.type = BYTE_STRING;
        return out;
    }

    /**
     * Converts to uppercase under 'use bytes' pragma.
     * Operates on the UTF-8 bytes of the input, only affecting ASCII.
     */
    public static RuntimeScalar ucBytes(RuntimeScalar runtimeScalar) {
        RuntimeScalar asBytes = toUtf8Bytes(runtimeScalar);
        return uppercaseBytesAsciiOnly(asBytes);
    }

    /**
     * Converts first character to lowercase under 'use bytes' pragma.
     * Operates on the UTF-8 bytes of the input, only affecting ASCII.
     */
    public static RuntimeScalar lcfirstBytes(RuntimeScalar runtimeScalar) {
        RuntimeScalar asBytes = toUtf8Bytes(runtimeScalar);
        String str = asBytes.toString();
        if (str.isEmpty()) {
            return asBytes;
        }
        // Only lowercase first byte if it's ASCII A-Z
        char first = str.charAt(0);
        if (first >= 'A' && first <= 'Z') {
            RuntimeScalar out = new RuntimeScalar((char) (first + 32) + str.substring(1));
            out.type = BYTE_STRING;
            return out;
        }
        return asBytes;
    }

    /**
     * Converts first character to titlecase under 'use bytes' pragma.
     * Operates on the UTF-8 bytes of the input, only affecting ASCII.
     */
    public static RuntimeScalar ucfirstBytes(RuntimeScalar runtimeScalar) {
        RuntimeScalar asBytes = toUtf8Bytes(runtimeScalar);
        String str = asBytes.toString();
        if (str.isEmpty()) {
            return asBytes;
        }
        // Only uppercase first byte if it's ASCII a-z
        char first = str.charAt(0);
        if (first >= 'a' && first <= 'z') {
            RuntimeScalar out = new RuntimeScalar((char) (first - 32) + str.substring(1));
            out.type = BYTE_STRING;
            return out;
        }
        return asBytes;
    }
}
