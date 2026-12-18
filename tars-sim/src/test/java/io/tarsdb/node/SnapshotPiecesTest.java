package io.tarsdb.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.env.Storage;
import io.tarsdb.env.TaskRunner;
import io.tarsdb.raft.Message;
import io.tarsdb.sim.SimDisk;
import io.tarsdb.sim.SimKernel;
import io.tarsdb.sim.SimTaskRunner;
import io.tarsdb.sim.SimulatedCrash;
import io.tarsdb.sim.SplitMix64;
import io.tarsdb.sim.Trace;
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
 * The pieces of a snapshot, each on the simulated disk (design 10.3 to 10.5): the checkpoint's description,
 * the chunked and resumable transfer, and the atomic install with a crash before every disk operation.
 * They live here, beside the simulated disk, because the node module cannot depend on the simulator.
 */
class SnapshotPiecesTest {

    private static final LsmEngine.Options ENGINE = new LsmEngine.Options(
                    "engine", 4096, 300, 128, 1 << 12, 4, 1 << 20, new CompactionOptions(2, 6, 10, 1024, 2, 512), false)
            .withoutWriteAheadLog();

    private static Bytes b(String text) {
        return Bytes.ofUtf8(text);
    }

    private static void writeFile(Storage storage, String path, String text) throws IOException {
        if (storage.exists(path)) {
            storage.delete(path);
        }
        try (Storage.WritableFile file = storage.create(path)) {
            file.write(text.getBytes(StandardCharsets.UTF_8));
            file.sync(true);
        }
    }

    private static String readFile(Storage storage, String path) throws IOException {
        return new String(CheckpointDescription.readAll(storage, path), StandardCharsets.UTF_8);
    }

    // ---- The description (design 10.3, step 4) ----

    @Test
    void aDescriptionNamesEveryFileWithItsSizeAndChecksum() throws IOException {
        SimDisk disk = new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), new Trace());
        disk.createDirectory("cp");
        writeFile(disk, "cp/000001.sst", "table one");
        writeFile(disk, "cp/MANIFEST-000002", "manifest");
        CheckpointDescription description =
                CheckpointDescription.describe(disk, "cp", 40, 3, List.of("000001.sst", "MANIFEST-000002"));
        assertEquals(description, CheckpointDescription.decode(description.encode()));
        assertEquals(17, description.totalBytes());
        description.write(disk, "cp");
        assertEquals(description, CheckpointDescription.verify(disk, "cp"));

        byte[] damaged = description.encode();
        damaged[20] ^= 1;
        assertThrows(CorruptionException.class, () -> CheckpointDescription.decode(damaged), "the trailer's CRC");

        writeFile(disk, "cp/000001.sst", "table ONE"); // same size, other bytes
        assertThrows(CorruptionException.class, () -> CheckpointDescription.verify(disk, "cp"));
        writeFile(disk, "cp/000001.sst", "table one");
        writeFile(disk, "cp/stray", "x");
        assertThrows(CorruptionException.class, () -> CheckpointDescription.verify(disk, "cp"), "an unknown file");
        disk.delete("cp/stray");
        disk.delete("cp/MANIFEST-000002");
        assertThrows(CorruptionException.class, () -> CheckpointDescription.verify(disk, "cp"), "a missing file");
    }

    // ---- The transfer (design 10.4) ----

    /** A leader's engine with data, flushed and checkpointed into "checkpoint"; returns what it holds. */
    private static SnapshotSender.Checkpoint leaderCheckpoint(SimDisk disk, TreeMap<Bytes, Bytes> model)
            throws IOException {
        SimKernel kernel = new SimKernel(0, new Trace());
        LsmEngine engine = LsmEngine.open(
                disk, new SimTaskRunner(kernel, new SplitMix64(2), 1_000, 50_000), ENGINE, PlantedBugs.none());
        for (int i = 1; i <= 300; i++) {
            Bytes key = b("k" + (i % 23));
            engine.write(WriteBatch.of(new WriteBatch.Put(key, b("v" + i))), i);
            model.put(key, b("v" + i));
            kernel.runUntilIdle();
        }
        engine.flush();
        kernel.runUntilIdle();
        List<LsmEngine.Checkpoint> taken = new ArrayList<>();
        engine.checkpoint(
                "checkpoint",
                outcome -> taken.add(((TaskRunner.Outcome.Success<LsmEngine.Checkpoint>) outcome).value()));
        kernel.runUntilIdle();
        LsmEngine.Checkpoint linked = taken.getFirst();
        CheckpointDescription description =
                CheckpointDescription.describe(disk, "checkpoint", linked.sequence(), 2, linked.files());
        description.write(disk, "checkpoint");
        return new SnapshotSender.Checkpoint("checkpoint", description, description.encode());
    }

    @Test
    void aTransferSurvivesLostDuplicatedAndStaleChunksAndAFollowerRestart() throws IOException {
        SimDisk leaderDisk = new SimDisk(new SplitMix64(3), SimDisk.Faults.none(), new Trace());
        TreeMap<Bytes, Bytes> model = new TreeMap<>();
        SnapshotSender.Checkpoint checkpoint = leaderCheckpoint(leaderDisk, model);
        SimDisk followerDisk = new SimDisk(new SplitMix64(4), SimDisk.Faults.none(), new Trace());
        SnapshotReceiver receiver = new SnapshotReceiver(followerDisk);
        SnapshotSender sender = new SnapshotSender(2, 5, checkpoint);
        SplitMix64 network = new SplitMix64(5);
        List<Message.InstallSnapshot> sentBefore = new ArrayList<>();
        Optional<CheckpointDescription> complete = Optional.empty();
        int restarts = 0;
        int sent = 0;
        while (complete.isEmpty()) {
            assertTrue(++sent < 100_000, "the transfer makes progress");
            Message.InstallSnapshot chunk = sender.nextChunk(leaderDisk, 1, 20);
            sentBefore.add(chunk);
            if (network.chance(0.2)) {
                continue; // lost: the sender's timer sends it again
            }
            if (network.chance(0.2)) {
                // an old chunk arrives late, out of order: ignored, and the answer says where to resume
                receiver.accept(1, sentBefore.get(network.nextInt(sentBefore.size())));
            }
            long total = checkpoint.descriptionBytes().length
                    + checkpoint.description().totalBytes();
            if (restarts < 2 && sender.acked() > total * (restarts + 1) / 3) {
                restarts++;
                followerDisk.crash();
                receiver = new SnapshotReceiver(followerDisk); // what it had received is gone (ADR 0048)
                SnapshotInstall.deleteTree(followerDisk, SnapshotReceiver.DIRECTORY);
            }
            SnapshotReceiver.Progress progress = receiver.accept(1, chunk);
            if (network.chance(0.2)) {
                continue; // the answer is lost
            }
            assertTrue(sender.acknowledged(progress.stored()));
            complete = progress.complete();
        }
        assertEquals(checkpoint.description(), complete.get());
        assertEquals(2, restarts);

        // the received directory is a whole engine, as of the checkpoint
        followerDisk.rename(SnapshotReceiver.DIRECTORY, "engine");
        SimKernel kernel = new SimKernel(0, new Trace());
        LsmEngine copy = LsmEngine.open(
                followerDisk, new SimTaskRunner(kernel, new SplitMix64(6), 1_000, 50_000), ENGINE, PlantedBugs.none());
        assertEquals(300, copy.lastSequence());
        TreeMap<Bytes, Bytes> found = new TreeMap<>();
        try (KvIterator it = copy.iterator()) {
            for (it.seekToFirst(); it.isValid(); it.next()) {
                found.put(it.key(), it.value());
            }
        }
        assertEquals(model, found);
    }

    @Test
    void aChunkOfAnotherSnapshotStartsTheTransferOver() throws IOException {
        SimDisk leaderDisk = new SimDisk(new SplitMix64(7), SimDisk.Faults.none(), new Trace());
        SnapshotSender.Checkpoint checkpoint = leaderCheckpoint(leaderDisk, new TreeMap<>());
        SimDisk followerDisk = new SimDisk(new SplitMix64(8), SimDisk.Faults.none(), new Trace());
        SnapshotReceiver receiver = new SnapshotReceiver(followerDisk);
        SnapshotSender oldLeader = new SnapshotSender(2, 5, checkpoint);
        long stored = 0;
        for (int i = 0; i < 3; i++) {
            stored = receiver.accept(1, oldLeader.nextChunk(leaderDisk, 1, 100)).stored();
            oldLeader.acknowledged(stored);
        }
        assertTrue(stored > 0);
        SnapshotSender newLeader = new SnapshotSender(2, 6, checkpoint); // a new term: another transfer
        assertEquals(
                Math.min(100, checkpoint.descriptionBytes().length),
                receiver.accept(3, newLeader.nextChunk(leaderDisk, 3, 100)).stored(),
                "only the new leader's first chunk is stored");
    }

    // ---- The install (design 10.5) ----

    /** A data directory with an old engine and a fully received new one. */
    private static SimDisk readyToInstall(long seed) throws IOException {
        SimDisk disk = new SimDisk(new SplitMix64(seed), SimDisk.Faults.none(), new Trace());
        disk.createDirectory("engine");
        writeFile(disk, "engine/DATA", "old");
        disk.createDirectory(SnapshotReceiver.DIRECTORY);
        writeFile(disk, SnapshotReceiver.DIRECTORY + "/DATA", "new");
        disk.syncDirectory(SnapshotReceiver.DIRECTORY);
        disk.syncDirectory("engine");
        disk.syncDirectory("");
        return disk;
    }

    /** The install's disk steps, as the node takes them; the log's mark is outside this test. */
    private static void install(SimDisk disk, boolean withIntent) throws IOException {
        if (withIntent) {
            SnapshotInstall.writeIntent(disk, new SnapshotInstall.Intent(40, 2));
        }
        SnapshotInstall.swap(disk, "engine");
        SnapshotInstall.finish(disk);
    }

    @Test
    void aCrashBeforeAnyDiskOperationLeavesTheOldEngineOrTheNewOneNeverNeither() throws IOException {
        int steps = 0;
        for (long crashAt = 1; ; crashAt++) {
            SimDisk disk = readyToInstall(crashAt); // each crash point with its own seed
            disk.crashBeforeOperation(crashAt);
            try {
                install(disk, true);
                disk.crashBeforeOperation(0);
                steps = (int) crashAt - 1;
                break; // the install finished before the crash came
            } catch (SimulatedCrash crash) {
                disk.crash();
            }
            Optional<SnapshotInstall.Intent> intent = SnapshotInstall.recover(disk, "engine");
            String data = readFile(disk, "engine/DATA");
            if (intent.isPresent()) {
                // design 11.4, step 2: an install under way is finished, never undone
                assertEquals(new SnapshotInstall.Intent(40, 2), intent.get());
                assertEquals("new", data, "crash before operation " + crashAt);
                SnapshotInstall.finish(disk);
            } else {
                // no durable intent: the install either never started or had finished
                assertTrue(data.equals("old") || data.equals("new"), "crash before operation " + crashAt);
                assertFalse(disk.exists(SnapshotReceiver.DIRECTORY) && data.equals("new"));
            }
            assertFalse(disk.exists(SnapshotInstall.OLD), "nothing left behind");
            assertFalse(disk.exists(SnapshotInstall.INTENT));
            assertFalse(disk.exists(SnapshotInstall.INTENT_DRAFT));
        }
        assertTrue(steps >= 8, "the install has several steps to crash in: " + steps);
    }

    @Test
    void withoutTheIntentRecordACrashCanLoseBothEngines() throws IOException {
        // planted bug B14 (design 13.5): the renames alone are not atomic together
        boolean lost = false;
        for (long seed = 1; seed <= 20 && !lost; seed++) { // what an unsynced crash keeps depends on the seed
            for (long crashAt = 1; crashAt < 20 && !lost; crashAt++) {
                SimDisk disk = readyToInstall(seed * 100 + crashAt);
                disk.crashBeforeOperation(crashAt);
                try {
                    install(disk, false);
                    break;
                } catch (SimulatedCrash crash) {
                    disk.crash();
                }
                assertEquals(Optional.empty(), SnapshotInstall.recover(disk, "engine"));
                lost = !disk.exists("engine/DATA");
            }
        }
        assertTrue(lost, "some crash leaves no engine directory at all");
    }

    @Test
    void theInstalledEngineHoldsExactlyTheReceivedBytes() throws IOException {
        SimDisk disk = readyToInstall(99);
        install(disk, true);
        assertArrayEquals("new".getBytes(StandardCharsets.UTF_8), CheckpointDescription.readAll(disk, "engine/DATA"));
        assertEquals(List.of("DATA"), disk.list("engine"));
    }
}
