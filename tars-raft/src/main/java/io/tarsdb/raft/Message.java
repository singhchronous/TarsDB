package io.tarsdb.raft;

import io.tarsdb.common.Bytes;
import java.util.List;

/**
 * The messages Raft nodes send each other (design 8.9). The interface is sealed, so a switch over the
 * message type must cover every case or the code does not compile.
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

    /**
     * One chunk of a snapshot (design 8.9, 10.4): the leader's storage-engine files as of index
     * {@code lastIncludedIndex}, sent one chunk at a time to a follower whose next entry the leader has deleted.
     *
     * <p>The files go in a fixed order, the checkpoint's description first (ADR 0048). {@code offset} is where
     * {@code data} starts in {@code file}.
     *
     * @param lastIncludedTerm the term of the entry at {@code lastIncludedIndex}
     * @param done true on the last chunk of the last file
     */
    record InstallSnapshot(
            long term,
            int leaderId,
            long lastIncludedIndex,
            long lastIncludedTerm,
            String file,
            long offset,
            Bytes data,
            boolean done)
            implements Message {}

    /**
     * The answer to an {@link InstallSnapshot} (design 8.9).
     *
     * <p>The design gives the term and the bytes stored. Two fields are added (ADR 0048): the snapshot's index,
     * so a late reply about an older snapshot is not taken for the current one, and {@code done}: the follower
     * has installed the snapshot, or already held everything in it, so the leader may go back to sending
     * entries after it.
     *
     * @param bytesStored how much of the snapshot, counted across all its files in order, the follower has
     *     stored; the leader sends from there, so a broken transfer resumes where it stopped (design 10.4)
     */
    record InstallSnapshotReply(long term, long lastIncludedIndex, long bytesStored, boolean done) implements Message {}
}
