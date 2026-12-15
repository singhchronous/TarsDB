package io.tarsdb.sim;

import java.nio.charset.StandardCharsets;

/**
 * A running hash of everything that happens in a simulation: every event and every disk operation.
 *
 * <p>The determinism check (design 13.4) runs a seed twice and compares the two hashes. Any difference means
 * something non-deterministic has crept into the code. Only the hash is kept, so tracing costs almost
 * nothing.
 */
public final class Trace {

    private long hash = 0xCBF29CE484222325L; // FNV-1a offset basis
    private long count;

    /** Folds one step, described as text, into the hash. */
    public void record(String step) {
        for (byte b : step.getBytes(StandardCharsets.UTF_8)) {
            hash = (hash ^ (b & 0xFF)) * 0x100000001B3L;
        }
        hash = (hash ^ '\n') * 0x100000001B3L;
        count++;
    }

    /** The hash of every step so far. */
    public long hash() {
        return hash;
    }

    /** How many steps have been recorded. */
    public long count() {
        return count;
    }
}
