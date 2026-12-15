package io.tarsdb.log;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.common.ByteReader;
import io.tarsdb.common.ByteWriter;
import io.tarsdb.common.Bytes;
import java.nio.charset.StandardCharsets;
import java.util.OptionalLong;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.LongRange;
import org.junit.jupiter.api.Test;

/** The byte layout of segment headers, record frames and segment file names. */
class LogFormatTest {

    @Test
    void headerStartsWithTheMagicText() {
        byte[] header = LogFormat.header(1);
        assertEquals(LogFormat.HEADER_BYTES, header.length);
        assertEquals("TARSLOG1", new String(header, 0, 8, StandardCharsets.US_ASCII));
        assertEquals("", LogFormat.validateHeader(header, 1));
    }

    @Property
    void anyFlippedBitInAHeaderIsDetected(
            @ForAll @LongRange(min = 1, max = 1_000_000) long id,
            @ForAll @IntRange(max = LogFormat.HEADER_BYTES - 1) int position,
            @ForAll @IntRange(max = 7) int bit) {
        byte[] header = LogFormat.header(id);
        header[position] ^= (byte) (1 << bit);
        assertNotEquals("", LogFormat.validateHeader(header, id));
    }

    @Test
    void headerMustMatchTheFileName() {
        assertTrue(LogFormat.validateHeader(LogFormat.header(7), 8).contains("file name"));
    }

    @Test
    void differentSegmentsStartDifferentChains() {
        assertNotEquals(LogFormat.chainSeed(LogFormat.header(1)), LogFormat.chainSeed(LogFormat.header(2)));
    }

    @Test
    void frameLayout() {
        ByteWriter out = new ByteWriter();
        int checksum = LogFormat.writeFrame(out, 42, 9, Bytes.ofUtf8("hi"));
        ByteReader in = new ByteReader(out.toByteArray());
        assertEquals(LogFormat.frameBytes(2), out.size());
        assertEquals(3, in.readFixed32()); // type + 2 payload bytes
        assertEquals(LogFormat.lengthCrc(3), in.readFixed32());
        assertEquals(checksum, in.readFixed32());
        assertEquals(9, in.readByte());
        assertEquals("hi", Bytes.copyOf(in.readBytes(2)).asUtf8());
        assertTrue(in.isAtEnd());
    }

    @Test
    void lengthCheckOfZeroIsNotZero() {
        // So an all-zero region never passes for a valid frame header (the scanner relies on this).
        assertNotEquals(0, LogFormat.lengthCrc(0));
    }

    @Test
    void segmentFileNames() {
        LogOptions options = LogOptions.defaults("engine", ".wal");
        assertEquals("000001.wal", options.fileName(1));
        assertEquals("engine/000042.wal", options.path(42));
        assertEquals("1234567.wal", options.fileName(1_234_567));
        assertEquals(OptionalLong.of(42), options.parseSegmentId("000042.wal"));
        assertEquals(OptionalLong.of(1_234_567), options.parseSegmentId("1234567.wal"));
        assertEquals(OptionalLong.empty(), options.parseSegmentId("LOCK"));
        assertEquals(OptionalLong.empty(), options.parseSegmentId("42.wal")); // not how we name it
        assertEquals(OptionalLong.empty(), options.parseSegmentId("0000042.wal"));
        assertEquals(OptionalLong.empty(), options.parseSegmentId("000042.log"));
        assertEquals(OptionalLong.empty(), options.parseSegmentId("00004x.wal"));
        assertEquals(OptionalLong.empty(), options.parseSegmentId("000000.wal"));
        assertEquals("", options.parentDirectory());
        assertEquals("data", new LogOptions("data/raft", ".log", 1 << 20, 1024).parentDirectory());
    }
}
