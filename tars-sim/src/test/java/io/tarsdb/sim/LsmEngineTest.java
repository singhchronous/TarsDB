package io.tarsdb.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.env.Storage;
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

/** The engine with SSTables on the simulated disk: flush, reopen, recovery's checks (design 6.3, 6.8, 6.10). */
class LsmEngineTest {

    private static LsmEngine.Options options(long memtableBytes, long manifestBytes) {
        return new LsmEngine.Options("engine", 4096, memtableBytes, 128, 1 << 12, 2, manifestBytes);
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
        TreeMap<Bytes, Bytes> scanned = new TreeMap<>();
        KvIterator it = engine.iterator();
        for (it.seekToFirst(); it.isValid(); it.next()) {
            scanned.put(it.key(), it.value());
        }
        assertEquals(model, scanned);
    }

    @Test
    void flushedDataIsReadFromSstablesAfterReopening() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process first = new Process(disk, trace, 1, options(400, 1 << 20));
        TreeMap<Bytes, Bytes> model = fill(first, 300);
        assertTrue(first.engine.liveTables() > 5, "tiny memtables should have flushed many times");
        assertTrue(first.engine.flushedSequence() > 0);
        assertMatches(first.engine, model);
        long flushed = first.engine.flushedSequence();
        first.engine.close();
        disk.crash();

        Process second = new Process(disk, trace, 2, options(400, 1 << 20));
        assertEquals(flushed, second.engine.flushedSequence());
        assertEquals(300, second.engine.lastSequence());
        // Only writes after the flushed sequence come from the log; the rest come from SSTables.
        assertEquals(300 - flushed, second.engine.recovery().records());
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
        assertEquals(model, scanned);
    }

    private static String read(SimDisk disk, String path) throws IOException {
        try (Storage.ReadableFile file = disk.openRead(path)) {
            byte[] data = new byte[(int) file.size()];
            file.read(0, data, 0, data.length);
            return new String(data, StandardCharsets.US_ASCII);
        }
    }
}
