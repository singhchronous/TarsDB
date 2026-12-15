package io.tarsdb.log;

import io.tarsdb.common.Bytes;
import java.util.Objects;

/**
 * One record as its owner sees it: a type and opaque payload bytes.
 *
 * @param type owner-defined, 1 to 255. The Raft log will use ENTRY, HARD_STATE and SNAPSHOT_MARK (design
 *     7.2); the storage engine uses its own write-batch type.
 * @param payload the record's contents
 */
public record LogRecord(int type, Bytes payload) {

    public LogRecord {
        if (type < 1 || type > 255) {
            throw new IllegalArgumentException("record type must be 1 to 255: " + type);
        }
        Objects.requireNonNull(payload, "payload");
    }
}
