package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import java.util.Optional;

/**
 * A sorted in-memory map from internal key to value: the newest writes, not yet in any SSTable (design 6.3).
 *
 * <p>Only the event loop writes to it, so it needs no locking. Once frozen it is never written again, and a
 * flush task may then read it from a background thread while the event loop reads it too: reads alone need
 * no locking either. Version 1 is {@link TreeMemtable}; milestone 9
 * adds an off-heap skip list behind this same interface, and the two are measured against each other.
 */
public interface Memtable {

    /** Adds every operation of {@code batch} at {@code sequence}. */
    void apply(WriteBatch batch, long sequence);

    /** The newest version of {@code userKey} held here. */
    Lookup get(Bytes userKey);

    /**
     * Roughly how much memory the entries take. When it passes the limit (16 MiB by default) the memtable is
     * frozen and flushed to an SSTable (design 6.3).
     */
    long approximateBytes();

    /** Number of entries, counting every version of every key. */
    int entryCount();

    /** The first entry at or after {@code key} in internal-key order. */
    Optional<Entry> ceiling(InternalKey key);

    /**
     * The first entry strictly after {@code key}. Scans step with this rather than with a Java iterator, so
     * a scan stays valid while new writes arrive in the active memtable (ADR 0029).
     */
    Optional<Entry> higher(InternalKey key);

    /** The smallest entry, if any. */
    Optional<Entry> first();
}
