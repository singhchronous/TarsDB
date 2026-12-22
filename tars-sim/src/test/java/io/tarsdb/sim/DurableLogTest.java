package io.tarsdb.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.PlantedBug;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.env.Storage;
import io.tarsdb.log.DurableLog;
import io.tarsdb.log.LogFormat;
import io.tarsdb.log.LogOptions;
import io.tarsdb.log.LogRecord;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The durable log on the simulated disk: group commit, segments, recovery (design 7). */
class DurableLogTest {

    private static final LogOptions OPTIONS = new LogOptions("log", ".wal", 120, 1 << 16);

    /** The same with zeros written ahead of the records (ADR 0060): part of a segment, up to its end. */
    private static final LogOptions PREALLOCATED = OPTIONS.withPreallocateBytes(64);

    /** One simulated process: a kernel and a task runner on a shared disk. */
    private static final class Process {
        final SimKernel kernel;
        final SimTaskRunner tasks;
        final List<Long> durableTickets = new ArrayList<>();
        final List<Exception> failures = new ArrayList<>();
        final List<Bytes> replayed = new ArrayList<>();
        final LogOptions options;
        DurableLog log;

        Process(long seed, Trace trace) {
            this(seed, trace, OPTIONS);
        }

        Process(long seed, Trace trace, LogOptions options) {
            kernel = new SimKernel(0, trace);
            tasks = new SimTaskRunner(kernel, new SplitMix64(seed), 1_000, 500_000);
            this.options = options;
        }

        DurableLog open(SimDisk disk, PlantedBugs bugs) throws IOException {
            return open(disk, bugs, 1);
        }

        DurableLog open(SimDisk disk, PlantedBugs bugs, long firstNeeded) throws IOException {
            log = DurableLog.open(disk, tasks, options, bugs, firstNeeded, record -> replayed.add(record.payload()));
            log.setListener(new DurableLog.Listener() {
                @Override
                public void onDurable(long ticket) {
                    durableTickets.add(ticket);
                }

                @Override
                public void onFailure(Exception error) {
                    failures.add(error);
                }
            });
            return log;
        }
    }

    private static Bytes payload(int i) {
        return Bytes.ofUtf8("record-" + i);
    }

    private static List<Bytes> payloads(int count) {
        List<Bytes> all = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            all.add(payload(i));
        }
        return all;
    }

    @Test
    void recordsAppendedDuringAFlushShareTheNextOne() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process process = new Process(1, trace);
        DurableLog log = process.open(disk, PlantedBugs.none());
        for (int i = 0; i < 5; i++) {
            log.append(new LogRecord(1, payload(i))); // all in one event
        }
        process.kernel.runUntilIdle();
        // The first append starts a flush at once; the other four wait for it and then go in one flush.
        assertEquals(List.of(1L, 5L), process.durableTickets);
        assertTrue(disk.isFullyDurable());
    }

    /** With group commit off, each flush carries one record, so five appends need five flushes (ADR 0061). */
    @Test
    void withoutGroupCommitEachFlushCarriesOneRecord() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process process = new Process(1, trace, OPTIONS.withGroupCommit(false));
        DurableLog log = process.open(disk, PlantedBugs.none());
        for (int i = 0; i < 5; i++) {
            log.append(new LogRecord(1, payload(i))); // all in one event
        }
        process.kernel.runUntilIdle();
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L), process.durableTickets);
        assertEquals(5, log.flushes());
        assertTrue(disk.isFullyDurable());
    }

    @Test
    void crashAtEveryDiskOperationWithoutGroupCommit() throws IOException {
        crashAtEveryDiskOperation(PREALLOCATED.withGroupCommit(false));
    }

    @Test
    void segmentsRollAndReplayInOrder() throws IOException {
        segmentsRollAndReplayInOrder(OPTIONS);
    }

    @Test
    void segmentsRollAndReplayInOrderWithPreallocation() throws IOException {
        segmentsRollAndReplayInOrder(PREALLOCATED);
    }

    private static void segmentsRollAndReplayInOrder(LogOptions options) throws IOException {
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process first = new Process(1, trace, options);
        DurableLog log = first.open(disk, PlantedBugs.none());
        for (int i = 0; i < 40; i++) {
            int index = i;
            first.kernel.schedule(i * 10_000L, "append", () -> log.append(new LogRecord(1, payload(index))));
        }
        first.kernel.runUntilIdle();
        assertTrue(disk.list("log").size() > 5, "segments should roll: " + disk.list("log"));
        disk.crash(); // everything was flushed, so nothing is lost

        Process second = new Process(2, trace, options);
        DurableLog reopened = second.open(disk, PlantedBugs.none());
        assertEquals(payloads(40), second.replayed);
        assertEquals(List.of(), reopened.recovery().repairs()); // a zero tail is not a repair (ADR 0060)
    }

    /**
     * With preallocation, the current segment holds zeros past its records and later records are written over
     * them; every older segment is cut to its records before the next one is created (ADR 0060).
     */
    @Test
    void preallocatedZerosStayOnlyInTheLastSegment() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process first = new Process(1, trace, OPTIONS.withPreallocateBytes(1 << 10));
        DurableLog log = first.open(disk, PlantedBugs.none());
        for (int i = 0; i < 40; i++) {
            int index = i;
            first.kernel.schedule(i * 10_000L, "append", () -> log.append(new LogRecord(1, payload(index))));
        }
        first.kernel.runUntilIdle();
        List<String> names = disk.list("log");
        for (String name : names.subList(0, names.size() - 1)) {
            byte[] bytes = read(disk, "log/" + name);
            assertTrue(bytes[bytes.length - 1] != 0, name + " should end with its last record");
        }
        assertEquals(120, disk.size("log/" + names.getLast()), "the last segment is zero-filled to its full size");

        disk.crash();
        Process second = new Process(2, trace, OPTIONS.withPreallocateBytes(1 << 10));
        DurableLog reopened = second.open(disk, PlantedBugs.none());
        assertEquals(payloads(40), second.replayed);
        reopened.append(new LogRecord(1, payload(40))); // written where the zeros begin
        second.kernel.runUntilIdle();
        disk.crash();
        Process third = new Process(3, trace);
        third.open(disk, PlantedBugs.none()); // and readable without preallocation
        assertEquals(payloads(41), third.replayed);
    }

    private static byte[] read(SimDisk disk, String path) throws IOException {
        try (Storage.ReadableFile file = disk.openRead(path)) {
            byte[] bytes = new byte[(int) file.size()];
            file.read(0, bytes, 0, bytes.length);
            return bytes;
        }
    }

    /**
     * The central safety property of the log, checked exhaustively: crash before every single disk operation
     * of a workload, under many crash outcomes, and the records that come back are always a prefix of the
     * records appended, never missing one that was reported durable.
     */
    @Test
    void crashAtEveryDiskOperationRecoversAPrefixWithEveryDurableRecord() throws IOException {
        crashAtEveryDiskOperation(OPTIONS);
    }

    /** The same with zeros written ahead, which adds the writes of zeros and the cutting of older segments. */
    @Test
    void crashAtEveryDiskOperationWithPreallocation() throws IOException {
        crashAtEveryDiskOperation(PREALLOCATED);
    }

    private static void crashAtEveryDiskOperation(LogOptions options) throws IOException {
        int records = 30;
        int checked = 0;
        for (long seed = 1; seed <= 20; seed++) {
            for (int crashAt = 1; ; crashAt++) {
                Trace trace = new Trace();
                SimDisk disk = new SimDisk(new SplitMix64(seed), new SimDisk.Faults(0.5, 0), trace);
                Process before = new Process(seed, trace, options);
                DurableLog log = before.open(disk, PlantedBugs.none());
                for (int i = 0; i < records; i++) {
                    int index = i;
                    before.kernel.schedule(i * 50_000L, "append", () -> log.append(new LogRecord(1, payload(index))));
                }
                disk.crashBeforeOperation(crashAt);
                boolean crashed = false;
                try {
                    before.kernel.runUntilIdle();
                } catch (SimulatedCrash crash) {
                    crashed = true;
                }
                long durable = before.durableTickets.isEmpty() ? 0 : before.durableTickets.getLast();
                disk.crash();

                Process after = new Process(seed + 1000, trace, options);
                after.open(disk, PlantedBugs.none());
                List<Bytes> back = after.replayed;
                assertTrue(back.size() >= durable, "seed " + seed + ", crash " + crashAt + ": lost durable records");
                assertEquals(payloads(back.size()), back, "seed " + seed + ", crash " + crashAt + ": not a prefix");
                checked++;
                if (!crashed) {
                    break; // the workload finished before operation crashAt: every point has been tried
                }
            }
        }
        assertTrue(checked > 500, "too few crash points: " + checked);
    }

    @Test
    void aFailedFlushStopsTheLogForGood() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), new SimDisk.Faults(0, 1.0), trace);
        Process process = new Process(1, trace);
        DurableLog log = process.open(disk, PlantedBugs.none());
        log.append(new LogRecord(1, payload(0)));
        process.kernel.runUntilIdle();
        assertEquals(1, process.failures.size());
        assertEquals(List.of(), process.durableTickets, "a failed flush must never be reported durable");
        assertTrue(log.isFailed());
        assertThrows(IllegalStateException.class, () -> log.append(new LogRecord(1, payload(1))));
    }

    @Test
    void plantedBugB15ReportsAFailedFlushAsDurable() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), new SimDisk.Faults(0, 1.0), trace);
        Process process = new Process(1, trace);
        DurableLog log = process.open(disk, PlantedBugs.of(PlantedBug.B15));
        log.append(new LogRecord(1, payload(0)));
        process.kernel.runUntilIdle();
        assertEquals(List.of(1L), process.durableTickets); // the lie the simulator must catch
    }

    /** Writes 40 flushed records across several segments, then crashes. */
    private static SimDisk diskWithSegments(Trace trace) throws IOException {
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process process = new Process(1, trace);
        DurableLog log = process.open(disk, PlantedBugs.none());
        for (int i = 0; i < 40; i++) {
            int index = i;
            process.kernel.schedule(i * 10_000L, "append", () -> log.append(new LogRecord(1, payload(index))));
        }
        process.kernel.runUntilIdle();
        disk.crash();
        return disk;
    }

    @Test
    void damageInAnOlderSegmentRefusesToStart() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = diskWithSegments(trace);
        disk.flipBit("log/000002.wal", LogFormat.HEADER_BYTES + 14, 3); // inside the first record's payload
        Process process = new Process(2, trace);
        assertThrows(CorruptionException.class, () -> process.open(disk, PlantedBugs.none()));
    }

    @Test
    void plantedBugB13SilentlyDropsRecordsAfterDamage() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = diskWithSegments(trace);
        disk.flipBit("log/000002.wal", LogFormat.HEADER_BYTES + 14, 3);
        Process process = new Process(2, trace);
        process.open(disk, PlantedBugs.of(PlantedBug.B13));
        assertTrue(process.replayed.size() < 40, "B13 must lose records");
        assertEquals(payloads(process.replayed.size()), process.replayed);
        assertFalse(disk.exists("log/000003.wal"), "later segments are deleted");
    }

    @Test
    void aMissingMiddleSegmentRefusesToStart() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = diskWithSegments(trace);
        disk.delete("log/000002.wal");
        disk.syncDirectory("log");
        Process process = new Process(2, trace);
        assertThrows(CorruptionException.class, () -> process.open(disk, PlantedBugs.none()));
    }

    @Test
    void aHalfCreatedLastSegmentIsDeletedAndRecreated() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = diskWithSegments(trace);
        List<String> names = disk.list("log");
        long next = names.size() + 1;
        String path = "log/" + String.valueOf(1_000_000 + next).substring(1) + ".wal";
        Storage.WritableFile half = disk.create(path);
        half.write(new byte[] {'T', 'A', 'R'}); // a crash cut the header short
        half.sync(false);
        disk.syncDirectory("log");

        Process process = new Process(2, trace);
        DurableLog log = process.open(disk, PlantedBugs.none());
        assertEquals(payloads(40), process.replayed);
        assertEquals(1, log.recovery().repairs().size());
        assertFalse(disk.exists(path));
        appendOneMore(process, log, disk, trace);
    }

    /** A crash after the header's zeros were flushed but not the header (ADR 0060). */
    @Test
    void aHalfCreatedLastSegmentOfZerosIsDeleted() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = diskWithSegments(trace);
        long next = disk.list("log").size() + 1;
        String path = "log/" + String.valueOf(1_000_000 + next).substring(1) + ".wal";
        Storage.WritableFile half = disk.create(path);
        half.write(new byte[96]);
        half.sync(false);
        disk.syncDirectory("log");

        Process process = new Process(2, trace);
        DurableLog log = process.open(disk, PlantedBugs.none());
        assertEquals(payloads(40), process.replayed);
        assertEquals(1, log.recovery().repairs().size());
        assertFalse(disk.exists(path));
        appendOneMore(process, log, disk, trace);
    }

    /** Appends record 40, crashes, and checks that all 41 come back. */
    private static void appendOneMore(Process process, DurableLog log, SimDisk disk, Trace trace) throws IOException {
        log.append(new LogRecord(1, payload(40)));
        process.kernel.runUntilIdle();
        disk.crash();
        Process again = new Process(3, trace);
        again.open(disk, PlantedBugs.none());
        assertEquals(payloads(41), again.replayed);
    }

    // ---- Dropping old segments (design 6.10, ADR 0026) ----------------------------------------------------

    /** Appends records 0 to 39 (several segments), draws a boundary, appends 40 to 44. */
    private static long fillAcrossABoundary(Process process, SimDisk disk) throws IOException {
        DurableLog log = process.open(disk, PlantedBugs.none());
        for (int i = 0; i < 40; i++) {
            int index = i;
            process.kernel.schedule(i * 10_000L, "append", () -> log.append(new LogRecord(1, payload(index))));
        }
        process.kernel.runUntilIdle();
        long boundary = log.startNewSegment();
        for (int i = 40; i < 45; i++) {
            log.append(new LogRecord(1, payload(i)));
        }
        process.kernel.runUntilIdle();
        return boundary;
    }

    @Test
    void droppedSegmentsAreGoneAndReplayStartsAtTheBoundary() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process first = new Process(1, trace);
        long boundary = fillAcrossABoundary(first, disk);
        assertTrue(boundary > 3, "the records should span several segments");
        first.log.dropSegmentsBefore(boundary);
        first.kernel.runUntilIdle();
        assertEquals(LogOptionsNames.name(boundary), disk.list("log").getFirst());
        disk.crash();

        Process second = new Process(2, trace);
        second.open(disk, PlantedBugs.none(), boundary);
        assertEquals(payloads(45).subList(40, 45), second.replayed);
    }

    @Test
    void obsoleteSegmentsLeftByACrashAreDeletedUnreadAtOpen() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process first = new Process(1, trace);
        long boundary = fillAcrossABoundary(first, disk); // no drop: as if the crash came first
        disk.crash();

        Process second = new Process(2, trace);
        second.open(disk, PlantedBugs.none(), boundary);
        assertEquals(payloads(45).subList(40, 45), second.replayed);
        assertEquals(LogOptionsNames.name(boundary), disk.list("log").getFirst());
    }

    @Test
    void aNewSegmentNeverReusesAnObsoleteNumber() throws IOException {
        // Every segment was dropped and the next one never made it to disk; the log must not restart at 1,
        // or the next open would treat the new records as obsolete and delete them.
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process process = new Process(1, trace);
        DurableLog log = process.open(disk, PlantedBugs.none(), 7);
        log.append(new LogRecord(1, payload(0)));
        process.kernel.runUntilIdle();
        assertEquals(List.of(LogOptionsNames.name(7)), disk.list("log"));
    }

    @Test
    void aMissingNeededSegmentRefusesToStart() throws IOException {
        Trace trace = new Trace();
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), trace);
        Process first = new Process(1, trace);
        long boundary = fillAcrossABoundary(first, disk);
        disk.delete("log/" + LogOptionsNames.name(boundary));
        disk.syncDirectory("log");
        disk.crash();
        assertThrows(CorruptionException.class, () -> new Process(2, trace).open(disk, PlantedBugs.none(), boundary));
    }

    /** Segment file names as the log writes them. */
    private static final class LogOptionsNames {
        static String name(long id) {
            String digits = Long.toString(id);
            return "0".repeat(Math.max(0, 6 - digits.length())) + digits + ".wal";
        }
    }
}
