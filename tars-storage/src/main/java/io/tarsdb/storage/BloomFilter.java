package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.DecodeException;
import io.tarsdb.common.XxHash64;
import java.util.List;

/**
 * A bloom filter over the user keys of one SSTable (design 6.5; hash: ADR 0027; layout: ADR 0030).
 *
 * <p><b>What it is.</b> A bloom filter answers "is this key in the set?" with either "definitely not" or
 * "maybe". It is a row of {@code m} bits, all zero at first. Adding a key sets {@code k} of them, at
 * positions computed from the key's hash. Asking about a key checks those same {@code k} positions: if any
 * is zero, the key was never added. If all are one, it probably was, but those bits might all have been set
 * by other keys: a <em>false positive</em>.
 *
 * <p><b>Why the engine wants it.</b> A read for a key that is not in a file would otherwise cost a disk
 * read of a data block. The filter lives in memory and answers "definitely not" for almost every such file,
 * so a read of an absent key usually touches no data block at all (design 6.13).
 *
 * <p><b>The numbers.</b> With 10 bits per key and 7 probes, the false-positive rate is about
 * {@code (1 - e^(-7/10))^7}, roughly 0.8%. A filter never says "definitely not" for a key that was added:
 * that would make a stored key unreadable, so the tests check it for every key.
 *
 * <p><b>Double hashing</b> (Kirsch and Mitzenmacher, 2006). Computing 7 independent hashes would be slow.
 * Instead one 64-bit hash is split into two 32-bit halves {@code h1} and {@code h2}, and probe {@code i} uses
 * {@code h1 + i * h2}. This is proven to give the same false-positive rate.
 *
 * <p><b>On disk:</b> the {@code m / 8} bytes of the bit array, then one byte holding {@code k}. Because
 * {@code k} is stored, files built with different bits per key can be read side by side (ADR 0057).
 */
final class BloomFilter {

    static final int DEFAULT_BITS_PER_KEY = 10;

    /** Smallest filter, so a file with very few keys still gets a useful rate. */
    private static final int MIN_BITS = 64;

    private final byte[] bits; // the bit array, then the probe count
    private final int bitCount;
    private final int probes;

    private BloomFilter(byte[] bits) {
        this.bits = bits;
        this.bitCount = (bits.length - 1) * 8;
        this.probes = bits[bits.length - 1] & 0xFF;
    }

    /** design 4.5: the best number of probes for {@code bitsPerKey} is {@code bitsPerKey × ln 2}: 7 for 10. */
    static int probesFor(int bitsPerKey) {
        return Math.clamp(Math.round(bitsPerKey * Math.log(2)), 1, 30);
    }

    /** Builds a filter holding every key in {@code keyHashes}, each from {@link #hash}, at 10 bits per key. */
    static byte[] build(List<Long> keyHashes) {
        return build(keyHashes, DEFAULT_BITS_PER_KEY);
    }

    /** Builds a filter holding every key in {@code keyHashes} with {@code bitsPerKey} bits for each. */
    static byte[] build(List<Long> keyHashes, int bitsPerKey) {
        int probes = probesFor(bitsPerKey);
        int bitCount = Math.max(MIN_BITS, keyHashes.size() * bitsPerKey);
        int bytes = (bitCount + 7) / 8;
        bitCount = bytes * 8;
        byte[] filter = new byte[bytes + 1];
        filter[bytes] = (byte) probes;
        for (long hash : keyHashes) {
            int h1 = (int) hash;
            int h2 = (int) (hash >>> 32);
            for (int i = 0; i < probes; i++) {
                int bit = position(h1 + i * h2, bitCount);
                filter[bit >>> 3] |= (byte) (1 << (bit & 7));
            }
        }
        return filter;
    }

    /**
     * Reads a filter written by {@link #build}. The block's checksum has already passed.
     *
     * @throws DecodeException if the layout is impossible
     */
    static BloomFilter decode(byte[] block) {
        if (block.length < 2) {
            throw new DecodeException("bloom filter of " + block.length + " bytes is too short");
        }
        int probes = block[block.length - 1] & 0xFF;
        if (probes < 1 || probes > 30) {
            throw new DecodeException("bloom filter with " + probes + " probes");
        }
        return new BloomFilter(block);
    }

    /** The hash a key is filed under. Part of the file format: changing it makes old filters wrong. */
    static long hash(Bytes userKey) {
        return XxHash64.hash(userKey);
    }

    /** False if {@code userKey} is definitely not in the file; true if it may be. */
    boolean mayContain(Bytes userKey) {
        long hash = hash(userKey);
        int h1 = (int) hash;
        int h2 = (int) (hash >>> 32);
        for (int i = 0; i < probes; i++) {
            int bit = position(h1 + i * h2, bitCount);
            if ((bits[bit >>> 3] & (1 << (bit & 7))) == 0) {
                return false;
            }
        }
        return true;
    }

    /** {@code value} read as an unsigned 32-bit number, modulo {@code bitCount}. */
    private static int position(int value, int bitCount) {
        return (int) ((value & 0xFFFFFFFFL) % bitCount);
    }
}
