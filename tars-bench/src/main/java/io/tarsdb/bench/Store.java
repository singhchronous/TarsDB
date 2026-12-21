package io.tarsdb.bench;

import java.io.IOException;
import org.HdrHistogram.Histogram;

/** One engine under test: TarsDB or the reference, RocksDB (design 15.1, principle 4). */
interface Store extends AutoCloseable {

    /**
     * What one workload measured, after its warm-up.
     *
     * @param measured operations measured
     * @param nanos time taken by the measured operations
     * @param writes latency of each measured write, in microseconds, from issue to durable
     * @param reads latency of each measured read, in microseconds
     * @param stalledWrites writes held back by the engine's back-pressure; negative if the engine does not say
     */
    record Phase(long measured, long nanos, Histogram writes, Histogram reads, long stalledWrites) {}

    /**
     * Counters that only grow, for amplification figures over a phase (design 15.3).
     *
     * @param userBytes bytes of keys and values written by the benchmark
     * @param diskBytesWritten bytes the engine wrote: log, flushes and compactions
     * @param pointReads point reads served
     * @param filesChecked SSTables consulted by point reads; negative if the engine does not say
     * @param blocksRead data blocks fetched by point reads and scans; negative if the engine does not say
     * @param filterNegatives files a bloom filter ruled out, so no block was read; negative if the engine does
     *     not say
     */
    record Counters(
            long userBytes,
            long diskBytesWritten,
            long pointReads,
            long filesChecked,
            long blocksRead,
            long filterNegatives) {}

    String name();

    /** Runs {@code workload} to completion. */
    Phase run(Workload workload) throws Exception;

    /** Reads every key in order; returns how many. */
    long scanAll() throws Exception;

    /** Closes and reopens the engine (cold block cache); returns the nanoseconds the open took. */
    long reopen() throws Exception;

    Counters counters() throws Exception;

    /** Waits until no flush or compaction is due or running, so the next workload starts from rest. */
    void settle() throws Exception;

    /** Bytes of the engine's files on disk now. */
    long diskBytes() throws Exception;

    /** Waits for background work, then closes. */
    @Override
    void close() throws IOException;
}
