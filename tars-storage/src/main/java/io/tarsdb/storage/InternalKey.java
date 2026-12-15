package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import java.util.Objects;

/**
 * A user key plus the sequence number and type of one write to it (design 6.2).
 *
 * <p>The engine never overwrites in place: every write adds a new internal key, and older versions stay
 * until compaction removes them. Internal keys sort by user key ascending (unsigned bytes), then by sequence
 * number <em>descending</em>, so the newest version of a key comes first and a read can stop at the first
 * entry it meets. The type breaks the (never expected) tie of one key written twice at one sequence number,
 * which keeps the order total.
 *
 * @param userKey the key the client supplied
 * @param sequence the order of the write; under Raft, the log index of the command. Fits in 7 bytes.
 * @param type a value or a tombstone
 */
public record InternalKey(Bytes userKey, long sequence, ValueType type) implements Comparable<InternalKey> {

    /** Sequence numbers are stored in 7 bytes (design 6.2). */
    public static final long MAX_SEQUENCE = (1L << 56) - 1;

    public InternalKey {
        Objects.requireNonNull(userKey, "userKey");
        Objects.requireNonNull(type, "type");
        if (sequence < 0 || sequence > MAX_SEQUENCE) {
            throw new IllegalArgumentException("sequence out of range: " + sequence);
        }
    }

    /**
     * The smallest internal key for {@code userKey}: it sorts before every real version of that key, so the
     * first entry at or after it is the newest version.
     */
    public static InternalKey seekNewest(Bytes userKey) {
        return new InternalKey(userKey, MAX_SEQUENCE, ValueType.PUT);
    }

    @Override
    public int compareTo(InternalKey other) {
        int byKey = userKey.compareTo(other.userKey);
        if (byKey != 0) {
            return byKey;
        }
        int bySequence = Long.compare(other.sequence, sequence); // descending: newest first
        if (bySequence != 0) {
            return bySequence;
        }
        return Integer.compare(other.type.code(), type.code()); // descending, so PUT sorts first
    }
}
