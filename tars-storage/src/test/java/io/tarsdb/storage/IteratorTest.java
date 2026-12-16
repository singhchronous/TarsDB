package io.tarsdb.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.tarsdb.common.Bytes;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.LongRange;
import org.junit.jupiter.api.Test;

/**
 * A merge of sorted sources is sorted and complete (design 6.7), and a snapshot scan shows exactly the live
 * keys as of its sequence number (ADR 0029). Sources here are memtables; SSTable sources are tested with the
 * simulated disk in tars-sim.
 */
class IteratorTest {

    @Provide
    Arbitrary<List<Entry>> entries() {
        return TestEntries.sorted(150);
    }

    private static List<Memtable> spread(List<Entry> entries, int sources) {
        List<Memtable> memtables = new ArrayList<>();
        for (int i = 0; i < sources; i++) {
            memtables.add(new TreeMemtable());
        }
        int i = 0;
        for (Entry entry : entries) {
            WriteBatch batch = entry.key().type() == ValueType.PUT
                    ? WriteBatch.of(new WriteBatch.Put(entry.key().userKey(), entry.value()))
                    : WriteBatch.of(new WriteBatch.Delete(entry.key().userKey()));
            memtables
                    .get(Math.floorMod(i++ * 7, sources))
                    .apply(batch, entry.key().sequence());
        }
        return memtables;
    }

    private static MergingIterator merge(List<Memtable> memtables) {
        List<InternalIterator> children = new ArrayList<>();
        for (Memtable memtable : memtables) {
            children.add(new MemtableIterator(memtable));
        }
        return new MergingIterator(children);
    }

    @Property
    void mergeYieldsEveryEntryInOrder(
            @ForAll("entries") List<Entry> entries, @ForAll @IntRange(min = 1, max = 6) int sources)
            throws IOException {
        MergingIterator merged = merge(spread(entries, sources));
        List<Entry> seen = new ArrayList<>();
        for (merged.seekToFirst(); merged.isValid(); merged.next()) {
            seen.add(new Entry(merged.key(), merged.value()));
        }
        assertEquals(entries, seen);
    }

    @Property
    void snapshotScanShowsTheLiveKeysAsOfItsSequence(
            @ForAll("entries") List<Entry> entries,
            @ForAll @IntRange(min = 1, max = 6) int sources,
            @ForAll @LongRange(min = 0, max = InternalKey.MAX_SEQUENCE) long snapshot)
            throws IOException {
        // The model: apply every entry with sequence <= snapshot, oldest first.
        List<Entry> byAge = new ArrayList<>(entries);
        byAge.sort((a, b) -> Long.compare(a.key().sequence(), b.key().sequence()));
        TreeMap<Bytes, Bytes> model = new TreeMap<>();
        for (Entry entry : byAge) {
            if (entry.key().sequence() <= snapshot) {
                if (entry.key().type() == ValueType.PUT) {
                    model.put(entry.key().userKey(), entry.value());
                } else {
                    model.remove(entry.key().userKey());
                }
            }
        }
        SnapshotIterator scan = new SnapshotIterator(merge(spread(entries, sources)), snapshot, () -> {});
        TreeMap<Bytes, Bytes> seen = new TreeMap<>();
        List<Bytes> order = new ArrayList<>();
        for (scan.seekToFirst(); scan.isValid(); scan.next()) {
            seen.put(scan.key(), scan.value());
            order.add(scan.key());
        }
        assertEquals(model, seen);
        assertEquals(new ArrayList<>(model.keySet()), order); // each key once, in order

        // Seeking to any key lands on the first live key at or after it.
        for (Bytes key : List.of(Bytes.ofUtf8("a"), Bytes.ofUtf8("b"), Bytes.ofUtf8("bc"), Bytes.ofUtf8("ccc"))) {
            scan.seek(key);
            Map.Entry<Bytes, Bytes> expected = model.ceilingEntry(key);
            assertEquals(expected == null ? null : expected.getKey(), scan.isValid() ? scan.key() : null);
        }
    }

    @Test
    void writesAfterTheSnapshotAreInvisibleEvenMidScan() throws IOException {
        TreeMemtable memtable = new TreeMemtable();
        memtable.apply(WriteBatch.of(new WriteBatch.Put(Bytes.ofUtf8("a"), Bytes.ofUtf8("1"))), 1);
        memtable.apply(WriteBatch.of(new WriteBatch.Put(Bytes.ofUtf8("c"), Bytes.ofUtf8("3"))), 2);
        SnapshotIterator scan = new SnapshotIterator(merge(List.of(memtable)), 2, () -> {});
        scan.seekToFirst();
        assertEquals(Bytes.ofUtf8("a"), scan.key());
        // New writes arrive while the scan is open, both before and after its position.
        memtable.apply(WriteBatch.of(new WriteBatch.Put(Bytes.ofUtf8("b"), Bytes.ofUtf8("new"))), 3);
        memtable.apply(WriteBatch.of(new WriteBatch.Delete(Bytes.ofUtf8("c"))), 4);
        scan.next();
        assertEquals(Bytes.ofUtf8("c"), scan.key());
        assertEquals(Bytes.ofUtf8("3"), scan.value());
        scan.next();
        assertEquals(false, scan.isValid());
    }
}
