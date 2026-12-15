package io.tarsdb.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.common.Bytes;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Test;

/** The memtable returns the newest version, and tells a delete apart from a key it never saw (design 6.3). */
class TreeMemtableTest {

    private static Bytes b(String text) {
        return Bytes.ofUtf8(text);
    }

    @Test
    void newestVersionWins() {
        TreeMemtable memtable = new TreeMemtable();
        memtable.apply(WriteBatch.of(new WriteBatch.Put(b("k"), b("old"))), 1);
        memtable.apply(WriteBatch.of(new WriteBatch.Put(b("k"), b("new"))), 2);
        assertEquals(new Lookup.Value(b("new")), memtable.get(b("k")));
        assertEquals(2, memtable.entryCount()); // both versions are kept until compaction
    }

    @Test
    void tombstoneIsNotMissing() {
        TreeMemtable memtable = new TreeMemtable();
        memtable.apply(WriteBatch.of(new WriteBatch.Put(b("k"), b("v"))), 1);
        memtable.apply(WriteBatch.of(new WriteBatch.Delete(b("k"))), 2);
        assertEquals(new Lookup.Tombstone(), memtable.get(b("k")));
        assertEquals(new Lookup.Missing(), memtable.get(b("other")));
        assertEquals(new Lookup.Missing(), memtable.get(b("k\0"))); // a longer key is a different key
        assertEquals(new Lookup.Missing(), memtable.get(b("j")));
    }

    @Test
    void sameKeyAtTheSameSequenceIsABug() {
        TreeMemtable memtable = new TreeMemtable();
        memtable.apply(WriteBatch.of(new WriteBatch.Put(b("k"), b("v"))), 1);
        assertThrows(
                IllegalStateException.class,
                () -> memtable.apply(WriteBatch.of(new WriteBatch.Put(b("k"), b("w"))), 1));
    }

    @Test
    void sizeGrowsWithEveryEntry() {
        TreeMemtable memtable = new TreeMemtable();
        memtable.apply(WriteBatch.of(new WriteBatch.Put(b("k"), b("value"))), 1);
        long one = memtable.approximateBytes();
        memtable.apply(WriteBatch.of(new WriteBatch.Delete(b("k"))), 2);
        assertTrue(one > 6 && memtable.approximateBytes() > one);
    }

    @Property
    void agreesWithASimpleMapOverAnyHistory(@ForAll @Size(max = 60) List<@IntRange(max = 1000) Integer> steps) {
        TreeMemtable memtable = new TreeMemtable();
        TreeMap<Bytes, Bytes> model = new TreeMap<>();
        long sequence = 0;
        for (int step : steps) {
            Bytes key = b("key" + step % 6);
            if (step % 4 == 0) {
                memtable.apply(WriteBatch.of(new WriteBatch.Delete(key)), ++sequence);
                model.remove(key);
            } else {
                Bytes value = b("v" + step);
                memtable.apply(WriteBatch.of(new WriteBatch.Put(key, value)), ++sequence);
                model.put(key, value);
            }
        }
        for (int i = 0; i < 6; i++) {
            Bytes key = b("key" + i);
            Lookup lookup = memtable.get(key);
            Optional<Bytes> actual =
                    lookup instanceof Lookup.Value value ? Optional.of(value.value()) : Optional.empty();
            assertEquals(Optional.ofNullable(model.get(key)), actual);
        }
    }
}
