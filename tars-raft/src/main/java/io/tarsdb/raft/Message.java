package io.tarsdb.raft;

import java.util.List;

/**
 * The messages Raft nodes send each other (design 8.9). The interface is sealed, so a switch over the
 * message type must cover every case or the code does not compile.
 *
 * <p>InstallSnapshot and its reply arrive with snapshots in milestone 7.
 */
public sealed interface Message {

    /** The sender's current term (or, for a pre-vote request, the term it would stand in). */
    long term();

    /**
     * A request for a vote, or, with {@code preVote} set, the question "would you vote for me?" (design 8.4).
     *
     * @param term the candidate's new term; for a pre-vote, its current term plus one, which it has not
     *     adopted
     * @param lastLogIndex index of the candidate's last log entry, 0 if its log is empty
     * @param lastLogTerm term of the candidate's last log entry, 0 if its log is empty
     */
    record RequestVote(long term, int candidateId, long lastLogIndex, long lastLogTerm, boolean preVote)
            implements Message {}

    /**
     * The answer to a {@link RequestVote}.
     *
     * @param term the voter's current term; for a granted pre-vote, the term asked about
     */
    record RequestVoteReply(long term, boolean granted, boolean preVote) implements Message {}

    /**
     * Entries to append, or with none, a heartbeat (design 8.5).
     *
     * @param readContext the leader's newest read round, which followers echo back (design 9.3)
     */
    record AppendEntries(
            long term,
            int leaderId,
            long prevLogIndex,
            long prevLogTerm,
            List<Entry> entries,
            long leaderCommit,
            long readContext)
            implements Message {

        public AppendEntries {
            entries = List.copyOf(entries);
        }
    }

    /**
     * The answer to an {@link AppendEntries}.
     *
     * @param matchIndex on success, the index of the last entry now known to match the leader's log
     * @param conflictIndex on rejection, where the leader should try next (design 8.5)
     * @param conflictTerm on rejection, the term of the conflicting entry, 0 if none
     */
    record AppendEntriesReply(
            long term, boolean success, long matchIndex, long conflictIndex, long conflictTerm, long readContext)
            implements Message {}
}
