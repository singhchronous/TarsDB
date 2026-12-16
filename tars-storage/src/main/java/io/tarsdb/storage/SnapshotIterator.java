package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import java.io.IOException;

/**
 * Turns the merged stream of every version of every key into what a user sees at one moment (ADR 0029).
 *
 * <p>The merged stream is in internal-key order: by user key, and within a key, newest version first. For
 * each user key the scan looks at the first version with a sequence number no later than the snapshot:
 *
 * <ul>
 *   <li>a PUT: that is the key's value; older versions are skipped;
 *   <li>a DELETE: the key is dead at the snapshot; it and all its older versions are skipped.
 * </ul>
 *
 * <p>Versions newer than the snapshot are ignored. They were written after the scan began.
 */
final class SnapshotIterator implements KvIterator {

    private final InternalIterator merged;
    private final long snapshot;
    private Bytes key; // null when not on a key
    private Bytes value;

    SnapshotIterator(InternalIterator merged, long snapshot) {
        this.merged = merged;
        this.snapshot = snapshot;
    }

    @Override
    public void seekToFirst() throws IOException {
        merged.seekToFirst();
        findNextLive(null);
    }

    @Override
    public void seek(Bytes target) throws IOException {
        // The first version of target no newer than the snapshot: newer ones sort before it.
        merged.seek(new InternalKey(target, snapshot, ValueType.PUT));
        findNextLive(null);
    }

    @Override
    public boolean isValid() {
        return key != null;
    }

    @Override
    public Bytes key() {
        requireValid();
        return key;
    }

    @Override
    public Bytes value() {
        requireValid();
        return value;
    }

    @Override
    public void next() throws IOException {
        requireValid();
        findNextLive(key);
    }

    /** Moves to the next user key, after {@code skip}, whose visible version is a value. */
    private void findNextLive(Bytes skip) throws IOException {
        key = null;
        value = null;
        while (merged.isValid()) {
            InternalKey candidate = merged.key();
            if (candidate.sequence() > snapshot || candidate.userKey().equals(skip)) {
                merged.next(); // written after the snapshot, or an older version of a key already decided
                continue;
            }
            skip = candidate.userKey(); // this version decides the key; skip its older versions after
            if (candidate.type() == ValueType.PUT) {
                key = candidate.userKey();
                value = merged.value();
                return;
            }
            merged.next(); // a tombstone: the key is dead at the snapshot
        }
    }

    private void requireValid() {
        if (key == null) {
            throw new IllegalStateException("the iterator is not on a key");
        }
    }
}
