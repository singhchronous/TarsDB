package io.tarsdb.common.protocol;

/**
 * How a node may answer a read (design 9.4). Only {@link #READ_INDEX} is always linearizable; the others are
 * kept to compare against it and to show, in simulation, when they break.
 */
public enum ReadMode {
    /** design 9.3: the leader confirms it still leads with a heartbeat round, then answers. */
    READ_INDEX,
    /**
     * The leader answers without a round if a majority confirmed it recently, by its own clock. Linearizable
     * only while clocks drift no more than {@code RaftOptions.MAX_CLOCK_DRIFT} and never jump (ADR 0046).
     */
    LEASE,
    /** The leader answers from its own data at once. Not linearizable: it exists to show the stale read. */
    UNSAFE_LOCAL,
    /** Any node answers from its own data. Not linearizable, by design: for clients that accept old data. */
    STALE;

    /** The wire byte, 1 to 4. */
    public int code() {
        return ordinal() + 1;
    }

    public static ReadMode ofCode(int code) {
        ReadMode[] all = values();
        if (code < 1 || code > all.length) {
            throw new IllegalArgumentException("unknown read mode " + code);
        }
        return all[code - 1];
    }
}
