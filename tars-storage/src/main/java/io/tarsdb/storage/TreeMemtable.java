package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The version 1 memtable: a red-black tree ({@link TreeMap}) ordered by internal key (design 6.3).
 *
 * <p>Insert and lookup cost O(log n). Because internal keys put the newest version of a user key first,
 * finding a key's current value is one "first entry at or after" search.
 */
public final class TreeMemtable implements Memtable {

    /** Rough per-entry cost beyond the key and value bytes: the sequence, the type and the tree node. */
    private static final int ENTRY_OVERHEAD = 64;

    private final TreeMap<InternalKey, Bytes> entries = new TreeMap<>();
    private long approximateBytes;

    @Override
    public void apply(WriteBatch batch, long sequence) {
        for (WriteBatch.Op op : batch.ops()) {
            switch (op) {
                case WriteBatch.Put put -> insert(new InternalKey(put.key(), sequence, ValueType.PUT), put.value());
                case WriteBatch.Delete delete ->
                    insert(new InternalKey(delete.key(), sequence, ValueType.DELETE), Bytes.EMPTY);
            }
        }
    }

    private void insert(InternalKey key, Bytes value) {
        Bytes previous = entries.put(key, value);
        if (previous != null) {
            throw new IllegalStateException("internal key written twice: " + key);
        }
        approximateBytes += key.userKey().length() + value.length() + ENTRY_OVERHEAD;
    }

    @Override
    public Lookup get(Bytes userKey) {
        Map.Entry<InternalKey, Bytes> newest = entries.ceilingEntry(InternalKey.seekNewest(userKey));
        if (newest == null || !newest.getKey().userKey().equals(userKey)) {
            return new Lookup.Missing();
        }
        return switch (newest.getKey().type()) {
            case PUT -> new Lookup.Value(newest.getValue());
            case DELETE -> new Lookup.Tombstone();
        };
    }

    @Override
    public long approximateBytes() {
        return approximateBytes;
    }

    @Override
    public int entryCount() {
        return entries.size();
    }

    @Override
    public Optional<Entry> ceiling(InternalKey key) {
        return entry(entries.ceilingEntry(key));
    }

    @Override
    public Optional<Entry> higher(InternalKey key) {
        return entry(entries.higherEntry(key));
    }

    @Override
    public Optional<Entry> first() {
        return entry(entries.firstEntry());
    }

    private static Optional<Entry> entry(Map.Entry<InternalKey, Bytes> found) {
        return found == null ? Optional.empty() : Optional.of(new Entry(found.getKey(), found.getValue()));
    }
}
