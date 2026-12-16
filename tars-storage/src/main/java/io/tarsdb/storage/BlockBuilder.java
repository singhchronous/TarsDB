package io.tarsdb.storage;

import io.tarsdb.common.ByteWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Builds one block of sorted entries with prefix-compressed keys (design 6.5).
 *
 * <p><b>Prefix compression.</b> Neighbouring keys in sorted order usually share a beginning ({@code
 * user:1041}, {@code user:1042}). Each entry stores only how many leading bytes it shares with the previous
 * key, and the rest:
 *
 * <pre>
 *   shared key length    varint
 *   unshared key length  varint
 *   value length         varint
 *   unshared key bytes
 *   value bytes
 * </pre>
 *
 * <p><b>Restart points.</b> To read an entry's key you need the key before it, and the one before that, back
 * to the start. To avoid scanning the whole block, every {@code restartInterval}-th entry (16 by default)
 * stores its key in full (shared length 0). The block ends with the offsets of these restart points, each as
 * 4 little-endian bytes, then their count, also 4 bytes. A lookup binary-searches the restart points, then
 * scans forward at most one interval of entries ({@link Block}).
 *
 * <p>Keys are encoded internal keys ({@link InternalKey#encode}) and must be added in increasing order.
 */
final class BlockBuilder {

    private final int restartInterval;
    private final ByteWriter entries = new ByteWriter();
    private final List<Integer> restarts = new ArrayList<>();
    private byte[] lastKey = new byte[0];
    private int sinceRestart;
    private int count;

    BlockBuilder(int restartInterval) {
        if (restartInterval < 1) {
            throw new IllegalArgumentException("restart interval must be at least 1: " + restartInterval);
        }
        this.restartInterval = restartInterval;
    }

    /** Adds an entry. {@code key} must sort after every key added before it. */
    void add(byte[] key, byte[] value) {
        if (count > 0 && InternalKey.compareEncoded(key, lastKey) <= 0) {
            throw new IllegalArgumentException("keys must be added in increasing order");
        }
        int shared = 0;
        if (sinceRestart == restartInterval || count == 0) {
            restarts.add(entries.size());
            sinceRestart = 0;
        } else {
            shared = Arrays.mismatch(key, lastKey);
            if (shared < 0) {
                shared = key.length; // cannot happen for distinct keys, but keeps the arithmetic safe
            }
            shared = Math.min(shared, Math.min(key.length, lastKey.length));
        }
        int unshared = key.length - shared;
        entries.writeVarInt(shared).writeVarInt(unshared).writeVarInt(value.length);
        entries.writeBytes(key, shared, unshared);
        entries.writeBytes(value);
        lastKey = key;
        sinceRestart++;
        count++;
    }

    /** True if nothing has been added since the last {@link #reset}. */
    boolean isEmpty() {
        return count == 0;
    }

    /** The key added last. */
    byte[] lastKey() {
        return lastKey;
    }

    /** Roughly the size {@link #finish} will return; used to cut blocks at about 4 KiB. */
    int estimatedSize() {
        return entries.size() + restarts.size() * 4 + 4;
    }

    /** The finished block: entries, restart offsets, restart count. */
    byte[] finish() {
        if (count == 0) {
            throw new IllegalStateException("an empty block is never written");
        }
        ByteWriter out = new ByteWriter(estimatedSize());
        out.writeBytes(entries.toByteArray());
        for (int restart : restarts) {
            out.writeFixed32(restart);
        }
        out.writeFixed32(restarts.size());
        return out.toByteArray();
    }

    /** Empties the builder for the next block. */
    void reset() {
        entries.reset();
        restarts.clear();
        lastKey = new byte[0];
        sinceRestart = 0;
        count = 0;
    }
}
