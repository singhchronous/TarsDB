package io.tarsdb.storage;

import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Decoded data blocks kept in memory, least recently used first out, bounded by bytes (design 6.6).
 *
 * <p>Reading a block from disk costs a system call and a checksum; a hot key's block is read again and
 * again. The cache keeps recent blocks, keyed by file number and offset, up to a byte budget (64 MiB by
 * default). When a new block would exceed it, the blocks unused for longest are dropped.
 *
 * <p>Built on {@link LinkedHashMap} in access order: every hit moves the entry to the back, so the front is
 * always the least recently used. Its iteration order depends only on the order of calls, never on hash
 * codes, so the cache behaves identically on every run (design 5.4).
 *
 * <p>Used only on the event loop.
 */
final class BlockCache {

    /** A block's identity: which file, and where in it. */
    record Key(long fileNumber, long offset) {}

    /** Reads a block on a miss. */
    @FunctionalInterface
    interface Loader {
        Block load() throws IOException;
    }

    private final long capacityBytes;
    private final LinkedHashMap<Key, Block> blocks = new LinkedHashMap<>(16, 0.75f, true);
    private long usedBytes;
    private long hits;
    private long misses;

    BlockCache(long capacityBytes) {
        if (capacityBytes < 0) {
            throw new IllegalArgumentException("negative capacity " + capacityBytes);
        }
        this.capacityBytes = capacityBytes;
    }

    /** The cached block, or the loaded one, which is then cached. */
    Block get(Key key, Loader loader) throws IOException {
        Block cached = blocks.get(key);
        if (cached != null) {
            hits++;
            return cached;
        }
        misses++;
        Block loaded = loader.load();
        if (loaded.sizeInBytes() <= capacityBytes) {
            blocks.put(key, loaded);
            usedBytes += loaded.sizeInBytes();
            evictOverflow();
        }
        return loaded;
    }

    /** Drops every block of one file; used when the file is deleted (milestone 3). */
    void evictFile(long fileNumber) {
        Iterator<Map.Entry<Key, Block>> it = blocks.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Key, Block> entry = it.next();
            if (entry.getKey().fileNumber() == fileNumber) {
                usedBytes -= entry.getValue().sizeInBytes();
                it.remove();
            }
        }
    }

    long usedBytes() {
        return usedBytes;
    }

    long hits() {
        return hits;
    }

    long misses() {
        return misses;
    }

    private void evictOverflow() {
        Iterator<Map.Entry<Key, Block>> it = blocks.entrySet().iterator();
        while (usedBytes > capacityBytes && it.hasNext()) {
            usedBytes -= it.next().getValue().sizeInBytes();
            it.remove();
        }
    }
}
