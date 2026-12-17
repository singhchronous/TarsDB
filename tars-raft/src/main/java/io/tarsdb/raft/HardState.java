package io.tarsdb.raft;

/**
 * The part of a node's Raft state that must survive a crash, other than the log (design 7.1, 8.1).
 *
 * @param term currentTerm: only ever increases
 * @param votedFor who this node voted for in {@code term}; 0 for no one (node ids start at 1)
 * @param commitIndex the highest index known to be committed; 0 until replication (milestone 5)
 */
public record HardState(long term, int votedFor, long commitIndex) {

    /** A node that has never run. */
    public static final HardState INITIAL = new HardState(0, 0, 0);

    public HardState {
        if (term < 0 || votedFor < 0 || commitIndex < 0) {
            throw new IllegalArgumentException("negative hard state: " + term + ", " + votedFor + ", " + commitIndex);
        }
    }
}
