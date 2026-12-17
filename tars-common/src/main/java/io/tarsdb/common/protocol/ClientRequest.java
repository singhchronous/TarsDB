package io.tarsdb.common.protocol;

import io.tarsdb.common.Bytes;
import java.util.Optional;

/**
 * A request from a client to a node (design 9.2, 9.6).
 *
 * <p>Every request carries a {@code requestId} the client chooses and the reply echoes, so the client can
 * tell the answer to this attempt from a late answer to an earlier one. Writes also carry the client's
 * session id and sequence number, which a retry never changes (design 9.6).
 */
public sealed interface ClientRequest {

    /**
     * Longest key a client may use: one byte short of the engine's 1,024, because the node puts a namespace
     * byte in front of every user key (design 9.2, ADR 0041).
     */
    int MAX_KEY_BYTES = 1023;

    /** Longest value: just under 1 MiB, leaving room for the session record that may repeat it (ADR 0041). */
    int MAX_VALUE_BYTES = (1 << 20) - 1024;

    long requestId();

    /** Ask for a session (design 9.2, step 1). */
    record Register(long requestId) implements ClientRequest {}

    /** A write: a put, a delete or a compare-and-set. */
    sealed interface Write extends ClientRequest {
        long clientId();

        long sequence();

        Bytes key();
    }

    record Put(long requestId, long clientId, long sequence, Bytes key, Bytes value) implements Write {}

    record Delete(long requestId, long clientId, long sequence, Bytes key) implements Write {}

    /** Set {@code key} to {@code value} if it currently holds {@code expected} (empty: if it is absent). */
    record CompareAndSet(long requestId, long clientId, long sequence, Bytes key, Optional<Bytes> expected, Bytes value)
            implements Write {}

    /** A read, answered as {@code mode} says (design 9.3, 9.4). */
    record Get(long requestId, Bytes key, ReadMode mode) implements ClientRequest {}

    /** The reply to a request. */
    record Reply(long requestId, Result result) {}
}
