package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import java.util.Objects;

/** One version of one key: an internal key and its value (empty for a tombstone). */
public record Entry(InternalKey key, Bytes value) {
    public Entry {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
    }
}
