package io.tarsdb.check;

import java.util.List;
import java.util.TreeMap;

/**
 * The Raft invariants of design 13.1 that elections can break, checked after every simulator event. The
 * simulator can see inside every node at once, which no real cluster allows, so a violation is caught at
 * the exact event where it first happens.
 *
 * <p>This class sees plain views of the nodes, not the nodes themselves, so it depends on nothing it checks.
 *
 * <ul>
 *   <li><b>Election safety</b>: at most one leader in any term, over the whole run.
 *   <li><b>Leader append-only</b>: a leader's log only grows during its term.
 *   <li><b>Log matching</b>: two logs with an entry of the same index and term agree up to that index.
 *   <li><b>Monotonic term</b>: a running node's term never decreases; the term on its disk never decreases,
 *       even across restarts; and the term in memory is never behind the one on disk.
 *   <li><b>One vote per term</b>: no node grants two candidates a vote in one term, even across restarts.
 *   <li><b>Durability before promise</b>: a vote grant leaves only when the vote is on disk.
 * </ul>
 *
 * <p>Commit, apply and leader-completeness checks join with replication in milestone 5.
 */
public final class RaftInvariants {

    /** One log entry, by position and term. */
    public record EntryId(long index, long term) {}

    /**
     * What the checker sees of one running node.
     *
     * @param term the current term, in memory
     * @param durableTerm the term on the node's disk now
     * @param log the node's log, oldest first
     */
    public record NodeView(int id, boolean leader, long term, long durableTerm, List<EntryId> log) {

        public NodeView {
            log = List.copyOf(log);
        }
    }

    private record LeaderLog(long term, List<EntryId> log) {}

    private final TreeMap<Long, Integer> leaderOfTerm = new TreeMap<>();
    private final TreeMap<Integer, Long> lastTerm = new TreeMap<>(); // in memory, this incarnation
    private final TreeMap<Integer, Long> highestDurableTerm = new TreeMap<>(); // ever
    private final TreeMap<Integer, LeaderLog> leaderLogs = new TreeMap<>();
    private final TreeMap<String, Integer> votes = new TreeMap<>(); // "voter/term" -> candidate
    private long checks;

    /** Checks the running nodes after an event. */
    public void check(List<NodeView> nodes) {
        checks++;
        for (NodeView node : nodes) {
            if (node.leader()) {
                Integer earlier = leaderOfTerm.putIfAbsent(node.term(), node.id());
                if (earlier != null && earlier != node.id()) {
                    throw new InvariantViolation("election safety: nodes " + earlier + " and " + node.id()
                            + " were both leader in term " + node.term());
                }
                LeaderLog before = leaderLogs.get(node.id());
                if (before != null && before.term() == node.term() && !isPrefix(before.log(), node.log())) {
                    throw new InvariantViolation("leader append-only: node " + node.id() + "'s log changed from "
                            + before.log() + " to " + node.log() + " during term " + node.term());
                }
                leaderLogs.put(node.id(), new LeaderLog(node.term(), node.log()));
            } else {
                leaderLogs.remove(node.id());
            }
            Long previous = lastTerm.put(node.id(), node.term());
            if (previous != null && node.term() < previous) {
                throw new InvariantViolation(
                        "monotonic term: node " + node.id() + " went from term " + previous + " to " + node.term());
            }
            Long highest = highestDurableTerm.get(node.id());
            if (highest != null && node.durableTerm() < highest) {
                throw new InvariantViolation("monotonic term: node " + node.id() + "'s disk went from term " + highest
                        + " to " + node.durableTerm());
            }
            highestDurableTerm.put(node.id(), node.durableTerm());
            if (node.term() < node.durableTerm()) {
                throw new InvariantViolation("monotonic term: node " + node.id() + " runs in term " + node.term()
                        + " but its disk says " + node.durableTerm());
            }
        }
        checkLogMatching(nodes);
    }

    /** design 8.5: if two logs hold the same (index, term), every earlier entry is the same too. */
    private static void checkLogMatching(List<NodeView> nodes) {
        for (int i = 0; i < nodes.size(); i++) {
            for (int j = i + 1; j < nodes.size(); j++) {
                List<EntryId> a = nodes.get(i).log();
                List<EntryId> b = nodes.get(j).log();
                int shared = Math.min(a.size(), b.size());
                int lastSame = -1;
                for (int k = shared - 1; k >= 0; k--) {
                    if (a.get(k).equals(b.get(k))) {
                        lastSame = k;
                        break;
                    }
                }
                if (lastSame >= 0 && !a.subList(0, lastSame + 1).equals(b.subList(0, lastSame + 1))) {
                    throw new InvariantViolation(
                            "log matching: nodes " + nodes.get(i).id() + " and "
                                    + nodes.get(j).id() + " share " + a.get(lastSame) + " but differ before it");
                }
            }
        }
    }

    private static boolean isPrefix(List<EntryId> shorter, List<EntryId> longer) {
        return shorter.size() <= longer.size()
                && longer.subList(0, shorter.size()).equals(shorter);
    }

    /**
     * Called as a vote grant leaves {@code voter}.
     *
     * @param durableTerm the term on the voter's disk at that moment
     * @param durableVotedFor the vote on the voter's disk at that moment; 0 for none
     */
    public void voteGranted(int voter, long term, int candidate, long durableTerm, int durableVotedFor) {
        if (durableTerm != term || durableVotedFor != candidate) {
            throw new InvariantViolation("durability before promise: node " + voter + " granted node " + candidate
                    + " its vote in term " + term + " while its disk says term " + durableTerm + ", vote "
                    + durableVotedFor);
        }
        Integer earlier = votes.putIfAbsent(voter + "/" + term, candidate);
        if (earlier != null && earlier != candidate) {
            throw new InvariantViolation("one vote per term: node " + voter + " voted for nodes " + earlier + " and "
                    + candidate + " in term " + term);
        }
    }

    /** Called when a node crashes: its next incarnation starts from its disk, not its memory. */
    public void crashed(int node) {
        lastTerm.remove(node);
        leaderLogs.remove(node);
    }

    /** The leader of each term that had one. */
    public TreeMap<Long, Integer> leaders() {
        return new TreeMap<>(leaderOfTerm);
    }

    /** How many times {@link #check} ran. */
    public long checks() {
        return checks;
    }
}
