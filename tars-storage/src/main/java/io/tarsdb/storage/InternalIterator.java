package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import java.io.IOException;

/**
 * A cursor over internal entries in internal-key order: every version of every key, tombstones included.
 *
 * <p>Each source of data has one: a memtable, an SSTable. {@link MergingIterator} combines them into one
 * sorted stream, and {@link SnapshotIterator} turns that into what a user sees: the newest live version of
 * each key.
 */
interface InternalIterator {

    /** True if positioned on an entry. */
    boolean isValid();

    /** The current entry's key. Only while {@link #isValid}. */
    InternalKey key();

    /** The current entry's value. Only while {@link #isValid}. */
    Bytes value();

    /** Moves to the first entry. */
    void seekToFirst() throws IOException;

    /** Moves to the first entry at or after {@code target}. */
    void seek(InternalKey target) throws IOException;

    /** Moves to the next entry. Only while {@link #isValid}. */
    void next() throws IOException;
}
