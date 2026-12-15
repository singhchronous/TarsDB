package io.tarsdb.common;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Objects;

/**
 * Reads values back from a byte array in the order {@link ByteWriter} wrote them.
 *
 * <p>Every read checks that enough bytes remain. If not, it throws {@link DecodeException} instead of
 * reading past the end. Decoders treat their input as untrusted: a network frame may be garbage, and a
 * record on disk may have been cut short by a crash (design 4.1, torn writes).
 *
 * <p>The reader does not copy the array it reads from. The caller must not change that array while
 * reading.
 */
public final class ByteReader {

    private static final VarHandle INT_LE = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG_LE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private final byte[] data;
    private final int limit;
    private int position;

    /** Reads all of {@code data}. */
    public ByteReader(byte[] data) {
        this(data, 0, data.length);
    }

    /** Reads {@code length} bytes of {@code data} starting at {@code offset}. */
    public ByteReader(byte[] data, int offset, int length) {
        Objects.checkFromIndexSize(offset, length, data.length);
        this.data = data;
        this.position = offset;
        this.limit = offset + length;
    }

    /** Position of the next byte to read, as an index into the original array. */
    public int position() {
        return position;
    }

    /** Bytes left to read. */
    public int remaining() {
        return limit - position;
    }

    /** True if every byte has been read. */
    public boolean isAtEnd() {
        return position == limit;
    }

    /** Reads one byte as an unsigned value from 0 to 255. */
    public int readByte() {
        require(1);
        return data[position++] & 0xFF;
    }

    /** Reads 4 little-endian bytes. */
    public int readFixed32() {
        require(4);
        int value = (int) INT_LE.get(data, position);
        position += 4;
        return value;
    }

    /** Reads 8 little-endian bytes. */
    public long readFixed64() {
        require(8);
        long value = (long) LONG_LE.get(data, position);
        position += 8;
        return value;
    }

    /**
     * Reads an unsigned varint of up to 10 bytes.
     *
     * @throws DecodeException if the input ends mid-varint, or the value does not fit in 64 bits
     */
    public long readVarLong() {
        long result = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            if (position >= limit) {
                throw new DecodeException("varint cut off at position " + position);
            }
            int b = data[position++] & 0xFF;
            // The 10th byte may only carry the single remaining bit (bit 63).
            if (shift == 63 && b > 1) {
                throw new DecodeException("varint overflows 64 bits at position " + (position - 1));
            }
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return result;
            }
        }
        throw new DecodeException("varint longer than " + VarInts.MAX_LONG_BYTES + " bytes");
    }

    /**
     * Reads a varint that must be a non-negative {@code int}, such as a length or a count.
     *
     * @throws DecodeException if the value is above {@link Integer#MAX_VALUE}
     */
    public int readVarInt() {
        long value = readVarLong();
        if (value < 0 || value > Integer.MAX_VALUE) {
            throw new DecodeException("varint " + Long.toUnsignedString(value) + " does not fit in an int");
        }
        return (int) value;
    }

    /** Reads {@code length} raw bytes into a new array. */
    public byte[] readBytes(int length) {
        if (length < 0) {
            throw new DecodeException("negative length " + length);
        }
        require(length);
        byte[] out = new byte[length];
        System.arraycopy(data, position, out, 0, length);
        position += length;
        return out;
    }

    /** Reads a varint length, then that many bytes: the inverse of {@link ByteWriter#writeLengthPrefixed}. */
    public Bytes readLengthPrefixed() {
        return Bytes.ofOwned(readBytes(readVarInt()));
    }

    /** Skips {@code count} bytes. */
    public void skip(int count) {
        if (count < 0) {
            throw new DecodeException("negative skip " + count);
        }
        require(count);
        position += count;
    }

    private void require(int count) {
        if (count > limit - position) {
            throw new DecodeException(
                    "needed " + count + " bytes at position " + position + " but only " + remaining() + " remain");
        }
    }
}
