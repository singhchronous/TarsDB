package io.tarsdb.common;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Objects;

/**
 * The XXH64 hash function, written out in the project (design 6.5, ADR 0027).
 *
 * <p>A <em>hash function</em> turns any byte string into a fixed-size number (here 64 bits) so that
 * different inputs almost always give different, evenly spread numbers. The bloom filter needs exactly
 * that. Unlike a checksum, a hash is not for detecting damage; unlike a cryptographic hash, it makes no
 * promise against an attacker, and it is very fast.
 *
 * <p>Why our own copy instead of {@code String.hashCode} or a library: the bloom filter is stored on disk, so
 * the hash must give the same answer on every machine and every Java version, forever. A file written today
 * must still be readable after an upgrade. Owning the code guarantees that.
 *
 * <p>The algorithm follows the published XXH64 specification exactly, and the tests check it against
 * reference values. In outline: the input is consumed in 32-byte stripes by four independent accumulators,
 * which are then merged; the tail (under 32 bytes) is mixed in 8, 4 and 1 bytes at a time; a final
 * "avalanche" step makes every input bit affect every output bit.
 */
public final class XxHash64 {

    private static final long P1 = 0x9E3779B185EBCA87L;
    private static final long P2 = 0xC2B2AE3D27D4EB4FL;
    private static final long P3 = 0x165667B19E3779F9L;
    private static final long P4 = 0x85EBCA77C2B2AE63L;
    private static final long P5 = 0x27D4EB2F165667C5L;

    private static final VarHandle LONG_LE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT_LE = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);

    private XxHash64() {}

    /** Hash of all of {@code data} with seed 0. */
    public static long hash(Bytes data) {
        byte[] bytes = data.toByteArray();
        return hash(bytes, 0, bytes.length, 0);
    }

    /** Hash of {@code length} bytes of {@code data} from {@code offset}, with the given seed. */
    public static long hash(byte[] data, int offset, int length, long seed) {
        Objects.checkFromIndexSize(offset, length, data.length);
        int position = offset;
        int end = offset + length;
        long h;

        if (length >= 32) {
            long v1 = seed + P1 + P2;
            long v2 = seed + P2;
            long v3 = seed;
            long v4 = seed - P1;
            int limit = end - 32;
            do {
                v1 = round(v1, (long) LONG_LE.get(data, position));
                v2 = round(v2, (long) LONG_LE.get(data, position + 8));
                v3 = round(v3, (long) LONG_LE.get(data, position + 16));
                v4 = round(v4, (long) LONG_LE.get(data, position + 24));
                position += 32;
            } while (position <= limit);
            h = Long.rotateLeft(v1, 1) + Long.rotateLeft(v2, 7) + Long.rotateLeft(v3, 12) + Long.rotateLeft(v4, 18);
            h = merge(h, v1);
            h = merge(h, v2);
            h = merge(h, v3);
            h = merge(h, v4);
        } else {
            h = seed + P5;
        }

        h += length;

        while (position + 8 <= end) {
            h ^= round(0, (long) LONG_LE.get(data, position));
            h = Long.rotateLeft(h, 27) * P1 + P4;
            position += 8;
        }
        if (position + 4 <= end) {
            h ^= ((int) INT_LE.get(data, position) & 0xFFFFFFFFL) * P1;
            h = Long.rotateLeft(h, 23) * P2 + P3;
            position += 4;
        }
        while (position < end) {
            h ^= (data[position] & 0xFFL) * P5;
            h = Long.rotateLeft(h, 11) * P1;
            position++;
        }

        // Avalanche: spread every bit across the whole result.
        h ^= h >>> 33;
        h *= P2;
        h ^= h >>> 29;
        h *= P3;
        h ^= h >>> 32;
        return h;
    }

    private static long round(long accumulator, long input) {
        accumulator += input * P2;
        accumulator = Long.rotateLeft(accumulator, 31);
        return accumulator * P1;
    }

    private static long merge(long h, long accumulator) {
        h ^= round(0, accumulator);
        return h * P1 + P4;
    }
}
