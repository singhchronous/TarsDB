package io.tarsdb.raft;

/** What a node is doing in the current term (design 8.1, 8.4). */
public enum Role {
    /** Follows a leader, or waits for one. */
    FOLLOWER,
    /** Its election timer fired; it is asking whether peers would vote for it, without raising its term. */
    PRE_CANDIDATE,
    /** It raised its term, voted for itself, and asks peers for their votes. */
    CANDIDATE,
    /** It won a majority of votes in the current term. */
    LEADER
}
