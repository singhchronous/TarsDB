package io.tarsdb.raft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.common.PlantedBug;
import io.tarsdb.common.PlantedBugs;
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

        Cluster(int size, PlantedBugs bugs) {
            List<Integer> members = new ArrayList<>();
            for (int i = 1; i <= size; i++) {
                members.add(i);
            }
            for (int id : members) {
                cores.put(id, new RaftCore(id, members, OPTIONS, RaftRecords.Recovered.empty(), random(id), bugs));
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
            for (RaftCore core : cores.values()) {
                core.step(new Input.Tick());
                collect(core);
            }
            deliver();
        }

        void ticks(int count) {
            for (int i = 0; i < count; i++) {
                tick();
            }
        }

        void collect(RaftCore core) {
            Ready ready = core.takeReady();
            for (Outbound out : ready.sendNow()) {
                inFlight.add(new Object[] {core.id(), out});
            }
            for (Outbound out : ready.sendAfterSync()) {
                inFlight.add(new Object[] {core.id(), out}); // records are durable at once here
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
                new RaftCore(2, members, OPTIONS, RaftRecords.Recovered.empty(), random(2), PlantedBugs.none());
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
                2, members, OPTIONS, RaftRecords.Recovered.empty(), random(2), PlantedBugs.of(PlantedBug.B1));
        voter.step(new Input.Receive(1, new RequestVote(1, 1, 0, 0, false)));
        Ready ready = voter.takeReady();
        assertEquals(List.of(new Outbound(1, new RequestVoteReply(1, true, false))), ready.sendNow());
    }

    @Test
    void aNodeVotesOncePerTermAndOnlyForAnUpToDateLog() {
        List<Integer> members = List.of(1, 2, 3);
        RaftRecords.Recovered withEntry = new RaftRecords.Recovered(
                new HardState(3, 0, 0), List.of(new Entry(3, 1, io.tarsdb.common.Bytes.EMPTY)));
        RaftCore voter = new RaftCore(2, members, OPTIONS, withEntry, random(2), PlantedBugs.none());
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
        RaftCore peer = new RaftCore(2, members, OPTIONS, RaftRecords.Recovered.empty(), random(2), PlantedBugs.none());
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

    private static boolean granted(Ready ready) {
        List<Outbound> all = new ArrayList<>(ready.sendNow());
        all.addAll(ready.sendAfterSync());
        return all.stream().anyMatch(o -> o.message() instanceof RequestVoteReply r && r.granted());
    }
}
