package io.tarsdb.log;

import io.tarsdb.common.ByteReader;
import io.tarsdb.common.ByteWriter;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.Crc32c;

/**
 * The bytes of a segment file: one header, then records (design 7.2, 7.3; ADR 0020, 0021, 0022).
 *
 * <pre>
 * Segment header, 24 bytes:
 *   magic       8  the ASCII text "TARSLOG1"
 *   version     4  format version, currently 1
 *   segment id  8  the number in the file name
 *   header CRC  4  CRC32C of the 20 bytes above
 *
 * Record frame, 12 bytes plus the body:
 *   length      4  length of the body (type + payload), at least 1
 *   length CRC  4  CRC32C of the 4 length bytes (ADR 0021)
 *   checksum    4  CRC32C over the previous record's checksum, the type and the payload
 *   type        1  owner-defined, 1 to 255
 *   payload     length - 1 bytes
 * </pre>
 *
 * <p>All fixed-width integers are little-endian (ADR 0017). The checksum is <em>chained</em>: the first
 * record of a segment chains from the header CRC, and every later record from the record before it. A stale
 * record left in reused disk space, or a record moved from elsewhere, therefore fails its check even though
 * its own bytes are intact (design 7.2). Because the segment id is inside the header CRC, the chains of two
 * segments never start from the same value.
 *
 * <p>This class only converts between values and bytes. Deciding what a damaged record means is the job of
 * {@link SegmentScanner}.
 */
public final class LogFormat {

    /** "TARSLOG1" read as a little-endian 64-bit integer: the byte 'T' comes first in the file. */
    static final long MAGIC = 0x31474F4C53524154L;

    static final int VERSION = 1;

    /** Size of the segment header. */
    public static final int HEADER_BYTES = 24;

    /** Bytes in front of a record's body: length, length CRC and checksum. */
    public static final int FRAME_HEADER_BYTES = 12;

    private LogFormat() {}

    /** The 24 header bytes of segment {@code segmentId}. */
    static byte[] header(long segmentId) {
        ByteWriter out = new ByteWriter(HEADER_BYTES);
        out.writeFixed64(MAGIC).writeFixed32(VERSION).writeFixed64(segmentId);
        byte[] firstTwenty = out.toByteArray();
        out.writeFixed32(Crc32c.of(firstTwenty));
        return out.toByteArray();
    }

    /** The value the first record's checksum chains from: the CRC stored at the end of the header. */
    static int chainSeed(byte[] header) {
        return new ByteReader(header, HEADER_BYTES - 4, 4).readFixed32();
    }

    /**
     * Checks a segment header.
     *
     * @return the reason it is invalid, or the empty string if it is a valid header for {@code segmentId}
     */
    static String validateHeader(byte[] data, long segmentId) {
        if (data.length < HEADER_BYTES) {
            return "header is " + data.length + " bytes, expected " + HEADER_BYTES;
        }
        ByteReader in = new ByteReader(data, 0, HEADER_BYTES);
        long magic = in.readFixed64();
        int version = in.readFixed32();
        long id = in.readFixed64();
        int storedCrc = in.readFixed32();
        if (Crc32c.of(data, 0, HEADER_BYTES - 4) != storedCrc) {
            return "header checksum mismatch";
        }
        if (magic != MAGIC) {
            return "not a log segment (bad magic number)";
        }
        if (version != VERSION) {
            return "unsupported format version " + version;
        }
        if (id != segmentId) {
            return "header says segment " + id + " but the file name says " + segmentId;
        }
        return "";
    }

    /** CRC32C of a length field's 4 bytes (ADR 0021). */
    static int lengthCrc(int length) {
        return new Crc32c().updateFixed32(length).value();
    }

    /** The chained checksum of a record (design 7.2). */
    static int checksum(int previous, int type, byte[] payload, int offset, int length) {
        return new Crc32c()
                .updateFixed32(previous)
                .updateByte(type)
                .update(payload, offset, length)
                .value();
    }

    /** Total bytes a record with this payload occupies in the file. */
    static int frameBytes(int payloadLength) {
        return FRAME_HEADER_BYTES + 1 + payloadLength;
    }

    /**
     * Appends one framed record to {@code out}.
     *
     * @param previous the checksum of the record before it, or the segment's chain seed
     * @return this record's checksum, which the next record chains from
     */
    static int writeFrame(ByteWriter out, int previous, int type, Bytes payload) {
        byte[] body = payload.toByteArray();
        int length = 1 + body.length;
        int checksum = checksum(previous, type, body, 0, body.length);
        out.writeFixed32(length)
                .writeFixed32(lengthCrc(length))
                .writeFixed32(checksum)
                .writeByte(type)
                .writeBytes(body);
        return checksum;
    }
}
