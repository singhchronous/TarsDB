package io.tarsdb.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;

class Crc32cTest {

    // Known answers. "123456789" is the standard check input for every CRC variant; the 32-byte
    // vectors come from the iSCSI specification (RFC 3720, appendix B.4), which defined CRC32C.

    @Test
    void standardCheckValue() {
        assertEquals(0xE3069283, Crc32c.of("123456789".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    void rfc3720Vectors() {
        byte[] zeros = new byte[32];
        byte[] ones = new byte[32];
        Arrays.fill(ones, (byte) 0xFF);
        byte[] ascending = new byte[32];
        byte[] descending = new byte[32];
        for (int i = 0; i < 32; i++) {
            ascending[i] = (byte) i;
            descending[i] = (byte) (31 - i);
        }
        assertEquals(0x8A9136AA, Crc32c.of(zeros));
        assertEquals(0x62A8AB43, Crc32c.of(ones));
        assertEquals(0x46DD794E, Crc32c.of(ascending));
        assertEquals(0x113FDB5C, Crc32c.of(descending));
    }

    @Test
    void emptyInputIsZero() {
        assertEquals(0, Crc32c.of(new byte[0]));
    }

    @Property
    void feedingInPiecesEqualsFeedingAtOnce(@ForAll byte[] data, @ForAll @IntRange(min = 0, max = 1000) int cut) {
        int split = Math.min(cut, data.length);
        int pieces = new Crc32c()
                .update(data, 0, split)
                .update(data, split, data.length - split)
                .value();
        assertEquals(Crc32c.of(data), pieces);
    }

    @Property
    void fixed32HelperMatchesLittleEndianBytes(@ForAll int value, @ForAll byte[] rest) {
        byte[] encoded = new ByteWriter().writeFixed32(value).writeBytes(rest).toByteArray();
        int viaHelper = new Crc32c().updateFixed32(value).update(rest).value();
        assertEquals(Crc32c.of(encoded), viaHelper);
    }

    /** The property checksums exist for: any single flipped bit changes the result (design 14.2). */
    @Property
    void anySingleBitFlipIsDetected(@ForAll byte[] data, @ForAll @IntRange(min = 0, max = 1 << 20) int bitChoice) {
        if (data.length == 0) {
            return;
        }
        int bit = bitChoice % (data.length * 8);
        byte[] damaged = data.clone();
        damaged[bit / 8] ^= (byte) (1 << (bit % 8));
        assertNotEquals(Crc32c.of(data), Crc32c.of(damaged));
    }

    @Test
    void resetStartsOver() {
        Crc32c crc = new Crc32c().update(new byte[] {1, 2, 3});
        assertEquals(0, crc.reset().value());
    }
}
