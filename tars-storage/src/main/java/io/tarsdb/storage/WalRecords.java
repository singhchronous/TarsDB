package io.tarsdb.storage;

import io.tarsdb.common.ByteReader;
import io.tarsdb.common.ByteWriter;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.DecodeException;

/**
 * The records the engine writes to its own log in standalone mode (design 6.4).
 *
 * <pre>
 * WRITE_BATCH payload:
 *   sequence   varint   the batch's sequence number
 *   count      varint   number of operations
 *   per operation:
 *     type     1 byte   PUT = 1, DELETE = 0 (the value-type codes of design 6.2)
 *     key      varint length, then the bytes
 *     value    varint length, then the bytes (PUT only)
 * </pre>
 *
 * <p>The log frame around it already carries a checksum, so the payload carries none.
 */
final class WalRecords {

    /** The log record type of a write batch. The engine's log holds no other type. */
    static final int WRITE_BATCH = 1;

    /** A decoded {@link #WRITE_BATCH} record. */
    record Decoded(long sequence, WriteBatch batch) {}

    /** The largest record payload: one batch at its largest, with room for keys and framing. */
    static final int MAX_PAYLOAD_BYTES = WriteBatch.MAX_VALUE_BYTES + (64 << 10);

    private WalRecords() {}

    static Bytes encode(long sequence, WriteBatch batch) {
        ByteWriter out = new ByteWriter();
        out.writeVarLong(sequence).writeVarInt(batch.size());
        for (WriteBatch.Op op : batch.ops()) {
            switch (op) {
                case WriteBatch.Put put ->
                    out.writeByte(ValueType.PUT.code())
                            .writeLengthPrefixed(put.key())
                            .writeLengthPrefixed(put.value());
                case WriteBatch.Delete delete ->
                    out.writeByte(ValueType.DELETE.code()).writeLengthPrefixed(delete.key());
            }
        }
        return out.toBytes();
    }

    /**
     * Decodes a payload written by {@link #encode}.
     *
     * @throws DecodeException if the bytes are not a valid write batch
     * @throws IllegalArgumentException if a key or value breaks the limits
     */
    static Decoded decode(Bytes payload) {
        ByteReader in = new ByteReader(payload.toByteArray());
        long sequence = in.readVarLong();
        int count = in.readVarInt();
        WriteBatch.Builder batch = WriteBatch.builder();
        for (int i = 0; i < count; i++) {
            int type = in.readByte();
            Bytes key = in.readLengthPrefixed();
            switch (ValueType.fromCode(type)) {
                case PUT -> batch.put(key, in.readLengthPrefixed());
                case DELETE -> batch.delete(key);
            }
        }
        if (!in.isAtEnd()) {
            throw new DecodeException(in.remaining() + " unexpected bytes after a write batch");
        }
        WriteBatch decoded = batch.build();
        if (decoded.size() != count) {
            throw new DecodeException(
                    "write batch repeats a key: " + count + " operations, " + decoded.size() + " distinct keys");
        }
        return new Decoded(sequence, decoded);
    }
}
