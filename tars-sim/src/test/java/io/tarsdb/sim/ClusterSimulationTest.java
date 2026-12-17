package io.tarsdb.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.tarsdb.common.PlantedBug;
import io.tarsdb.common.PlantedBugs;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/**
 * Milestone 4's exit condition (design 17.1): "thousands of seeds with partitions and crashes: never two
 * leaders in a term; a leader always emerges in calm phases". Plus the checks that make that claim mean
 * something: runs are deterministic, plans really contain the faults, a saved plan replays the same run, and
 * the simulator catches the election bugs planted in milestone 4 (B1, B16; ADR 0039).
 */
class ClusterSimulationTest {

    private static final int SEEDS = 2_000;

    @Test
    void electionsStaySafeAndLiveAcrossThousandsOfSeeds() {
        long events = 0;
        long chaos = 0;
        long faults = 0;
        long crashes = 0;
        long linkFaults = 0;
        long leaders = 0;
        long messages = 0;
        long lost = 0;
        long duplicated = 0;
        long highestTerm = 0;
        long slowestCalm = 0;
        int lanSeeds = 0;
        int fiveNodeSeeds = 0;
        for (long seed = 1; seed <= SEEDS; seed++) {
            ClusterSimulation.Result r = ClusterSimulation.run(seed, PlantedBugs.none());
            if (!r.passed()) {
                fail(r.failure().orElseThrow() + "\nplan:\n" + r.plan());
            }
            events += r.events();
            chaos += r.chaosPhases();
            faults += r.faults();
            crashes += r.crashes();
            linkFaults += r.linkFaults();
            leaders += r.leaders();
            messages += r.messages();
            lost += r.lost();
            duplicated += r.duplicated();
            highestTerm = Math.max(highestTerm, r.terms());
            slowestCalm = Math.max(slowestCalm, r.slowestCalmNanos());
            lanSeeds += r.lan() ? 1 : 0;
            fiveNodeSeeds += r.nodes() == 5 ? 1 : 0;
        }
        System.out.printf(
                Locale.ROOT,
                "cluster simulation: %d seeds (%d with 5 nodes, %d on a LAN), %d events, %d chaos phases, %d faults"
                        + " (%d crashes, %d partitions, cuts, bridges and isolated leaders), %d leaders elected,"
                        + " highest term %d, %d messages (%d lost, %d duplicated), slowest calm phase settled in"
                        + " %.2f s%n",
                SEEDS,
                fiveNodeSeeds,
                lanSeeds,
                events,
                chaos,
                faults,
                crashes,
                linkFaults,
                leaders,
                highestTerm,
                messages,
                lost,
                duplicated,
                slowestCalm / 1e9);
        assertTrue(chaos >= SEEDS, "every seed has at least one chaos phase");
        assertTrue(crashes > 5_000, "crashes: " + crashes);
        assertTrue(linkFaults > 10_000, "link faults: " + linkFaults);
        assertTrue(leaders > 5_000, "leaders: " + leaders);
        assertTrue(lost > messages / 20, "lost: " + lost);
        assertTrue(duplicated > 0);
        assertTrue(lanSeeds > SEEDS / 3 && fiveNodeSeeds > SEEDS / 3, "both networks and both sizes are used");
    }

    @Test
    void aSeedAlwaysReplaysTheSameRun() {
        // design 13.4
        for (long seed = 1; seed <= 30; seed++) {
            assertEquals(
                    ClusterSimulation.run(seed, PlantedBugs.none()), ClusterSimulation.run(seed, PlantedBugs.none()));
        }
    }

    @Test
    void aSavedPlanReplaysTheSameRun() {
        for (long seed = 1; seed <= 30; seed++) {
            ClusterSimulation.Result generated = ClusterSimulation.run(seed, PlantedBugs.none());
            ClusterSimulation.Result replayed =
                    ClusterSimulation.run(seed, FaultPlan.parse(generated.plan()), PlantedBugs.none());
            assertEquals(generated, replayed);
        }
    }

    @Test
    void catchesPlantedBugB1VoteNotFlushedBeforeReplying() {
        assertCaught(PlantedBug.B1, 100, "durability before promise");
    }

    @Test
    void catchesPlantedBugB16ElectionTimeoutNotRandomised() {
        assertCaught(PlantedBug.B16, 3_000, "liveness");
    }

    private static void assertCaught(PlantedBug bug, int maxSeeds, String checker) {
        for (long seed = 1; seed <= maxSeeds; seed++) {
            ClusterSimulation.Result result = ClusterSimulation.run(seed, PlantedBugs.of(bug));
            if (!result.passed()) {
                String failure = result.failure().get();
                System.out.println(bug + " caught at seed " + seed + ": " + failure);
                assertTrue(failure.contains(checker), "caught, but by another check: " + failure);
                return;
            }
        }
        fail(bug + " (" + bug.description() + ") was not caught in " + maxSeeds + " seeds");
    }
}
