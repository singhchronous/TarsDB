package io.tarsdb.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.tarsdb.common.PlantedBug;
import io.tarsdb.common.PlantedBugs;
import java.util.Arrays;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/**
 * The exit conditions of milestones 4 and 5 (design 17.1): across thousands of seeds with partitions, crashes
 * and message faults, never two leaders in a term, a leader always emerges in calm phases, the Raft
 * invariants always hold, and the clients' whole history is linearizable. Plus the checks that make that
 * claim mean something: runs are deterministic, plans really contain the faults, a saved plan replays the
 * same run, and the simulator catches the planted bugs B1 to B5, B9 and B16 (design 13.5).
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
        int smallBatchSeeds = 0;
        long operations = 0;
        long indeterminate = 0;
        long committed = 0;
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
            smallBatchSeeds += r.smallBatches() ? 1 : 0;
            operations += r.operations();
            indeterminate += r.indeterminate();
            committed += r.committed();
        }
        System.out.printf(
                Locale.ROOT,
                "cluster simulation: %d seeds (%d with 5 nodes, %d on a LAN), %d events, %d chaos phases, %d faults"
                        + " (%d crashes, %d partitions, cuts, bridges and isolated leaders), %d leaders elected,"
                        + " highest term %d, %d messages (%d lost, %d duplicated), slowest calm phase settled in"
                        + " %.2f s; %d client operations checked linearizable (%d writes indeterminate), %d"
                        + " entries committed, %d seeds with one-entry batches%n",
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
                slowestCalm / 1e9,
                operations,
                indeterminate,
                committed,
                smallBatchSeeds);
        assertTrue(chaos >= SEEDS, "every seed has at least one chaos phase");
        assertTrue(crashes > 5_000, "crashes: " + crashes);
        assertTrue(linkFaults > 10_000, "link faults: " + linkFaults);
        assertTrue(leaders > 5_000, "leaders: " + leaders);
        assertTrue(lost > messages / 20, "lost: " + lost);
        assertTrue(duplicated > 0);
        assertTrue(lanSeeds > SEEDS / 3 && fiveNodeSeeds > SEEDS / 3, "both networks and both sizes are used");
        assertTrue(smallBatchSeeds > SEEDS / 3, "both batch limits are used");
        assertTrue(operations > 200L * SEEDS, "client operations: " + operations);
        assertTrue(indeterminate > 0, "some writes end indeterminate, so the checker meets them");
        assertTrue(committed > 100L * SEEDS, "entries committed: " + committed);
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
    void catchesPlantedBugB2OldTermEntryCommittedByCountingCopies() {
        // The hardest one: it needs three leaders in a row, cut off at just the wrong moments (ADR 0044).
        assertCaught(PlantedBug.B2, 3_000, "leader completeness", "state machine safety", "linearizability");
    }

    @Test
    void catchesPlantedBugB3FollowerTruncatesOnAnyShorterRequest() {
        assertCaught(PlantedBug.B3, 100, "leader completeness", "monotonic commit", "linearizability");
    }

    @Test
    void catchesPlantedBugB4SuccessBeforeFlushingEntries() {
        assertCaught(PlantedBug.B4, 100, "durability before promise");
    }

    @Test
    void catchesPlantedBugB5OutOfDateCandidateWinsVotes() {
        assertCaught(PlantedBug.B5, 300, "leader completeness");
    }

    @Test
    void catchesPlantedBugB9SessionDuplicateCheckDisabled() {
        assertCaught(PlantedBug.B9, 300, "linearizability");
    }

    @Test
    void catchesPlantedBugB16ElectionTimeoutNotRandomised() {
        assertCaught(PlantedBug.B16, 3_000, "liveness");
    }

    private static void assertCaught(PlantedBug bug, int maxSeeds, String... checkers) {
        for (long seed = 1; seed <= maxSeeds; seed++) {
            ClusterSimulation.Result result = ClusterSimulation.run(seed, PlantedBugs.of(bug));
            if (!result.passed()) {
                String failure = result.failure().get();
                System.out.println(bug + " caught at seed " + seed + ": " + failure);
                assertTrue(
                        Arrays.stream(checkers).anyMatch(failure::contains),
                        "caught, but by another check: " + failure);
                return;
            }
        }
        fail(bug + " (" + bug.description() + ") was not caught in " + maxSeeds + " seeds");
    }
}
