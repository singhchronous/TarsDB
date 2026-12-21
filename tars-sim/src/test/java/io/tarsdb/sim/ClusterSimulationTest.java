package io.tarsdb.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.tarsdb.common.PlantedBug;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.common.protocol.ReadMode;
import io.tarsdb.node.RaftNode;
import io.tarsdb.sim.cli.TarsSim;
import java.util.Arrays;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/**
 * The exit conditions of milestones 4 to 7 (design 17.1): across thousands of seeds with partitions, crashes,
 * message faults, pauses, clock faults and disk faults, never two leaders in a term, a leader always emerges in
 * calm phases, the Raft invariants always hold, nodes that applied the same entries hold the same data, and
 * the clients' whole history is linearizable, whether they read by ReadIndex or by lease; lagging followers
 * catch up by snapshot. Plus the checks that make that claim mean something: runs are deterministic, plans
 * really contain the faults, every snapshot path really runs (design 14.5), a saved plan replays the same
 * run, and the simulator catches the planted bugs B1 to B9 and B13 to B16 (design 13.5).
 *
 * <p>Seeds run in parallel, one simulation per thread, as {@code tars-sim run} runs them (design 12.9).
 */
class ClusterSimulationTest {

    private static final int SEEDS = 2_000;
    private static final int THREADS = Runtime.getRuntime().availableProcessors();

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
        int shortLogSeeds = 0;
        long operations = 0;
        long indeterminate = 0;
        long committed = 0;
        long timeFaults = 0;
        int leaseSeeds = 0;
        int fewestClients = Integer.MAX_VALUE;
        int mostClients = 0;
        int fewestKeys = Integer.MAX_VALUE;
        int mostKeys = 0;
        long diskFaults = 0;
        long lostNodes = 0;
        RaftNode.Counters snapshots = RaftNode.Counters.ZERO;
        for (ClusterSimulation.Result r : TarsSim.runSeeds(1, SEEDS, PlantedBugs.none(), THREADS)) {
            if (!r.passed()) {
                fail(ClusterSimulation.report(r));
            }
            timeFaults += r.timeFaults();
            diskFaults += r.diskFaults();
            lostNodes += r.lostNodes();
            snapshots = snapshots.plus(r.snapshots());
            leaseSeeds += r.readMode() == ReadMode.LEASE ? 1 : 0;
            fewestClients = Math.min(fewestClients, r.clients());
            mostClients = Math.max(mostClients, r.clients());
            fewestKeys = Math.min(fewestKeys, r.keys());
            mostKeys = Math.max(mostKeys, r.keys());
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
            shortLogSeeds += r.shortLogs() ? 1 : 0;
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
                        + " entries committed, %d seeds with one-entry batches; %d pauses and clock faults; %d"
                        + " seeds reading by lease; %d to %d clients on %d to %d keys%n",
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
                smallBatchSeeds,
                timeFaults,
                leaseSeeds,
                fewestClients,
                mostClients,
                fewestKeys,
                mostKeys);
        System.out.printf(
                Locale.ROOT,
                "snapshots: %d seeds with short logs, %d disk faults (%d nodes lost to bit flips); %s%n",
                shortLogSeeds,
                diskFaults,
                lostNodes,
                snapshots);
        assertTrue(chaos >= SEEDS, "every seed has at least one chaos phase");
        assertTrue(crashes > 4_000, "crashes: " + crashes);
        assertTrue(linkFaults > 10_000, "link faults: " + linkFaults);
        assertTrue(leaders > 5_000, "leaders: " + leaders);
        assertTrue(lost > messages / 100, "lost: " + lost); // over 1%: loss faults really drop messages
        assertTrue(duplicated > 0);
        assertTrue(lanSeeds > SEEDS / 3 && fiveNodeSeeds > SEEDS / 3, "both networks and both sizes are used");
        assertTrue(smallBatchSeeds > SEEDS / 3, "both batch limits are used");
        assertTrue(shortLogSeeds > SEEDS / 3 && shortLogSeeds < SEEDS * 2 / 3, "short and long logs are both used");
        assertTrue(operations > 200L * SEEDS, "client operations: " + operations);
        assertTrue(indeterminate > 0, "some writes end indeterminate, so the checker meets them");
        assertTrue(committed > 100L * SEEDS, "entries committed: " + committed);
        assertTrue(timeFaults > SEEDS, "pauses and clock faults: " + timeFaults);
        assertTrue(leaseSeeds > SEEDS / 3 && leaseSeeds < SEEDS * 2 / 3, "both read paths are used: " + leaseSeeds);
        // design 12.7: 3 to 10 clients on 5 to 20 keys (ADR 0046)
        assertEquals(3, fewestClients);
        assertEquals(10, mostClients);
        assertEquals(5, fewestKeys);
        assertEquals(20, mostKeys);
        // design 14.5: a rare path that never ran is untested, however many seeds pass
        assertTrue(diskFaults > SEEDS / 2, "disk faults: " + diskFaults);
        assertTrue(lostNodes > 0, "bit flips that stopped a node: " + lostNodes);
        assertTrue(snapshots.installs() > 0, "snapshots installed: " + snapshots);
        assertTrue(snapshots.installRecoveries() > 0, "interrupted installs recovered: " + snapshots);
        assertTrue(snapshots.chunksResent() > 0, "transfers resumed after a lost chunk: " + snapshots);
        assertTrue(snapshots.transfersRestarted() > 0, "transfers restarted after a follower restart: " + snapshots);
        assertTrue(snapshots.logTruncations() > 0, "log truncations: " + snapshots);
        assertTrue(snapshots.segmentDrops() > 0, "log segments deleted: " + snapshots);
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
    void catchesPlantedBugB6ReadsServedWithNoLeadershipCheck() {
        assertCaught(PlantedBug.B6, 300, "linearizability");
    }

    @Test
    void catchesPlantedBugB7LeaseReadsWithClockSkew() {
        // A leader cut off with a slow clock keeps a lease it no longer deserves (ADR 0046). Measured over
        // 12,000 seeds: 6 caught before pipelining, 3 after (ADR 0057), about 1 in 2,700 pooled. The old budget
        // of 3,000 passed only because seed 418 happened to catch it; 10,000 misses at that rate about one
        // time in 40, and the first catch is now seed 8256.
        assertCaught(PlantedBug.B7, 10_000, "linearizability");
    }

    @Test
    void catchesPlantedBugB8ReadIndexBeforeTheLeaderCommitsInItsTerm() {
        assertCaught(PlantedBug.B8, 3_000, "linearizability");
    }

    @Test
    void catchesPlantedBugB9SessionDuplicateCheckDisabled() {
        assertCaught(PlantedBug.B9, 300, "linearizability");
    }

    @Test
    void catchesPlantedBugB13MidFileLogCorruptionTreatedAsATornTail() {
        // the log loses entries the state machine has applied, or a term it had promised
        assertCaught(PlantedBug.B13, 300, "node failure", "monotonic term", "durability before promise");
    }

    @Test
    void catchesPlantedBugB14SnapshotInstallWithoutTheIntentRecord() {
        // a crash mid-install leaves the engine and the log out of step, and nothing at startup mends it
        assertCaught(PlantedBug.B14, 300, "node failure");
    }

    @Test
    void catchesPlantedBugB15FsyncErrorIgnored() {
        // what the failed fsync dropped is missing after the next crash: a hole in the log, or a lost term
        assertCaught(PlantedBug.B15, 300, "node failure", "monotonic term", "durability before promise");
    }

    @Test
    void catchesPlantedBugB16ElectionTimeoutNotRandomised() {
        assertCaught(PlantedBug.B16, 3_000, "liveness");
    }

    /** Runs seeds in parallel batches until one fails; the first failing seed must fail by one of {@code checkers}. */
    private static void assertCaught(PlantedBug bug, int maxSeeds, String... checkers) {
        int batch = THREADS; // a small batch: some seeds past the first failure can be slow under a bug
        for (long first = 1; first <= maxSeeds; first += batch) {
            long last = Math.min(maxSeeds, first + batch - 1);
            for (ClusterSimulation.Result result : TarsSim.runSeeds(first, last, PlantedBugs.of(bug), THREADS)) {
                if (!result.passed()) {
                    String failure = result.failure().get();
                    System.out.println(bug + " caught at seed " + result.seed() + ": " + failure);
                    assertTrue(
                            Arrays.asList(checkers).contains(result.checker()), "caught by another check: " + failure);
                    return;
                }
            }
        }
        fail(bug + " (" + bug.description() + ") was not caught in " + maxSeeds + " seeds");
    }
}
