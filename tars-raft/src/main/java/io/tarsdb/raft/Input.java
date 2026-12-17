package io.tarsdb.raft;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.protocol.ReadMode;

/** One thing that happens to a Raft node; {@link RaftCore#step} takes one at a time (design 5.6). */
public sealed interface Input {

    /**
     * One tick of the node's local clock has passed (design 8.2); {@code nowNanos} is that clock's reading,
     * used only to time read leases (ADR 0046).
     */
    record Tick(long nowNanos) implements Input {}

    /** A message arrived from peer {@code from}. */
    record Receive(int from, Message message) implements Input {}

    /** A client's command for the log; only a leader takes it (design 5.8, step 3). */
    record Propose(Bytes command) implements Input {}

    /** The log writer has made this node's log durable up to {@code index} (design 5.5, {@code LogSynced}). */
    record LogSynced(long index) implements Input {}

    /**
     * A client wants a linearizable read; only a leader takes it (design 9.3, 9.4). {@code mode} is
     * {@link ReadMode#READ_INDEX} or {@link ReadMode#LEASE}; the other modes never reach the core.
     * {@code nowNanos} is the node's clock as the read arrived.
     */
    record ReadRequest(long readId, ReadMode mode, long nowNanos) implements Input {
        public ReadRequest {
            if (mode != ReadMode.READ_INDEX && mode != ReadMode.LEASE) {
                throw new IllegalArgumentException("the Raft core does not serve " + mode + " reads");
            }
        }
    }
}
