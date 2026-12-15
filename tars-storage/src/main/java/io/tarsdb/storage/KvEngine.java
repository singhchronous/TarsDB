package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import java.io.IOException;
import java.util.Optional;

/**
 * The storage engine as the rest of the system sees it (design 6.1).
 *
 * <p>Milestone 1 provides writes and point reads. Ordered scans, checkpoints and the flushed sequence
 * arrive with SSTables (milestones 2 and 3) and snapshots (milestone 7).
 */
public interface KvEngine extends AutoCloseable {

    /**
     * Applies {@code batch} atomically at {@code sequence}, which must be larger than every earlier one.
     * Under Raft the sequence is the log index of the command (design 6.2).
     */
    void write(WriteBatch batch, long sequence);

    /** The current value of {@code key}, or empty if it is absent or deleted. */
    Optional<Bytes> get(Bytes key);

    /** The sequence of the last batch written, including any recovered at open; 0 if none. */
    long lastSequence();

    @Override
    void close() throws IOException;
}
