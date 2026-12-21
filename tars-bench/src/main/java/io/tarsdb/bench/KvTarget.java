package io.tarsdb.bench;

import io.tarsdb.common.Bytes;
import java.util.function.Consumer;

/**
 * A replicated key-value store under load: TarsDB, or etcd as the reference (design 15.4). Calls return at
 * once; {@code done} runs later, on any thread, with how the operation ended.
 */
interface KvTarget extends AutoCloseable {

    enum Outcome {
        /** A definite answer: the write is durable on a majority, or the read returned a value or none. */
        OK,
        /** A definite refusal or error. */
        FAILED,
        /** No answer within the deadline: for a write, it may or may not have happened. */
        TIMEOUT
    }

    void put(Bytes key, Bytes value, Consumer<Outcome> done);

    void get(Bytes key, Consumer<Outcome> done);

    /** One line for the report: what was measured, with which settings. */
    String describe();

    @Override
    void close();
}
