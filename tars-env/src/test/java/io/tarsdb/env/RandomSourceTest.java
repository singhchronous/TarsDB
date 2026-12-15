package io.tarsdb.env;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.LongRange;
import org.junit.jupiter.api.Test;

class RandomSourceTest {

    /** SplitMix64: a tiny, fully deterministic generator, enough to drive the default methods. */
    static final class SplitMix64 implements RandomSource {
        private long state;

        SplitMix64(long seed) {
            this.state = seed;
        }

        @Override
        public long nextLong() {
            long z = (state += 0x9E3779B97F4A7C15L);
            z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
            z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
            return z ^ (z >>> 31);
        }
    }

    @Property
    void boundedValuesStayInRange(@ForAll long seed, @ForAll @LongRange(min = 1) long bound) {
        RandomSource random = new SplitMix64(seed);
        for (int i = 0; i < 20; i++) {
            long v = random.nextLong(bound);
            assertTrue(v >= 0 && v < bound, v + " outside [0, " + bound + ")");
        }
    }

    @Property
    void electionTimeoutRangeIsInclusive(@ForAll long seed) {
        // Design 8.2: the election timeout is random in 50 to 100 ticks.
        RandomSource random = new SplitMix64(seed);
        for (int i = 0; i < 50; i++) {
            long ticks = random.nextLongBetween(50, 100);
            assertTrue(ticks >= 50 && ticks <= 100);
        }
    }

    @Property
    void doublesAreInUnitInterval(@ForAll long seed) {
        double d = new SplitMix64(seed).nextDouble();
        assertTrue(d >= 0.0 && d < 1.0);
    }

    @Test
    void sameSeedSameSequence() {
        RandomSource a = new SplitMix64(42);
        RandomSource b = new SplitMix64(42);
        for (int i = 0; i < 1_000; i++) {
            assertEquals(a.nextLongBetween(50, 100), b.nextLongBetween(50, 100));
        }
    }

    @Test
    void roughlyUniform() {
        RandomSource random = new SplitMix64(7);
        int[] counts = new int[10];
        for (int i = 0; i < 100_000; i++) {
            counts[random.nextInt(10)]++;
        }
        for (int c : counts) {
            assertTrue(c > 9_000 && c < 11_000, "bucket count " + c);
        }
    }

    @Test
    void rejectsNonPositiveBound() {
        assertThrows(IllegalArgumentException.class, () -> new SplitMix64(1).nextLong(0));
    }
}
