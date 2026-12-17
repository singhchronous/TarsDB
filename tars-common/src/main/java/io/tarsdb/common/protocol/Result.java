package io.tarsdb.common.protocol;

import io.tarsdb.common.Bytes;
import java.util.Optional;

/**
 * The answer to a client request (design 9.5). The first four are definite outcomes; the others tell the
 * client library what to do next.
 */
public sealed interface Result {

    /** True for an outcome the client may report to the application as final (design 9.5). */
    boolean isDefinite();

    /** The request was done; a {@code Get} carries the value it found. */
    record Ok(Optional<Bytes> value) implements Result {
        public static final Ok EMPTY = new Ok(Optional.empty());

        @Override
        public boolean isDefinite() {
            return true;
        }
    }

    /** A {@code Get} found no value. */
    record NotFound() implements Result {
        @Override
        public boolean isDefinite() {
            return true;
        }
    }

    /** A compare-and-set found {@code current} instead of the expected value; nothing changed. */
    record CasFailed(Optional<Bytes> current) implements Result {
        @Override
        public boolean isDefinite() {
            return true;
        }
    }

    /** A registration succeeded: {@code clientId} is the log index of the registration (design 9.2). */
    record Registered(long clientId) implements Result {
        @Override
        public boolean isDefinite() {
            return true;
        }
    }

    /** This node is not the leader; {@code hint} is the one it believes is, if it knows. */
    record NotLeader(Optional<Integer> hint) implements Result {
        @Override
        public boolean isDefinite() {
            return false;
        }
    }

    /** The leader is overloaded: back off and retry (design 8.10). */
    record Busy() implements Result {
        @Override
        public boolean isDefinite() {
            return false;
        }
    }

    /** The client's session was removed (design 9.2): exactly-once is not promised across this. */
    record SessionExpired() implements Result {
        @Override
        public boolean isDefinite() {
            return false;
        }
    }

    /** The key is longer than {@link ClientRequest#MAX_KEY_BYTES}. */
    record KeyTooLarge() implements Result {
        @Override
        public boolean isDefinite() {
            return true;
        }
    }

    /** The value is longer than {@link ClientRequest#MAX_VALUE_BYTES}. */
    record ValueTooLarge() implements Result {
        @Override
        public boolean isDefinite() {
            return true;
        }
    }
}
