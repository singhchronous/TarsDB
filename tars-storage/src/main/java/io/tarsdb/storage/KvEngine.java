package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import java.io.IOException;
import java.util.Optional;

/**
 * The storage engine as the rest of the system sees it (design 6.1).
 *
 * <p>Reads may touch SSTables on disk, so they can fail with {@link IOException}; damage found while reading
 * is a {@link io.tarsdb.common.CorruptionException}. Checkpoints for snapshots are {@link
 * LsmEngine#checkpoint}.
 */
public interface KvEngine extends AutoCloseable {

    /**
     * Applies {@code batch} atomically at {@code sequence}, which must be larger than every earlier one.
     * Under Raft the sequence is the log index of the command (design 6.2).
     */
    void write(WriteBatch batch, long sequence);

    /** The current value of {@code key}, or empty if it is absent or deleted. */
    Optional<Bytes> get(Bytes key) throws IOException;

    /** An ordered scan of the live keys as they are now (ADR 0029). */
    KvIterator iterator();

    /** The sequence of the last batch written, including any recovered at open; 0 if none. */
    long lastSequence();

    /** Every write up to this sequence is in SSTables (design 6.1). Under Raft, replay starts after it. */
    long flushedSequence();

    @Override
    void close() throws IOException;
}
