package io.tarsdb.check;

import io.tarsdb.common.Bytes;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * One client operation as the client saw it (design 12.7): what it asked, when, and what came back.
 *
 * <p>An operation without a completion time is <em>indeterminate</em>: its deadline passed with no definite
 * answer, so it may have taken effect at any moment after its invocation, or never (design 13.2). Only
 * writes can be indeterminate; a read with no answer tells nothing and is left out of the history.
 *
 * @param client which client ran it; a client runs one operation at a time
 * @param invokeNanos when the client started it, in virtual time
 * @param completeNanos when the answer arrived; empty if indeterminate
 * @param response the answer; empty if indeterminate
 */
public record Operation(
        int client, Bytes key, Call call, long invokeNanos, OptionalLong completeNanos, Optional<Response> response) {

    public Operation {
        if (completeNanos.isPresent() != response.isPresent()) {
            throw new IllegalArgumentException("a completion time comes with a response");
        }
        if (completeNanos.isPresent() && completeNanos.getAsLong() < invokeNanos) {
            throw new IllegalArgumentException("completed before it was invoked");
        }
        if (response.isEmpty() && call instanceof Call.Get) {
            throw new IllegalArgumentException("a read without an answer is left out of the history");
        }
    }

    /** A completed operation. */
    public static Operation completed(int client, Bytes key, Call call, long invoke, long complete, Response r) {
        return new Operation(client, key, call, invoke, OptionalLong.of(complete), Optional.of(r));
    }

    /** A write whose outcome is unknown. */
    public static Operation indeterminate(int client, Bytes key, Call call, long invoke) {
        return new Operation(client, key, call, invoke, OptionalLong.empty(), Optional.empty());
    }

    public boolean isIndeterminate() {
        return response.isEmpty();
    }

    /** What the client asked for. */
    public sealed interface Call {
        record Put(Bytes value) implements Call {}

        record Delete() implements Call {}

        /** Set to {@code value} if the key holds {@code expected} (empty: is absent). */
        record CompareAndSet(Optional<Bytes> expected, Bytes value) implements Call {}

        record Get() implements Call {}
    }

    /** What came back. */
    public sealed interface Response {
        /** A write was done. */
        record Ok() implements Response {}

        /** A compare-and-set found {@code current}, so did nothing. */
        record CasFailed(Optional<Bytes> current) implements Response {}

        /** A read returned {@code value} (empty: NOT_FOUND). */
        record Read(Optional<Bytes> value) implements Response {}
    }

    @Override
    public String toString() {
        String outcome = response.map(Object::toString).orElse("indeterminate");
        String done = completeNanos.isPresent() ? String.valueOf(completeNanos.getAsLong()) : "?";
        return "client " + client + " " + key + " " + call + " [" + invokeNanos + ", " + done + "] -> " + outcome;
    }
}
