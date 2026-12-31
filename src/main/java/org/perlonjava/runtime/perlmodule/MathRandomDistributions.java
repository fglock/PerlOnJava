package org.perlonjava.runtime.perlmodule;

/** Distribution transforms over the Math::Random uniform stream. */
final class MathRandomDistributions {
    private static final int CENTRAL_BANDS = 32;
    // Gaussian quantiles at 1/2 + i/64, i = 0..31, then at 1 - 2^-i,
    // i = 7..32. The finite uniform generator cannot reach another band.
    private static final double[] NORMAL_BOUNDARIES = {
            0, 0.039176085503097632, 0.078412412733112183, 0.11776987457909532,
            0.15731068461017067, 0.19709908429431228, 0.23720210932878763, 0.27769043982157676,
            0.3186393639643752, 0.36012989178956939, 0.40225006532172525, 0.44509652498551627,
            0.48877641111466946, 0.53340970624128048, 0.57913216225555597, 0.62609901234642107,
            0.67448975019608171, 0.7245143834923653, 0.77642176114792749, 0.83051087820539915,
            0.88714655901887607, 0.94678175630104555, 1.0099901692495821, 1.0775155670402803,
            1.1503493803760079, 1.2298587592165893, 1.3180108973035367, 1.4177971379962673,
            1.5341205443525459, 1.6759397227734438, 1.8627318674216511, 2.1538746940614559,
            2.4175590162365048, 2.6600674686174597, 2.8856349124267573, 3.0972690781987837,
            3.2971933456919635, 3.4871041041144304, 3.6683292851213229, 3.84193068550191,
            4.0087725941685841, 4.1695693233491058, 4.3249190408260452, 4.4753284246542036,
            4.6212310014992477, 4.7630010342678135, 4.9009642079631925, 5.0354059694639259,
            5.1665781197287526, 5.2947040848545983, 5.4199831749168688, 5.5425940578029387,
            5.6626976174594388, 5.7804393244789338, 5.8959512167395705, 6.0093535655307422,
            6.1207562859719413, 6.2302601379890419,
    };

    private static final double LOG_TWO = Math.log(2);
    private static final double LOG_TWO_PI = Math.log(2 * Math.PI);
    private static final double[] EXPONENTIAL_THRESHOLDS = exponentialThresholds();
    private final MathRandomStreams streams;

    MathRandomDistributions(MathRandomStreams streams) {
        this.streams = streams;
    }

    /**
     * Forsythe's alternating comparisons in equal-probability normal
     * intervals. The first six bits select the sign and a half-normal
     * band. A zero band uses binary subdivision of the upper tail.
     */
    double normal(double mean, double deviation) {
        double selection = streams.nextUniform() * (2 * CENTRAL_BANDS);
        boolean negative = selection >= CENTRAL_BANDS;
        double magnitude = negative ? selection - CENTRAL_BANDS : selection;
        int band = (int) magnitude;
        double fraction = magnitude - band;
        double sample = band == 0 ? normalTail(fraction) : normalCenter(band - 1, fraction);
        return mean + deviation * (negative ? -sample : sample);
    }

    private double normalCenter(int band, double fraction) {
        double lower = NORMAL_BOUNDARIES[band];
        double width = NORMAL_BOUNDARIES[band + 1] - lower;
        double maximum = normalExponent(lower, width);

        // Above the largest exponent, the first comparison will accept
        // every coordinate, so this part of the uniform also locates it.
        while (fraction <= maximum) {
            double offset = streams.nextUniform() * width;
            if (acceptNormalOffset(lower, offset, fraction)) {
                return lower + offset;
            }
            fraction = streams.nextUniform();
        }
        return lower + (fraction - maximum) * width / (1 - maximum);
    }

    private double normalTail(double fraction) {
        int band = CENTRAL_BANDS - 1;
        while (fraction < 0.5) {
            fraction *= 2;
            band++;
        }
        double lower = NORMAL_BOUNDARIES[band];
        double width = NORMAL_BOUNDARIES[band + 1] - lower;
        double offset = (2 * fraction - 1) * width;
        while (!acceptNormalOffset(lower, offset, streams.nextUniform())) {
            offset = streams.nextUniform() * width;
        }
        return lower + offset;
    }

    private boolean acceptNormalOffset(double lower, double offset, double draw) {
        if (draw > normalExponent(lower, offset)) {
            return true;
        }

        // Accept after an even number of decreasing uniforms. The chance
        // of acceptance at a coordinate w is exp(-(lower*w + w*w/2)).
        while (true) {
            double next = streams.nextUniform();
            if (next > draw) {
                return false;
            }
            draw = streams.nextUniform();
            if (draw > next) {
                return true;
            }
        }
    }

    private static double normalExponent(double lower, double offset) {
        return offset * (lower + offset / 2);
    }

    /**
     * Ahrens and Dieter (1972). A geometric number of log(2) intervals
     * is followed by a truncated exponential on the last interval.
     */
    double exponential(double mean) {
        double residual = streams.nextUniform();
        int completeIntervals = 0;
        while (residual <= 0.5) {
            residual *= 2;
            completeIntervals++;
        }
        residual = 2 * residual - 1;
        double base = completeIntervals * LOG_TWO;
        if (residual <= LOG_TWO) {
            return mean * (base + residual);
        }

        // Conditional on the selected Taylor-series term, the residual
        // is the minimum of that many independent uniforms.
        double minimum = streams.nextUniform();
        for (int i = 1; i < EXPONENTIAL_THRESHOLDS.length; i++) {
            minimum = Math.min(minimum, streams.nextUniform());
            if (residual <= EXPONENTIAL_THRESHOLDS[i]) {
                break;
            }
        }
        return mean * (base + LOG_TWO * minimum);
    }

    private static double[] exponentialThresholds() {
        double[] thresholds = new double[16];
        double term = 1;
        double sum = 0;
        for (int i = 0; i < thresholds.length; i++) {
            term *= LOG_TWO / (i + 1);
            sum += term;
            thresholds[i] = sum;
        }
        thresholds[thresholds.length - 1] = 1;
        return thresholds;
    }

    double gamma(double rate, double shape) {
        positiveFinite(rate, "gamma rate");
        return standardGamma(shape) / rate;
    }

    /** Ahrens and Dieter's GD method uses a normal proposal and a Laplace correction. */
    private double standardGamma(double shape) {
        positiveFinite(shape, "gamma shape");
        if (shape < 1) {
            return smallShapeGamma(shape);
        }
        double center = shape - 0.5;
        double scale = Math.sqrt(center);
        double z = normal(0, 1);
        double root = scale + z / 2;
        if (z >= 0) {
            return root * root;
        }
        double draw = streams.nextUniform();
        if ((Math.sqrt(32) - 12 * scale) * draw <= z * z * z) {
            return root * root;
        }

        double logQuotientAtZero = gammaQuotientAtZero(shape, center);
        if (root > 0 && Math.log1p(-draw) <= gammaQuotient(z, scale, center, logQuotientAtZero)) {
            return root * root;
        }

        GammaEnvelope envelope = GammaEnvelope.forShape(shape, scale, center);
        while (true) {
            double laplaceMagnitude = exponential(1);
            double signAndHeight = 2 * streams.nextUniform() - 1;
            double proposal = envelope.center() + Math.copySign(envelope.scale() * laplaceMagnitude, signAndHeight);
            if (proposal <= -0.71874483771719) {
                continue;
            }
            double logQuotient = gammaQuotient(proposal, scale, center, logQuotientAtZero);
            if (logQuotient > 0 && envelope.height() * Math.abs(signAndHeight)
                    <= Math.expm1(logQuotient) * Math.exp(laplaceMagnitude - proposal * proposal / 2)) {
                double accepted = scale + proposal / 2;
                return accepted * accepted;
            }
        }
    }

    /** GS uses a power-law envelope below one and an exponential envelope above one. */
    private double smallShapeGamma(double shape) {
        double envelopeArea = 1 + shape / Math.E;
        while (true) {
            double fraction = envelopeArea * streams.nextUniform();
            if (fraction < 1) {
                double candidate = Math.pow(fraction, 1 / shape);
                if (exponential(1) >= candidate) {
                    return candidate;
                }
            } else {
                double candidate = -Math.log((envelopeArea - fraction) / shape);
                if (exponential(1) >= (1 - shape) * Math.log(candidate)) {
                    return candidate;
                }
            }
        }
    }

    private record GammaEnvelope(double center, double scale, double height) {
        static GammaEnvelope forShape(double shape, double root, double center) {
            if (shape <= 3.686) {
                return new GammaEnvelope(0.463 + root + 0.178 * center,
                        1.235, 0.195 / root - 0.079 + 0.16 * root);
            }
            if (shape <= 13.022) {
                return new GammaEnvelope(1.654 + 0.0076 * center, 1.68 / root + 0.275, 0.062 / root + 0.024);
            }
            return new GammaEnvelope(1.77, 0.75, 0.1515 / root);
        }
    }

    private static double gammaQuotientAtZero(double shape, double center) {
        if (shape < 8) {
            double shifted = shape;
            double shift = 0;
            while (shifted < 16) {
                shift += Math.log(shifted++);
            }
            double logGamma = (shifted - 0.5) * Math.log(shifted) - shifted
                    + LOG_TWO_PI / 2 + stirlingError(shifted) - shift;
            return LOG_TWO_PI / 2 - logGamma - center + center * Math.log(center);
        }

        // Sum the convergent expansion of (1 - x) log(1 - x) + x
        // after removing the leading term that would otherwise cancel 1/2.
        double x = 0.5 / shape;
        double term = 0.25 / shape;
        double total = 0;
        for (int n = 2; ; n++) {
            double next = total + term / (n * (n - 1.0));
            if (next == total) {
                return next - stirlingError(shape);
            }
            total = next;
            term *= x;
        }
    }

    private static double gammaQuotient(double z, double scale, double center, double atZero) {
        double v = z / (2 * scale);
        if (Math.abs(v) > 0.25) {
            return atZero + center * (2 * (Math.log1p(v) - v) + v * v);
        }

        double power = v * v * v;
        double sum = 0;
        for (int n = 3; ; n++) {
            double next = sum + power * (2.0 / n);
            if (next == sum) {
                return atZero + center * next;
            }
            sum = next;
            power *= -v;
        }
    }

    /** Cheng's two rejection regions, BB above one and BC otherwise. */
    double beta(double alpha, double beta) {
        positiveFinite(alpha, "beta alpha");
        positiveFinite(beta, "beta beta");
        double smaller = Math.min(alpha, beta);
        double larger = Math.max(alpha, beta);
        double total = smaller + larger;
        positiveFinite(total, "combined beta shapes");
        boolean central = smaller > 1;
        double first = central ? smaller : larger;
        double second = central ? larger : smaller;
        double logScale = central
                ? Math.sqrt((total - 2) / (2 * first * second - total)) : 1 / second;
        double coefficient = first + 1 / logScale;
        double offset = 1 + first - second;
        double innerCutoff = offset * (0.0138889 + 0.0416667 * second) / (first * logScale - 0.777778);
        double outerCutoff = 0.25 + (0.5 + 0.25 / offset) * second;
        double logFirst = Math.log(first);
        double logSecond = Math.log(second);
        double logTotal = Math.log(total);

        while (true) {
            double u = streams.nextUniform();
            double v = streams.nextUniform();
            double coordinate = u * u * v;
            if (!central && (u < 0.5
                    ? 0.25 * v + coordinate - u * v >= innerCutoff : coordinate >= outerCutoff)) {
                continue;
            }
            double transform = logScale * (Math.log(u) - Math.log1p(-u));
            double logWeighted = logFirst + transform;
            double logHeight = central
                    ? coefficient * transform + total * (logTotal - logSum(logSecond, logWeighted))
                    : total * (logTotal - logSum(logSecond - transform, logFirst));
            if ((!central && u >= 0.5 && coordinate <= 0.25)
                    || logHeight - 2 * LOG_TWO >= Math.log(coordinate)) {
                double difference = logSecond - logWeighted;
                return 1 / (1 + Math.exp(first == alpha ? difference : -difference));
            }
        }
    }

    private static double logSum(double a, double b) {
        double upper = Math.max(a, b);
        return upper + Math.log1p(Math.exp(Math.min(a, b) - upper));
    }

    double chiSquare(double degrees) {
        return 2 * standardGamma(degrees / 2);
    }

    double noncentralChiSquare(double degrees, double noncentrality) {
        double central = degrees == 1 ? 0 : chiSquare(degrees - 1);
        double shifted = normal(Math.sqrt(noncentrality), 1);
        return central + shifted * shifted;
    }

    double f(double numerator, double denominator) {
        return (chiSquare(numerator) / numerator) / (chiSquare(denominator) / denominator);
    }

    double noncentralF(double numerator, double denominator, double noncentrality) {
        return (noncentralChiSquare(numerator, noncentrality) / numerator)
                / (chiSquare(denominator) / denominator);
    }

    long negativeBinomial(long successes, double probability) {
        return poisson(gamma(probability / (1 - probability), successes));
    }

    long poisson(double mean) {
        if (mean < 0 || !Double.isFinite(mean) || mean >= (double) Long.MAX_VALUE) {
            throw new IllegalArgumentException("Poisson mean exceeds the supported integer range");
        }
        return mean < 10 ? poissonInversion(mean) : poissonRejection(mean);
    }

    private long poissonInversion(double mean) {
        double uniform = streams.nextUniform();
        double probability = Math.exp(-mean);
        long value = 0;
        while (uniform > probability) {
            uniform -= probability;
            value++;
            probability *= mean / value;
        }
        return value;
    }

    /** Ahrens and Dieter's PD method using a discretized normal proposal. */
    private long poissonRejection(double mean) {
        double deviation = Math.sqrt(mean);
        double location = mean + deviation * normal(0, 1);
        if (location >= 0) {
            long candidate = (long) location;
            if (candidate >= Math.floor(mean - 1.1484)) {
                return candidate;
            }
            double u = streams.nextUniform();
            double offset = mean - candidate;
            if (6 * mean * mean * u >= offset * offset * offset
                    || (1 - u) * normalBinMass(candidate, mean, deviation) <= Math.exp(logPoisson(candidate, mean))) {
                return candidate;
            }
        }

        while (true) {
            double distance = exponential(1);
            double signAndHeight = 2 * streams.nextUniform() - 1;
            double proposal = 1.8 + Math.copySign(distance, signAndHeight);
            if (proposal <= -0.6744) {
                continue;
            }
            long candidate = (long) (mean + deviation * proposal);
            double correction = Math.exp(logPoisson(candidate, mean)) - normalBinMass(candidate, mean, deviation);
            if (0.1069 / mean * Math.abs(signAndHeight) * Math.exp(-distance) <= correction) {
                return candidate;
            }
        }
    }

    private static double normalBinMass(long count, double mean, double deviation) {
        // Integrate the normal density over the bin using the even
        // Hermite terms in the expansion about its midpoint.
        double x = (count - mean + 0.5) / deviation;
        double square = x * x;
        double inverse = 1 / mean;
        double correction = 1 + inverse * ((square - 1) / 24
                + inverse * (((square - 6) * square + 3) / 1920
                + inverse * ((((square - 15) * square + 45) * square - 15) / 322560)));
        return Math.exp(-square / 2) * correction / (deviation * Math.sqrt(2 * Math.PI));
    }

    long binomial(long trials, double probability) {
        double rare = Math.min(probability, 1 - probability);
        long sample = trials * rare < 30
                ? binomialInversion(trials, rare) : binomialRejection(trials, rare);
        return probability > 0.5 ? trials - sample : sample;
    }

    private long binomialInversion(long trials, double probability) {
        double remaining = streams.nextUniform();
        double mass = Math.pow(1 - probability, trials);
        double odds = probability / (1 - probability);
        long count = 0;
        while (count < trials && remaining > mass) {
            remaining -= mass;
            mass *= (trials - count) * odds / ++count;
        }
        return count;
    }

    /** Kachitvichyanukul and Schmeiser's four-region BTPE envelope. */
    private long binomialRejection(long trials, double probability) {
        double complement = 1 - probability;
        double modePosition = trials * probability + probability;
        long mode = (long) modePosition;
        double center = mode + 0.5;
        double width = Math.floor(2.195 * Math.sqrt(trials * probability * complement) - 4.6 * complement) + 0.5;
        double left = center - width;
        double right = center + width;
        double height = 0.134 + 20.5 / (15.3 + mode);
        double lambdaLeft = tailRate((modePosition - left) / (modePosition - left * probability));
        double lambdaRight = tailRate((right - modePosition) / (right * complement));
        double parallelograms = width * (1 + 2 * height);
        double leftTail = parallelograms + height / lambdaLeft;
        double area = leftTail + height / lambdaRight;
        double modeLogMass = logBinomial(trials, mode, probability);

        while (true) {
            double u = streams.nextUniform() * area;
            double v = streams.nextUniform();
            if (u <= width) {
                return (long) (center - width * v + u);
            }

            long count;
            double envelopeHeight;
            if (u <= parallelograms) {
                double coordinate = left + (u - width) / height;
                count = (long) coordinate;
                envelopeHeight = v * height + 1 - Math.abs(center - coordinate) / width;
                if (envelopeHeight <= 0 || envelopeHeight > 1) {
                    continue;
                }
            } else if (u <= leftTail) {
                count = (long) (left + Math.log(v) / lambdaLeft);
                envelopeHeight = v * (u - parallelograms) * lambdaLeft;
            } else {
                count = (long) (right - Math.log(v) / lambdaRight);
                envelopeHeight = v * (u - leftTail) * lambdaRight;
            }

            if (count >= 0 && count <= trials
                    && Math.log(envelopeHeight) <= logBinomial(trials, count, probability) - modeLogMass) {
                return count;
            }
        }
    }

    private static double tailRate(double slope) {
        return slope * (1 + slope / 2);
    }

    private static double logPoisson(long value, double mean) {
        return value == 0 ? -mean
                : -stirlingError(value) - deviance(value, mean) - (LOG_TWO_PI + Math.log(value)) / 2;
    }

    private static double logBinomial(long trials, long count, double probability) {
        if (count == 0) {
            return trials * Math.log1p(-probability);
        }
        long complement = trials - count;
        if (complement == 0) {
            return trials * Math.log(probability);
        }
        return stirlingError(trials) - stirlingError(count) - stirlingError(complement)
                - deviance(count, trials * probability) - deviance(complement, trials * (1 - probability))
                - (LOG_TWO_PI + Math.log(count) + Math.log((double) complement / trials)) / 2;
    }

    private static double stirlingError(double value) {
        if (value < 16 && value == Math.rint(value)) {
            double logFactorial = 0;
            for (int i = 2; i <= value; i++) {
                logFactorial += Math.log(i);
            }
            return logFactorial - (value + 0.5) * Math.log(value) + value - LOG_TWO_PI / 2;
        }
        double inverse = 1.0 / value;
        double squared = inverse * inverse;
        return inverse * (1.0 / 12 - squared * (1.0 / 360 - squared / 1260));
    }

    // Expand x * log(x / mean) + mean - x around x == mean before subtracting.
    private static double deviance(double value, double mean) {
        double difference = value - mean;
        if (Math.abs(difference) > 0.1 * (value + mean)) {
            return value * Math.log(value / mean) - difference;
        }
        double ratio = difference / (value + mean);
        double squared = ratio * ratio;
        double estimate = difference * ratio;
        double term = 2 * value * ratio;
        for (int k = 3; ; k += 2) {
            term *= squared;
            double next = estimate + term / k;
            if (next == estimate) {
                return next;
            }
            estimate = next;
        }
    }

    private static void positiveFinite(double value, String name) {
        if (!(value > 0) || !Double.isFinite(value)) {
            throw new IllegalArgumentException(name + " must be positive and finite");
        }
    }
}
