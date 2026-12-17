package io.tarsdb.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.log.LogDump;
import io.tarsdb.storage.CompactionOptions;
import io.tarsdb.storage.EngineVerifier;
import io.tarsdb.storage.LsmEngine;
import io.tarsdb.storage.TableDump;
import io.tarsdb.storage.WriteBatch;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The verify, dump-sst and dump-log tools on the simulated disk (design 11.7). */
class ToolsTest {

    private final Trace trace = new Trace();
    private final SimDisk disk = new SimDisk(new SplitMix64(7), SimDisk.Faults.none(), trace);

    /** Writes, flushes and compacts, then closes the engine, leaving files of every kind. */
    private void fillAndClose(int writes) throws IOException {
        SimKernel kernel = new SimKernel(0, trace);
        LsmEngine engine = LsmEngine.open(
                disk,
                new SimTaskRunner(kernel, new SplitMix64(1), 1_000, 50_000),
                new LsmEngine.Options(
                        "engine", 4096, 300, 128, 0, 4, 1 << 20, new CompactionOptions(2, 6, 10, 1024, 2, 512), true),
                PlantedBugs.none());
        for (int i = 1; i <= writes; i++) {
            Bytes key = Bytes.ofUtf8("k" + (i % 50));
            engine.write(
                    i % 7 == 0
                            ? WriteBatch.of(new WriteBatch.Delete(key))
                            : WriteBatch.of(new WriteBatch.Put(key, Bytes.ofUtf8("value-" + i))),
                    i);
            kernel.runUntilIdle();
        }
        engine.close();
    }

    private List<String> sstables() throws IOException {
        List<String> tables = new ArrayList<>();
        for (String name : disk.list("engine")) {
            if (name.endsWith(".sst")) {
                tables.add("engine/" + name);
            }
        }
        return tables;
    }

    @Test
    void aHealthyDirectoryVerifiesClean() throws IOException {
        fillAndClose(600);
        EngineVerifier.Report report = EngineVerifier.verify(disk, "engine");
        assertTrue(report.ok(), "problems: " + report.problems());
        assertTrue(report.checked().size() > 3, "checked: " + report.checked());
        assertTrue(
                report.checked().stream().anyMatch(line -> line.startsWith("MANIFEST-")),
                report.checked().toString());
    }

    @Test
    void everyFlippedBitInALiveTableIsAProblem() throws IOException {
        fillAndClose(600);
        String table = sstables().getFirst();
        long size = disk.size(table);
        for (long offset = 0; offset < size; offset += 7) {
            disk.flipBit(table, offset, (int) (offset % 8));
            EngineVerifier.Report report = EngineVerifier.verify(disk, "engine");
            assertFalse(report.ok(), "a flipped bit at byte " + offset + " of " + table + " was not reported");
            disk.flipBit(table, offset, (int) (offset % 8)); // put it back
        }
        assertTrue(EngineVerifier.verify(disk, "engine").ok());
    }

    @Test
    void leftoversAreNotesNotProblems() throws IOException {
        fillAndClose(600);
        String table = sstables().getFirst();
        disk.link(table, "engine/999999.sst"); // an orphan: a copy the manifest does not name
        disk.create("engine/CURRENT.tmp").close();
        EngineVerifier.Report report = EngineVerifier.verify(disk, "engine");
        assertTrue(report.ok(), "problems: " + report.problems());
        assertTrue(
                report.notes().stream().anyMatch(n -> n.startsWith("999999.sst: orphan")),
                report.notes().toString());
        assertTrue(
                report.notes().stream().anyMatch(n -> n.startsWith("CURRENT.tmp")),
                report.notes().toString());
    }

    @Test
    void aMissingLiveTableIsAProblem() throws IOException {
        fillAndClose(600);
        disk.delete(sstables().getFirst());
        EngineVerifier.Report report = EngineVerifier.verify(disk, "engine");
        assertFalse(report.ok());
        assertTrue(
                report.problems().stream().anyMatch(p -> p.contains("missing")),
                report.problems().toString());
    }

    @Test
    void dumpSstListsPropertiesThenEveryEntryInOrder() throws IOException {
        fillAndClose(600);
        List<String> lines = new ArrayList<>();
        TableDump.dump(disk, sstables().getFirst(), lines::add);
        assertTrue(lines.get(0).startsWith("file engine/"), lines.get(0));
        long entries = Long.parseLong(lines.get(1).split(" ")[1].replace(",", ""));
        assertEquals(5 + entries, lines.size(), "one line per entry after five header lines");
        assertTrue(
                lines.subList(5, lines.size()).stream()
                        .allMatch(l -> l.matches("k\\d+ @\\d+ (PUT = value-\\d+|DELETE)")),
                lines.toString());
    }

    @Test
    void dumpSstStopsAtDamage() throws IOException {
        fillAndClose(600);
        String table = sstables().getFirst();
        disk.flipBit(table, 3, 0); // inside the first data block
        assertThrows(CorruptionException.class, () -> TableDump.dump(disk, table, line -> {}));
    }

    @Test
    void dumpLogListsEveryRecordOfEverySegment() throws IOException {
        fillAndClose(40); // too few to flush: everything is still in the log
        List<String> lines = new ArrayList<>();
        LogDump.dump(disk, "engine", ".wal", 1 << 20, lines::add);
        long records = lines.stream().filter(l -> l.startsWith("  #")).count();
        assertTrue(records > 0 && records <= 40, lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.matches("\\d{6}\\.wal: \\d+ records")), lines.toString());
    }
}
