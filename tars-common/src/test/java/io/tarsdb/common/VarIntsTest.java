package io.tarsdb.common;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import org.junit.jupiter.api.Test;

class VarIntsTest {

    @Test
    void knownEncodings() {
        assertEncodes(0, 0x00);
        assertEncodes(1, 0x01);
        assertEncodes(127, 0x7F);
        assertEncodes(128, 0x80, 0x01);
        assertEncodes(300, 0xAC, 0x02);
        assertEncodes(16_383, 0xFF, 0x7F);
        assertEncodes(16_384, 0x80, 0x80, 0x01);
        assertEncodes(-1L, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x01);
    }

    @Property
    void roundTripsAnyLong(@ForAll long value) {
        byte[] encoded = new ByteWriter().writeVarLong(value).toByteArray();
        assertEquals(VarInts.encodedLength(value), encoded.length);
        ByteReader reader = new ByteReader(encoded);
        assertEquals(value, reader.readVarLong());
        assertEquals(true, reader.isAtEnd());
    }

    @Property
    void anyTruncationIsRejected(@ForAll long value) {
        byte[] encoded = new ByteWriter().writeVarLong(value).toByteArray();
        for (int cut = 0; cut < encoded.length; cut++) {
            byte[] prefix = Arrays.copyOf(encoded, cut);
            assertThrows(DecodeException.class, () -> new ByteReader(prefix).readVarLong());
        }
    }

    @Test
    void rejectsValuesOver64Bits() {
        byte[] tooBig = {
            (byte) 0xFF,
            (byte) 0xFF,
            (byte) 0xFF,
            (byte) 0xFF,
            (byte) 0xFF,
            (byte) 0xFF,
            (byte) 0xFF,
            (byte) 0xFF,
            (byte) 0xFF,
            0x02
        };
        assertThrows(DecodeException.class, () -> new ByteReader(tooBig).readVarLong());
    }

    @Test
    void rejectsElevenByteVarints() {
        byte[] eleven = new byte[11];
        Arrays.fill(eleven, (byte) 0x80);
        assertThrows(DecodeException.class, () -> new ByteReader(eleven).readVarLong());
    }

    @Test
    void readVarIntRejectsValuesAboveIntMax() {
        byte[] big = new ByteWriter().writeVarLong(Integer.MAX_VALUE + 1L).toByteArray();
        assertThrows(DecodeException.class, () -> new ByteReader(big).readVarInt());
    }

    @Test
    void writeVarIntRejectsNegatives() {
        assertThrows(IllegalArgumentException.class, () -> new ByteWriter().writeVarInt(-1));
    }

    private static void assertEncodes(long value, int... expected) {
        byte[] want = new byte[expected.length];
        for (int i = 0; i < expected.length; i++) {
            want[i] = (byte) expected[i];
        }
        assertArrayEquals(want, new ByteWriter().writeVarLong(value).toByteArray(), "encoding of " + value);
    }
}
