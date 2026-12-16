package io.tarsdb.storage;

/**
 * Whether background work is keeping up, as the engine reports it to whoever applies writes (design 6.11).
 *
 * <p>The engine never refuses a write: under Raft the entry is already committed and must be applied. It
 * says how far behind flushing and compaction are, and the caller holds writes back. Client replies then
 * wait, which slows clients down naturally.
 */
public enum WriteStall {
    /** Keep going. */
    NONE,
    /**
     * Level 0 has reached the slowdown threshold: delay each write by {@link #SLOWDOWN_DELAY_MICROS}, so
     * compaction gets time without writes stopping outright.
     */
    SLOWDOWN,
    /**
     * Level 0 has reached the stop threshold, or more than two frozen memtables are waiting: apply no writes
     * until the engine reports a lower level.
     */
    STOP;

    /** How long to hold each write back while slowed down: 1 ms, as LevelDB does (ADR 0034). */
    public static final long SLOWDOWN_DELAY_MICROS = 1000;
}
