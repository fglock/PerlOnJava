package org.perlonjava.runtime.perlmodule;

import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.runtimetypes.NameNormalizer;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.ThreadCloneableResource;

import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarUndef;

/**
 * Java port of the MT19937 XS functions from Math-Random-MT 1.17.
 * Copyright (C) 1997-2002 Makoto Matsumoto and Takuji Nishimura.
 * Copyright 2001 Abhijit Menon-Sen.
 * See Math/Random/MT-LICENSE.txt in the Perl library for the BSD license.
 */
public final class MathRandomMT extends PerlModuleBase {
    public static final String XS_VERSION = "1.17";
    private static final String CLASS_NAME = "Math::Random::MT";

    private MathRandomMT() {
        super(CLASS_NAME, false);
    }

    public static void initialize() throws NoSuchMethodException {
        MathRandomMT module = new MathRandomMT();
        module.registerMethod("init", null);
        module.registerMethod("init_seed", null);
        module.registerMethod("setup_array", null);
        module.registerMethod("get_seed", null);
        module.registerMethod("genrand", null);
        module.registerMethod("genirand", null);
        module.registerMethod("DESTROY", null);
    }

    public static RuntimeList init(RuntimeArray args, int ctx) {
        RuntimeScalar referent = new RuntimeScalar(new State());
        referent.blessId = NameNormalizer.getBlessId(CLASS_NAME);
        return referent.createReference().getList();
    }

    public static RuntimeList init_seed(RuntimeArray args, int ctx) {
        State generator = getState(args.get(0));
        generator.seed((int) args.get(1).getLong());
        return new RuntimeList();
    }

    public static RuntimeList setup_array(RuntimeArray args, int ctx) {
        State generator = getState(args.get(0));
        int[] seeds = new int[args.size() - 1];
        for (int i = 0; i < seeds.length; i++) {
            seeds[i] = (int) args.get(i + 1).getLong();
        }
        generator.seed(seeds);
        return new RuntimeList();
    }

    public static RuntimeList get_seed(RuntimeArray args, int ctx) {
        return new RuntimeScalar(Integer.toUnsignedLong(getState(args.get(0)).initialSeed)).getList();
    }

    public static RuntimeList genrand(RuntimeArray args, int ctx) {
        double value = getState(args.get(0)).nextUnsignedWord() / 4294967296.0;
        return new RuntimeScalar(value).getList();
    }

    public static RuntimeList genirand(RuntimeArray args, int ctx) {
        return new RuntimeScalar(getState(args.get(0)).nextUnsignedWord()).getList();
    }

    public static RuntimeList DESTROY(RuntimeArray args, int ctx) {
        // Java owns the state and reclaims it with the referent.
        return new RuntimeList();
    }

    private static State getState(RuntimeScalar object) {
        if (object.value instanceof RuntimeScalar referent && referent.value instanceof State state) {
            return state;
        }
        WarnDie.die(new RuntimeScalar("Expected a Math::Random::MT object"), scalarUndef);
        return null;
    }

    private static final class State implements ThreadCloneableResource {
        private static final int WORD_COUNT = 624;
        private static final int PERIOD_OFFSET = 397;
        private static final int HIGH_BIT = 0x80000000;
        private static final int LOWER_BITS = 0x7fffffff;
        private static final int TWIST_MATRIX = 0x9908b0df;
        private static final int ARRAY_INITIAL_SEED = 19650218;

        private final int[] words;
        private int index;
        private int initialSeed;

        State() {
            words = new int[WORD_COUNT];
        }

        private State(State original) {
            words = original.words.clone();
            index = original.index;
            initialSeed = original.initialSeed;
        }

        @Override
        public Object cloneForThread(ThreadCloneContext context) {
            return new State(this);
        }

        void seed(int seed) {
            initialSeed = seed;
            words[0] = seed;
            for (int i = 1; i < WORD_COUNT; i++) {
                words[i] = 1812433253 * mixSeedWord(words[i - 1]) + i;
            }
            index = WORD_COUNT;
        }

        void seed(int[] seeds) {
            seed(ARRAY_INITIAL_SEED);
            int i = 1;
            int j = 0;
            for (int k = Math.max(WORD_COUNT, seeds.length); k > 0; k--) {
                words[i] = (words[i] ^ (1664525 * mixSeedWord(words[i - 1]))) + seeds[j] + j;
                i = advanceSeedIndex(i);
                j = (j + 1) % seeds.length;
            }
            for (int k = WORD_COUNT - 1; k > 0; k--) {
                words[i] = (words[i] ^ (1566083941 * mixSeedWord(words[i - 1]))) - i;
                i = advanceSeedIndex(i);
            }
            // Array seeding preserves the bootstrap seed for get_seed().
            words[0] = HIGH_BIT;
        }

        private int advanceSeedIndex(int i) {
            if (i + 1 < WORD_COUNT) {
                return i + 1;
            }
            words[0] = words[WORD_COUNT - 1];
            return 1;
        }

        private static int mixSeedWord(int word) {
            return word ^ (word >>> 30);
        }

        long nextUnsignedWord() {
            if (index == WORD_COUNT) {
                twist();
            }
            int word = words[index++];
            word ^= word >>> 11;
            word ^= (word << 7) & 0x9d2c5680;
            word ^= (word << 15) & 0xefc60000;
            word ^= word >>> 18;
            return Integer.toUnsignedLong(word);
        }

        private void twist() {
            for (int i = 0; i < WORD_COUNT; i++) {
                int word = (words[i] & HIGH_BIT) | (words[(i + 1) % WORD_COUNT] & LOWER_BITS);
                int matrix = (word & 1) == 0 ? 0 : TWIST_MATRIX;
                words[i] = words[(i + PERIOD_OFFSET) % WORD_COUNT] ^ (word >>> 1) ^ matrix;
            }
            index = 0;
        }
    }
}
