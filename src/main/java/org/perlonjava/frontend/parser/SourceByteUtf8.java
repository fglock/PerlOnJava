package org.perlonjava.frontend.parser;

import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.runtime.operators.PerlUtfString;
import org.perlonjava.runtime.runtimetypes.PerlCompilerException;

import java.util.List;
import java.util.function.IntUnaryOperator;

import static org.perlonjava.runtime.perlmodule.Strict.HINT_UTF8;

/** UTF-8 reads from files kept as octets because some of their bytes are unencoded. */
final class SourceByteUtf8 {
    private static final int MAX_SEQUENCE = 13;

    private record Position(int token, int offset) {}
    private record Sequence(int length, long codePoint, String error) {}

    private SourceByteUtf8() {}

    static boolean isActive(Parser parser) {
        return parser.sourceTokensAreOctets && parser.ctx.symbolTable.isStrictOptionEnabled(HINT_UTF8);
    }

    static void validateToken(Parser parser, int tokenIndex) {
        if (isActive(parser)) {
            validateActiveToken(parser, tokenIndex);
        }
    }

    static void validateLine(Parser parser, int tokenIndex) {
        if (!isActive(parser) || tokenIndex <= parser.validatedByteUtf8Through) {
            return;
        }
        // Validate through the end of the current source line at statement boundaries,
        // matching Perl's line-at-a-time UTF-8 decoding before syntax errors on later tokens.
        for (int i = tokenIndex; i < parser.tokens.size(); i++) {
            LexerToken token = parser.tokens.get(i);
            if (token.type == LexerTokenType.EOF) {
                parser.validatedByteUtf8Through = i;
                break;
            }
            validateActiveToken(parser, i);
            parser.validatedByteUtf8Through = i;
            if (token.type == LexerTokenType.NEWLINE) {
                break;
            }
        }
    }

    static void validateActiveToken(Parser parser, int tokenIndex) {
        if (tokenIndex >= parser.tokens.size()) return;
        LexerToken token = parser.tokens.get(tokenIndex);
        if (token.type == LexerTokenType.EOF) return;
        for (int offset = 0; offset < token.text.length(); offset++) {
            int value = token.text.charAt(offset);
            if (value < 0x80 || value > 0xff) continue;
            Position position = new Position(tokenIndex, offset);
            if (continuation(value)) {
                if (!continuesEarlierSequence(parser.tokens, position)) {
                    malformed(parser, position, readSequence(distance -> byteAt(parser.tokens, position, distance)));
                }
            } else {
                Sequence sequence = readSequence(distance -> byteAt(parser.tokens, position, distance));
                if (sequence.error() != null) malformed(parser, position, sequence);
                offset += sequence.length() - 1;
            }
        }
    }

    private static boolean continuesEarlierSequence(List<LexerToken> tokens, Position position) {
        for (int back = 1; back < MAX_SEQUENCE; back++) {
            int lead = byteAt(tokens, position, -back);
            if (continuation(lead)) continue;
            if (lead < 0xc0) return false;
            int displacement = -back;
            Sequence sequence = readSequence(distance -> byteAt(tokens, position, displacement + distance));
            return sequence.error() == null && sequence.length() > back;
        }
        return false;
    }

    private static int byteAt(List<LexerToken> tokens, Position position, int distance) {
        int token = position.token();
        int offset = position.offset() + distance;
        while (offset < 0 && token > 0) {
            offset += tokens.get(--token).text.length();
        }
        if (offset < 0) return -1;
        while (token < tokens.size()) {
            LexerToken value = tokens.get(token++);
            if (value.type == LexerTokenType.EOF) return -1;
            if (offset < value.text.length()) return value.text.charAt(offset);
            offset -= value.text.length();
        }
        return -1;
    }

    private static boolean continuation(int value) {
        return value >= 0x80 && value <= 0xbf;
    }

    private static int sequenceLength(int lead) {
        return lead <= 0xdf ? 2 : lead <= 0xef ? 3 : lead <= 0xf7 ? 4
                : lead <= 0xfb ? 5 : lead <= 0xfd ? 6 : lead == 0xfe ? 7 : MAX_SEQUENCE;
    }

    private static int minimumBits(int length) {
        return switch (length) {
            case 2 -> 7;
            case 3 -> 11;
            case 4 -> 16;
            case 5 -> 21;
            case 6 -> 26;
            case 7 -> 31;
            default -> 36;
        };
    }

    private static Sequence readSequence(IntUnaryOperator byteAt) {
        int lead = byteAt.applyAsInt(0);
        if (continuation(lead)) {
            return invalid(escape(lead) + " (unexpected continuation byte " + hex(lead)
                    + ", with no preceding start byte)");
        }

        int length = sequenceLength(lead);
        long value = length < 7 ? lead & ((1 << (7 - length)) - 1) : 0;
        for (int index = 1; index < length; index++) {
            int next = byteAt.applyAsInt(index);
            if (next < 0) {
                return invalid(escapedBytes(byteAt, index) + " (too short; " + index
                        + " byte" + (index == 1 ? "" : "s") + " available, need " + length + ")");
            }
            if (!continuation(next)) {
                String msg = escapedBytes(byteAt, index + 1) + " (unexpected non-continuation byte "
                        + hex(next) + ", immediately after start byte " + hex(lead)
                        + "; need " + length + " bytes, got " + index + ")";
                if (lead == 0xc0 || lead == 0xc1) {
                    msg += "\nMalformed UTF-8 character: " + escape(lead)
                            + " (any UTF-8 sequence that starts with \"" + escape(lead)
                            + "\" is overlong which can and should be represented with a different, shorter sequence)";
                }
                return invalid(msg);
            }
            if (value >>> 58 != 0) {
                return invalid(escapedBytes(byteAt, length) + " (code point overflow)");
            }
            value = (value << 6) | (next & 0x3f);
        }
        if (Long.compareUnsigned(value, 1L << minimumBits(length)) < 0) {
            return invalid(escapedBytes(byteAt, length) + " (overlong UTF-8 sequence)");
        }
        return new Sequence(length, value, null);
    }

    private static Sequence invalid(String detail) {
        return new Sequence(0, 0, "Malformed UTF-8 character: " + detail);
    }

    private static String escapedBytes(IntUnaryOperator byteAt, int count) {
        StringBuilder text = new StringBuilder();
        for (int index = 0; index < count; index++) {
            int value = byteAt.applyAsInt(index);
            if (value < 0) break;
            text.append(escape(value));
        }
        return text.toString();
    }

    private static String escape(int value) {
        return String.format("\\x%02x", value);
    }

    private static String hex(int value) {
        return String.format("0x%02x", value);
    }

    private static void malformed(Parser parser, Position position, Sequence sequence) {
        var location = parser.ctx.errorUtil.getSourceLocationAccurate(position.token());
        String at = " at " + location.fileName() + " line " + location.lineNumber() + ".";
        throw new PerlCompilerException(sequence.error().replace("\n", at + "\n") + at
                + "\nMalformed UTF-8 character (fatal)" + at);
    }

    static String decodeValidated(String octets) {
        StringBuilder decoded = new StringBuilder(octets.length());
        for (int offset = 0; offset < octets.length();) {
            char first = octets.charAt(offset);
            if (first < 0x80 || first > 0xff) {
                decoded.append(first);
                offset++;
                continue;
            }
            int start = offset;
            Sequence sequence = readSequence(distance -> start + distance < octets.length()
                    ? octets.charAt(start + distance) : -1);
            if (sequence.error() != null) {
                throw new PerlCompilerException(sequence.error() + "\nMalformed UTF-8 character (fatal)");
            }
            long value = sequence.codePoint();
            if (Long.compareUnsigned(value, Character.MAX_CODE_POINT) > 0
                    || value >= Character.MIN_SURROGATE && value <= Character.MAX_SURROGATE) {
                decoded.append(PerlUtfString.encodeInternalCodePoint(value));
            } else {
                decoded.appendCodePoint((int) value);
            }
            offset += sequence.length();
        }
        return decoded.toString();
    }
}
