package io.tarsdb.raft;

import io.tarsdb.common.Bytes;

/**
 * One entry of the Raft log (design 8.1).
 *
 * @param term the term of the leader that created it
 * @param index its position in the log, from 1
 * @param command what the state machine applies; empty for a leader's no-op (design 8.4)
 */
public record Entry(long term, long index, Bytes command) {

    public Entry {
        if (term < 1 || index < 1) {
            throw new IllegalArgumentException("term and index start at 1: term " + term + ", index " + index);
        }
    }
}
