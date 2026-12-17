package io.tarsdb.sim;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * A running hash of everything that happens in a simulation: every event and every disk operation.
 *
 * <p>The determinism check (design 13.4) runs a seed twice and compares the two hashes. Any difference means
 * something non-deterministic has crept into the code.
 *
 * <p>It also keeps the last {@link #TAIL} steps, for the failure report's event trace around the violation
 * (design 13.6), and can pass every step to a listener, to print a whole run.
 */
public final class Trace {

    /** How many recent steps are kept. */
    public static final int TAIL = 200;

    private long hash = 0xCBF29CE484222325L; // FNV-1a offset basis
    private long count;
    private final String[] recent = new String[TAIL]; // a ring: step n is at n % TAIL
    private Optional<Consumer<String>> listener = Optional.empty();

    /** Folds one step, described as text, into the hash. */
    public void record(String step) {
        for (byte b : step.getBytes(StandardCharsets.UTF_8)) {
            hash = (hash ^ (b & 0xFF)) * 0x100000001B3L;
        }
        hash = (hash ^ '\n') * 0x100000001B3L;
        recent[(int) (count % TAIL)] = step;
        count++;
        if (listener.isPresent()) {
            listener.get().accept(count + " " + step);
        }
    }

    /** Every step from now on also goes to {@code each}, numbered from 1. */
    public void setListener(Consumer<String> each) {
        this.listener = Optional.of(each);
    }

    /** The hash of every step so far. */
    public long hash() {
        return hash;
    }

    /** How many steps have been recorded. */
    public long count() {
        return count;
    }

    /** The last steps, oldest first, each with its number. */
    public List<String> tail() {
        List<String> out = new ArrayList<>();
        for (long n = Math.max(0, count - TAIL); n < count; n++) {
            out.add((n + 1) + " " + recent[(int) (n % TAIL)]);
        }
        return out;
    }
}
