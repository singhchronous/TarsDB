package io.tarsdb.sim;

import io.tarsdb.env.RandomSource;
import java.nio.charset.StandardCharsets;

/**
 * A small, fast, seeded random number generator: SplitMix64 (Steele, Lea and Flood, 2014).
 *
 * <p>Every random choice in a simulation comes from generators derived from one seed (design 12.1), so the
 * same seed always replays the same run. {@link #fork} derives an independent stream for each part of the
 * simulation (disk, workload, faults). Forks depend only on the seed and the stream's name, not on how many
 * numbers other streams have drawn, so adding one random call to the disk code does not change what the
 * workload sees, and old seeds keep reproducing mostly the same scenarios.
 */
public final class SplitMix64 implements RandomSource {

    private static final long GOLDEN_GAMMA = 0x9E3779B97F4A7C15L;

    private final long seed;
    private long state;

    public SplitMix64(long seed) {
        this.seed = seed;
        this.state = seed;
    }

    @Override
    public long nextLong() {
        state += GOLDEN_GAMMA;
        return mix(state);
    }

    /** An independent generator for the stream called {@code name}, derived from this one's seed. */
    public SplitMix64 fork(String name) {
        long hash = 0xCBF29CE484222325L; // FNV-1a, a fixed, documented hash: same on every JVM
        for (byte b : name.getBytes(StandardCharsets.UTF_8)) {
            hash = (hash ^ (b & 0xFF)) * 0x100000001B3L;
        }
        return new SplitMix64(mix(seed ^ hash));
    }

    /** The SplitMix64 finaliser: scrambles the bits of {@code z} so nearby inputs give unrelated outputs. */
    static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
