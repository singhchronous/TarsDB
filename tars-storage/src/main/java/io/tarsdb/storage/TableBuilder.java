package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import io.tarsdb.env.Storage.WritableFile;
import io.tarsdb.storage.TableFormat.BlockHandle;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Writes one SSTable, front to back, in a single pass (design 6.5, ADR 0030).
 *
 * <p>Entries arrive in internal-key order. They fill a data block until it reaches about {@code blockBytes}
 * (4 KiB by default); the block is then written with its trailer, and its last key and position go into
 * the index. At the end come the filter block, the properties block, the index block and the footer.
 *
 * <p>The builder only writes. Making the file durable (sync it, then sync its directory) is the caller's
 * job, because the order of those steps is the crash-safety rule of design 6.9, and the flush that calls
 * this is where that rule, and the planted bugs that break it, live.
 *
 * <p>Runs inside a background task; it touches nothing but the new file.
 */
final class TableBuilder {

    static final int DATA_RESTART_INTERVAL = 16;

    /**
     * The index stores every key in full (a restart point per entry), so a lookup is a pure binary search
     * with no scan.
     */
    static final int INDEX_RESTART_INTERVAL = 1;

    private final WritableFile file;
    private final int blockBytes;
    private final int bloomBitsPerKey;
    private final BlockBuilder data = new BlockBuilder(DATA_RESTART_INTERVAL);
    private final BlockBuilder index = new BlockBuilder(INDEX_RESTART_INTERVAL);
    private final List<Long> keyHashes = new ArrayList<>();
    private long offset;

    private InternalKey smallest;
    private InternalKey largest;
    private Bytes lastUserKey;
    private long entries;
    private long tombstones;
    private long smallestSequence = Long.MAX_VALUE;
    private long largestSequence = Long.MIN_VALUE;
    private long rawKeyBytes;
    private long rawValueBytes;

    TableBuilder(WritableFile file, int blockBytes) {
        this(file, blockBytes, BloomFilter.DEFAULT_BITS_PER_KEY);
    }

    TableBuilder(WritableFile file, int blockBytes, int bloomBitsPerKey) {
        if (blockBytes < 1) {
            throw new IllegalArgumentException("block size must be positive: " + blockBytes);
        }
        this.file = file;
        this.blockBytes = blockBytes;
        this.bloomBitsPerKey = bloomBitsPerKey;
    }

    /** Adds an entry; keys must arrive in increasing internal-key order. */
    void add(InternalKey key, Bytes value) throws IOException {
        if (largest != null && key.compareTo(largest) <= 0) {
            throw new IllegalArgumentException("entries must be added in increasing order");
        }
        byte[] encoded = key.encode();
        data.add(encoded, value.toByteArray());

        if (smallest == null) {
            smallest = key;
        }
        largest = key;
        // One filter entry per user key, however many versions it has.
        if (!key.userKey().equals(lastUserKey)) {
            keyHashes.add(BloomFilter.hash(key.userKey()));
            lastUserKey = key.userKey();
        }
        entries++;
        if (key.type() == ValueType.DELETE) {
            tombstones++;
        }
        smallestSequence = Math.min(smallestSequence, key.sequence());
        largestSequence = Math.max(largestSequence, key.sequence());
        rawKeyBytes += encoded.length;
        rawValueBytes += value.length();

        if (data.estimatedSize() >= blockBytes) {
            flushDataBlock();
        }
    }

    /** Bytes written so far plus the data block being built: what the file would be if finished now, roughly. */
    long estimatedFileBytes() {
        return offset + data.estimatedSize();
    }

    /** True if no entry has been added. An empty SSTable is never written. */
    boolean isEmpty() {
        return entries == 0;
    }

    /**
     * Writes the filter, properties, index and footer. The file is complete but not yet durable.
     *
     * @return the file's description for the manifest
     */
    FileMeta finish(long fileNumber) throws IOException {
        if (isEmpty()) {
            throw new IllegalStateException("an empty SSTable is never written");
        }
        if (!data.isEmpty()) {
            flushDataBlock();
        }
        BlockHandle filter = writeBlock(BloomFilter.build(keyHashes, bloomBitsPerKey));
        TableProperties properties = new TableProperties(
                entries, tombstones, smallest, largest, smallestSequence, largestSequence, rawKeyBytes, rawValueBytes);
        BlockHandle propertiesHandle = writeBlock(properties.encode());
        BlockHandle indexHandle = writeBlock(index.finish());
        byte[] footer = TableFormat.encodeFooter(new TableFormat.Footer(filter, propertiesHandle, indexHandle));
        file.write(footer);
        offset += footer.length;
        return new FileMeta(fileNumber, offset, smallest, largest);
    }

    private void flushDataBlock() throws IOException {
        byte[] lastKey = data.lastKey();
        BlockHandle handle = writeBlock(data.finish());
        data.reset();
        index.add(lastKey, handle.encode());
    }

    private BlockHandle writeBlock(byte[] block) throws IOException {
        BlockHandle handle = new BlockHandle(offset, block.length);
        file.write(block);
        file.write(TableFormat.trailer(block));
        offset = handle.end();
        return handle;
    }
}
