package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.DecodeException;
import io.tarsdb.env.Storage;
import io.tarsdb.storage.TableFormat.BlockHandle;
import java.io.IOException;
import java.util.Optional;

/**
 * An open SSTable: its file, with the index and filter blocks held in memory (design 6.5, 6.6).
 *
 * <p>Opening reads the footer, then the filter, properties and index blocks, checking every checksum. After
 * that a point read costs at most one data-block read, through the block cache: the filter rules out most
 * absent keys, and a binary search of the index names the one block that could hold the key.
 *
 * <p>Any damage found is a {@link CorruptionException}: the file was synced before the manifest named it
 * (design 6.9), so it cannot be a torn write.
 *
 * <p>Used only on the event loop. Kept open by the {@link TableCache}.
 */
final class Table implements AutoCloseable {

    private final String path;
    private final FileMeta meta;
    private final Storage.ReadableFile file;
    private final BlockCache blockCache;
    private final BloomFilter filter;
    private final TableProperties properties;
    private final Block index;
    private final long dataEnd; // data blocks lie before this offset

    private Table(
            String path,
            FileMeta meta,
            Storage.ReadableFile file,
            BlockCache blockCache,
            BloomFilter filter,
            TableProperties properties,
            Block index,
            long dataEnd) {
        this.path = path;
        this.meta = meta;
        this.file = file;
        this.blockCache = blockCache;
        this.filter = filter;
        this.properties = properties;
        this.index = index;
        this.dataEnd = dataEnd;
    }

    /**
     * Opens the table and checks its fixed parts against each other and against the manifest's record.
     *
     * @throws CorruptionException if anything does not match
     */
    static Table open(Storage storage, String path, FileMeta meta, BlockCache blockCache) throws IOException {
        return open(storage, path, meta.number(), Optional.of(meta), blockCache);
    }

    /**
     * Opens a table no manifest describes, such as an orphan, for the verify and dump tools: every fixed part
     * is checked against the others, and the file's description is taken from its own properties block.
     */
    static Table inspect(Storage storage, String path, long number, BlockCache blockCache) throws IOException {
        return open(storage, path, number, Optional.empty(), blockCache);
    }

    private static Table open(
            Storage storage, String path, long number, Optional<FileMeta> expected, BlockCache blockCache)
            throws IOException {
        Storage.ReadableFile file = storage.openRead(path);
        try {
            long size = file.size();
            if (expected.isPresent() && size != expected.get().size()) {
                throw new CorruptionException(path + " is " + size + " bytes; the manifest says "
                        + expected.get().size());
            }
            if (size < TableFormat.FOOTER_BYTES) {
                throw new CorruptionException(path + " is too short to be an SSTable");
            }
            TableFormat.Footer footer;
            BloomFilter filter;
            TableProperties properties;
            Block index;
            try {
                footer = TableFormat.decodeFooter(
                        readExactly(file, path, size - TableFormat.FOOTER_BYTES, TableFormat.FOOTER_BYTES), size);
                filter = BloomFilter.decode(readBlock(file, path, footer.filter()));
                properties = TableProperties.decode(readBlock(file, path, footer.properties()));
                index = Block.decode(readBlock(file, path, footer.index()));
            } catch (DecodeException | IllegalArgumentException e) {
                throw new CorruptionException(path + ": " + e.getMessage(), e);
            }
            FileMeta meta = expected.orElse(new FileMeta(number, size, properties.smallest(), properties.largest()));
            if (!properties.smallest().equals(meta.smallest())
                    || !properties.largest().equals(meta.largest())) {
                throw new CorruptionException(path + " holds keys " + properties.smallest() + " to "
                        + properties.largest() + "; the manifest says " + meta.smallest() + " to " + meta.largest());
            }
            return new Table(
                    path,
                    meta,
                    file,
                    blockCache,
                    filter,
                    properties,
                    index,
                    footer.filter().offset());
        } catch (IOException | RuntimeException e) {
            file.close();
            throw e;
        }
    }

    FileMeta meta() {
        return meta;
    }

    TableProperties properties() {
        return properties;
    }

    /** The index block: for each data block, its last key and its handle. */
    Block index() {
        return index;
    }

    /** The newest version of {@code userKey} in this file (design 6.6, step 4). */
    Lookup get(Bytes userKey) throws IOException {
        if (!filter.mayContain(userKey)) {
            return Lookup.Missing.FILTERED; // "definitely not": no data block read at all
        }
        byte[] target = InternalKey.seekNewest(userKey).encode();
        Block.Cursor indexCursor = index.cursor();
        try {
            indexCursor.seek(target);
            if (!indexCursor.isValid()) {
                return new Lookup.Missing(); // every key in the file sorts before the target
            }
            Block.Cursor cursor = dataBlock(handleAt(indexCursor)).cursor();
            cursor.seek(target);
            if (!cursor.isValid() || !InternalKey.hasUserKey(cursor.key(), userKey.toByteArray())) {
                return new Lookup.Missing();
            }
            InternalKey found = InternalKey.decode(cursor.key());
            return switch (found.type()) {
                case PUT -> new Lookup.Value(cursor.value());
                case DELETE -> new Lookup.Tombstone();
            };
        } catch (DecodeException | IllegalArgumentException e) {
            throw new CorruptionException(path + ": " + e.getMessage(), e);
        }
    }

    /** The data block an index entry points to, through the block cache. */
    Block dataBlock(BlockHandle handle) throws IOException {
        if (handle.end() > dataEnd) {
            throw new CorruptionException(path + ": index points past the data blocks");
        }
        return blockCache.get(new BlockCache.Key(meta.number(), handle.offset()), () -> {
            try {
                return Block.decode(readBlock(file, path, handle));
            } catch (DecodeException e) {
                throw new CorruptionException(path + " block at " + handle.offset() + ": " + e.getMessage(), e);
            }
        });
    }

    /** The data block handle stored at an index cursor's position. */
    BlockHandle handleAt(Block.Cursor indexCursor) {
        try {
            return BlockHandle.decode(indexCursor.value());
        } catch (DecodeException | IllegalArgumentException e) {
            throw new CorruptionException(path + ": bad index entry: " + e.getMessage(), e);
        }
    }

    String path() {
        return path;
    }

    @Override
    public void close() throws IOException {
        file.close();
    }

    /** Reads a block and its trailer, checks the checksum, and returns the block's bytes. */
    private static byte[] readBlock(Storage.ReadableFile file, String path, BlockHandle handle) throws IOException {
        byte[] withTrailer = readExactly(file, path, handle.offset(), handle.size() + TableFormat.TRAILER_BYTES);
        String problem = TableFormat.checkBlock(withTrailer);
        if (!problem.isEmpty()) {
            throw new CorruptionException(path + " block at " + handle.offset() + ": " + problem);
        }
        byte[] block = new byte[handle.size()];
        System.arraycopy(withTrailer, 0, block, 0, block.length);
        return block;
    }

    private static byte[] readExactly(Storage.ReadableFile file, String path, long position, int length)
            throws IOException {
        byte[] out = new byte[length];
        int done = 0;
        while (done < length) {
            int read = file.read(position + done, out, done, length - done);
            if (read <= 0) {
                throw new CorruptionException(path + ": unexpected end of file at byte " + (position + done));
            }
            done += read;
        }
        return out;
    }
}
