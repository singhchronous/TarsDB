package io.tarsdb.bench;

import io.tarsdb.storage.CompactionOptions;
import io.tarsdb.storage.LsmEngine;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.HdrHistogram.Histogram;
import org.HdrHistogram.Recorder;
import org.rocksdb.BlockBasedTableConfig;
import org.rocksdb.BloomFilter;
import org.rocksdb.CompressionType;
import org.rocksdb.LRUCache;
import org.rocksdb.Options;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksIterator;
import org.rocksdb.Statistics;
import org.rocksdb.TickerType;
import org.rocksdb.WriteOptions;

/**
 * The reference engine: RocksDB through its Java binding, on the same machine, with fsync on every write and
 * the same memtable, block, cache, bloom-filter and level settings as TarsDB (design 15.1, 15.3).
 *
 * <p>Clients are threads, each doing one blocking operation at a time; RocksDB groups their concurrent
 * synced writes into shared fsyncs itself, as TarsDB's group commit does.
 */
final class RocksStore implements Store {

    static {
        RocksDB.loadLibrary();
    }

    private final Path directory;
    private final LsmEngine.Options settings;
    private final Statistics statistics = new Statistics();
    private final LRUCache cache;
    private Options options;
    private RocksDB db;
    private final AtomicLong userBytes = new AtomicLong();
    private final AtomicLong pointReads = new AtomicLong();

    RocksStore(Path directory, LsmEngine.Options settings) throws Exception {
        this.directory = directory;
        this.settings = settings;
        this.cache = new LRUCache(settings.blockCacheBytes());
        open();
    }

    @Override
    public String name() {
        return "RocksDB " + RocksDB.rocksdbVersion();
    }

    private void open() throws Exception {
        CompactionOptions compaction = settings.compaction();
        BlockBasedTableConfig table = new BlockBasedTableConfig()
                .setBlockSize(settings.blockBytes())
                .setBlockCache(cache)
                .setFilterPolicy(new BloomFilter(settings.bloomBitsPerKey())) // design 6.5: as TarsDB
                .setWholeKeyFiltering(true);
        options = new Options()
                .setCreateIfMissing(true)
                .setStatistics(statistics)
                .setTableFormatConfig(table)
                .setCompressionType(CompressionType.NO_COMPRESSION) // TarsDB version 1 does not compress
                .setWriteBufferSize(settings.memtableBytes())
                .setMaxWriteBufferNumber(3) // design 6.11: stop with more than two frozen memtables
                .setLevel0FileNumCompactionTrigger(compaction.level0Trigger())
                .setLevel0SlowdownWritesTrigger(compaction.level0Slowdown())
                .setLevel0StopWritesTrigger(compaction.level0Stop())
                .setMaxBytesForLevelBase(compaction.level1Bytes())
                .setMaxBytesForLevelMultiplier(compaction.levelMultiplier())
                .setTargetFileSizeBase(compaction.targetFileBytes())
                .setNumLevels(7)
                .setMaxOpenFiles(settings.tableCacheFiles())
                .setMaxBackgroundJobs(2) // design 5.7: two background workers
                .setAvoidFlushDuringShutdown(true); // like a crash: the log holds the memtable
        db = RocksDB.open(options, directory.toString());
    }

    @Override
    public Phase run(Workload workload) throws Exception {
        Recorder writes = new Recorder(3);
        Recorder reads = new Recorder(3);
        AtomicLong issued = new AtomicLong();
        AtomicLong measureStart = new AtomicLong(System.nanoTime());
        List<Thread> threads = new ArrayList<>();
        List<Exception> errors = new ArrayList<>();
        SplittableRandom root = new SplittableRandom(workload.name().hashCode());
        for (int client = 0; client < workload.clients(); client++) {
            SplittableRandom random = root.split();
            threads.add(Thread.ofPlatform().name("rocks-client-" + client).start(() -> {
                try (WriteOptions sync = new WriteOptions().setSync(true);
                        ReadOptions read = new ReadOptions()) {
                    while (true) {
                        long index = issued.getAndIncrement();
                        if (index >= workload.operations()) {
                            return;
                        }
                        if (index == workload.warmup()) {
                            measureStart.set(System.nanoTime());
                        }
                        boolean measure = index >= workload.warmup();
                        byte[] key = workload.keyFor(index, random);
                        long start = System.nanoTime();
                        if (random.nextDouble() < workload.writeFraction()) {
                            byte[] value = workload.value(random);
                            start = System.nanoTime();
                            db.put(sync, key, value);
                            userBytes.addAndGet(key.length + value.length);
                            if (measure) {
                                writes.recordValue(Math.max(1, (System.nanoTime() - start) / 1_000));
                            }
                        } else {
                            db.get(read, key);
                            pointReads.incrementAndGet();
                            if (measure) {
                                reads.recordValue(Math.max(1, (System.nanoTime() - start) / 1_000));
                            }
                        }
                    }
                } catch (Exception e) {
                    synchronized (errors) {
                        errors.add(e);
                    }
                }
            }));
        }
        for (Thread thread : threads) {
            thread.join();
        }
        long end = System.nanoTime();
        if (!errors.isEmpty()) {
            throw errors.getFirst();
        }
        Histogram writeHistogram = writes.getIntervalHistogram();
        Histogram readHistogram = reads.getIntervalHistogram();
        return new Phase(
                workload.operations() - Math.min(workload.warmup(), workload.operations()),
                end - measureStart.get(),
                writeHistogram,
                readHistogram,
                -1); // RocksDB delays writes inside put(); it does not count them
    }

    @Override
    public long scanAll() {
        long count = 0;
        try (RocksIterator it = db.newIterator()) {
            for (it.seekToFirst(); it.isValid(); it.next()) {
                count++;
            }
        }
        return count;
    }

    @Override
    public long reopen() throws Exception {
        db.close();
        options.close();
        long start = System.nanoTime();
        open();
        return System.nanoTime() - start;
    }

    @Override
    public Counters counters() {
        long written = statistics.getTickerCount(TickerType.WAL_FILE_BYTES)
                + statistics.getTickerCount(TickerType.FLUSH_WRITE_BYTES)
                + statistics.getTickerCount(TickerType.COMPACT_WRITE_BYTES);
        long blocks = statistics.getTickerCount(TickerType.BLOCK_CACHE_DATA_HIT)
                + statistics.getTickerCount(TickerType.BLOCK_CACHE_DATA_MISS);
        return new Counters(userBytes.get(), written, pointReads.get(), -1, blocks, -1);
    }

    @Override
    public long diskBytes() throws Exception {
        try (Stream<Path> files = Files.walk(directory)) {
            long total = 0;
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                total += Files.size(file);
            }
            return total;
        }
    }

    /** Waits until RocksDB reports no pending flush or compaction. */
    @Override
    public void settle() throws Exception {
        while (db.getLongProperty("rocksdb.num-running-compactions") > 0
                || db.getLongProperty("rocksdb.num-running-flushes") > 0
                || db.getLongProperty("rocksdb.compaction-pending") > 0
                || db.getLongProperty("rocksdb.mem-table-flush-pending") > 0) {
            Thread.sleep(5);
        }
    }

    @Override
    public void close() {
        db.close();
        options.close();
        cache.close();
        statistics.close();
    }
}
