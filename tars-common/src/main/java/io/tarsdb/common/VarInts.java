package io.tarsdb.common;

/**
 * Variable-length integers ("varints"), used in SSTable blocks (design 6.5) and the wire protocol (11.1).
 *
 * <p>Most numbers we store are small: key lengths, value lengths, shared-prefix lengths. Writing each as a
 * fixed 8-byte {@code long} wastes space. A varint stores 7 bits of the number per byte, lowest bits first;
 * the top bit of each byte says "more bytes follow". Examples:
 *
 * <pre>
 *   0        -> 00
 *   1        -> 01
 *   127      -> 7f
 *   128      -> 80 01        (low 7 bits 0000000 with "more" set, then 0000001)
 *   300      -> ac 02        (300 = 0b1_0010_1100: low 7 bits 0101100 | 0x80, then 0b10)
 * </pre>
 *
 * <p>Values are treated as <em>unsigned</em> 64-bit numbers. A {@code long} needs at most 10 bytes
 * (64 / 7 rounded up). Negative numbers are legal but always take the full 10 bytes; TarsDB only encodes
 * lengths, indexes and terms, which are never negative. This is the same format as LevelDB and Protocol
 * Buffers.
 *
 * <p>Reading is done by {@link ByteReader#readVarLong()}, which rejects truncated and over-long input.
 */
public final class VarInts {

    /** The most bytes a 64-bit varint can occupy. */
    public static final int MAX_LONG_BYTES = 10;

    /** The most bytes a 32-bit varint can occupy. */
    public static final int MAX_INT_BYTES = 5;

    private VarInts() {}

    /** How many bytes {@code value} takes when encoded, from 1 to 10. */
    public static int encodedLength(long value) {
        int bytes = 1;
        while ((value & ~0x7FL) != 0) {
            value >>>= 7;
            bytes++;
        }
        return bytes;
    }

    /**
     * Writes {@code value} into {@code destination} at {@code position}.
     *
     * @return the position just after the last byte written
     * @throws ArrayIndexOutOfBoundsException if the array is too small
     */
    public static int put(byte[] destination, int position, long value) {
        while ((value & ~0x7FL) != 0) {
            destination[position++] = (byte) ((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        destination[position++] = (byte) value;
        return position;
    }
}
