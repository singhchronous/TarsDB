package io.tarsdb.env;

/**
 * The node's local clock (design 5.2).
 *
 * <p>The value is <em>monotonic local time</em>, like {@code System.nanoTime()}: it only ever increases
 * while the process runs, and has no fixed relation to the date or to other nodes' clocks. It is used for
 * timeouts and latency measurement only.
 *
 * <p>Raft's safety never depends on this clock (design 3.4). In the simulator it can run fast or slow, or
 * jump forward, so that the tests prove it.
 */
public interface Clock {

    /** Current local time in nanoseconds. Only differences between two readings are meaningful. */
    long nanoTime();
}
