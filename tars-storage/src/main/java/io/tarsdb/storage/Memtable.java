package io.tarsdb.storage;

import io.tarsdb.common.Bytes;

/**
 * A sorted in-memory map from internal key to value: the newest writes, not yet in any SSTable (design 6.3).
 *
 * <p>Only the event loop writes to it, so it needs no locking. Version 1 is {@link TreeMemtable}; milestone 9
 * adds an off-heap skip list behind this same interface, and the two are measured against each other.
 */
public interface Memtable {

    /** Adds every operation of {@code batch} at {@code sequence}. */
    void apply(WriteBatch batch, long sequence);

    /** The newest version of {@code userKey} held here. */
    Lookup get(Bytes userKey);

    /**
     * Roughly how much memory the entries take. When it passes the limit (16 MiB by default) the memtable is
     * frozen and flushed to an SSTable (milestone 2).
     */
    long approximateBytes();

    /** Number of entries, counting every version of every key. */
    int entryCount();
}
