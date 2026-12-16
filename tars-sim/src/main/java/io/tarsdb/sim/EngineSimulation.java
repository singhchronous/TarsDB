package io.tarsdb.sim;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.log.LogFormat;
import io.tarsdb.storage.KvIterator;
import io.tarsdb.storage.LsmEngine;
import io.tarsdb.storage.WriteBatch;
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
 *       as durable. Check every read and scan against the model. Memtables are tiny, so flushes to SSTables
 *       run constantly and the crashes land in the middle of them (design 12.8).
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
            int operationsPerCycle,
            double syncFailureProbability,
            double zeroFillProbability,
            double bitFlipProbability,
            long maxTaskNanos) {

        static Settings from(SplitMix64 random) {
            return new Settings(
                    (int) random.nextLongBetween(1, 32),
                    random.nextInt(64),
                    random.nextLongBetween(64, 2048),
                    // Mostly tiny, so flushes overlap crashes; sometimes large, so most crashes hit the log.
                    random.chance(0.3) ? 1L << 20 : random.nextLongBetween(100, 4096),
                    (int) random.nextLongBetween(32, 1024),
                    random.nextLongBetween(0, 16_384),
                    (int) random.nextLongBetween(1, 8),
                    random.nextLongBetween(128, 4096),
                    (int) random.nextLongBetween(1, 80),
                    random.chance(0.3) ? 0.05 : 0.0,
                    random.chance(0.5) ? 0.5 : 0.0,
                    random.chance(0.3) ? 0.05 : 0.0,
                    random.nextLongBetween(10_000, 3_000_000));
        }

        LsmEngine.Options engineOptions() {
            return new LsmEngine.Options(
                    DIRECTORY,
                    segmentBytes,
                    memtableBytes,
                    blockBytes,
                    blockCacheBytes,
                    tableCacheFiles,
                    manifestBytes);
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
    private int tornTails;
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
                flushes += engine.flushesCompleted();
                if (engine.flushInFlight()) {
                    crashesDuringFlush++; // the crash below cuts a flush short
                }
            } catch (CheckFailed failed) {
                return result(Optional.empty(), Optional.of(failed.getMessage()));
            } catch (CorruptionException e) {
                return corruption(flipped, e);
            }
            time = kernel.nanoTime() + 1_000_000;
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
        engine.setDurabilityListener(new LsmEngine.DurabilityListener() {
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
            kernel.schedule(workload.nextLong(window), "client operation", () -> clientOperation(engine));
        }
        switch (faults.nextInt(3)) {
            // Early crashes mostly tear a log write; later ones mostly land inside a flush.
            case 0 ->
                disk.crashBeforeOperation(
                        faults.chance(0.5) ? faults.nextLongBetween(1, 8) : faults.nextLongBetween(1, 60));
            case 1 ->
                kernel.schedule(faults.nextLong(window + 1), "crash", () -> {
                    throw new SimulatedCrash("at a random time");
                });
            default -> {} // run until quiet, then crash
        }
        try {
            kernel.runUntilIdle();
        } catch (SimulatedCrash crash) {
            trace.record(crash.getMessage());
        }
    }

    private void clientOperation(LsmEngine engine) {
        Bytes key = keys.get(workload.nextInt(keys.size()));
        try {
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
        for (String repair : engine.recovery().repairs()) {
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
        KvIterator it = engine.iterator();
        if (from.isPresent()) {
            it.seek(from.get());
        } else {
            it.seekToFirst();
        }
        Map<Bytes, Bytes> expected = from.isPresent() ? model.tailMap(from.get(), true) : model;
        List<String> seen = new ArrayList<>();
        for (; it.isValid(); it.next()) {
            seen.add(it.key() + "=" + it.value());
        }
        List<String> wanted = new ArrayList<>();
        expected.forEach((k, v) -> wanted.add(k + "=" + v));
        scans++;
        if (!seen.equals(wanted)) {
            throw new CheckFailed(what + (from.isPresent() ? " from " + from.get() : "") + " returned " + seen
                    + ", expected " + wanted);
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
                tornTails,
                corruptionDetectedIn,
                trace.hash(),
                failure.map(message -> "seed " + seed + ": " + message));
    }
}
