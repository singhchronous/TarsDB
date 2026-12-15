package io.tarsdb.common;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * An immutable sequence of bytes, compared as <em>unsigned</em> bytes.
 *
 * <p>Keys and values in TarsDB are arbitrary bytes, not strings (design section 17.5, "Bytes"). Java's
 * {@code byte} is signed: {@code (byte) 0xFF} is {@code -1}, so a naive comparison would sort {@code 0xFF}
 * before {@code 0x01}. Every on-disk format and every merge in the storage engine depends on one fixed
 * order, so this class always compares as unsigned, which is the order {@code memcmp} in C uses.
 *
 * <p>Immutability matters because a {@code Bytes} may be stored in the memtable, sent to another node and
 * read by a background task at the same time. If a caller could change the array underneath, those copies
 * would silently diverge. {@link #copyOf(byte[])} therefore copies; {@link #ofOwned(byte[])} skips the copy
 * for callers that promise never to touch the array again.
 *
 * <p>{@link #hashCode()} is computed from the contents (not from object identity), so it is the same on
 * every run and every machine (design section 5.4).
 */
public final class Bytes implements Comparable<Bytes> {

    /** The empty byte sequence. */
    public static final Bytes EMPTY = new Bytes(new byte[0]);

    private final byte[] data;

    private Bytes(byte[] data) {
        this.data = data;
    }

    /** Returns a {@code Bytes} holding a copy of {@code source}. */
    public static Bytes copyOf(byte[] source) {
        Objects.requireNonNull(source, "source");
        return source.length == 0 ? EMPTY : new Bytes(source.clone());
    }

    /** Returns a {@code Bytes} holding a copy of {@code length} bytes of {@code source} from {@code offset}. */
    public static Bytes copyOf(byte[] source, int offset, int length) {
        Objects.checkFromIndexSize(offset, length, source.length);
        return length == 0 ? EMPTY : new Bytes(Arrays.copyOfRange(source, offset, offset + length));
    }

    /**
     * Takes ownership of {@code owned} without copying it.
     *
     * <p>The caller must not modify the array afterwards. Decoders use this to avoid a second copy of data
     * they have just allocated themselves.
     */
    public static Bytes ofOwned(byte[] owned) {
        Objects.requireNonNull(owned, "owned");
        return owned.length == 0 ? EMPTY : new Bytes(owned);
    }

    /** Returns the UTF-8 encoding of {@code text}. Convenient in tests and the command-line client. */
    public static Bytes ofUtf8(String text) {
        return ofOwned(text.getBytes(StandardCharsets.UTF_8));
    }

    /** Number of bytes. */
    public int length() {
        return data.length;
    }

    /** True if there are no bytes. */
    public boolean isEmpty() {
        return data.length == 0;
    }

    /** The byte at {@code index}, as an unsigned value from 0 to 255. */
    public int byteAt(int index) {
        return data[index] & 0xFF;
    }

    /** A fresh copy of the contents. */
    public byte[] toByteArray() {
        return data.clone();
    }

    /** Copies all bytes into {@code destination} starting at {@code destinationOffset}. */
    public void copyTo(byte[] destination, int destinationOffset) {
        System.arraycopy(data, 0, destination, destinationOffset, data.length);
    }

    /** The bytes from {@code from} (inclusive) to {@code to} (exclusive), as a new {@code Bytes}. */
    public Bytes slice(int from, int to) {
        Objects.checkFromToIndex(from, to, data.length);
        return copyOf(data, from, to - from);
    }

    /** True if this sequence begins with {@code prefix}. */
    public boolean startsWith(Bytes prefix) {
        return prefix.data.length <= data.length
                && Arrays.equals(data, 0, prefix.data.length, prefix.data, 0, prefix.data.length);
    }

    /** Decodes the contents as UTF-8 text. */
    public String asUtf8() {
        return new String(data, StandardCharsets.UTF_8);
    }

    /**
     * Unsigned lexicographic order: compare byte by byte as values 0 to 255; if one sequence is a prefix of
     * the other, the shorter one comes first.
     */
    @Override
    public int compareTo(Bytes other) {
        return Arrays.compareUnsigned(data, other.data);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Bytes that && Arrays.equals(data, that.data);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(data);
    }

    /** Printable ASCII is shown as is; every other byte as {@code \xNN}. For logs and test failures. */
    @Override
    public String toString() {
        StringBuilder out = new StringBuilder(data.length + 8).append("Bytes[");
        for (byte b : data) {
            int v = b & 0xFF;
            if (v >= 0x20 && v < 0x7F && v != '\\') {
                out.append((char) v);
            } else {
                out.append(String.format("\\x%02x", v));
            }
        }
        return out.append(']').toString();
    }
}
