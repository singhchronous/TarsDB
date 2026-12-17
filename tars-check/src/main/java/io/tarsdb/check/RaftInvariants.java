package io.tarsdb.check;

import io.tarsdb.common.Bytes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The Raft invariants of design 13.1, checked after every simulator event. The simulator can see inside every
 * node at once, which no real cluster allows, so a violation is caught at the exact event where it first
 * happens.
 *
 * <p>This class sees plain views of the nodes, not the nodes themselves, so it depends on nothing it checks.
 *
 * <ul>
 *   <li><b>Election safety</b>: at most one leader in any term, over the whole run.
 *   <li><b>Leader append-only</b>: a leader's log only grows during its term.
 *   <li><b>Log matching</b>: two logs with an entry of the same index and term agree up to that index.
 *   <li><b>Leader completeness</b>: an entry known committed is in the log of every leader of a later term.
 *   <li><b>State machine safety</b>: no two nodes apply different entries at one index. Nodes that report
 *       a commit index must also agree on everything up to it.
 *   <li><b>Monotonic term</b>: a running node's term never decreases; the term on its disk never decreases,
 *       even across restarts; and the term in memory is never behind the one on disk.
 *   <li><b>Monotonic commit</b>: a running node's commit index never decreases, and never passes its log.
 *   <li><b>Applied is committed</b>: no node applies past its commit index.
 *   <li><b>One vote per term</b>: no node grants two candidates a vote in one term, even across restarts.
 *   <li><b>Durability before promise</b>: a vote grant, or an AppendEntries success, leaves only when what it
 *       claims is on disk.
 * </ul>
 *
 * <p>Logs are compared by prefix hashes ({@link LogView#prefixHash}), so each check costs little however long
 * the logs grow (ADR 0043).
 */
public final class RaftInvariants {

    /** A node's log as the checker sees it. Index 0 is before the first entry: term 0, hash 0. */
    public interface LogView {
        long lastIndex();

        long termAt(long index);

        /** A hash of the index and term of every entry from 1 to {@code index}; equal on equal prefixes. */
        long prefixHash(long index);

        /** A view of a list of entries, oldest first: for tests. */
        static LogView of(List<EntryId> entries) {
            List<Long> hashes = new ArrayList<>();
            long h = 0;
            for (EntryId entry : entries) {
                h = h * 31 + entry.index() * 1_000_003 + entry.term();
                hashes.add(h);
            }
            return new LogView() {
                @Override
                public long lastIndex() {
                    return entries.size();
                }

                @Override
                public long termAt(long index) {
                    return index == 0 ? 0 : entries.get((int) index - 1).term();
                }

                @Override
                public long prefixHash(long index) {
                    return index == 0 ? 0 : hashes.get((int) index - 1);
                }
            };
        }
    }

    /** One log entry, by position and term. */
    public record EntryId(long index, long term) {}

    /**
     * What the checker sees of one running node.
     *
     * @param term the current term, in memory
     * @param durableTerm the term on the node's disk now
     */
    public record NodeView(
            int id, boolean leader, long term, long durableTerm, long commitIndex, long appliedIndex, LogView log) {}

    private record LeaderLog(long term, long lastIndex, long hash) {}

    /** An index seen committed: its prefix hash and the term of the node that reported it. */
    private record Committed(long hash, long reportedInTerm) {}

    private record Applied(long term, Bytes command, int node) {}

    private final TreeMap<Long, Integer> leaderOfTerm = new TreeMap<>();
    private final TreeMap<Integer, Long> lastTerm = new TreeMap<>(); // in memory, this incarnation
    private final TreeMap<Integer, Long> lastCommit = new TreeMap<>(); // this incarnation
    private final TreeMap<Integer, Long> highestDurableTerm = new TreeMap<>(); // ever
    private final TreeMap<Integer, LeaderLog> leaderLogs = new TreeMap<>();
    private final TreeMap<String, Integer> votes = new TreeMap<>(); // "voter/term" -> candidate
    private final TreeMap<Long, Committed> committed = new TreeMap<>(); // by index; each a new highest
    private final TreeMap<Long, Applied> applied = new TreeMap<>(); // the first entry applied at each index
    private final TreeMap<String, List<Long>> matched = new TreeMap<>(); // log pairs last found consistent
    private long checks;

    /** Checks the running nodes after an event. */
    public void check(List<NodeView> nodes) {
        checks++;
        for (NodeView node : nodes) {
            checkTerms(node);
            if (node.leader()) {
                checkLeader(node);
            } else {
                leaderLogs.remove(node.id());
            }
            checkCommit(node);
        }
        for (int i = 0; i < nodes.size(); i++) {
            for (int j = i + 1; j < nodes.size(); j++) {
                checkLogMatching(nodes.get(i), nodes.get(j));
            }
        }
    }

    private void checkTerms(NodeView node) {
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

    private void checkLeader(NodeView node) {
        Integer earlier = leaderOfTerm.putIfAbsent(node.term(), node.id());
        if (earlier != null && earlier != node.id()) {
            throw new InvariantViolation("election safety: nodes " + earlier + " and " + node.id()
                    + " were both leader in term " + node.term());
        }
        LogView log = node.log();
        LeaderLog before = leaderLogs.get(node.id());
        if (before != null
                && before.term() == node.term()
                && (log.lastIndex() < before.lastIndex() || log.prefixHash(before.lastIndex()) != before.hash())) {
            throw new InvariantViolation("leader append-only: node " + node.id() + "'s log of " + before.lastIndex()
                    + " entries changed during term " + node.term() + "; it now has " + log.lastIndex());
        }
        leaderLogs.put(node.id(), new LeaderLog(node.term(), log.lastIndex(), log.prefixHash(log.lastIndex())));
        // Leader completeness: the highest index committed in an earlier term must be in this log.
        for (Map.Entry<Long, Committed> c : committed.descendingMap().entrySet()) {
            if (c.getValue().reportedInTerm() < node.term()) {
                long index = c.getKey();
                if (log.lastIndex() < index
                        || log.prefixHash(index) != c.getValue().hash()) {
                    throw new InvariantViolation("leader completeness: node " + node.id() + " leads term " + node.term()
                            + " without the committed entry at index " + index);
                }
                break;
            }
        }
    }

    private void checkCommit(NodeView node) {
        long commit = node.commitIndex();
        Long previous = lastCommit.put(node.id(), commit);
        if (previous != null && commit < previous) {
            throw new InvariantViolation(
                    "monotonic commit: node " + node.id() + " went from commit index " + previous + " to " + commit);
        }
        if (commit > node.log().lastIndex()) {
            throw new InvariantViolation("monotonic commit: node " + node.id() + " has commit index " + commit
                    + " but its log ends at " + node.log().lastIndex());
        }
        if (node.appliedIndex() > commit) {
            throw new InvariantViolation("applied is committed: node " + node.id() + " applied up to "
                    + node.appliedIndex() + " with commit index " + commit);
        }
        if (commit == 0) {
            return;
        }
        Map.Entry<Long, Committed> known = committed.floorEntry(commit);
        if (known != null
                && node.log().prefixHash(known.getKey()) != known.getValue().hash()) {
            throw new InvariantViolation("state machine safety: node " + node.id() + " has committed up to " + commit
                    + ", but its log differs from what was committed before at index " + known.getKey());
        }
        if (committed.isEmpty() || commit > committed.lastKey()) {
            committed.put(commit, new Committed(node.log().prefixHash(commit), node.term()));
        }
    }

    /** design 8.5: if two logs hold the same (index, term), every earlier entry is the same too. */
    private void checkLogMatching(NodeView a, NodeView b) {
        LogView x = a.log();
        LogView y = b.log();
        // Unchanged logs need no new check; logs only change on a few events.
        String pair = a.id() + "/" + b.id();
        List<Long> fingerprint =
                List.of(x.lastIndex(), x.prefixHash(x.lastIndex()), y.lastIndex(), y.prefixHash(y.lastIndex()));
        if (fingerprint.equals(matched.get(pair))) {
            return;
        }
        // The highest index where the terms agree; if the logs agree up to it, they agree wherever terms do.
        long k = Math.min(x.lastIndex(), y.lastIndex());
        while (k > 0 && x.termAt(k) != y.termAt(k)) {
            k--;
        }
        if (k > 0 && x.prefixHash(k) != y.prefixHash(k)) {
            throw new InvariantViolation("log matching: nodes " + a.id() + " and " + b.id() + " share entry " + k
                    + " of term " + x.termAt(k) + " but differ before it");
        }
        matched.put(pair, fingerprint);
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

    /**
     * Called as an AppendEntries success leaves {@code node}: it claims the log matches up to {@code matchIndex},
     * which must be on disk.
     */
    public void appendAcknowledged(int node, long matchIndex, long durableIndex) {
        if (matchIndex > durableIndex) {
            throw new InvariantViolation("durability before promise: node " + node + " acknowledged entries up to "
                    + matchIndex + " while its disk holds its log up to " + durableIndex);
        }
    }

    /** Called as {@code node} applies an entry (design 13.1, state machine safety). */
    public void applied(int node, long index, long term, Bytes command) {
        Applied first = applied.putIfAbsent(index, new Applied(term, command, node));
        if (first != null && (first.term() != term || !first.command().equals(command))) {
            throw new InvariantViolation("state machine safety: at index " + index + " node " + first.node()
                    + " applied an entry of term " + first.term() + ", node " + node + " one of term " + term);
        }
    }

    /** Called when a node crashes: its next incarnation starts from its disk, not its memory. */
    public void crashed(int node) {
        lastTerm.remove(node);
        lastCommit.remove(node);
        leaderLogs.remove(node);
    }

    /** The leader of each term that had one. */
    public TreeMap<Long, Integer> leaders() {
        return new TreeMap<>(leaderOfTerm);
    }

    /** The highest index any node has reported committed. */
    public long highestCommitted() {
        return committed.isEmpty() ? 0 : committed.lastKey();
    }

    /** How many times {@link #check} ran. */
    public long checks() {
        return checks;
    }
}
