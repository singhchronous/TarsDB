package io.tarsdb.sim;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.log.LogFormat;
import io.tarsdb.storage.CompactionOptions;
import io.tarsdb.storage.KvIterator;
import io.tarsdb.storage.LsmEngine;
import io.tarsdb.storage.WriteBatch;
import io.tarsdb.storage.WriteStall;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The storage engine simulator: the engine against a plain sorted map, through many crashes (design 12.8).
 *
 * <p>One run, for one seed:
 *
 * <ol>
 *   <li>Open the engine on the simulated disk and check what it recovered against the reference model,
 *       with a point read of every key and a full ordered scan.
 *   <li>Apply random writes, reads and scans at random virtual times. Track which writes were acknowledged
 *       as durable. Check every read and scan against the model. Memtables, files and levels are tiny, so
 *       flushes and compactions run constantly and the crashes land in the middle of them (design 12.8).
 *       Some scans stay open across later writes and compactions, and must still see the engine exactly as
 *       it was when they began (ADR 0029, ADR 0033). Writes respect the engine's back-pressure (design
 *       6.11).
 *   <li>Crash: at a random disk operation, at a random time, when an fsync fails, or once all is quiet.
 *       Apply the crash to the disk. Sometimes also flip a bit in a file that holds flushed data: an older
 *       log segment or an SSTable.
 *   <li>Repeat.
 * </ol>
 *
 * <p><b>The rule checked after every crash</b> (design 12.8): every acknowledged write is present; no write
 * that was never issued is present; unacknowledged writes may be present or absent, but the engine's
 * contents must equal the model after <em>some prefix</em> of the writes in the order they were issued.
 * The engine reports how far it recovered (its last sequence number, {@code p}); the check demands {@code
 * acknowledged <= p <= issued} and that every key holds exactly what the model holds after write {@code p}.
 *
 * <p><b>Bit flips</b> (ADR 0031). Damage to flushed data must never produce a wrong answer. If the damaged file is still
 * in use after the restart (recovery deletes obsolete log segments and orphan SSTables unread), the engine
 * must detect the damage: by refusing to start, or by failing the first read of the damaged part, which the
 * recovery check's full scan always reaches. Detection ends the run: a node that refuses to serve is a lost
 * node, and here there is no other node to take over.
 *
 * <p><b>No forgotten work.</b> When a cycle runs until quiet, the engine must not be sitting on a flush or
 * compaction that is due, or on replaced files nobody reads: that would be a scheduling bug, and with
 * back-pressure it would stop writes for good.
 *
 * <p>Everything random comes from the seed, so a failing seed replays exactly.
 */
public final class EngineSimulation {

    /**
     * Settings drawn from the seed, so different seeds explore different shapes of workload and disk.
     *
     * @param keyCount size of the key space; small, so writes collide (design 12.7)
     * @param maxValuePadding values are unique tags plus up to this many padding bytes
     * @param segmentBytes tiny log segments, so segments roll constantly (design 11.6)
     * @param memtableBytes usually tiny memtables, so flushes overlap crashes (design 12.8)
     * @param blockBytes tiny data blocks, so tables have many blocks
     * @param blockCacheBytes a small block cache, so blocks are evicted and read again
     * @param tableCacheFiles a small table cache, so tables are closed and reopened
     * @param manifestBytes a small manifest limit, so flushes switch manifests
     * @param compaction tiny levels and files, so compactions run constantly and reach the deepest levels
     * @param operationsPerCycle the most client operations between two crashes
     * @param syncFailureProbability chance that one fsync fails
     * @param zeroFillProbability chance that a torn write's lost part reads as zeros
     * @param bitFlipProbability chance, at each crash, of flipping a bit in flushed data
     * @param maxTaskNanos the longest a background task takes
     */
    public record Settings(
            int keyCount,
            int maxValuePadding,
            long segmentBytes,
            long memtableBytes,
            int blockBytes,
            long blockCacheBytes,
            int tableCacheFiles,
            long manifestBytes,
            CompactionOptions compaction,
            int operationsPerCycle,
            double syncFailureProbability,
            double zeroFillProbability,
            double bitFlipProbability,
            long maxTaskNanos) {

        static Settings from(SplitMix64 random) {
            return new Settings(
                    // Usually few keys, so writes collide; sometimes many, so there is data for deep levels.
                    (int) (random.chance(0.5) ? random.nextLongBetween(1, 32) : random.nextLongBetween(32, 400)),
                    random.nextInt(64),
                    random.nextLongBetween(64, 2048),
                    // Mostly tiny, so flushes overlap crashes; sometimes large, so most crashes hit the log.
                    random.chance(0.3) ? 1L << 20 : random.nextLongBetween(100, 4096),
                    (int) random.nextLongBetween(32, 1024),
                    random.nextLongBetween(0, 16_384),
                    (int) random.nextLongBetween(1, 8),
                    random.nextLongBetween(128, 4096),
                    compactionOptions(random),
                    (int) random.nextLongBetween(1, 80),
                    random.chance(0.3) ? 0.05 : 0.0,
                    random.chance(0.5) ? 0.5 : 0.0,
                    random.chance(0.3) ? 0.05 : 0.0,
                    random.nextLongBetween(10_000, 3_000_000));
        }

        private static CompactionOptions compactionOptions(SplitMix64 random) {
            int trigger = (int) random.nextLongBetween(1, 4);
            int slowdown = trigger + random.nextInt(4);
            int stop = slowdown + random.nextInt(4);
            return new CompactionOptions(
                    trigger,
                    slowdown,
                    stop,
                    random.nextLongBetween(128, 2048),
                    (int) random.nextLongBetween(2, 3),
                    random.nextLongBetween(128, 2048));
        }

        LsmEngine.Options engineOptions() {
            return new LsmEngine.Options(
                    DIRECTORY,
                    segmentBytes,
                    memtableBytes,
                    blockBytes,
                    blockCacheBytes,
                    tableCacheFiles,
                    manifestBytes,
                    compaction,
                    true);
        }
    }

    /**
     * What one run did.
     *
     * @param crashes crashes applied to the disk
     * @param writes write batches issued
     * @param acknowledged write batches the engine reported durable
     * @param reads point reads checked against the model
     * @param scans full or partial scans checked against the model
     * @param flushes memtables flushed to SSTables
     * @param crashesDuringFlush crashes that struck while a flush was in flight
     * @param compactions compactions completed, trivial moves included
     * @param crashesDuringCompaction crashes that struck while a compaction was in flight
     * @param droppedTombstones tombstones compactions discarded
     * @param deepestLevel the deepest level that held a file
     * @param longScans scans kept open across later writes, checked when they finished
     * @param stalledWrites writes held back by back-pressure
     * @param tornTails torn log tails cut off and torn manifest edits ignored while recovering
     * @param corruptionDetectedIn the suffix of the damaged file ({@code .wal} or {@code .sst}) if the run
     *     ended because the engine correctly detected a bit flip
     * @param traceHash hash of every event and disk operation, for the determinism check (design 13.4)
     * @param failure what went wrong, if the engine broke the rule
     */
    public record Result(
            long seed,
            Settings settings,
            int crashes,
            long writes,
            long acknowledged,
            long reads,
            long scans,
            long flushes,
            int crashesDuringFlush,
            long compactions,
            int crashesDuringCompaction,
            long droppedTombstones,
            int deepestLevel,
            long longScans,
            long stalledWrites,
            int tornTails,
            Optional<String> corruptionDetectedIn,
            long traceHash,
            Optional<String> failure) {

        public boolean passed() {
            return failure.isEmpty();
        }
    }

    /** Thrown inside an event when a check fails; ends the run. */
    private static final class CheckFailed extends RuntimeException {
        private static final long serialVersionUID = 1L;

        CheckFailed(String message) {
            super(message, null, false, false);
        }
    }

    private static final String DIRECTORY = "engine";

    private final long seed;
    private final int maxCrashes;
    private final PlantedBugs bugs;
    private final Settings settings;
    private final SplitMix64 workload;
    private final SplitMix64 faults;
    private final SplitMix64 tasks;
    private final Trace trace = new Trace();
    private final SimDisk disk;
    private final List<Bytes> keys = new ArrayList<>();

    // The reference model.
    private TreeMap<Bytes, Bytes> recovered = new TreeMap<>(); // contents at the last recovery
    private long recoveredSequence; // the sequence number recovered then
    private final List<WriteBatch> issuedSince = new ArrayList<>(); // batch i has sequence recovered + 1 + i
    private TreeMap<Bytes, Bytes> issued = new TreeMap<>(); // contents after every issued write
    private long acknowledgedSequence;

    // Statistics.
    private int crashes;
    private long writes;
    private long acknowledged;
    private long reads;
    private long scans;
    private long flushes;
    private int crashesDuringFlush;
    private long compactions;
    private int crashesDuringCompaction;
    private long droppedTombstones;
    private int deepestLevel;
    private long longScans;
    private long stalledWrites;
    private int tornTails;

    /** A scan kept open while the workload goes on, with the model as it was when the scan began. */
    private record LongScan(KvIterator iterator, TreeMap<Bytes, Bytes> model, List<String> seen) {}

    private final List<LongScan> openScans = new ArrayList<>(); // of the current process
    private boolean crashInNextCompaction; // this cycle's crash strikes inside a compaction
    private long valueCounter;
    private long time;

    private EngineSimulation(long seed, int maxCrashes, PlantedBugs bugs) {
        SplitMix64 root = new SplitMix64(seed);
        this.seed = seed;
        this.maxCrashes = maxCrashes;
        this.bugs = bugs;
        this.settings = Settings.from(root.fork("settings"));
        this.workload = root.fork("workload");
        this.faults = root.fork("faults");
        this.tasks = root.fork("tasks");
        this.disk = new SimDisk(
                root.fork("disk"),
                new SimDisk.Faults(settings.zeroFillProbability(), settings.syncFailureProbability()),
                trace);
        for (int i = 0; i < settings.keyCount(); i++) {
            keys.add(Bytes.ofUtf8("key" + i));
        }
    }

    /** Runs one seed through up to {@code maxCrashes} crashes. */
    public static Result run(long seed, int maxCrashes, PlantedBugs bugs) {
        return new EngineSimulation(seed, maxCrashes, bugs).run();
    }

    private Result run() {
        Optional<String> flipped = Optional.empty(); // a file damaged at the last crash
        while (crashes < maxCrashes) {
            SimKernel kernel = new SimKernel(time, trace);
            SimTaskRunner runner = new SimTaskRunner(kernel, tasks, 1_000, settings.maxTaskNanos());
            if (faults.chance(0.1)) {
                // Crash while recovering. Opening takes about a dozen disk operations (repairs, a new
                // manifest), so a crash armed here usually lands inside recovery.
                disk.crashBeforeOperation(faults.nextLongBetween(1, 15));
            }

            LsmEngine engine;
            try {
                engine = LsmEngine.open(disk, runner, settings.engineOptions(), bugs);
            } catch (SimulatedCrash crash) {
                crashDisk();
                continue; // the damaged file, if any, is still damaged: keep expecting detection
            } catch (IOException e) {
                crashDisk(); // an fsync failed while recovering: the node stops, and restarts later
                continue;
            } catch (CorruptionException e) {
                return corruption(flipped, e);
            }

            try {
                if (flipped.isPresent() && !stillExists(flipped.get())) {
                    flipped = Optional.empty(); // obsolete or orphaned: recovery deleted it unread
                }
                if (flipped.isPresent() && flipped.get().endsWith(".wal")) {
                    // A log segment still present after open was replayed, so its damage must have stopped
                    // the open.
                    throw new CheckFailed("a bit flip in " + flipped.get() + " was not detected; recovered "
                            + engine.lastSequence() + ", acknowledged " + acknowledgedSequence);
                }
                checkRecovery(engine);
                if (flipped.isPresent()) {
                    throw new CheckFailed(
                            "a bit flip in live SSTable " + flipped.get() + " was not detected by a full scan");
                }
                runWorkload(kernel, engine);
                LsmEngine.Stats stats = engine.stats();
                flushes += stats.flushes();
                compactions += stats.compactions();
                droppedTombstones += stats.droppedTombstones();
                List<Integer> perLevel = engine.filesPerLevel();
                for (int level = 0; level < perLevel.size(); level++) {
                    if (perLevel.get(level) > 0) {
                        deepestLevel = Math.max(deepestLevel, level);
                    }
                }
                if (engine.compactionRunning()) {
                    crashesDuringCompaction++; // the crash below cuts a compaction short
                } else if (engine.flushRunning()) {
                    crashesDuringFlush++; // the crash below cuts a flush short
                }
            } catch (CheckFailed failed) {
                return result(Optional.empty(), Optional.of(failed.getMessage()));
            } catch (CorruptionException e) {
                return corruption(flipped, e);
            }
            time = kernel.nanoTime() + 1_000_000;
            openScans.clear(); // the process is gone, and its scans with it
            crashDisk();
            flipped = maybeFlipBit();
        }
        return result(Optional.empty(), Optional.empty());
    }

    /** The engine reported damage: correct if a file it uses was damaged, a failure otherwise. */
    private Result corruption(Optional<String> flipped, CorruptionException e) {
        if (flipped.isPresent()) {
            String suffix = flipped.get().substring(flipped.get().lastIndexOf('.'));
            return result(Optional.of(suffix), Optional.empty()); // correctly refused (design 7.8)
        }
        return result(
                Optional.empty(),
                Optional.of("engine reported corruption, but no data was damaged: " + e.getMessage()));
    }

    // ---- One process lifetime ---------------------------------------------------------------------------

    private void runWorkload(SimKernel kernel, LsmEngine engine) {
        long syncFailuresBefore = disk.syncFailuresInjected();
        engine.setListener(new LsmEngine.Listener() {
            @Override
            public void onDurable(long sequence) {
                long issuedUpTo = recoveredSequence + issuedSince.size();
                if (sequence < acknowledgedSequence || sequence > issuedUpTo) {
                    throw new CheckFailed("durable sequence " + sequence + " outside [" + acknowledgedSequence + ", "
                            + issuedUpTo + "]");
                }
                acknowledged += sequence - acknowledgedSequence;
                acknowledgedSequence = sequence;
            }

            @Override
            public void onFailure(Exception error) {
                if (disk.syncFailuresInjected() == syncFailuresBefore) {
                    // Only an injected fsync failure may stop the engine; anything else is a bug, and one
                    // that would otherwise hide as writes that are simply never acknowledged.
                    throw new CheckFailed("the engine failed though no fault was injected: " + error);
                }
                throw new SimulatedCrash("fsync failed, so the node stops (design 7.7): " + error.getMessage());
            }
        });

        int operations = workload.nextInt(settings.operationsPerCycle() + 1);
        long window = 1 + operations * (settings.maxTaskNanos() / 4);
        for (int i = 0; i < operations; i++) {
            kernel.schedule(workload.nextLong(window), "client operation", () -> clientOperation(kernel, engine));
        }
        boolean untilQuiet = false;
        crashInNextCompaction = false;
        switch (faults.nextInt(6)) {
            // Early crashes mostly tear a log write; later ones mostly land inside a flush. Two chances in
            // six, like crashes inside a compaction: both need the most luck to hit.
            case 0, 4 ->
                disk.crashBeforeOperation(
                        faults.chance(0.5) ? faults.nextLongBetween(1, 8) : faults.nextLongBetween(1, 60));
            // Inside a compaction: armed by the first client operation that finds one waiting to run.
            case 3, 5 -> crashInNextCompaction = true;
            case 1 ->
                kernel.schedule(faults.nextLong(window + 1), "crash", () -> {
                    throw new SimulatedCrash("at a random time");
                });
            default -> untilQuiet = true; // run until quiet, then crash
        }
        try {
            kernel.runUntilIdle();
        } catch (SimulatedCrash crash) {
            trace.record(crash.getMessage());
            return;
        }
        if (untilQuiet) {
            finishLongScans();
            kernel.runUntilIdle(); // closing scans may free files to delete
            if (engine.backgroundWorkPending()) {
                throw new CheckFailed("the engine went quiet with work still due: files per level "
                        + engine.filesPerLevel() + ", bytes per level " + engine.bytesPerLevel());
            }
        }
    }

    /** Stops after this many back-to-back stalls of one write: background work has stopped for good. */
    private static final int MAX_STALLS_PER_WRITE = 10_000;

    private void clientOperation(SimKernel kernel, LsmEngine engine) {
        clientOperation(kernel, engine, 0);
    }

    private void clientOperation(SimKernel kernel, LsmEngine engine, int stalls) {
        if (crashInNextCompaction && engine.compactionRunning()) {
            // The job has been submitted but not yet run: crash at one of its own disk operations (or at
            // a log write that gets in first).
            crashInNextCompaction = false;
            disk.crashBeforeOperation(faults.nextLongBetween(1, 40));
        }
        Bytes key = keys.get(workload.nextInt(keys.size()));
        try {
            if (!openScans.isEmpty() && workload.chance(0.2)) {
                advanceLongScan(openScans.get(workload.nextInt(openScans.size())));
                return;
            }
            if (workload.chance(0.03)) {
                startLongScan(engine);
                return;
            }
            if (workload.chance(0.05)) {
                checkScan(engine, issued, workload.chance(0.5) ? Optional.of(key) : Optional.empty(), "scan");
                return;
            }
            if (workload.chance(0.3)) {
                Optional<Bytes> actual = engine.get(key);
                Optional<Bytes> expected = Optional.ofNullable(issued.get(key));
                reads++;
                if (!actual.equals(expected)) {
                    throw new CheckFailed("read of " + key + " returned " + actual + ", expected " + expected);
                }
                return;
            }
        } catch (IOException e) {
            throw new CheckFailed("read failed on a disk that never fails reads: " + e);
        }
        // design 6.11: hold the write back while the engine asks for it, then try again.
        WriteStall stall = engine.writeStall();
        boolean slowed = stall == WriteStall.SLOWDOWN && stalls == 0;
        if (stall == WriteStall.STOP || slowed) {
            if (stalls >= MAX_STALLS_PER_WRITE) {
                throw new CheckFailed("writes stopped for good: files per level " + engine.filesPerLevel());
            }
            stalledWrites++;
            long delay = slowed ? WriteStall.SLOWDOWN_DELAY_MICROS * 1_000 : 1 + settings.maxTaskNanos() / 4;
            kernel.schedule(delay, "stalled write", () -> clientOperation(kernel, engine, stalls + 1));
            return;
        }
        WriteBatch.Builder batch = WriteBatch.builder();
        int size = (int) workload.nextLongBetween(1, 3);
        for (int i = 0; i < size; i++) {
            Bytes target = i == 0 ? key : keys.get(workload.nextInt(keys.size()));
            if (workload.chance(0.25)) {
                batch.delete(target);
            } else {
                // Unique per write, so a wrong value always shows which write it came from (design 12.7).
                String padding = "x".repeat(workload.nextInt(settings.maxValuePadding() + 1));
                batch.put(target, Bytes.ofUtf8("v" + (++valueCounter) + padding));
            }
        }
        WriteBatch built = batch.build();
        long sequence = engine.lastSequence() + 1;
        engine.write(built, sequence);
        issuedSince.add(built);
        apply(issued, built);
        writes++;
    }

    // ---- Checks -----------------------------------------------------------------------------------------

    /** The rule of design 12.8, checked right after the engine has recovered. */
    private void checkRecovery(LsmEngine engine) {
        long p = engine.lastSequence();
        long issuedUpTo = recoveredSequence + issuedSince.size();
        if (p < acknowledgedSequence) {
            throw new CheckFailed("acknowledged write lost: recovered up to sequence " + p + ", but "
                    + acknowledgedSequence + " was acknowledged");
        }
        if (p > issuedUpTo) {
            throw new CheckFailed("recovered sequence " + p + ", but only " + issuedUpTo + " were issued");
        }
        if (engine.flushedSequence() > p) {
            throw new CheckFailed("flushed sequence " + engine.flushedSequence() + " is past the recovered " + p);
        }
        TreeMap<Bytes, Bytes> expected = new TreeMap<>(recovered);
        for (WriteBatch batch : issuedSince.subList(0, (int) (p - recoveredSequence))) {
            apply(expected, batch);
        }
        try {
            // Every byte of every live SSTable is read here: the scan walks every data block, and opening
            // each table checks its footer, index, filter and properties.
            checkScan(engine, expected, Optional.empty(), "after recovering to sequence " + p + ", the scan");
            for (Bytes key : keys) {
                Optional<Bytes> actual = engine.get(key);
                Optional<Bytes> wanted = Optional.ofNullable(expected.get(key));
                if (!actual.equals(wanted)) {
                    throw new CheckFailed("after recovering to sequence " + p + ", " + key + " is " + actual
                            + " but the model says " + wanted);
                }
            }
        } catch (IOException e) {
            throw new CheckFailed("read failed on a disk that never fails reads: " + e);
        }
        if (engine.durableSequence() != p) {
            throw new CheckFailed("durable sequence " + engine.durableSequence() + " after recovering to " + p);
        }
        for (String repair : engine.recovery().orElseThrow().repairs()) {
            trace.record("repair " + repair);
            if (repair.contains("torn")) {
                tornTails++;
            }
        }
        for (String note : engine.openNotes()) {
            trace.record("open " + note);
            if (note.contains("torn")) {
                tornTails++; // a torn manifest edit, ignored
            }
        }
        // Writes after p are gone for good; the next write reuses sequence p + 1.
        recovered = expected;
        recoveredSequence = p;
        issuedSince.clear();
        issued = new TreeMap<>(expected);
        acknowledgedSequence = p;
    }

    /** A scan from the start, or from {@code from}, must list exactly the model's keys and values. */
    private void checkScan(LsmEngine engine, TreeMap<Bytes, Bytes> model, Optional<Bytes> from, String what)
            throws IOException {
        List<String> seen = new ArrayList<>();
        try (KvIterator it = engine.iterator()) {
            if (from.isPresent()) {
                it.seek(from.get());
            } else {
                it.seekToFirst();
            }
            for (; it.isValid(); it.next()) {
                seen.add(it.key() + "=" + it.value());
            }
        }
        Map<Bytes, Bytes> expected = from.isPresent() ? model.tailMap(from.get(), true) : model;
        List<String> wanted = new ArrayList<>();
        expected.forEach((k, v) -> wanted.add(k + "=" + v));
        scans++;
        if (!seen.equals(wanted)) {
            throw new CheckFailed(what + (from.isPresent() ? " from " + from.get() : "") + " returned " + seen
                    + ", expected " + wanted);
        }
    }

    /**
     * Opens a scan to be read a little at a time while writes, flushes and compactions go on. It must end up
     * listing exactly the model as it was now (ADR 0029, ADR 0033).
     */
    private void startLongScan(LsmEngine engine) throws IOException {
        KvIterator it = engine.iterator();
        it.seekToFirst();
        openScans.add(new LongScan(it, new TreeMap<>(issued), new ArrayList<>()));
    }

    /** Reads a few more keys of a long scan; checks and closes it at its end. */
    private void advanceLongScan(LongScan scan) throws IOException {
        int steps = 1 + workload.nextInt(4);
        for (int i = 0; i < steps && scan.iterator().isValid(); i++) {
            scan.seen().add(scan.iterator().key() + "=" + scan.iterator().value());
            scan.iterator().next();
        }
        if (!scan.iterator().isValid()) {
            finishLongScan(scan);
        }
    }

    /** Reads every long scan to its end and checks it. */
    private void finishLongScans() {
        try {
            for (LongScan scan : List.copyOf(openScans)) {
                for (; scan.iterator().isValid(); scan.iterator().next()) {
                    scan.seen()
                            .add(scan.iterator().key() + "=" + scan.iterator().value());
                }
                finishLongScan(scan);
            }
        } catch (IOException e) {
            throw new CheckFailed("read failed on a disk that never fails reads: " + e);
        }
    }

    private void finishLongScan(LongScan scan) {
        scan.iterator().close();
        openScans.remove(scan);
        longScans++;
        List<String> wanted = new ArrayList<>();
        scan.model().forEach((k, v) -> wanted.add(k + "=" + v));
        if (!scan.seen().equals(wanted)) {
            throw new CheckFailed("a scan kept open across later writes returned " + scan.seen()
                    + ", but when it began the model was " + wanted);
        }
    }

    private static void apply(TreeMap<Bytes, Bytes> model, WriteBatch batch) {
        for (WriteBatch.Op op : batch.ops()) {
            switch (op) {
                case WriteBatch.Put put -> model.put(put.key(), put.value());
                case WriteBatch.Delete delete -> model.remove(delete.key());
            }
        }
    }

    // ---- Faults -----------------------------------------------------------------------------------------

    private void crashDisk() {
        disk.crash();
        crashes++;
    }

    private boolean stillExists(String path) {
        try {
            return disk.exists(path);
        } catch (IOException e) {
            throw new IllegalStateException("the simulated disk failed outside the code under test", e);
        }
    }

    /**
     * Sometimes flips one bit in a file that holds flushed data: an SSTable, or an older log segment.
     *
     * <p>The last log segment is never chosen: a crash can tear it, and damage there is indistinguishable
     * from a torn write (design 7.8). If the last segment is too short to hold a header, recovery will delete
     * it, making the one before it the last, so that one is skipped too. The manifest is never chosen, for
     * the same reason: its last edit may be torn.
     *
     * @return the damaged file, if a bit was flipped
     */
    private Optional<String> maybeFlipBit() {
        if (!faults.chance(settings.bitFlipProbability())) {
            return Optional.empty();
        }
        try {
            List<String> segments = new ArrayList<>();
            List<String> candidates = new ArrayList<>();
            for (String name : disk.list(DIRECTORY)) {
                if (name.endsWith(".wal")) {
                    segments.add(DIRECTORY + "/" + name);
                } else if (name.endsWith(".sst")) {
                    candidates.add(DIRECTORY + "/" + name);
                }
            }
            int olderSegments = segments.size() - 1;
            if (!segments.isEmpty() && disk.size(segments.getLast()) <= LogFormat.HEADER_BYTES) {
                olderSegments--;
            }
            for (int i = 0; i < olderSegments; i++) {
                candidates.add(segments.get(i));
            }
            if (candidates.isEmpty()) {
                return Optional.empty();
            }
            String target = candidates.get(faults.nextInt(candidates.size()));
            long size = disk.size(target);
            if (size == 0) {
                return Optional.empty();
            }
            disk.flipBit(target, faults.nextLong(size), faults.nextInt(8));
            return Optional.of(target);
        } catch (IOException e) {
            throw new IllegalStateException("the simulated disk failed outside the code under test", e);
        }
    }

    private Result result(Optional<String> corruptionDetectedIn, Optional<String> failure) {
        Objects.requireNonNull(failure);
        return new Result(
                seed,
                settings,
                crashes,
                writes,
                acknowledged,
                reads,
                scans,
                flushes,
                crashesDuringFlush,
                compactions,
                crashesDuringCompaction,
                droppedTombstones,
                deepestLevel,
                longScans,
                stalledWrites,
                tornTails,
                corruptionDetectedIn,
                trace.hash(),
                failure.map(message -> "seed " + seed + ": " + message));
    }
}
