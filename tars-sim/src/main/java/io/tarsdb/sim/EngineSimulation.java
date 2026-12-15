package io.tarsdb.sim;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.log.LogFormat;
import io.tarsdb.storage.LsmEngine;
import io.tarsdb.storage.WriteBatch;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The storage engine simulator: the engine against a plain sorted map, through many crashes (design 12.8).
 *
 * <p>One run, for one seed:
 *
 * <ol>
 *   <li>Open the engine on the simulated disk and check what it recovered against the reference model.
 *   <li>Apply random writes and reads at random virtual times. Track which writes were acknowledged as
 *       durable. Check every read against the model.
 *   <li>Crash: at a random disk operation, at a random time, when a flush fails, or once all is quiet.
 *       Apply the crash to the disk. Sometimes also flip a bit in an older, fully flushed log segment.
 *   <li>Repeat.
 * </ol>
 *
 * <p><b>The rule checked after every crash</b> (design 12.8): every acknowledged write is present; no write
 * that was never issued is present; unacknowledged writes may be present or absent, but the engine's
 * contents must equal the model after <em>some prefix</em> of the writes in the order they were issued.
 * The engine reports how far it recovered (its last sequence number, {@code p}); the check demands {@code
 * acknowledged <= p <= issued} and that every key holds exactly what the model holds after write {@code p}.
 *
 * <p>After a bit flip the engine must refuse to start (design 7.8). That ends the run: a node that refuses to
 * start is a lost node, and here there is no other node to take over.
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
     * @param operationsPerCycle the most client operations between two crashes
     * @param syncFailureProbability chance that one fsync fails
     * @param zeroFillProbability chance that a torn write's lost part reads as zeros
     * @param bitFlipProbability chance, at each crash, of flipping a bit in an older log segment
     * @param maxTaskNanos the longest a background flush takes
     */
    public record Settings(
            int keyCount,
            int maxValuePadding,
            long segmentBytes,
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
                    (int) random.nextLongBetween(1, 80),
                    random.chance(0.3) ? 0.05 : 0.0,
                    random.chance(0.5) ? 0.5 : 0.0,
                    random.chance(0.3) ? 0.05 : 0.0,
                    random.nextLongBetween(10_000, 3_000_000));
        }
    }

    /**
     * What one run did.
     *
     * @param crashes crashes applied to the disk
     * @param writes write batches issued
     * @param acknowledged write batches the engine reported durable
     * @param reads reads checked against the model
     * @param tornTails torn log tails the engine cut off while recovering
     * @param corruptionDetected true if the run ended because the engine correctly refused to start after a
     *     bit flip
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
            int tornTails,
            boolean corruptionDetected,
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
        boolean expectCorruption = false;
        while (crashes < maxCrashes) {
            SimKernel kernel = new SimKernel(time, trace);
            SimTaskRunner runner = new SimTaskRunner(kernel, tasks, 1_000, settings.maxTaskNanos());
            if (faults.chance(0.2)) {
                disk.crashBeforeOperation(faults.nextLongBetween(1, 10)); // crash while recovering
            }

            LsmEngine engine;
            try {
                engine = LsmEngine.open(disk, runner, new LsmEngine.Options(DIRECTORY, settings.segmentBytes()), bugs);
            } catch (SimulatedCrash crash) {
                crashDisk();
                continue;
            } catch (IOException e) {
                crashDisk(); // an fsync failed while repairing the log: the node stops, and restarts later
                continue;
            } catch (CorruptionException e) {
                if (expectCorruption) {
                    return result(true, Optional.empty()); // correctly refused to start (design 7.8)
                }
                return result(
                        false, Optional.of("engine refused to start, but no data was corrupted: " + e.getMessage()));
            }
            if (expectCorruption) {
                return result(
                        false,
                        Optional.of("a bit flip in a flushed log segment was not detected; recovered "
                                + engine.lastSequence() + ", acknowledged " + acknowledgedSequence));
            }

            try {
                checkRecovery(engine);
                runWorkload(kernel, engine);
            } catch (CheckFailed failed) {
                return result(false, Optional.of(failed.getMessage()));
            }
            time = kernel.nanoTime() + 1_000_000;
            crashDisk();
            expectCorruption = maybeFlipBit();
        }
        return result(false, Optional.empty());
    }

    // ---- One process lifetime ---------------------------------------------------------------------------

    private void runWorkload(SimKernel kernel, LsmEngine engine) {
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
                throw new SimulatedCrash("fsync failed, so the node stops (design 7.7): " + error.getMessage());
            }
        });

        int operations = workload.nextInt(settings.operationsPerCycle() + 1);
        long window = 1 + operations * (settings.maxTaskNanos() / 4);
        for (int i = 0; i < operations; i++) {
            kernel.schedule(workload.nextLong(window), "client operation", () -> clientOperation(engine));
        }
        switch (faults.nextInt(3)) {
            case 0 -> disk.crashBeforeOperation(faults.nextLongBetween(1, 40));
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
        if (workload.chance(0.3)) {
            Optional<Bytes> actual = engine.get(key);
            Optional<Bytes> expected = Optional.ofNullable(issued.get(key));
            reads++;
            if (!actual.equals(expected)) {
                throw new CheckFailed("read of " + key + " returned " + actual + ", expected " + expected);
            }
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
        TreeMap<Bytes, Bytes> expected = new TreeMap<>(recovered);
        for (WriteBatch batch : issuedSince.subList(0, (int) (p - recoveredSequence))) {
            apply(expected, batch);
        }
        for (Bytes key : keys) {
            Optional<Bytes> actual = engine.get(key);
            Optional<Bytes> wanted = Optional.ofNullable(expected.get(key));
            if (!actual.equals(wanted)) {
                throw new CheckFailed("after recovering to sequence " + p + ", " + key + " is " + actual
                        + " but the model says " + wanted);
            }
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
        // Writes after p are gone for good; the next write reuses sequence p + 1.
        recovered = expected;
        recoveredSequence = p;
        issuedSince.clear();
        issued = new TreeMap<>(expected);
        acknowledgedSequence = p;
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

    /**
     * Sometimes flips one bit in a fully flushed, older log segment. The last segment is never chosen: a
     * crash can tear it, and damage there is indistinguishable from a torn write (design 7.8). If the last
     * segment is too short to hold a header, recovery will delete it, making the one before it the last, so
     * that one is skipped too.
     *
     * @return true if a bit was flipped, so the engine must now refuse to start
     */
    private boolean maybeFlipBit() {
        if (!faults.chance(settings.bitFlipProbability())) {
            return false;
        }
        try {
            List<String> segments = new ArrayList<>();
            for (String name : disk.list(DIRECTORY)) {
                if (name.endsWith(".wal")) {
                    segments.add(DIRECTORY + "/" + name);
                }
            }
            if (segments.isEmpty()) {
                return false;
            }
            int candidates = segments.size() - 1;
            if (disk.size(segments.getLast()) <= LogFormat.HEADER_BYTES) {
                candidates--;
            }
            if (candidates <= 0) {
                return false;
            }
            String target = segments.get(faults.nextInt(candidates));
            long size = disk.size(target);
            disk.flipBit(target, faults.nextLong(size), faults.nextInt(8));
            return true;
        } catch (IOException e) {
            throw new IllegalStateException("the simulated disk failed outside the code under test", e);
        }
    }

    private Result result(boolean corruptionDetected, Optional<String> failure) {
        Objects.requireNonNull(failure);
        return new Result(
                seed,
                settings,
                crashes,
                writes,
                acknowledged,
                reads,
                tornTails,
                corruptionDetected,
                trace.hash(),
                failure.map(message -> "seed " + seed + ": " + message));
    }
}
