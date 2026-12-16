package io.tarsdb.common;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Our XXH64 must give the reference answers, or bloom filters written today become unreadable (ADR 0027). */
class XxHash64Test {

    @Test
    void publishedReferenceValues() {
        assertEquals(0xEF46DB3751D8E999L, XxHash64.hash(Bytes.EMPTY));
        assertEquals(0x44BC2CF5AD770999L, XxHash64.hash(Bytes.ofUtf8("abc")));
    }

    /**
     * The low 32 bits of XXH64 with seed 0, taken from the content checksum the {@code zstd} tool writes at the
     * end of a frame ({@code zstd --check}), stored there as 4 little-endian bytes. The input of length n is
     * bytes {@code (31 i + 7) mod 256}. The lengths cover every path: under 4, 4 to 7, 8 to 31, exactly 32,
     * and many 32-byte stripes with every kind of tail.
     */
    @ParameterizedTest
    @CsvSource({
        "0, 99e9d851", "1, b7bb58e8", "3, f987a432", "4, 048fffe3", "7, 8e9a6f6c", "8, e0839626",
        "9, 095c219e", "15, a7ca5793", "16, 13c42bb0", "31, a1d49aa3", "32, 3dc41c67", "33, 647685ed",
        "63, 7f050727", "64, 7ed12957", "100, 51c1703e", "1000, 353d0428"
    })
    void matchesZstdChecksums(int length, String littleEndianHex) {
        byte[] input = new byte[length];
        for (int i = 0; i < length; i++) {
            input[i] = (byte) ((i * 31 + 7) % 256);
        }
        int expected = Integer.reverseBytes(Integer.parseUnsignedInt(littleEndianHex, 16));
        assertEquals(expected, (int) XxHash64.hash(input, 0, length, 0));
    }

    @Property
    void offsetDoesNotChangeTheHash(@ForAll byte[] data, @ForAll byte prefix) {
        byte[] shifted = new byte[data.length + 1];
        shifted[0] = prefix;
        System.arraycopy(data, 0, shifted, 1, data.length);
        assertEquals(XxHash64.hash(data, 0, data.length, 0), XxHash64.hash(shifted, 1, data.length, 0));
    }

    @Test
    void seedChangesTheHash() {
        byte[] data = "key".getBytes(StandardCharsets.UTF_8);
        org.junit.jupiter.api.Assertions.assertNotEquals(
                XxHash64.hash(data, 0, data.length, 0), XxHash64.hash(data, 0, data.length, 1));
    }
}
