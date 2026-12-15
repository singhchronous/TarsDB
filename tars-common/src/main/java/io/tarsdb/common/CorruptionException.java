package io.tarsdb.common;

/**
 * Stored data that was durably written is damaged, so the node must stop.
 *
 * <p>Design sections 3.3 (guarantee G5) and 17.5: corruption is a distinct exception that stops the node
 * rather than letting it serve or replicate bad data. It is unchecked on purpose: no code path should catch
 * it and carry on. Only the top of the node (or the simulator, which records it as a crashed node) handles
 * it.
 *
 * <p>Not every bad checksum is corruption. A bad record at the very end of the Raft log, with nothing after
 * it, is a torn write from a crash and is safely truncated (design 7.8). That case is handled by the log
 * reader and never becomes this exception.
 */
public final class CorruptionException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public CorruptionException(String message) {
        super(message);
    }

    public CorruptionException(String message, Throwable cause) {
        super(message, cause);
    }
}
