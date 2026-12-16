package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import java.util.Optional;

/**
 * Walks a memtable by repeated "first entry after this key" lookups, O(log n) per step.
 *
 * <p>A Java iterator over the tree would fail as soon as a write changed the active memtable. A lookup
 * that starts from the current key cannot be disturbed: new entries simply appear or not, and the scan above
 * hides any newer than its snapshot (ADR 0029).
 */
final class MemtableIterator implements InternalIterator {

    private final Memtable memtable;
    private Optional<Entry> current = Optional.empty();

    MemtableIterator(Memtable memtable) {
        this.memtable = memtable;
    }

    @Override
    public boolean isValid() {
        return current.isPresent();
    }

    @Override
    public InternalKey key() {
        return current.orElseThrow().key();
    }

    @Override
    public Bytes value() {
        return current.orElseThrow().value();
    }

    @Override
    public void seekToFirst() {
        current = memtable.first();
    }

    @Override
    public void seek(InternalKey target) {
        current = memtable.ceiling(target);
    }

    @Override
    public void next() {
        current = memtable.higher(current.orElseThrow().key());
    }
}
