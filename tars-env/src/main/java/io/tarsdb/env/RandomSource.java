package io.tarsdb.env;

/**
 * Random numbers for core code (design 5.2 and 5.4).
 *
 * <p>Core code uses randomness for election timeouts (design 8.2) and client backoff jitter (9.6). It must
 * never use {@code Math.random()}, {@code ThreadLocalRandom} or an unseeded {@code java.util.Random}: those
 * produce different numbers on every run, and a simulated failure could not be replayed.
 *
 * <p>An implementation supplies only {@link #nextLong()}. Every other method is defined here, in one place,
 * on top of it. The same sequence of {@code nextLong()} values therefore always produces the same timeouts,
 * whichever implementation supplied them.
 */
public interface RandomSource {

    /** A uniformly distributed 64-bit value. */
    long nextLong();

    /**
     * A uniformly distributed value from 0 (inclusive) to {@code bound} (exclusive).
     *
     * <p>Simply taking {@code nextLong() % bound} would be slightly biased towards small values whenever
     * 2<sup>64</sup> is not a multiple of {@code bound}. Values from the incomplete last "round" are
     * rejected and drawn again instead.
     *
     * @throws IllegalArgumentException if {@code bound} is not positive
     */
    default long nextLong(long bound) {
        if (bound <= 0) {
            throw new IllegalArgumentException("bound must be positive: " + bound);
        }
        long bits;
        long value;
        do {
            bits = nextLong() >>> 1; // 63 uniform bits, so the value is never negative
            value = bits % bound;
        } while (bits - value + (bound - 1) < 0); // overflow means bits fell in the incomplete last round
        return value;
    }

    /** A uniformly distributed value from {@code min} to {@code max}, both inclusive. */
    default long nextLongBetween(long min, long max) {
        if (min > max) {
            throw new IllegalArgumentException("min " + min + " > max " + max);
        }
        return min + nextLong(max - min + 1);
    }

    /** A uniformly distributed value from 0 (inclusive) to {@code bound} (exclusive). */
    default int nextInt(int bound) {
        return (int) nextLong(bound);
    }

    /** A uniformly distributed value from 0.0 (inclusive) to 1.0 (exclusive). */
    default double nextDouble() {
        return (nextLong() >>> 11) * 0x1.0p-53; // the top 53 bits, the precision of a double
    }

    /** True with probability {@code probability}. */
    default boolean chance(double probability) {
        return nextDouble() < probability;
    }
}
