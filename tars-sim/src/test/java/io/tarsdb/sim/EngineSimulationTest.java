package io.tarsdb.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.tarsdb.common.PlantedBug;
import io.tarsdb.common.PlantedBugs;
import org.junit.jupiter.api.Test;

/**
 * The engine's exit conditions (design 17.1). Milestone 1: a put-and-get store survives 10,000 simulated
 * crashes against the reference model. Milestone 2: the model test passes with flushes overlapping crashes.
 * Plus the checks that make those claims mean something: the run is deterministic, it really does crash in
 * the middle of flushes, and the simulator catches the planted bugs of the log and the flush.
 */
class EngineSimulationTest {

    private static final int CRASHES_PER_SEED = 10;
    private static final int TARGET_CRASHES = 10_000;

    @Test
    void storeSurvivesTenThousandCrashes() {
        int crashes = 0;
        long writes = 0;
        long acknowledged = 0;
        long reads = 0;
        long scans = 0;
        long flushes = 0;
        int crashesDuringFlush = 0;
        int tornTails = 0;
        int logFlipsDetected = 0;
        int tableFlipsDetected = 0;
        long seed = 0;
        while (crashes < TARGET_CRASHES) {
            seed++;
            EngineSimulation.Result result = EngineSimulation.run(seed, CRASHES_PER_SEED, PlantedBugs.none());
            if (!result.passed()) {
                fail(result.failure().orElseThrow() + "\nsettings: " + result.settings());
            }
            crashes += result.crashes();
            writes += result.writes();
            acknowledged += result.acknowledged();
            reads += result.reads();
            scans += result.scans();
            flushes += result.flushes();
            crashesDuringFlush += result.crashesDuringFlush();
            tornTails += result.tornTails();
            logFlipsDetected +=
                    result.corruptionDetectedIn().filter(".wal"::equals).isPresent() ? 1 : 0;
            tableFlipsDetected +=
                    result.corruptionDetectedIn().filter(".sst"::equals).isPresent() ? 1 : 0;
        }
        System.out.printf(
                "engine simulation: %d seeds, %d crashes, %d writes (%d acknowledged), %d reads and %d scans"
                        + " checked, %d flushes (%d cut short by a crash), %d torn tails repaired, bit flips"
                        + " detected: %d in log segments, %d in SSTables%n",
                seed,
                crashes,
                writes,
                acknowledged,
                reads,
                scans,
                flushes,
                crashesDuringFlush,
                tornTails,
                logFlipsDetected,
                tableFlipsDetected);
        // The run must actually exercise the interesting paths, or passing proves little.
        assertTrue(tornTails > 100, "too few torn tails: " + tornTails);
        assertTrue(flushes > 1_000, "too few flushes: " + flushes);
        // Milestone 2's exit condition is about exactly this case (design 17.1).
        assertTrue(crashesDuringFlush > 500, "too few crashes during a flush: " + crashesDuringFlush);
        assertTrue(logFlipsDetected > 5, "too few log bit flips: " + logFlipsDetected);
        assertTrue(tableFlipsDetected > 5, "too few SSTable bit flips: " + tableFlipsDetected);
        assertTrue(acknowledged > writes / 2, "too few writes acknowledged: " + acknowledged + " of " + writes);
    }

    @Test
    void sameSeedReplaysExactly() {
        // design 13.4: run twice, compare a hash of every event and disk operation.
        for (long seed = 1; seed <= 20; seed++) {
            EngineSimulation.Result first = EngineSimulation.run(seed, CRASHES_PER_SEED, PlantedBugs.none());
            EngineSimulation.Result second = EngineSimulation.run(seed, CRASHES_PER_SEED, PlantedBugs.none());
            assertEquals(first, second, "seed " + seed + " did not replay exactly");
        }
        assertNotEquals(
                EngineSimulation.run(1, CRASHES_PER_SEED, PlantedBugs.none()).traceHash(),
                EngineSimulation.run(2, CRASHES_PER_SEED, PlantedBugs.none()).traceHash());
    }

    @Test
    void catchesPlantedBugB11DirectoryNotFlushedAfterCreatingAnSstable() {
        assertCaught(PlantedBug.B11);
    }

    @Test
    void catchesPlantedBugB12ManifestUpdatedBeforeTheSstableIsFlushed() {
        assertCaught(PlantedBug.B12);
    }

    @Test
    void catchesPlantedBugB13MidFileCorruptionTreatedAsTornTail() {
        assertCaught(PlantedBug.B13);
    }

    @Test
    void catchesPlantedBugB15FsyncErrorIgnored() {
        assertCaught(PlantedBug.B15);
    }

    /** A planted bug must make some seed fail (design 13.5); report how many seeds that took. */
    private static void assertCaught(PlantedBug bug) {
        for (long seed = 1; seed <= 2_000; seed++) {
            EngineSimulation.Result result = EngineSimulation.run(seed, CRASHES_PER_SEED, PlantedBugs.of(bug));
            if (!result.passed()) {
                System.out.printf(
                        "%s caught at seed %d: %s%n",
                        bug, seed, result.failure().orElseThrow());
                return;
            }
        }
        fail(bug + " (" + bug.description() + ") was not caught in 2,000 seeds");
    }
}
