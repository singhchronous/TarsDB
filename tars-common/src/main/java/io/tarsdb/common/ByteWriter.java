package io.tarsdb.common;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Builds a byte array piece by piece: the encoding side of every TarsDB format.
 *
 * <p>Fixed-width integers are written <em>little-endian</em> (lowest byte first), as LevelDB and RocksDB do.
 * Any fixed choice works as long as reader and writer agree; little-endian is also the native order of the
 * x86 and ARM processors we run on.
 *
 * <p>The internal array grows by doubling, so appending {@code n} bytes costs O(n) in total.
 */
public final class ByteWriter {

    private static final VarHandle INT_LE = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG_LE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private byte[] buffer;
    private int size;

    /** A writer with a small initial capacity. */
    public ByteWriter() {
        this(64);
    }

    /** A writer whose first {@code initialCapacity} bytes need no reallocation. */
    public ByteWriter(int initialCapacity) {
        if (initialCapacity < 0) {
            throw new IllegalArgumentException("negative capacity: " + initialCapacity);
        }
        this.buffer = new byte[Math.max(initialCapacity, 16)];
    }

    /** Number of bytes written so far. */
    public int size() {
        return size;
    }

    /** Forgets everything written, keeping the allocated space for reuse. */
    public ByteWriter reset() {
        size = 0;
        return this;
    }

    /** Appends one byte (the low 8 bits of {@code value}). */
    public ByteWriter writeByte(int value) {
        ensureRoom(1);
        buffer[size++] = (byte) value;
        return this;
    }

    /** Appends {@code value} as 4 little-endian bytes. */
    public ByteWriter writeFixed32(int value) {
        ensureRoom(4);
        INT_LE.set(buffer, size, value);
        size += 4;
        return this;
    }

    /** Appends {@code value} as 8 little-endian bytes. */
    public ByteWriter writeFixed64(long value) {
        ensureRoom(8);
        LONG_LE.set(buffer, size, value);
        size += 8;
        return this;
    }

    /** Appends {@code value} as an unsigned varint of 1 to 10 bytes (see {@link VarInts}). */
    public ByteWriter writeVarLong(long value) {
        // Room for this value's bytes only, so a writer sized exactly never grows (ADR 0057).
        ensureRoom(VarInts.encodedLength(value));
        size = VarInts.put(buffer, size, value);
        return this;
    }

    /**
     * Appends a non-negative {@code int} as a varint of 1 to 5 bytes.
     *
     * @throws IllegalArgumentException if {@code value} is negative; lengths and counts never are
     */
    public ByteWriter writeVarInt(int value) {
        if (value < 0) {
            throw new IllegalArgumentException("negative varint: " + value);
        }
        return writeVarLong(value);
    }

    /** Appends {@code length} raw bytes of {@code source} from {@code offset}. */
    public ByteWriter writeBytes(byte[] source, int offset, int length) {
        java.util.Objects.checkFromIndexSize(offset, length, source.length);
        ensureRoom(length);
        System.arraycopy(source, offset, buffer, size, length);
        size += length;
        return this;
    }

    /** Appends all of {@code source}, raw. */
    public ByteWriter writeBytes(byte[] source) {
        return writeBytes(source, 0, source.length);
    }

    /** Appends the contents of {@code source}, raw. */
    public ByteWriter writeBytes(Bytes source) {
        ensureRoom(source.length());
        source.copyTo(buffer, size);
        size += source.length();
        return this;
    }

    /** Appends a varint length, then the bytes: the "length-prefixed byte string" of design 11.1. */
    public ByteWriter writeLengthPrefixed(Bytes source) {
        writeVarInt(source.length());
        return writeBytes(source);
    }

    /**
     * The bytes written, handing over the internal array without a copy when they fill it exactly, as they do
     * when the writer was created with the exact size (ADR 0057). The writer is empty afterwards.
     */
    public byte[] finish() {
        if (size != buffer.length) {
            return toByteArray();
        }
        byte[] full = buffer;
        buffer = new byte[16];
        size = 0;
        return full;
    }

    /** A copy of the bytes written so far. */
    public byte[] toByteArray() {
        return Arrays.copyOf(buffer, size);
    }

    /** The bytes written so far, as an immutable {@link Bytes}. */
    public Bytes toBytes() {
        return Bytes.ofOwned(toByteArray());
    }

    private void ensureRoom(int extra) {
        int needed = size + extra;
        if (needed < 0) {
            throw new IllegalStateException("ByteWriter would exceed 2 GiB");
        }
        if (needed > buffer.length) {
            int newCapacity = Math.max(needed, buffer.length * 2);
            if (newCapacity < 0) {
                newCapacity = Integer.MAX_VALUE - 8;
            }
            buffer = Arrays.copyOf(buffer, newCapacity);
        }
    }
}
