package io.tarsdb.raft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.PlantedBug;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.common.protocol.ReadMode;
import io.tarsdb.env.RandomSource;
import io.tarsdb.raft.Message.AppendEntries;
import io.tarsdb.raft.Message.RequestVote;
import io.tarsdb.raft.Message.RequestVoteReply;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * The election rules (design 8.3, 8.4, 8.7) on cores wired together by hand: messages are delivered in
 * order, instantly, and every record is durable at once, unless a test cuts a link.
 */
class RaftCoreTest {

    private static final RaftOptions OPTIONS = RaftOptions.defaults();

    /** A seeded generator, so timeouts differ per node but every run is the same. */
    private static RandomSource random(long seed) {
        long[] state = {seed};
        return () -> {
            long z = (state[0] += 0x9E3779B97F4A7C15L);
            z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
            z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
            return z ^ (z >>> 31);
        };
    }

    /** A few cores and the messages between them. */
    private static final class Cluster {
        final TreeMap<Integer, RaftCore> cores = new TreeMap<>();
        final ArrayDeque<Object[]> inFlight = new ArrayDeque<>(); // {from, Outbound}
        final TreeSet<String> cut = new TreeSet<>(); // "a>b": messages from a to b are lost
        final List<Message> sent = new ArrayList<>();
        long now; // every node's clock, in nanoseconds: one tick per tick()

        Cluster(int size, PlantedBugs bugs) {
            List<Integer> members = new ArrayList<>();
            for (int i = 1; i <= size; i++) {
                members.add(i);
            }
            for (int id : members) {
                cores.put(id, new RaftCore(id, members, OPTIONS, RaftRecords.Recovered.empty(), 0, random(id), bugs));
            }
        }

        void isolate(int node) {
            for (int other : cores.keySet()) {
                if (other != node) {
                    cut.add(node + ">" + other);
                    cut.add(other + ">" + node);
                }
            }
        }

        void heal() {
            cut.clear();
        }

        /** One tick on every node, then deliver until quiet. */
        void tick() {
            now += RaftOptions.TICK_NANOS;
            for (RaftCore core : cores.values()) {
                core.step(new Input.Tick(now));
                collect(core);
            }
            deliver();
        }

        void ticks(int count) {
            for (int i = 0; i < count; i++) {
                tick();
            }
        }

        final TreeMap<Integer, List<Entry>> applied = new TreeMap<>();
        final TreeMap<Integer, List<Long>> readsReady = new TreeMap<>();
        final List<Integer> snapshotsNeeded = new ArrayList<>();
        final List<Ready.SnapshotChunk> chunks = new ArrayList<>();

        void collect(RaftCore core) {
            Ready ready = core.takeReady();
            for (Outbound out : ready.sendNow()) {
                inFlight.add(new Object[] {core.id(), out});
            }
            for (Outbound out : ready.sendAfterSync()) {
                inFlight.add(new Object[] {core.id(), out}); // records are durable at once here
            }
            applied.computeIfAbsent(core.id(), k -> new ArrayList<>()).addAll(ready.committed());
            for (ReadGrant grant : ready.readsReady()) {
                readsReady.computeIfAbsent(core.id(), k -> new ArrayList<>()).add(grant.readId());
            }
            snapshotsNeeded.addAll(ready.snapshotsNeeded());
            chunks.addAll(ready.snapshotChunks());
            if (!ready.toPersist().isEmpty()) {
                core.step(new Input.LogSynced(core.lastIndex()));
                collect(core);
            }
        }

        void deliver() {
            while (!inFlight.isEmpty()) {
                Object[] next = inFlight.poll();
                int from = (int) next[0];
                Outbound out = (Outbound) next[1];
                sent.add(out.message());
                if (cut.contains(from + ">" + out.to())) {
                    continue;
                }
                RaftCore to = cores.get(out.to());
                to.step(new Input.Receive(from, out.message()));
                collect(to);
            }
        }

        List<RaftCore> leaders() {
            return cores.values().stream().filter(c -> c.role() == Role.LEADER).toList();
        }
    }

    @Test
    void threeNodesElectExactlyOneLeaderWithinTheMaximumTimeout() {
        Cluster cluster = new Cluster(3, PlantedBugs.none());
        cluster.ticks(OPTIONS.electionTicksMax() + 5);
        assertEquals(1, cluster.leaders().size());
        RaftCore leader = cluster.leaders().getFirst();
        assertEquals(1, leader.term(), "PreVote means one election, in term 1");
        for (RaftCore core : cluster.cores.values()) {
            assertEquals(1, core.term());
            assertEquals(leader.id(), core.leaderId().orElseThrow());
        }
        assertEquals(1, leader.log().size(), "the leader's no-op");
        assertTrue(leader.log().getFirst().command().isEmpty());
    }

    @Test
    void anIsolatedNodeNeverRaisesItsTermAndDoesNotDisturbTheLeaderWhenItReturns() {
        Cluster cluster = new Cluster(3, PlantedBugs.none());
        cluster.ticks(OPTIONS.electionTicksMax() + 5);
        RaftCore leader = cluster.leaders().getFirst();
        int follower = leader.id() == 1 ? 2 : 1;
        cluster.isolate(follower);
        cluster.ticks(OPTIONS.electionTicksMax() * 10);
        assertEquals(1, cluster.cores.get(follower).term(), "pre-votes fail, so the term never rises");
        cluster.heal();
        cluster.ticks(OPTIONS.electionTicksMax());
        assertEquals(List.of(leader), cluster.leaders());
        assertEquals(1, leader.term(), "the leader was never forced to step down");
        assertEquals(leader.id(), cluster.cores.get(follower).leaderId().orElseThrow());
    }

    @Test
    void aLeaderCutOffFromTheMajorityStepsDownAndTheMajorityElectsANewOne() {
        Cluster cluster = new Cluster(3, PlantedBugs.none());
        cluster.ticks(OPTIONS.electionTicksMax() + 5);
        RaftCore old = cluster.leaders().getFirst();
        cluster.isolate(old.id());
        // Replies are counted per window of electionTicksMin; the window the cut falls in may already hold
        // some, so the leader steps down by the end of the next one.
        cluster.ticks(2 * OPTIONS.electionTicksMin() + 1);
        assertEquals(Role.FOLLOWER, old.role(), "CheckQuorum (design 8.7)");
        cluster.ticks(OPTIONS.electionTicksMax() * 2);
        RaftCore next = cluster.leaders().getFirst();
        assertTrue(next.id() != old.id());
        assertEquals(2, next.term());
        cluster.heal();
        cluster.ticks(OPTIONS.heartbeatTicks() + 1);
        assertEquals(2, old.term(), "the old leader learns the new term from a heartbeat");
        assertEquals(next.id(), old.leaderId().orElseThrow());
    }

    @Test
    void aVoteGrantWaitsForTheVoteToBeDurable() {
        List<Integer> members = List.of(1, 2, 3);
        RaftCore voter =
                new RaftCore(2, members, OPTIONS, RaftRecords.Recovered.empty(), 0, random(2), PlantedBugs.none());
        voter.step(new Input.Receive(1, new RequestVote(1, 1, 0, 0, false)));
        Ready ready = voter.takeReady();
        assertEquals(List.of(RaftRecords.hardState(new HardState(1, 1, 0))), ready.toPersist());
        assertEquals(List.of(new Outbound(1, new RequestVoteReply(1, true, false))), ready.sendAfterSync());
        assertTrue(ready.sendNow().isEmpty());
    }

    @Test
    void withB1TheGrantLeavesBeforeTheVoteIsDurable() {
        List<Integer> members = List.of(1, 2, 3);
        RaftCore voter = new RaftCore(
                2, members, OPTIONS, RaftRecords.Recovered.empty(), 0, random(2), PlantedBugs.of(PlantedBug.B1));
        voter.step(new Input.Receive(1, new RequestVote(1, 1, 0, 0, false)));
        Ready ready = voter.takeReady();
        assertEquals(List.of(new Outbound(1, new RequestVoteReply(1, true, false))), ready.sendNow());
    }

    @Test
    void aNodeVotesOncePerTermAndOnlyForAnUpToDateLog() {
        List<Integer> members = List.of(1, 2, 3);
        RaftRecords.Recovered withEntry = new RaftRecords.Recovered(
                new HardState(3, 0, 0), List.of(new Entry(3, 1, io.tarsdb.common.Bytes.EMPTY)));
        RaftCore voter = new RaftCore(2, members, OPTIONS, withEntry, 0, random(2), PlantedBugs.none());
        voter.step(new Input.Receive(1, new RequestVote(4, 1, 0, 0, false))); // empty log: not up to date
        assertFalse(granted(voter.takeReady()));
        assertEquals(4, voter.term(), "the higher term is adopted even when the vote is refused");
        voter.step(new Input.Receive(3, new RequestVote(4, 3, 1, 3, false)));
        assertTrue(granted(voter.takeReady()));
        voter.step(new Input.Receive(1, new RequestVote(4, 1, 5, 3, false))); // a better log, but already voted
        assertFalse(granted(voter.takeReady()));
        voter.step(new Input.Receive(3, new RequestVote(4, 3, 1, 3, false))); // the same candidate again: yes
        assertTrue(granted(voter.takeReady()));
    }

    @Test
    void aPreVoteRequestDoesNotRaiseTheTermOfTheNodeAsked() {
        List<Integer> members = List.of(1, 2, 3);
        RaftCore peer =
                new RaftCore(2, members, OPTIONS, RaftRecords.Recovered.empty(), 0, random(2), PlantedBugs.none());
        for (int i = 1; i <= OPTIONS.electionTicksMin(); i++) {
            peer.step(new Input.Tick(i * RaftOptions.TICK_NANOS)); // a new node first waits (ADR 0046)
        }
        peer.takeReady();
        peer.step(new Input.Receive(1, new RequestVote(7, 1, 0, 0, true)));
        Ready ready = peer.takeReady();
        assertEquals(0, peer.term());
        assertTrue(ready.toPersist().isEmpty());
        assertEquals(List.of(new Outbound(1, new RequestVoteReply(7, true, true))), ready.sendNow());
        peer.step(new Input.Receive(3, new AppendEntries(1, 3, 0, 0, List.of(), 0, 0)));
        peer.takeReady();
        peer.step(new Input.Receive(1, new RequestVote(2, 1, 0, 0, true)));
        assertFalse(granted(peer.takeReady()), "it has just heard from a leader");
    }

    @Test
    void withB16EveryNodeTimesOutTogetherAndTheVoteSplits() {
        Cluster cluster = new Cluster(3, PlantedBugs.of(PlantedBug.B16));
        cluster.ticks(OPTIONS.electionTicksMax() * 10);
        assertTrue(cluster.leaders().isEmpty(), "same timeouts, same instant: no one ever wins");
    }

    // ---- Replication (design 8.5, 8.6) ----

    private static Entry entry(long term, long index, String command) {
        return new Entry(term, index, Bytes.ofUtf8(command));
    }

    @Test
    void aWriteIsReplicatedCommittedAndAppliedOnEveryNode() {
        Cluster cluster = new Cluster(3, PlantedBugs.none());
        cluster.ticks(OPTIONS.electionTicksMax() + 5);
        RaftCore leader = cluster.leaders().getFirst();
        leader.step(new Input.Propose(Bytes.ofUtf8("put a")));
        cluster.collect(leader);
        cluster.deliver();
        cluster.ticks(OPTIONS.heartbeatTicks()); // followers learn the commit index from the next heartbeat
        for (RaftCore core : cluster.cores.values()) {
            assertEquals(2, core.commitIndex());
            List<Entry> applied = cluster.applied.get(core.id());
            assertEquals(List.of(new Entry(1, 1, Bytes.EMPTY), entry(1, 2, "put a")), applied);
        }
    }

    @Test
    void aFollowerReplacesAConflictingSuffixAndReportsWhereATermStarts() {
        RaftRecords.Recovered log = new RaftRecords.Recovered(
                new HardState(2, 0, 0), List.of(entry(1, 1, "a"), entry(2, 2, "b"), entry(2, 3, "c")));
        RaftCore follower = new RaftCore(2, List.of(1, 2, 3), OPTIONS, log, 0, random(2), PlantedBugs.none());
        // The leader of term 3 thinks entry 3 has term 3: wrong, so report term 2, which starts at index 2.
        follower.step(new Input.Receive(1, new AppendEntries(3, 1, 3, 3, List.of(), 0, 0)));
        assertEquals(
                List.of(new Outbound(1, new Message.AppendEntriesReply(3, false, 0, 2, 2, 0))),
                follower.takeReady().sendNow());
        follower.step(new Input.Receive(1, new AppendEntries(3, 1, 1, 1, List.of(entry(3, 2, "x")), 0, 0)));
        Ready ready = follower.takeReady();
        assertEquals(List.of(entry(1, 1, "a"), entry(3, 2, "x")), follower.log());
        assertEquals(
                List.of(new Outbound(1, new Message.AppendEntriesReply(3, true, 2, 0, 0, 0))),
                ready.sendAfterSync(),
                "success waits for the new entry to be durable");
    }

    @Test
    void aLateShorterRequestDoesNotCutOffNewerEntriesUnlessB3IsOn() {
        for (boolean b3 : new boolean[] {false, true}) {
            RaftCore follower = new RaftCore(
                    2,
                    List.of(1, 2, 3),
                    OPTIONS,
                    RaftRecords.Recovered.empty(),
                    0,
                    random(2),
                    b3 ? PlantedBugs.of(PlantedBug.B3) : PlantedBugs.none());
            List<Entry> three = List.of(entry(1, 1, "a"), entry(1, 2, "b"), entry(1, 3, "c"));
            follower.step(new Input.Receive(1, new AppendEntries(1, 1, 0, 0, three, 0, 0)));
            follower.step(new Input.Receive(1, new AppendEntries(1, 1, 0, 0, three.subList(0, 1), 0, 0)));
            assertEquals(b3 ? 1 : 3, follower.lastIndex());
        }
    }

    @Test
    void withB4SuccessLeavesBeforeTheEntriesAreDurable() {
        RaftCore follower = new RaftCore(
                2,
                List.of(1, 2, 3),
                OPTIONS,
                RaftRecords.Recovered.empty(),
                0,
                random(2),
                PlantedBugs.of(PlantedBug.B4));
        follower.step(new Input.Receive(1, new AppendEntries(1, 1, 0, 0, List.of(entry(1, 1, "a")), 0, 0)));
        Ready ready = follower.takeReady();
        assertEquals(List.of(new Outbound(1, new Message.AppendEntriesReply(1, true, 1, 0, 0, 0))), ready.sendNow());
    }

    @Test
    void aLeaderNeverCommitsAnOldTermEntryByCountingCopiesUnlessB2IsOn() {
        for (boolean b2 : new boolean[] {false, true}) {
            RaftRecords.Recovered log = new RaftRecords.Recovered(new HardState(3, 0, 0), List.of(entry(2, 1, "old")));
            RaftCore leader = new RaftCore(
                    1,
                    List.of(1, 2, 3),
                    OPTIONS,
                    log,
                    0,
                    random(1),
                    b2 ? PlantedBugs.of(PlantedBug.B2) : PlantedBugs.none());
            for (int i = 0; i < OPTIONS.electionTicksMax(); i++) {
                leader.step(new Input.Tick(i * RaftOptions.TICK_NANOS));
            }
            leader.step(new Input.Receive(2, new RequestVoteReply(4, true, true)));
            leader.step(new Input.Receive(2, new RequestVoteReply(4, true, false)));
            assertEquals(Role.LEADER, leader.role());
            leader.step(new Input.LogSynced(2)); // its own copy of the no-op, entry 2, is durable
            // Node 2 now holds entry 1 (term 2) but not yet the no-op: two copies of an old-term entry.
            leader.step(new Input.Receive(2, new Message.AppendEntriesReply(4, true, 1, 0, 0, 0)));
            assertEquals(b2 ? 1 : 0, leader.commitIndex());
        }
    }

    // ---- ReadIndex (design 9.3) ----

    @Test
    void aReadIsGrantedOnceAMajorityConfirmsTheLeaderAndNeverOnAnIsolatedOne() {
        Cluster cluster = new Cluster(3, PlantedBugs.none());
        cluster.ticks(OPTIONS.electionTicksMax() + 5);
        RaftCore leader = cluster.leaders().getFirst();
        leader.step(new Input.ReadRequest(7, ReadMode.READ_INDEX, cluster.now));
        cluster.collect(leader);
        cluster.deliver();
        assertEquals(List.of(7L), cluster.readsReady.get(leader.id()));

        cluster.isolate(leader.id());
        leader.step(new Input.ReadRequest(8, ReadMode.READ_INDEX, cluster.now));
        cluster.collect(leader);
        cluster.ticks(OPTIONS.electionTicksMin()); // heartbeats retry the round, but no one answers
        assertEquals(List.of(7L), cluster.readsReady.get(leader.id()));
    }

    // ---- Leases (design 9.4, ADR 0046) ----

    @Test
    void aLeaseReadNeedsNoRoundWhileAMajorityConfirmedTheLeaderRecently() {
        Cluster cluster = new Cluster(3, PlantedBugs.none());
        cluster.ticks(OPTIONS.electionTicksMax() + 10);
        RaftCore leader = cluster.leaders().getFirst();
        leader.step(new Input.ReadRequest(7, ReadMode.LEASE, cluster.now));
        Ready ready = leader.takeReady();
        assertEquals(List.of(new ReadGrant(7)), ready.readsReady(), "answered at once");
        assertTrue(ready.sendNow().isEmpty(), "no heartbeat round: " + ready.sendNow());
    }

    @Test
    void aLeaseRunsOutBeforeAnyoneElseCanBeElected() {
        Cluster cluster = new Cluster(3, PlantedBugs.none());
        cluster.ticks(OPTIONS.electionTicksMax() + 10);
        RaftCore leader = cluster.leaders().getFirst();
        cluster.isolate(leader.id());
        int leaseTicks = (int) (OPTIONS.leaseNanos() / RaftOptions.TICK_NANOS);
        assertTrue(leaseTicks < OPTIONS.electionTicksMin() - 2, "lease ticks: " + leaseTicks);
        cluster.ticks(leaseTicks + 1);
        assertEquals(Role.LEADER, leader.role(), "CheckQuorum has not stepped it down yet");
        leader.step(new Input.ReadRequest(8, ReadMode.LEASE, cluster.now));
        cluster.collect(leader);
        cluster.ticks(5);
        assertEquals(null, cluster.readsReady.get(leader.id()), "an expired lease falls back to ReadIndex");
        // The others still refuse pre-votes: no new leader exists while the lease could have been valid.
        for (RaftCore core : cluster.cores.values()) {
            if (core != leader) {
                assertEquals(leader.term(), core.term());
            }
        }
    }

    @Test
    void aNodeThatHasJustStartedWaitsBeforeGrantingAPreVote() {
        RaftCore fresh = new RaftCore(
                2, List.of(1, 2, 3), OPTIONS, RaftRecords.Recovered.empty(), 0, random(2), PlantedBugs.none());
        fresh.step(new Input.Receive(1, new Message.RequestVote(1, 1, 0, 0, true)));
        assertFalse(granted(fresh.takeReady()), "it may have confirmed a lease just before it crashed");
        for (int i = 1; i <= OPTIONS.electionTicksMin(); i++) {
            fresh.step(new Input.Tick(i * RaftOptions.TICK_NANOS));
            fresh.takeReady();
        }
        fresh.step(new Input.Receive(1, new Message.RequestVote(1, 1, 0, 0, true)));
        assertTrue(granted(fresh.takeReady()));
    }

    private static boolean granted(Ready ready) {
        List<Outbound> all = new ArrayList<>(ready.sendNow());
        all.addAll(ready.sendAfterSync());
        return all.stream().anyMatch(o -> o.message() instanceof RequestVoteReply r && r.granted());
    }

    // ---- Snapshots (design 10) ----

    /** A three-node cluster with a leader and {@code count} more entries committed everywhere. */
    private static Cluster clusterWithEntries(int count) {
        Cluster cluster = new Cluster(3, PlantedBugs.none());
        cluster.ticks(OPTIONS.electionTicksMax() + 5);
        RaftCore leader = cluster.leaders().getFirst();
        for (int i = 0; i < count; i++) {
            leader.step(new Input.Propose(Bytes.ofUtf8("put " + i)));
            cluster.collect(leader);
            cluster.deliver();
        }
        cluster.ticks(OPTIONS.heartbeatTicks());
        return cluster;
    }

    @Test
    void theHardStateFollowsTheEntriesItsCommitIndexCovers() {
        // docs/bugs/0005: a durable commit index must never point at entries not yet on disk before it
        Cluster cluster = clusterWithEntries(4);
        RaftCore leader = cluster.leaders().getFirst();
        RaftCore follower = cluster.cores.values().stream()
                .filter(n -> n != leader)
                .findFirst()
                .orElseThrow();
        long next = follower.lastIndex() + 1;
        long newTerm = leader.term() + 1; // a new term and a new commit index: the hard state changes
        follower.step(new Input.Receive(
                leader.id(),
                new Message.AppendEntries(
                        newTerm,
                        leader.id(),
                        follower.lastIndex(),
                        follower.termAt(follower.lastIndex()),
                        List.of(new Entry(newTerm, next, Bytes.EMPTY)),
                        next,
                        0)));
        assertEquals(next, follower.commitIndex());
        assertEquals(
                List.of(RaftRecords.ENTRY, RaftRecords.HARD_STATE),
                follower.takeReady().toPersist().stream().map(r -> r.type()).toList(),
                "the entry first: a hard state on disk then means the entry it commits is too");
    }

    @Test
    void compactingForgetsAppliedEntriesAndWritesAMarkWithTheHardState() {
        Cluster cluster = clusterWithEntries(4);
        RaftCore leader = cluster.leaders().getFirst();
        long last = leader.lastIndex();
        long hashBefore = leader.hashAfterSnapshot(last) - leader.hashAfterSnapshot(3);
        leader.step(new Input.Compact(3));
        Ready ready = leader.takeReady();
        assertEquals(3, leader.snapshotIndex());
        assertEquals(leader.termAt(3), leader.snapshotTerm());
        assertEquals(last, leader.lastIndex(), "only the front of the log goes");
        assertEquals(4, leader.log().getFirst().index());
        assertEquals(hashBefore, leader.hashAfterSnapshot(last), "hashes of what remains are unchanged");
        assertEquals(
                List.of(RaftRecords.SNAPSHOT_MARK, RaftRecords.HARD_STATE),
                ready.toPersist().stream().map(r -> r.type()).toList(),
                "the hard state follows the mark into its new segment, so older segments can be deleted (ADR 0049)");
    }

    @Test
    void aFollowerBehindTheLeadersSnapshotGetsASnapshotAndThenEntriesAgain() {
        Cluster cluster = clusterWithEntries(0);
        RaftCore leader = cluster.leaders().getFirst();
        int lagging = cluster.cores.keySet().stream()
                .filter(id -> id != leader.id())
                .findFirst()
                .orElseThrow();
        cluster.isolate(lagging);
        for (int i = 0; i < 5; i++) {
            leader.step(new Input.Propose(Bytes.ofUtf8("put " + i)));
            cluster.collect(leader);
            cluster.deliver();
        }
        cluster.ticks(OPTIONS.heartbeatTicks());
        long compactTo = leader.commitIndex();
        leader.step(new Input.Compact(compactTo));
        cluster.collect(leader);
        cluster.heal();
        cluster.sent.clear();
        cluster.ticks(2 * OPTIONS.heartbeatTicks());
        assertEquals(List.of(lagging), cluster.snapshotsNeeded, "asked once");
        assertTrue(leader.sendingSnapshotTo(lagging));
        cluster.ticks(2 * OPTIONS.heartbeatTicks());
        long appends = cluster.sent.stream()
                .filter(m -> m instanceof AppendEntries ae && ae.leaderId() == leader.id())
                .count();
        // Four heartbeat rounds reach the follower not getting a snapshot, plus one to the lagging follower: the
        // leader had moved its next index past the entries lost while it was cut off (pipelining, ADR 0057),
        // so it learns the follower needs a snapshot only from that heartbeat's rejection.
        assertEquals(5, appends, "four heartbeat rounds to the other follower, one probe to the lagging one");

        // The node sends the files; here, one chunk that is also the last.
        RaftCore follower = cluster.cores.get(lagging);
        Message.InstallSnapshot chunk = new Message.InstallSnapshot(
                leader.term(), leader.id(), compactTo, leader.snapshotTerm(), "CHECKPOINT", 0, Bytes.EMPTY, true);
        follower.step(new Input.Receive(leader.id(), chunk));
        cluster.collect(follower);
        assertEquals(List.of(new Ready.SnapshotChunk(leader.id(), chunk)), cluster.chunks);
        follower.step(new Input.SnapshotInstalled(compactTo, leader.snapshotTerm()));
        cluster.collect(follower);
        assertEquals(compactTo, follower.snapshotIndex());
        assertEquals(compactTo, follower.commitIndex());
        assertEquals(compactTo, follower.appliedIndex());
        leader.step(new Input.Receive(lagging, new Message.InstallSnapshotReply(leader.term(), compactTo, 1, true)));
        cluster.collect(leader);
        cluster.deliver();
        assertFalse(leader.sendingSnapshotTo(lagging));
        cluster.ticks(OPTIONS.heartbeatTicks());
        assertEquals(leader.lastIndex(), follower.lastIndex(), "entries after the snapshot followed it");
        assertEquals(leader.hashAfterSnapshot(leader.lastIndex()), follower.hashAfterSnapshot(follower.lastIndex()));
    }

    @Test
    void installingASnapshotKeepsTheEntriesAfterItOnlyIfTheTermsAgree() {
        List<Entry> five =
                List.of(entry(1, 1, "a"), entry(1, 2, "b"), entry(1, 3, "c"), entry(2, 4, "d"), entry(2, 5, "e"));
        RaftCore same = new RaftCore(
                2,
                List.of(1, 2, 3),
                OPTIONS,
                new RaftRecords.Recovered(new HardState(2, 0, 0), five),
                0,
                random(2),
                PlantedBugs.none());
        same.step(new Input.SnapshotInstalled(3, 1));
        assertEquals(List.of(entry(2, 4, "d"), entry(2, 5, "e")), same.log());
        assertEquals(5, same.lastIndex());

        RaftCore other = new RaftCore(
                2,
                List.of(1, 2, 3),
                OPTIONS,
                new RaftRecords.Recovered(new HardState(2, 0, 0), five),
                0,
                random(2),
                PlantedBugs.none());
        other.step(new Input.SnapshotInstalled(3, 2)); // the entry at 3 is of term 1: another history
        assertEquals(List.of(), other.log());
        assertEquals(3, other.lastIndex());
        assertEquals(2, other.lastTerm());
        assertEquals(3, other.durableIndex(), "nothing after the snapshot is on disk any more");
    }

    @Test
    void aFollowerAnswersASnapshotItAlreadyHasAtOnce() {
        RaftCore follower = new RaftCore(
                2,
                List.of(1, 2, 3),
                OPTIONS,
                new RaftRecords.Recovered(new HardState(1, 0, 2), List.of(entry(1, 1, "a"), entry(1, 2, "b"))),
                0,
                random(2),
                PlantedBugs.none());
        follower.step(
                new Input.Receive(1, new Message.InstallSnapshot(1, 1, 2, 1, "CHECKPOINT", 0, Bytes.EMPTY, false)));
        Ready ready = follower.takeReady();
        assertEquals(List.of(), ready.snapshotChunks(), "design 10.6: at or below its commit index");
        assertEquals(List.of(new Outbound(1, new Message.InstallSnapshotReply(1, 2, 0, true))), ready.sendNow());
    }

    @Test
    void aFollowerSkipsEntriesItsSnapshotAlreadyHolds() {
        RaftCore follower = new RaftCore(
                2,
                List.of(1, 2, 3),
                OPTIONS,
                new RaftRecords.Recovered(new HardState(2, 0, 5), 5, 2, List.of()),
                5,
                random(2),
                PlantedBugs.none());
        List<Entry> fourToSeven = List.of(entry(2, 4, "d"), entry(2, 5, "e"), entry(2, 6, "f"), entry(2, 7, "g"));
        follower.step(new Input.Receive(1, new AppendEntries(2, 1, 3, 2, fourToSeven, 6, 0)));
        Ready ready = follower.takeReady();
        assertEquals(List.of(entry(2, 6, "f"), entry(2, 7, "g")), follower.log());
        assertEquals(
                List.of(new Outbound(1, new Message.AppendEntriesReply(2, true, 7, 0, 0, 0))), ready.sendAfterSync());
        assertEquals(6, follower.commitIndex());

        follower.step(new Input.Receive(1, new AppendEntries(2, 1, 1, 1, List.of(entry(2, 2, "b")), 6, 0)));
        assertEquals(
                List.of(new Outbound(1, new Message.AppendEntriesReply(2, true, 2, 0, 0, 0))),
                follower.takeReady().sendAfterSync(),
                "an old request inside the snapshot matches as far as it goes");
        assertEquals(7, follower.lastIndex());
    }
}
