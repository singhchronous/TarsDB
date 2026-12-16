package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.DecodeException;
import java.io.IOException;

/**
 * Walks every entry of one SSTable: an index cursor picks the data block, a block cursor walks it (a
 * "two-level" iterator).
 *
 * <p>Data blocks come from the table cache and block cache one at a time, so a long scan holds at most one
 * block of the file in memory beyond what the caches hold.
 */
final class TableIterator implements InternalIterator {

    private final TableCache tables;
    private final FileMeta meta;
    private Block.Cursor index; // opened on first use
    private Block.Cursor block; // null when not inside a data block
    private InternalKey key;

    TableIterator(TableCache tables, FileMeta meta) {
        this.tables = tables;
        this.meta = meta;
    }

    @Override
    public boolean isValid() {
        return block != null && block.isValid();
    }

    @Override
    public InternalKey key() {
        if (!isValid()) {
            throw new IllegalStateException("the iterator is not on an entry");
        }
        return key;
    }

    @Override
    public Bytes value() {
        return block.value();
    }

    @Override
    public void seekToFirst() throws IOException {
        Block.Cursor cursor = indexCursor();
        try {
            cursor.seekToFirst();
            openBlock();
            if (block != null) {
                block.seekToFirst();
            }
        } catch (DecodeException e) {
            throw corrupt(e);
        }
        skipExhaustedBlocks();
    }

    @Override
    public void seek(InternalKey target) throws IOException {
        byte[] encoded = target.encode();
        Block.Cursor cursor = indexCursor();
        try {
            cursor.seek(encoded); // the first block whose last key is at or after the target
        } catch (DecodeException e) {
            throw corrupt(e);
        }
        openBlock();
        if (block != null) {
            try {
                block.seek(encoded);
            } catch (DecodeException e) {
                throw corrupt(e);
            }
        }
        skipExhaustedBlocks();
    }

    @Override
    public void next() throws IOException {
        if (!isValid()) {
            throw new IllegalStateException("the iterator is not on an entry");
        }
        try {
            block.next();
        } catch (DecodeException e) {
            throw corrupt(e);
        }
        skipExhaustedBlocks();
    }

    private Block.Cursor indexCursor() throws IOException {
        if (index == null) {
            index = tables.get(meta).index().cursor();
        }
        return index;
    }

    /** Opens the data block the index cursor is on, or none if the index is exhausted. */
    private void openBlock() throws IOException {
        if (!index.isValid()) {
            block = null;
            return;
        }
        Table table = tables.get(meta); // fetched each time: the cache may have closed an older handle
        block = table.dataBlock(table.handleAt(index)).cursor();
    }

    /** Moves past the end of a data block into the next one, and decodes the current key. */
    private void skipExhaustedBlocks() throws IOException {
        try {
            while (block != null && !block.isValid()) {
                index.next();
                openBlock();
                if (block != null) {
                    block.seekToFirst();
                }
            }
            key = block == null ? null : InternalKey.decode(block.key());
        } catch (DecodeException e) {
            throw corrupt(e);
        }
    }

    private CorruptionException corrupt(DecodeException e) {
        return new CorruptionException(meta.fileName() + ": " + e.getMessage(), e);
    }
}
