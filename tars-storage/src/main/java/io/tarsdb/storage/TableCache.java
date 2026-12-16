package io.tarsdb.storage;

import io.tarsdb.env.Storage;
import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Open SSTables, up to a limit (500 by default), least recently used first out (design 6.6).
 *
 * <p>Opening a table reads and checks its footer, index and filter, so the engine keeps tables open. An
 * operating system limits how many files a process may hold open, hence the cap. Evicting a table closes its
 * file; the next read of it opens it again.
 *
 * <p>Readers must not hold a {@link Table} across a call that may evict it: they fetch it from the cache for
 * each block they read.
 *
 * <p>Used only on the event loop.
 */
final class TableCache implements AutoCloseable {

    private final Storage storage;
    private final String directory;
    private final BlockCache blockCache;
    private final int capacity;
    private final LinkedHashMap<Long, Table> tables = new LinkedHashMap<>(16, 0.75f, true);

    TableCache(Storage storage, String directory, BlockCache blockCache, int capacity) {
        if (capacity < 1) {
            throw new IllegalArgumentException("the table cache must hold at least one table: " + capacity);
        }
        this.storage = storage;
        this.directory = directory;
        this.blockCache = blockCache;
        this.capacity = capacity;
    }

    /** The open table for {@code meta}, opening it if needed. */
    Table get(FileMeta meta) throws IOException {
        Table table = tables.get(meta.number());
        if (table != null) {
            return table;
        }
        String path = directory.isEmpty() ? meta.fileName() : directory + "/" + meta.fileName();
        table = Table.open(storage, path, meta, blockCache);
        tables.put(meta.number(), table);
        Iterator<Map.Entry<Long, Table>> it = tables.entrySet().iterator();
        while (tables.size() > capacity && it.hasNext()) {
            Table eldest = it.next().getValue();
            it.remove();
            eldest.close();
        }
        return table;
    }

    /**
     * Forgets a table that is about to be deleted: closes it if open, and drops its blocks from the block
     * cache, so the cache never holds a dead file's data.
     */
    void evict(long fileNumber) throws IOException {
        Table table = tables.remove(fileNumber);
        blockCache.evictFile(fileNumber);
        if (table != null) {
            table.close();
        }
    }

    /** The cache of data blocks that tables opened here share. */
    BlockCache blockCache() {
        return blockCache;
    }

    /** Number of tables open now. */
    int openTables() {
        return tables.size();
    }

    @Override
    public void close() throws IOException {
        for (Table table : tables.values()) {
            table.close();
        }
        tables.clear();
    }
}
