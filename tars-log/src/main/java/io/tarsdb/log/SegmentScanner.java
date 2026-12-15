package io.tarsdb.log;

import io.tarsdb.common.ByteReader;
import io.tarsdb.common.Bytes;
import java.util.function.Consumer;

/**
 * Reads the records of one segment and decides how the segment ends (design 7.8; ADR 0021, 0023).
 *
 * <p>The central question: when a record is damaged, was it <em>torn</em> or <em>corrupted</em>?
 *
 * <ul>
 *   <li>A <b>torn</b> record is one whose write was cut off by a crash. Its fsync never completed, so the
 *       node never told anyone about it, and dropping it loses nothing that was promised. A crash can only
 *       tear the end of the <em>last</em> segment, and after a torn record there is nothing, or only zeros
 *       (a file whose length reached the disk before its data did).
 *   <li>A <b>corrupted</b> record is flushed data that later changed. The node may have promised it to
 *       others, so guessing is unsafe: the node must refuse to start (design 7.8). Real data after the
 *       damage, or damage in an older segment, can only mean corruption.
 * </ul>
 *
 * <p>Scanning stops at the first record that is not valid. Records before it are delivered to the sink in
 * order; nothing after it is.
 */
final class SegmentScanner {

    /** How a segment ends. A sealed interface, so every caller must handle all three. */
    sealed interface Outcome {

        /** Every byte belongs to a valid record. {@code chain} is the last record's checksum. */
        record Clean(int chain) implements Outcome {}

        /** The segment ends with a torn write; everything from {@code validEnd} on should be cut off. */
        record TornTail(int validEnd, int chain, String reason) implements Outcome {}

        /**
         * Flushed data is damaged at {@code position}. {@code chain} is the checksum of the last valid record
         * before it, needed only by planted bug B13, which truncates here instead of refusing to start.
         */
        record Corrupt(int position, int chain, String reason) implements Outcome {}
    }

    private SegmentScanner() {}

    /**
     * Scans {@code data}, a whole segment file whose header the caller has already validated.
     *
     * @param isLast true for the last segment, the only one a crash can tear
     * @param maxPayloadBytes a length above this was never written by us
     * @param sink receives every valid record, in order
     */
    static Outcome scan(byte[] data, boolean isLast, int maxPayloadBytes, Consumer<LogRecord> sink) {
        int chain = LogFormat.chainSeed(data);
        int position = LogFormat.HEADER_BYTES;
        while (position < data.length) {
            int remaining = data.length - position;

            // Not even a full frame header: a write cut off in its first bytes.
            if (remaining < LogFormat.FRAME_HEADER_BYTES) {
                return tornOrCorrupt(isLast, position, chain, "incomplete frame header");
            }

            ByteReader in = new ByteReader(data, position, LogFormat.FRAME_HEADER_BYTES);
            int length = in.readFixed32();
            int lengthCrc = in.readFixed32();
            int storedChecksum = in.readFixed32();

            // An all-zero region: the file's length reached the disk but its data did not (design 7.8,
            // "zero length"). Only acceptable if everything from here to the end is zero; real bytes after
            // a zero gap mean flushed data was lost (ADR 0023).
            if (length == 0 && lengthCrc == 0) {
                if (allZero(data, position)) {
                    return tornOrCorrupt(isLast, position, chain, "zero-filled tail");
                }
                return new Outcome.Corrupt(position, chain, "zero-length record followed by data");
            }

            // The length field is checked before it is trusted (ADR 0021). A crash can damage it only if
            // the write was cut off inside the frame header, and then everything after it is zero.
            if (lengthCrc != LogFormat.lengthCrc(length)) {
                if (isLast && allZero(data, position + 8)) {
                    return new Outcome.TornTail(position, chain, "torn frame header");
                }
                return new Outcome.Corrupt(position, chain, "length checksum mismatch");
            }
            if (length < 1 || length - 1 > maxPayloadBytes) {
                return new Outcome.Corrupt(
                        position, chain, "impossible record length " + Integer.toUnsignedString(length));
            }

            // The length is genuine, so a record running past the end was cut off by a crash.
            long end = (long) position + LogFormat.FRAME_HEADER_BYTES + length;
            if (end > data.length) {
                return tornOrCorrupt(isLast, position, chain, "record extends past the end of the file");
            }

            int typeOffset = position + LogFormat.FRAME_HEADER_BYTES;
            int type = data[typeOffset] & 0xFF;
            int computed = LogFormat.checksum(chain, type, data, typeOffset + 1, length - 1);
            if (computed != storedChecksum) {
                // A complete record with a bad checksum. Torn only if it is the last thing in the file
                // (its body was partly zero-filled by the crash); otherwise flushed data changed.
                if (isLast && allZero(data, (int) end)) {
                    return new Outcome.TornTail(position, chain, "checksum mismatch in the final record");
                }
                return new Outcome.Corrupt(position, chain, "checksum mismatch");
            }
            if (type == 0) {
                return new Outcome.Corrupt(position, chain, "record type 0 is never written");
            }

            sink.accept(new LogRecord(type, Bytes.copyOf(data, typeOffset + 1, length - 1)));
            chain = storedChecksum;
            position = (int) end;
        }
        return new Outcome.Clean(chain);
    }

    /** A damaged end is a torn write in the last segment, and corruption anywhere else (design 7.8). */
    private static Outcome tornOrCorrupt(boolean isLast, int position, int chain, String reason) {
        if (isLast) {
            return new Outcome.TornTail(position, chain, reason);
        }
        return new Outcome.Corrupt(position, chain, reason + " in an older segment");
    }

    /** True if every byte from {@code from} to the end is zero (also true when there are none). */
    static boolean allZero(byte[] data, int from) {
        for (int i = Math.max(from, 0); i < data.length; i++) {
            if (data[i] != 0) {
                return false;
            }
        }
        return true;
    }
}
