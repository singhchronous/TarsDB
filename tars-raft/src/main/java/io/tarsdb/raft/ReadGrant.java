package io.tarsdb.raft;

/** The read {@code readId} may now be answered from the state machine (design 9.3, step 6). */
public record ReadGrant(long readId) {}
