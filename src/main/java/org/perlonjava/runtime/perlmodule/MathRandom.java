package org.perlonjava.runtime.perlmodule;

import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeContextType;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.ThreadCloneableResource;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.ThreadLocalRandom;

import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarUndef;

/** Java provider for the Math::Random 0.75 Perl wrappers. */
public final class MathRandom extends PerlModuleBase {
    public static final String XS_VERSION = "0.75";
    private static final String STATE = "Math::Random::__java_state";

    private MathRandom() {
        super("Math::Random", false);
    }

    public static void initialize() throws NoSuchMethodException {
        MathRandom module = new MathRandom();
        module.registerMethod("get_seed", null);
        module.registerMethod("genbet", null);
        module.registerMethod("genchi", null);
        module.registerMethod("genexp", null);
        module.registerMethod("genf", null);
        module.registerMethod("gengam", null);
        module.registerMethod("psetmn", null);
        module.registerMethod("pgenmn", "");
        module.registerMethod("rspriw", null);
        module.registerMethod("rsprfw", null);
        module.registerMethod("svprfw", null);
        module.registerMethod("pgnmul", null);
        module.registerMethod("gvpriw", null);
        module.registerMethod("gennch", null);
        module.registerMethod("gennf", null);
        module.registerMethod("gennor", null);
        module.registerMethod("pgnprm", "$");
        module.registerMethod("genunf", null);
        module.registerMethod("ignpoi", null);
        module.registerMethod("ignuin", null);
        module.registerMethod("ignnbn", null);
        module.registerMethod("ignbin", null);
        module.registerMethod("phrtsd", "$");
        module.registerMethod("random_get_seed", "");
        module.registerMethod("salfph", "$");
        module.registerMethod("setall", "$$");
        module.registerMethod("random_advance_state", null);
        module.registerMethod("random_init_generator", null);
        module.registerMethod("random_set_antithetic", null);
        module.registerMethod("random_get_generator_num", null);
        module.registerMethod("random_set_generator_num", null);
        module.registerMethod("random_integer", null);
        module.registerMethod("gvprfw", null);

        RuntimeScalar state = GlobalVariable.getGlobalVariable(STATE);
        if (!(state.value instanceof State)) {
            state.set(new RuntimeScalar(new State()));
        }
    }

    public static RuntimeList get_seed(RuntimeArray args, int ctx) {
        return integer(ThreadLocalRandom.current().nextInt(1 << 30));
    }

    public static RuntimeList random_get_seed(RuntimeArray args, int ctx) {
        return seedResult(state().streams.seed(), ctx);
    }

    public static RuntimeList phrtsd(RuntimeArray args, int ctx) {
        return seedResult(phraseSeed(args.get(0)), ctx);
    }

    public static RuntimeList salfph(RuntimeArray args, int ctx) {
        state().streams.reseed(phraseSeed(args.get(0)));
        return new RuntimeList();
    }

    public static RuntimeList setall(RuntimeArray args, int ctx) {
        long first = args.get(0).getLong();
        long second = args.get(1).getLong();
        if (first < 1 || first >= MathRandomStreams.FIRST_MODULUS
                || second < 1 || second >= MathRandomStreams.SECOND_MODULUS) {
            return error("Math::Random seeds are outside their supported range");
        }
        state().streams.reseed(new MathRandomStreams.Seed(first, second));
        return new RuntimeList();
    }

    public static RuntimeList random_integer(RuntimeArray args, int ctx) {
        return integer(state().streams.nextInteger());
    }

    public static RuntimeList random_get_generator_num(RuntimeArray args, int ctx) {
        return integer(state().streams.streamNumber());
    }

    public static RuntimeList random_set_generator_num(RuntimeArray args, int ctx) {
        long stream = args.get(0).getLong();
        if (stream < 1 || stream > 32) {
            return error("incorrect value for 'g'; must be 1 <= g <= 32");
        }
        return integer(state().streams.selectStream(stream));
    }

    public static RuntimeList random_advance_state(RuntimeArray args, int ctx) {
        long exponent = args.get(0).getLong();
        if (exponent < 0) {
            return error("incorrect value for k; must be >=0");
        }
        state().streams.advance(exponent);
        return new RuntimeList();
    }

    public static RuntimeList random_init_generator(RuntimeArray args, int ctx) {
        long mode = args.get(0).getLong();
        if (mode < -1 || mode > 1) {
            return error("incorrect value for isdtyp; must be -1, 0, or 1");
        }
        state().streams.initialize(mode);
        return new RuntimeList();
    }

    public static RuntimeList random_set_antithetic(RuntimeArray args, int ctx) {
        state().streams.setAntithetic(args.get(0).getLong() != 0);
        return new RuntimeList();
    }

    public static RuntimeList genunf(RuntimeArray args, int ctx) {
        double low = args.get(0).getDouble();
        double high = args.get(1).getDouble();
        return number(low + (high - low) * state().streams.nextUniform());
    }

    public static RuntimeList ignuin(RuntimeArray args, int ctx) {
        long low = args.get(0).getLong();
        long high = args.get(1).getLong();
        long range = high - low;
        if (high < low || range < 0 || range > MathRandomStreams.FIRST_MODULUS - 2) {
            return error("random_uniform_integer: invalid range");
        }
        return integer(state().streams.nextInclusive(low, high));
    }

    public static RuntimeList gennor(RuntimeArray args, int ctx) {
        return number(state().distributions.normal(args.get(0).getDouble(), args.get(1).getDouble()));
    }

    public static RuntimeList genexp(RuntimeArray args, int ctx) {
        return number(state().distributions.exponential(args.get(0).getDouble()));
    }

    public static RuntimeList gengam(RuntimeArray args, int ctx) {
        return number(state().distributions.gamma(args.get(0).getDouble(), args.get(1).getDouble()));
    }

    public static RuntimeList genbet(RuntimeArray args, int ctx) {
        return number(state().distributions.beta(args.get(0).getDouble(), args.get(1).getDouble()));
    }

    public static RuntimeList genchi(RuntimeArray args, int ctx) {
        return number(state().distributions.chiSquare(args.get(0).getDouble()));
    }

    public static RuntimeList gennch(RuntimeArray args, int ctx) {
        return number(state().distributions.noncentralChiSquare(args.get(0).getDouble(), args.get(1).getDouble()));
    }

    public static RuntimeList genf(RuntimeArray args, int ctx) {
        return number(state().distributions.f(args.get(0).getDouble(), args.get(1).getDouble()));
    }

    public static RuntimeList gennf(RuntimeArray args, int ctx) {
        return number(state().distributions.noncentralF(
                args.get(0).getDouble(), args.get(1).getDouble(), args.get(2).getDouble()));
    }

    public static RuntimeList ignbin(RuntimeArray args, int ctx) {
        return integer(state().distributions.binomial(args.get(0).getLong(), args.get(1).getDouble()));
    }

    public static RuntimeList ignnbn(RuntimeArray args, int ctx) {
        return integer(state().distributions.negativeBinomial(args.get(0).getLong(), args.get(1).getDouble()));
    }

    public static RuntimeList ignpoi(RuntimeArray args, int ctx) {
        return integer(state().distributions.poisson(args.get(0).getDouble()));
    }

    public static RuntimeList rspriw(RuntimeArray args, int ctx) {
        long size = args.get(0).getLong();
        if (size < 0 || size > Integer.MAX_VALUE - 8) {
            return integer(0);
        }
        state().reserveIntegers((int) size);
        return integer(1);
    }

    public static RuntimeList rsprfw(RuntimeArray args, int ctx) {
        long size = args.get(0).getLong();
        if (size < 0 || size > Integer.MAX_VALUE - 8) {
            return integer(0);
        }
        State state = state();
        if (state.reals.length < size) {
            state.reals = Arrays.copyOf(state.reals, (int) size);
        }
        return integer(1);
    }

    public static RuntimeList gvpriw(RuntimeArray args, int ctx) {
        return integer(state().integers[Math.toIntExact(args.get(0).getLong())]);
    }

    public static RuntimeList gvprfw(RuntimeArray args, int ctx) {
        return number(state().reals[Math.toIntExact(args.get(0).getLong())]);
    }

    public static RuntimeList svprfw(RuntimeArray args, int ctx) {
        state().reals[Math.toIntExact(args.get(0).getLong())] = args.get(1).getDouble();
        return new RuntimeList();
    }

    public static RuntimeList pgnprm(RuntimeArray args, int ctx) {
        int length = Math.toIntExact(args.get(0).getLong());
        State state = state();
        state.reserveIntegers(length);
        for (int i = 0; i < length; i++) {
            state.integers[i] = i;
        }
        for (int i = 0; i + 1 < length; i++) {
            int other = (int) state.streams.nextInclusive(i, length - 1);
            long previous = state.integers[i];
            state.integers[i] = state.integers[other];
            state.integers[other] = previous;
        }
        return new RuntimeList();
    }

    public static RuntimeList pgnmul(RuntimeArray args, int ctx) {
        long remaining = args.get(0).getLong();
        int categories = Math.toIntExact(args.get(1).getLong());
        State state = state();
        state.reserveIntegers(categories);
        double total = 1;
        for (int category = 0; category + 1 < categories; category++) {
            double weight = state.reals[category];
            double probability = total > 0 ? Math.clamp(weight / total, 0, 1) : 0;
            long count = state.distributions.binomial(remaining, probability);
            state.integers[category] = count;
            remaining -= count;
            total -= weight;
        }
        state.integers[categories - 1] = remaining;
        return new RuntimeList();
    }

    public static RuntimeList psetmn(RuntimeArray args, int ctx) {
        int dimension = Math.toIntExact(args.get(0).getLong());
        State state = state();
        double[][] factor = new double[dimension][dimension];
        // Cholesky factor of the covariance matrix in the input's lower triangle.
        for (int row = 0; row < dimension; row++) {
            for (int column = 0; column <= row; column++) {
                double value = state.reals[dimension + row * dimension + column];
                for (int k = 0; k < column; k++) {
                    value -= factor[row][k] * factor[column][k];
                }
                if (row == column) {
                    if (!(value > 0) || !Double.isFinite(value)) {
                        return error("random_multivariate_normal: covariance matrix is not positive definite");
                    }
                    factor[row][column] = Math.sqrt(value);
                } else {
                    factor[row][column] = value / factor[column][column];
                }
            }
        }
        state.means = Arrays.copyOf(state.reals, dimension);
        state.factor = factor;
        state.normalWork = new double[dimension];
        return integer(1);
    }

    public static RuntimeList pgenmn(RuntimeArray args, int ctx) {
        State state = state();
        int dimension = state.means.length;
        for (int i = 0; i < dimension; i++) {
            state.normalWork[i] = state.distributions.normal(0, 1);
        }
        for (int row = 0; row < dimension; row++) {
            double value = state.means[row];
            for (int column = 0; column <= row; column++) {
                value += state.factor[row][column] * state.normalWork[column];
            }
            state.reals[row] = value;
        }
        return integer(1);
    }

    private static State state() {
        return (State) GlobalVariable.getGlobalVariable(STATE).value;
    }

    private static MathRandomStreams.Seed phraseSeed(RuntimeScalar input) {
        byte[] bytes = input.toString().getBytes(Utf8.isUtf8(input)
                ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1);
        return MathRandomStreams.seedFromPhrase(bytes);
    }

    private static RuntimeList seedResult(MathRandomStreams.Seed seed, int context) {
        if (context == RuntimeContextType.LIST) {
            return new RuntimeList(new RuntimeScalar(seed.first()), new RuntimeScalar(seed.second()));
        }
        return integer(seed.second());
    }

    private static RuntimeList integer(long value) {
        return new RuntimeScalar(value).getList();
    }

    private static RuntimeList number(double value) {
        return new RuntimeScalar(value).getList();
    }

    private static RuntimeList error(String message) {
        return WarnDie.die(new RuntimeScalar(message), scalarUndef).getList();
    }

    private static final class State implements ThreadCloneableResource {
        final MathRandomStreams streams;
        final MathRandomDistributions distributions;
        long[] integers = new long[0];
        double[] reals = new double[0];
        double[] means = new double[0];
        double[][] factor = new double[0][];
        double[] normalWork = new double[0];

        State() {
            this(new MathRandomStreams());
        }

        private State(MathRandomStreams streams) {
            this.streams = streams;
            distributions = new MathRandomDistributions(streams);
        }

        void reserveIntegers(int length) {
            if (integers.length < length) {
                integers = Arrays.copyOf(integers, length);
            }
        }

        @Override
        public Object cloneForThread(ThreadCloneContext context) {
            State child = new State(new MathRandomStreams(streams));
            child.integers = integers.clone();
            child.reals = reals.clone();
            child.means = means;
            child.factor = factor;
            child.normalWork = normalWork.clone();
            return child;
        }
    }
}
