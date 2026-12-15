package io.tarsdb.common;

import java.util.Objects;

/**
 * CRC32C checksums (design section 4.2).
 *
 * <p>A checksum is a small number computed from a block of bytes. The writer stores it next to the data;
 * the reader recomputes it and compares. A mismatch means the bytes changed or were only partly written.
 * CRC32C (the "Castagnoli" polynomial) is used rather than the older CRC32 because modern x86 and ARM
 * processors compute it in hardware, and the JDK's {@link java.util.zip.CRC32C} uses those instructions.
 *
 * <p>This class adds two things on top of the JDK class:
 *
 * <ul>
 *   <li>helpers that feed fixed-width integers, so the Raft log can <em>chain</em> checksums: each record's
 *       checksum covers the previous record's checksum first (design section 7.2);
 *   <li>a result typed as {@code int}, the 4 bytes actually stored on disk.
 * </ul>
 *
 * <p>An instance is a running computation and is not thread-safe. Use one per thread, or the static
 * {@link #of(byte[])} helpers.
 */
public final class Crc32c {

    private final java.util.zip.CRC32C crc = new java.util.zip.CRC32C();

    /** Starts a new, empty checksum computation. */
    public Crc32c() {}

    /** Checksum of all of {@code data}. */
    public static int of(byte[] data) {
        return of(data, 0, data.length);
    }

    /** Checksum of {@code length} bytes of {@code data} starting at {@code offset}. */
    public static int of(byte[] data, int offset, int length) {
        return new Crc32c().update(data, offset, length).value();
    }

    /** Adds {@code length} bytes of {@code data} from {@code offset} to the computation. */
    public Crc32c update(byte[] data, int offset, int length) {
        Objects.checkFromIndexSize(offset, length, data.length);
        crc.update(data, offset, length);
        return this;
    }

    /** Adds all of {@code data}. */
    public Crc32c update(byte[] data) {
        return update(data, 0, data.length);
    }

    /** Adds the contents of {@code data}. */
    public Crc32c update(Bytes data) {
        return update(data.toByteArray());
    }

    /** Adds one byte (the low 8 bits of {@code value}). */
    public Crc32c updateByte(int value) {
        crc.update(value);
        return this;
    }

    /**
     * Adds {@code value} as 4 little-endian bytes, the same bytes {@link ByteWriter#writeFixed32} produces.
     * Used to chain a previous checksum into the next one.
     */
    public Crc32c updateFixed32(int value) {
        crc.update(value);
        crc.update(value >>> 8);
        crc.update(value >>> 16);
        crc.update(value >>> 24);
        return this;
    }

    /** The checksum of everything added so far. Does not reset the computation. */
    public int value() {
        return (int) crc.getValue();
    }

    /** Clears the computation so the instance can be reused. */
    public Crc32c reset() {
        crc.reset();
        return this;
    }
}
