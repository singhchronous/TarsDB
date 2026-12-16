package io.tarsdb.storage;

import io.tarsdb.common.ByteReader;
import io.tarsdb.common.ByteWriter;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.DecodeException;
import java.util.Arrays;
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

    // ---- On-disk form (design 6.5, ADR 0030) ------------------------------------------------------------------

    /** Bytes after the user key in the encoded form: 7 bytes of sequence and 1 of type, as one number. */
    static final int TRAILER_BYTES = 8;

    /**
     * The form stored in SSTables: the user key, then 8 little-endian bytes holding {@code sequence << 8 |
     * type}. Sequence and type share one number because both sort the same way (descending), so {@link
     * #compareEncoded} needs a single comparison for them.
     */
    byte[] encode() {
        return new ByteWriter(userKey.length() + TRAILER_BYTES)
                .writeBytes(userKey)
                .writeFixed64(sequence << 8 | type.code())
                .toByteArray();
    }

    /**
     * Reads the form written by {@link #encode}.
     *
     * @throws DecodeException if the bytes are too short or name an unknown type
     */
    static InternalKey decode(byte[] encoded) {
        if (encoded.length < TRAILER_BYTES + 1) {
            throw new DecodeException("internal key of " + encoded.length + " bytes is too short");
        }
        int userLength = encoded.length - TRAILER_BYTES;
        long trailer = new ByteReader(encoded, userLength, TRAILER_BYTES).readFixed64();
        int code = (int) (trailer & 0xFF);
        if (code != ValueType.DELETE.code() && code != ValueType.PUT.code()) {
            throw new DecodeException("unknown value type " + code);
        }
        return new InternalKey(Bytes.copyOf(encoded, 0, userLength), trailer >>> 8, ValueType.fromCode(code));
    }

    /**
     * Compares two encoded internal keys in the same order as {@link #compareTo}, without decoding them:
     * user keys ascending (unsigned bytes), then the trailer, and so sequence and type, descending.
     */
    static int compareEncoded(byte[] a, byte[] b) {
        int aUser = a.length - TRAILER_BYTES;
        int bUser = b.length - TRAILER_BYTES;
        int byKey = Arrays.compareUnsigned(a, 0, aUser, b, 0, bUser);
        if (byKey != 0) {
            return byKey;
        }
        // Unsigned: a sequence near the 7-byte maximum shifted left by 8 sets the top bit.
        return Long.compareUnsigned(trailer(b, bUser), trailer(a, aUser));
    }

    /** True if the encoded key's user key equals {@code userKey}. */
    static boolean hasUserKey(byte[] encoded, byte[] userKey) {
        return Arrays.equals(encoded, 0, encoded.length - TRAILER_BYTES, userKey, 0, userKey.length);
    }

    private static long trailer(byte[] encoded, int at) {
        return new ByteReader(encoded, at, TRAILER_BYTES).readFixed64();
    }
}
