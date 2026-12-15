package io.tarsdb.log;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import io.tarsdb.common.ByteWriter;
import io.tarsdb.common.Bytes;
import io.tarsdb.log.SegmentScanner.Outcome;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.jqwik.api.Assume;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Test;

/** How a segment ends: clean, torn, or corrupt (design 7.8; ADR 0021, 0023). */
class SegmentScannerTest {

    private static final int MAX_PAYLOAD = 1 << 20;
    private static final int TYPE = 7;

    /** A segment's bytes plus where each record starts. */
    private record Segment(byte[] bytes, List<Integer> starts) {
        int lastStart() {
            return starts.getLast();
        }
    }

    private static Segment segment(long id, List<byte[]> payloads) {
        ByteWriter out = new ByteWriter();
        byte[] header = LogFormat.header(id);
        out.writeBytes(header);
        int chain = LogFormat.chainSeed(header);
        List<Integer> starts = new ArrayList<>();
        for (byte[] payload : payloads) {
            starts.add(out.size());
            chain = LogFormat.writeFrame(out, chain, TYPE, Bytes.copyOf(payload));
        }
        return new Segment(out.toByteArray(), starts);
    }

    private static List<byte[]> scanned(byte[] data, boolean isLast, Outcome[] outcome) {
        List<byte[]> records = new ArrayList<>();
        outcome[0] = SegmentScanner.scan(data, isLast, MAX_PAYLOAD, record -> {
            assertEquals(TYPE, record.type());
            records.add(record.payload().toByteArray());
        });
        return records;
    }

    private static void assertSamePayloads(List<byte[]> expected, List<byte[]> actual) {
        assertEquals(expected.size(), actual.size(), "number of records");
        for (int i = 0; i < expected.size(); i++) {
            assertArrayEquals(expected.get(i), actual.get(i), "record " + i);
        }
    }

    @Property
    void intactSegmentReplaysEveryRecord(@ForAll @Size(max = 8) List<@Size(max = 40) byte[]> payloads) {
        Outcome[] outcome = new Outcome[1];
        List<byte[]> records = scanned(segment(3, payloads).bytes(), false, outcome);
        assertInstanceOf(Outcome.Clean.class, outcome[0]);
        assertSamePayloads(payloads, records);
    }

    @Property
    void cuttingTheLastRecordAnywhereIsATornTail(
            @ForAll @Size(min = 1, max = 6) List<@Size(max = 30) byte[]> payloads,
            @ForAll @IntRange(max = 10_000) int cutChoice) {
        Segment segment = segment(1, payloads);
        int length = segment.bytes().length - segment.lastStart();
        int cut = segment.lastStart() + 1 + cutChoice % (length - 1); // strictly inside the last record
        byte[] torn = Arrays.copyOf(segment.bytes(), cut);

        Outcome[] outcome = new Outcome[1];
        List<byte[]> records = scanned(torn, true, outcome);
        Outcome.TornTail tail = assertInstanceOf(Outcome.TornTail.class, outcome[0]);
        assertEquals(segment.lastStart(), tail.validEnd());
        assertSamePayloads(payloads.subList(0, payloads.size() - 1), records);

        // The same damage in an older segment cannot be a crash: older segments were fully flushed.
        scanned(torn, false, outcome);
        assertInstanceOf(Outcome.Corrupt.class, outcome[0]);
    }

    @Property
    void zeroFillingTheEndOfTheLastRecordIsATornTail(
            @ForAll @Size(min = 1, max = 6) List<@Size(max = 30) byte[]> payloads,
            @ForAll @IntRange(max = 10_000) int cutChoice) {
        Segment segment = segment(1, payloads);
        int length = segment.bytes().length - segment.lastStart();
        int cut = segment.lastStart() + cutChoice % length;
        // The file kept its full length, but the bytes from the cut on never reached the disk: zeros.
        byte[] zeroFilled = Arrays.copyOf(Arrays.copyOf(segment.bytes(), cut), segment.bytes().length);
        Assume.that(!Arrays.equals(zeroFilled, segment.bytes())); // the lost bytes were zeros anyway: intact

        Outcome[] outcome = new Outcome[1];
        List<byte[]> records = scanned(zeroFilled, true, outcome);
        Outcome.TornTail tail = assertInstanceOf(Outcome.TornTail.class, outcome[0]);
        assertEquals(segment.lastStart(), tail.validEnd());
        assertSamePayloads(payloads.subList(0, payloads.size() - 1), records);
    }

    @Property
    void flippingABitBeforeTheLastRecordIsCorruption(
            @ForAll @Size(min = 2, max = 6) List<@Size(max = 30) byte[]> payloads,
            @ForAll @IntRange(max = 100_000) int positionChoice,
            @ForAll @IntRange(max = 7) int bit) {
        Segment segment = segment(1, payloads);
        int span = segment.lastStart() - LogFormat.HEADER_BYTES;
        int position = LogFormat.HEADER_BYTES + positionChoice % span;
        byte[] damaged = segment.bytes().clone();
        damaged[position] ^= (byte) (1 << bit);

        // Valid records follow the damage, so it cannot be a torn write, even in the last segment.
        Outcome[] outcome = new Outcome[1];
        scanned(damaged, true, outcome);
        assertInstanceOf(Outcome.Corrupt.class, outcome[0]);
    }

    @Test
    void aCorruptedLengthPointingPastTheEndIsNotMistakenForATornTail() {
        // The hole ADR 0021 closes: without the length check, this looked like a record cut off by a crash,
        // and replay would silently drop it and everything after it.
        Segment segment = segment(1, List.of(new byte[] {1}, new byte[] {2}, new byte[] {3}));
        byte[] damaged = segment.bytes().clone();
        damaged[segment.starts().get(1) + 3] ^= 0x40; // high byte of the length: now points far past the end

        Outcome[] outcome = new Outcome[1];
        List<byte[]> records = scanned(damaged, true, outcome);
        Outcome.Corrupt corrupt = assertInstanceOf(Outcome.Corrupt.class, outcome[0]);
        assertEquals(segment.starts().get(1), corrupt.position());
        assertEquals(1, records.size());
    }

    @Test
    void recordsInTheWrongOrderBreakTheChain() {
        // Each record's checksum covers the one before it (design 7.2), so moving whole, intact records
        // is detected.
        Segment segment = segment(1, List.of(new byte[] {1}, new byte[] {2}, new byte[] {3}));
        byte[] bytes = segment.bytes();
        int second = segment.starts().get(1);
        int third = segment.starts().get(2);
        ByteWriter swapped = new ByteWriter();
        swapped.writeBytes(bytes, 0, second)
                .writeBytes(bytes, third, bytes.length - third)
                .writeBytes(bytes, second, third - second);

        Outcome[] outcome = new Outcome[1];
        scanned(swapped.toByteArray(), true, outcome);
        Outcome.Corrupt corrupt = assertInstanceOf(Outcome.Corrupt.class, outcome[0]);
        assertEquals(second, corrupt.position());
    }

    @Test
    void aRecordFromAnotherSegmentFailsItsCheck() {
        // Same payloads in segment 2: its chain starts from a different header CRC, so its records do not
        // fit into segment 1, though each one is intact.
        Segment one = segment(1, List.of(new byte[] {1}));
        Segment two = segment(2, List.of(new byte[] {1}, new byte[] {2}));
        ByteWriter mixed = new ByteWriter();
        mixed.writeBytes(one.bytes())
                .writeBytes(
                        two.bytes(),
                        two.starts().get(1),
                        two.bytes().length - two.starts().get(1));

        Outcome[] outcome = new Outcome[1];
        scanned(mixed.toByteArray(), false, outcome);
        assertInstanceOf(Outcome.Corrupt.class, outcome[0]);
    }

    @Test
    void zerosFollowedByDataAreCorruption() {
        // A zero gap is only a torn tail if nothing real comes after it (ADR 0023).
        Segment segment = segment(1, List.of(new byte[] {1}, new byte[] {2}));
        byte[] bytes = segment.bytes();
        int second = segment.starts().get(1);
        ByteWriter gapped = new ByteWriter();
        gapped.writeBytes(bytes, 0, second).writeBytes(new byte[16]).writeBytes(bytes, second, bytes.length - second);

        Outcome[] outcome = new Outcome[1];
        scanned(gapped.toByteArray(), true, outcome);
        assertInstanceOf(Outcome.Corrupt.class, outcome[0]);
    }

    @Test
    void aLengthLargerThanAnyRecordWeWriteIsCorruption() {
        ByteWriter out = new ByteWriter().writeBytes(LogFormat.header(1));
        int length = MAX_PAYLOAD + 2;
        out.writeFixed32(length)
                .writeFixed32(LogFormat.lengthCrc(length))
                .writeFixed32(0)
                .writeByte(TYPE);

        Outcome[] outcome = new Outcome[1];
        scanned(out.toByteArray(), true, outcome);
        assertInstanceOf(Outcome.Corrupt.class, outcome[0]);
    }

    @Test
    void anEmptySegmentIsClean() {
        Outcome[] outcome = new Outcome[1];
        assertEquals(0, scanned(LogFormat.header(5), true, outcome).size());
        assertEquals(
                LogFormat.chainSeed(LogFormat.header(5)),
                assertInstanceOf(Outcome.Clean.class, outcome[0]).chain());
    }
}
