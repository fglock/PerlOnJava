package org.perlonjava.runtime.operators;

import org.perlonjava.runtime.runtimetypes.GlobalRuntimeScalar;
import org.perlonjava.runtime.runtimetypes.ReadOnlyAlias;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarReadOnly;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarType;
import org.perlonjava.runtime.runtimetypes.UnsignedWordValue;

/**
 * Runtime support for the JVM emitter's native evaluation of small integer
 * expressions ({@code + - * & | ^ ~} over scalar variables and integer
 * literals); see {@code EmitIntegerExpression}.
 *
 * <p>The emitter reads each variable once, asks {@link #isPlainInteger} or
 * {@link #isPlainIntegerWord} whether all of them qualify, and only then
 * computes the expression with 64-bit arithmetic. {@link #add}, {@link #subtract} and {@link #multiply}
 * return {@link #OVERFLOW} instead of a result that is not the exact
 * mathematical value, where Perl would produce an unsigned or floating-point
 * result, and the emitted code then takes the regular operator path instead.
 * Bitwise operators work on 64-bit words, as Perl's do.</p>
 */
public final class IntegerExpressionFastPath {

    /**
     * Sentinel for an inexact result. An exact result equal to it also takes
     * the regular path, which is merely slower.
     */
    public static final long OVERFLOW = Long.MIN_VALUE;

    private IntegerExpressionFastPath() {
    }

    /**
     * True for an untainted scalar holding a signed IV whose type and value
     * fields are its Perl value. Magical and proxy scalars (tied, special
     * variables, element proxies) are excluded by class; overloaded objects
     * cannot have the INTEGER type.
     */
    public static boolean isPlainInteger(RuntimeScalar scalar) {
        if (scalar.type != RuntimeScalarType.INTEGER || scalar.tainted) return false;
        Class<?> c = scalar.getClass();
        return (c == RuntimeScalar.class || c == GlobalRuntimeScalar.class
                || c == RuntimeScalarReadOnly.class || c == ReadOnlyAlias.class)
                && RuntimeScalar.isSignedIntegerPayload(scalar.value);
    }

    /**
     * Like {@link #isPlainInteger}, also accepting an unsigned word; for
     * variables that are only bitwise operands.
     */
    public static boolean isPlainIntegerWord(RuntimeScalar scalar) {
        if (scalar.type != RuntimeScalarType.INTEGER || scalar.tainted) return false;
        Class<?> c = scalar.getClass();
        return (c == RuntimeScalar.class || c == GlobalRuntimeScalar.class
                || c == RuntimeScalarReadOnly.class || c == ReadOnlyAlias.class)
                && (scalar.value instanceof UnsignedWordValue
                    || RuntimeScalar.isSignedIntegerPayload(scalar.value));
    }

    /**
     * The 64-bit word of a guarded scalar: an IV's two's-complement bits,
     * which are its unsigned cast, or an unsigned word's bits.
     */
    public static long wordValue(RuntimeScalar scalar) {
        Object value = scalar.value;
        return value instanceof UnsignedWordValue word
                ? word.bits() : ((Number) value).longValue();
    }

    public static long add(long a, long b) {
        long r = a + b;
        return ((a ^ r) & (b ^ r)) < 0 ? OVERFLOW : r;
    }

    public static long subtract(long a, long b) {
        long r = a - b;
        return ((a ^ b) & (a ^ r)) < 0 ? OVERFLOW : r;
    }

    public static long multiply(long a, long b) {
        long r = a * b;
        return Math.multiplyHigh(a, b) == (r >> 63) ? r : OVERFLOW;
    }

    /** A new mutable scalar, as the regular arithmetic operators return. */
    public static RuntimeScalar result(long value) {
        return new RuntimeScalar(value);
    }

    /** The scalar for a bitwise result word, unsigned when its top bit is set. */
    public static RuntimeScalar wordResult(long bits) {
        return bits >= 0 ? new RuntimeScalar(bits) : BitwiseOperators.unsignedWordScalar(bits);
    }

    /** Stores a bitwise result word into an assignment target. */
    public static RuntimeScalar assignWord(RuntimeScalar target, long bits) {
        if (bits >= 0) return assign(target, bits);
        return target.set(BitwiseOperators.unsignedWordScalar(bits));
    }

    /** Stores the result into an assignment target and returns the target. */
    public static RuntimeScalar assign(RuntimeScalar target, long value) {
        if (target.canUpdateArithmeticIntegerInPlace()) {
            return target.setArithmeticIntegerResult(value, false);
        }
        return target.set(new RuntimeScalar(value));
    }
}
