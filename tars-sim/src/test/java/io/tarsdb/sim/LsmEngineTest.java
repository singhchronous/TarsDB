package io.tarsdb.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.env.Storage;
import io.tarsdb.storage.CompactionOptions;
import io.tarsdb.storage.KvIterator;
import io.tarsdb.storage.LsmEngine;
import io.tarsdb.storage.WriteBatch;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * The engine with SSTables on the simulated disk: flush, compaction, reopen, recovery's checks (design 6.3,
 * 6.7, 6.8, 6.10).
 */
class LsmEngineTest {

    private static LsmEngine.Options options(long memtableBytes, long manifestBytes) {
        return new LsmEngine.Options(
                "engine", 4096, memtableBytes, 128, 1 << 12, 2, manifestBytes, CompactionOptions.defaults(), true);
    }

    private static final class Process {
        final SimKernel kernel;
        final LsmEngine engine;

        Process(SimDisk disk, Trace trace, long seed, LsmEngine.Options options) throws IOException {
            kernel = new SimKernel(0, trace);
            engine = LsmEngine.open(
                    disk, new SimTaskRunner(kernel, new SplitMix64(seed), 1_000, 50_000), options, PlantedBugs.none());
        }
    }

    private static Bytes b(String text) {
        return Bytes.ofUtf8(text);
    }

    /** Writes keys k0..k(n-1), overwriting some and deleting every fifth, and returns the model. */
    private static TreeMap<Bytes, Bytes> fill(Process process, int count) {
        TreeMap<Bytes, Bytes> model = new TreeMap<>();
        long sequence = process.engine.lastSequence();
        for (int i = 0; i < count; i++) {
            Bytes key = b("k" + (i % 37));
            WriteBatch batch = i % 5 == 4
                    ? WriteBatch.of(new WriteBatch.Delete(key))
                    : WriteBatch.of(new WriteBatch.Put(key, b("v" + i)));
            process.engine.write(batch, ++sequence);
            if (i % 5 == 4) {
                model.remove(key);
            } else {
                model.put(key, b("v" + i));
            }
            process.kernel.runUntilIdle(); // let flushes finish
        }
        return model;
    }

    private static void assertMatches(LsmEngine engine, TreeMap<Bytes, Bytes> model) throws IOException {
        for (int i = 0; i < 40; i++) {
            Bytes key = b("k" + i);
            assertEquals(Optional.ofNullable(model.get(key)), engine.get(key), "key " + key);
        }
        assertEquals(model, scanAll(engine));
    }

    private static TreeMap<Bytes, Bytes> scanAll(LsmEngine engine) throws IOException {
        TreeMap<Bytes, Bytes> scanned = new TreeMap<>();
        try (KvIterator it = engine.iterator()) {
            for (it.seekToFirst(); it.isValid(); it.next()) {
                scanned.put(it.key(), it.value());
            }
        }
        return scanned;
    }

    /** Tiny levels: level 0 compacts at 2 files, level 1 holds 1 KiB, each level 2x the last, 512-byte files. */
    private static LsmEngine.Options tinyLevels() {
        return new LsmEngine.Options(
                "engine", 4096, 300, 128, 1 << 12, 4, 1 << 20, new CompactionOptions(2, 6, 10, 1024, 2, 512), true);
    }

    private static List<String> tables(SimDisk disk) throws IOException {
        List<String> names = new ArrayList<>();
        for (String name : disk.list("engine")) {
            if (name.endsWith(".sst")) {
                names.add(name);
            }
        }
        return names;
    }

    @Test
    void withoutItsLogTheEngineKeepsExactlyWhatItFlushed() throws IOException {
        // design 6.4, ADR 0007: under Raft the engine has no log; the Raft log replays the rest.
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process first = new Process(disk, trace, 1, options(2 << 10, 64 << 10).withoutWriteAheadLog());
        fill(first, 500);
        assertTrue(disk.list("engine").stream().noneMatch(n -> n.endsWith(".wal")), "no log files expected");
        long flushed = first.engine.flushedSequence();
        assertTrue(flushed > 0 && flushed < 500, "flushed up to " + flushed);
        assertEquals(flushed, first.engine.durableSequence(), "durable means flushed when there is no log");
        disk.crash();

        Process second = new Process(disk, trace, 2, options(2 << 10, 64 << 10).withoutWriteAheadLog());
        assertEquals(flushed, second.engine.lastSequence());
        assertTrue(second.engine.recovery().isEmpty());
        // Exactly the first `flushed` writes survive: the same as a fresh engine given only those.
        Process reference = new Process(
                new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), new Trace()),
                new Trace(),
                3,
                options(2 << 10, 64 << 10).withoutWriteAheadLog());
        assertMatches(second.engine, fill(reference, (int) flushed));
    }

    @Test
    void anEngineWithoutItsLogRefusesADirectoryThatHasOne() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process first = new Process(disk, trace, 1, options(1 << 20, 64 << 10));
        fill(first, 10);
        first.engine.close();
        disk.crash();
        assertThrows(
                CorruptionException.class,
                () -> new Process(disk, trace, 2, options(1 << 20, 64 << 10).withoutWriteAheadLog()));
    }

    @Test
    void compactionMovesDataDownAndKeepsEveryAnswer() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process first = new Process(disk, trace, 1, tinyLevels());
        TreeMap<Bytes, Bytes> model = fill(first, 2_000);
        LsmEngine.Stats stats = first.engine.stats();
        assertTrue(stats.compactions() > 20, "compactions: " + stats);
        assertTrue(stats.droppedVersions() > 0 && stats.droppedTombstones() > 0, "nothing dropped: " + stats);
        List<Integer> perLevel = first.engine.filesPerLevel();
        assertTrue(perLevel.get(0) < 2, "level 0 should have been compacted: " + perLevel);
        assertTrue(perLevel.get(2) + perLevel.get(3) > 0, "nothing reached level 2 or 3: " + perLevel);
        assertFalse(first.engine.backgroundWorkPending(), "quiet engine with work due: " + perLevel);
        // Replaced files are gone from the disk: only live ones remain.
        assertEquals(first.engine.liveTables(), tables(disk).size());
        assertMatches(first.engine, model);
        first.engine.close();
        disk.crash();

        Process second = new Process(disk, trace, 2, tinyLevels());
        assertEquals(perLevel, second.engine.filesPerLevel());
        assertMatches(second.engine, model);
    }

    @Test
    void anOpenScanKeepsCompactedFilesUntilItIsClosed() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process process = new Process(disk, trace, 1, tinyLevels());
        TreeMap<Bytes, Bytes> before = fill(process, 300);
        KvIterator it = process.engine.iterator();
        it.seekToFirst();
        List<String> pinned = tables(disk);

        fill(process, 1_500); // compactions replace every file the scan reads
        assertTrue(process.engine.stats().compactions() > 5);
        assertTrue(tables(disk).containsAll(pinned), "a file an open scan reads was deleted");
        TreeMap<Bytes, Bytes> scanned = new TreeMap<>();
        for (; it.isValid(); it.next()) {
            scanned.put(it.key(), it.value());
        }
        assertEquals(before, scanned, "the scan must see the engine as it was when it began");

        it.close();
        process.kernel.runUntilIdle(); // the deletion task
        assertEquals(process.engine.liveTables(), tables(disk).size(), "replaced files outlived the scan");
        assertThrows(IllegalStateException.class, it::seekToFirst);
    }

    @Test
    void flushedDataIsReadFromSstablesAfterReopening() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process first = new Process(disk, trace, 1, options(400, 1 << 20));
        TreeMap<Bytes, Bytes> model = fill(first, 300);
        assertTrue(first.engine.stats().flushes() > 5, "tiny memtables should have flushed many times");
        assertTrue(first.engine.flushedSequence() > 0);
        assertMatches(first.engine, model);
        long flushed = first.engine.flushedSequence();
        first.engine.close();
        disk.crash();

        Process second = new Process(disk, trace, 2, options(400, 1 << 20));
        assertEquals(flushed, second.engine.flushedSequence());
        assertEquals(300, second.engine.lastSequence());
        // Only writes after the flushed sequence come from the log; the rest come from SSTables.
        assertEquals(300 - flushed, second.engine.recovery().orElseThrow().records());
        assertMatches(second.engine, model);
    }

    @Test
    void oldLogSegmentsAreDeletedOnceFlushed() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process process = new Process(disk, trace, 1, options(400, 1 << 20));
        fill(process, 300);
        long segments =
                disk.list("engine").stream().filter(n -> n.endsWith(".wal")).count();
        assertTrue(segments <= 2, "flushed segments should be gone: " + disk.list("engine"));
    }

    @Test
    void aLargeManifestIsReplacedAndOnlyTheActiveOneRemains() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process first = new Process(disk, trace, 1, options(400, 1)); // every flush starts a new manifest
        TreeMap<Bytes, Bytes> model = fill(first, 200);
        List<String> manifests = new ArrayList<>();
        for (String name : disk.list("engine")) {
            if (name.startsWith("MANIFEST-")) {
                manifests.add(name);
            }
        }
        assertEquals(1, manifests.size(), "old manifests should be deleted: " + disk.list("engine"));
        assertEquals(manifests.getFirst() + "\n", read(disk, "engine/CURRENT"));
        first.engine.close();
        disk.crash();
        assertMatches(new Process(disk, trace, 2, options(400, 1)).engine, model);
    }

    @Test
    void orphanFilesAreDeletedAtOpen() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process first = new Process(disk, trace, 1, options(400, 1 << 20));
        TreeMap<Bytes, Bytes> model = fill(first, 100);
        first.engine.close();
        // A crash mid-flush leaves a file no manifest names; a crash mid-switch leaves a temporary file.
        for (String name : List.of("engine/999999.sst", "engine/CURRENT.tmp", "engine/MANIFEST-999998")) {
            try (Storage.WritableFile file = disk.create(name)) {
                file.write(new byte[] {1, 2, 3});
            }
        }
        disk.syncDirectory("engine");
        disk.crash();

        Process second = new Process(disk, trace, 2, options(400, 1 << 20));
        assertFalse(disk.exists("engine/999999.sst"));
        assertFalse(disk.exists("engine/CURRENT.tmp"));
        assertFalse(disk.exists("engine/MANIFEST-999998"));
        assertTrue(second.engine.openNotes().contains("deleted orphan 999999.sst"));
        assertMatches(second.engine, model);
    }

    @Test
    void dataFilesWithoutCurrentRefuseToStart() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process first = new Process(disk, trace, 1, options(400, 1 << 20));
        fill(first, 100);
        first.engine.close();
        disk.delete("engine/CURRENT");
        disk.syncDirectory("engine");
        disk.crash();
        assertThrows(CorruptionException.class, () -> new Process(disk, trace, 2, options(400, 1 << 20)));
    }

    @Test
    void aMissingLiveSstableRefusesToStart() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process first = new Process(disk, trace, 1, options(400, 1 << 20));
        fill(first, 100);
        first.engine.close();
        String table = disk.list("engine").stream()
                .filter(n -> n.endsWith(".sst"))
                .findFirst()
                .orElseThrow();
        disk.delete("engine/" + table);
        disk.syncDirectory("engine");
        disk.crash();
        CorruptionException e =
                assertThrows(CorruptionException.class, () -> new Process(disk, trace, 2, options(400, 1 << 20)));
        assertTrue(e.getMessage().contains("missing"), e.getMessage());
    }

    @Test
    void aScanIgnoresWritesMadeAfterItBegan() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process process = new Process(disk, trace, 1, options(400, 1 << 20));
        TreeMap<Bytes, Bytes> model = fill(process, 120);
        KvIterator it = process.engine.iterator();
        it.seekToFirst();
        fill(process, 120); // more writes and flushes while the scan is open
        TreeMap<Bytes, Bytes> scanned = new TreeMap<>();
        for (; it.isValid(); it.next()) {
            scanned.put(it.key(), it.value());
        }
        it.close();
        assertEquals(model, scanned);
    }

    private static String read(SimDisk disk, String path) throws IOException {
        try (Storage.ReadableFile file = disk.openRead(path)) {
            byte[] data = new byte[(int) file.size()];
            file.read(0, data, 0, data.length);
            return new String(data, StandardCharsets.US_ASCII);
        }
    }

    @Test
    void aCheckpointIsAnEngineDirectoryThatOutlivesCompactionAndACrash() throws IOException {
        // design 10.3: hard links to one version's SSTables, plus a manifest naming exactly them
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(3), SimDisk.Faults.none(), trace);
        LsmEngine.Options options = new LsmEngine.Options(
                        "engine",
                        4096,
                        300,
                        128,
                        1 << 12,
                        4,
                        1 << 20,
                        new CompactionOptions(2, 6, 10, 1024, 2, 512),
                        false)
                .withoutWriteAheadLog();
        Process first = new Process(disk, trace, 3, options);
        TreeMap<Bytes, Bytes> model = fill(first, 400);
        first.engine.flush();
        first.kernel.runUntilIdle();
        assertEquals(first.engine.lastSequence(), first.engine.flushedSequence(), "flush() flushed everything");
        List<LsmEngine.Checkpoint> taken = new ArrayList<>();
        first.engine.checkpoint(
                "copy",
                outcome ->
                        taken.add(((io.tarsdb.env.TaskRunner.Outcome.Success<LsmEngine.Checkpoint>) outcome).value()));
        first.kernel.runUntilIdle();
        LsmEngine.Checkpoint checkpoint = taken.getFirst();
        assertEquals(400, checkpoint.sequence());
        assertEquals("CURRENT", checkpoint.files().getLast());
        assertEquals(checkpoint.files().size(), disk.list("copy").size(), "the listed files, and only those");

        fill(first, 400); // more flushes and compactions delete the originals
        assertTrue(first.engine.stats().filesDeleted() > 0);
        disk.crash();

        Process copy = new Process(
                disk,
                trace,
                4,
                new LsmEngine.Options(
                                "copy",
                                4096,
                                300,
                                128,
                                1 << 12,
                                4,
                                1 << 20,
                                new CompactionOptions(2, 6, 10, 1024, 2, 512),
                                false)
                        .withoutWriteAheadLog());
        assertEquals(400, copy.engine.lastSequence());
        assertMatches(copy.engine, model);
    }
}
