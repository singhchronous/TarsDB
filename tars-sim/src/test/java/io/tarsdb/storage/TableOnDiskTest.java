package io.tarsdb.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.env.Storage;
import io.tarsdb.sim.SimDisk;
import io.tarsdb.sim.SplitMix64;
import io.tarsdb.sim.Trace;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Assume;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;

/**
 * Whole SSTables written to and read from the simulated disk (design 6.5, 6.6). In package {@code
 * io.tarsdb.storage} to reach the engine's internal classes; in this module for the simulated disk.
 */
class TableOnDiskTest {

    @Provide
    Arbitrary<List<Entry>> entries() {
        Arbitrary<Entry> entry = Combinators.combine(
                        Arbitraries.strings()
                                .withChars('a', 'b', 'c')
                                .ofMinLength(1)
                                .ofMaxLength(5),
                        Arbitraries.longs().between(1, 1_000),
                        Arbitraries.of(ValueType.class),
                        Arbitraries.strings().ofMaxLength(60))
                .as((key, sequence, type, value) -> new Entry(
                        new InternalKey(Bytes.ofUtf8(key), sequence, type),
                        type == ValueType.DELETE ? Bytes.EMPTY : Bytes.ofUtf8(value)));
        return entry.list().ofMinSize(1).ofMaxSize(300).map(TableOnDiskTest::sortAndDedupe);
    }

    private static List<Entry> sortAndDedupe(List<Entry> entries) {
        TreeMap<String, Entry> byVersion = new TreeMap<>();
        for (Entry entry : entries) {
            byVersion.putIfAbsent(entry.key().userKey() + "@" + entry.key().sequence(), entry);
        }
        TreeMap<InternalKey, Entry> sorted = new TreeMap<>();
        byVersion.values().forEach(e -> sorted.put(e.key(), e));
        return new ArrayList<>(sorted.values());
    }

    private static SimDisk disk() throws IOException {
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), new Trace());
        disk.createDirectory("t");
        return disk;
    }

    private static FileMeta write(Storage storage, List<Entry> entries, int blockBytes) throws IOException {
        try (Storage.WritableFile file = storage.create("t/" + FileNames.table(1))) {
            TableBuilder builder = new TableBuilder(file, blockBytes);
            for (Entry entry : entries) {
                builder.add(entry.key(), entry.value());
            }
            FileMeta meta = builder.finish(1);
            file.sync(true);
            return meta;
        }
    }

    /** The newest version of each user key, as a point read should report it. */
    private static TreeMap<Bytes, Lookup> newest(List<Entry> entries) {
        TreeMap<Bytes, Lookup> model = new TreeMap<>();
        for (Entry entry : entries) { // internal-key order: newest version of a key comes first
            model.putIfAbsent(
                    entry.key().userKey(),
                    entry.key().type() == ValueType.PUT ? new Lookup.Value(entry.value()) : new Lookup.Tombstone());
        }
        return model;
    }

    @Property(tries = 300)
    void pointReadsReturnTheNewestVersion(
            @ForAll("entries") List<Entry> entries, @ForAll @IntRange(min = 16, max = 512) int blockBytes)
            throws IOException {
        SimDisk disk = disk();
        FileMeta meta = write(disk, entries, blockBytes);
        assertEquals(entries.getFirst().key(), meta.smallest());
        assertEquals(entries.getLast().key(), meta.largest());
        TableCache cache = new TableCache(disk, "t", new BlockCache(1 << 12), 1);
        Table table = cache.get(meta);
        newest(entries).forEach((key, expected) -> {
            try {
                assertEquals(expected, table.get(key));
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        for (String absent : List.of("d", "aaaaaa", "ab0", "")) {
            Bytes key = Bytes.ofUtf8(absent);
            if (!newest(entries).containsKey(key)) {
                // Absent, whether the bloom filter or the index found that out (ADR 0055).
                assertInstanceOf(Lookup.Missing.class, table.get(key));
            }
        }
        assertEquals(entries.size(), table.properties().entries());
    }

    @Property(tries = 300)
    void iteratorWalksEveryEntryAndSeeksCorrectly(
            @ForAll("entries") List<Entry> entries,
            @ForAll @IntRange(min = 16, max = 512) int blockBytes,
            @ForAll @IntRange(min = 1, max = 1_000) int targetSequence)
            throws IOException {
        SimDisk disk = disk();
        FileMeta meta = write(disk, entries, blockBytes);
        // A one-table cache and a tiny block cache: every block read goes through eviction paths.
        TableIterator it = new TableIterator(new TableCache(disk, "t", new BlockCache(64), 1), meta);
        List<Entry> seen = new ArrayList<>();
        for (it.seekToFirst(); it.isValid(); it.next()) {
            seen.add(new Entry(it.key(), it.value()));
        }
        assertEquals(entries, seen);

        for (String user : List.of("a", "b", "bb", "c", "cab", "d")) {
            InternalKey target = new InternalKey(Bytes.ofUtf8(user), targetSequence, ValueType.PUT);
            it.seek(target);
            InternalKey expected = entries.stream()
                    .map(Entry::key)
                    .filter(k -> k.compareTo(target) >= 0)
                    .findFirst()
                    .orElse(null);
            assertEquals(expected, it.isValid() ? it.key() : null);
        }
    }

    /**
     * Every byte of an SSTable is covered by a checksum: flip any single bit, and opening the table plus a
     * full scan reports corruption. Checked for every bit of a small table.
     */
    @Test
    void everyFlippedBitIsDetected() throws IOException {
        List<Entry> entries = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            ValueType type = i % 4 == 3 ? ValueType.DELETE : ValueType.PUT;
            entries.add(new Entry(
                    new InternalKey(Bytes.ofUtf8("key" + (10 + i)), 100 - i, type),
                    type == ValueType.PUT ? Bytes.ofUtf8("value" + i) : Bytes.EMPTY));
        }
        long size = write(disk(), entries, 64).size();
        int detected = 0;
        for (long offset = 0; offset < size; offset++) {
            for (int bit = 0; bit < 8; bit++) {
                SimDisk disk = disk();
                FileMeta meta = write(disk, entries, 64);
                disk.flipBit("t/" + FileNames.table(1), offset, bit);
                try {
                    TableIterator it = new TableIterator(new TableCache(disk, "t", new BlockCache(0), 1), meta);
                    for (it.seekToFirst(); it.isValid(); it.next()) {
                        // read everything
                    }
                    fail("bit " + bit + " of byte " + offset + " flipped without detection");
                } catch (CorruptionException expected) {
                    detected++;
                }
            }
        }
        assertEquals(size * 8, detected);
        assertTrue(size > 200, "the table should have several blocks: " + size + " bytes");
    }

    @Property(tries = 50)
    void aTableWhoseKeysDifferFromTheManifestIsRefused(@ForAll("entries") List<Entry> entries) throws IOException {
        Assume.that(entries.size() > 1);
        SimDisk disk = disk();
        FileMeta meta = write(disk, entries, 128);
        FileMeta wrong = new FileMeta(meta.number(), meta.size(), entries.get(1).key(), meta.largest());
        try {
            new TableCache(disk, "t", new BlockCache(0), 1).get(wrong);
            fail("opened a table whose smallest key differs from the manifest's record");
        } catch (CorruptionException expected) {
            // the file is not the one the manifest meant
        }
    }
}
