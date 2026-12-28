package org.perlonjava.runtime.perlmodule;

/**
 * The combined congruential generator described by L'Ecuyer and Côté,
 * "Implementing a Random Number Package with Splitting Facilities" (1991).
 * Stream and block jumps use modular powers of the published multipliers.
 */
final class MathRandomStreams {
    static final long FIRST_MODULUS = 2147483563L;
    static final long SECOND_MODULUS = 2147483399L;
    private static final long FIRST_MULTIPLIER = 40014;
    private static final long SECOND_MULTIPLIER = 40692;
    private static final long UNIFORM_CARDINALITY = FIRST_MODULUS - 1;
    private static final int STREAM_COUNT = 32;
    private static final int BLOCK_SHIFT = 30;
    private static final int STREAM_SHIFT = 50;
    private static final long PHRASE_MODULUS = 1L << 30;

    // Weights of the 0.75 phrase-to-seed mapping. The two components use
    // opposite orders, and the final non-space byte is excluded.
    private static final int[] PHRASE_WEIGHTS = {
            8521739, 5266711, 3254959, 2011673, 1243273, 768389, 474899, 293507
    };

    record Seed(long first, long second) {}

    private static final Seed STEP = new Seed(FIRST_MULTIPLIER, SECOND_MULTIPLIER);
    private static final Seed BLOCK_JUMP = multiplierForPowerOfTwo(BLOCK_SHIFT);
    private static final Seed STREAM_JUMP = multiplierForPowerOfTwo(STREAM_SHIFT);

    private final Seed[] initial;
    private final Seed[] block;
    private final Seed[] current;
    private final boolean[] antithetic;
    private int active;

    MathRandomStreams() {
        initial = new Seed[STREAM_COUNT];
        block = new Seed[STREAM_COUNT];
        current = new Seed[STREAM_COUNT];
        antithetic = new boolean[STREAM_COUNT];
        reseed(new Seed(1234567890, 123456789));
    }

    MathRandomStreams(MathRandomStreams source) {
        initial = source.initial.clone();
        block = source.block.clone();
        current = source.current.clone();
        antithetic = source.antithetic.clone();
        active = source.active;
    }

    void reseed(Seed startingSeed) {
        Seed seed = startingSeed;
        for (int stream = 0; stream < STREAM_COUNT; stream++) {
            initial[stream] = seed;
            block[stream] = seed;
            current[stream] = seed;
            seed = multiply(seed, STREAM_JUMP);
        }
    }

    static Seed seedFromPhrase(byte[] bytes) {
        long first = 1234567890;
        long second = 123456789;
        int length = 0;
        while (length < bytes.length && bytes[length] != 0) {
            length++;
        }
        while (length > 0 && bytes[length - 1] == ' ') {
            length--;
        }
        for (int i = 0; i + 1 < length; i++) {
            int lane = i % PHRASE_WEIGHTS.length;
            first = (first + (long) bytes[i] * PHRASE_WEIGHTS[lane]) % PHRASE_MODULUS;
            second = (second + (long) bytes[i] * PHRASE_WEIGHTS[PHRASE_WEIGHTS.length - 1 - lane])
                    % PHRASE_MODULUS;
        }
        return new Seed(first, second);
    }

    Seed seed() {
        return current[active];
    }

    int streamNumber() {
        return active + 1;
    }

    int selectStream(long number) {
        int previous = streamNumber();
        active = (int) number - 1;
        return previous;
    }

    void setAntithetic(boolean enabled) {
        antithetic[active] = enabled;
    }

    void initialize(long mode) {
        if (mode == -1) {
            block[active] = initial[active];
        } else if (mode == 1) {
            block[active] = multiply(block[active], BLOCK_JUMP);
        }
        current[active] = block[active];
    }

    void advance(long exponent) {
        Seed next = multiply(seed(), multiplierForPowerOfTwo(exponent));
        initial[active] = next;
        block[active] = next;
        current[active] = next;
    }

    long nextInteger() {
        Seed old = seed();
        Seed next = multiply(old, STEP);
        current[active] = next;
        long value = next.first() - next.second();
        if (value <= 0) {
            value += UNIFORM_CARDINALITY;
        }
        return antithetic[active] ? FIRST_MODULUS - value : value;
    }

    double nextUniform() {
        return nextInteger() / (double) FIRST_MODULUS;
    }

    long nextInclusive(long low, long high) {
        if (low == high) {
            return low;
        }
        long width = high - low + 1;
        long limit = (UNIFORM_CARDINALITY / width) * width;
        long outcome;
        do {
            outcome = nextInteger() - 1;
        } while (outcome >= limit);
        return low + outcome % width;
    }

    private static Seed multiplierForPowerOfTwo(long exponent) {
        // Each prime modulus has a nonzero cycle, so powers can be reduced
        // modulo the respective cycle before exponentiation.
        return new Seed(
                power(FIRST_MULTIPLIER, power(2, exponent, FIRST_MODULUS - 1), FIRST_MODULUS),
                power(SECOND_MULTIPLIER, power(2, exponent, SECOND_MODULUS - 1), SECOND_MODULUS));
    }

    private static long power(long base, long exponent, long modulus) {
        long result = 1;
        for (long remaining = exponent; remaining != 0; remaining >>>= 1) {
            if ((remaining & 1) != 0) {
                result = result * base % modulus;
            }
            base = base * base % modulus;
        }
        return result;
    }

    private static Seed multiply(Seed seed, Seed factor) {
        return new Seed(
                Math.floorMod(seed.first() * factor.first(), FIRST_MODULUS),
                Math.floorMod(seed.second() * factor.second(), SECOND_MODULUS));
    }
}
