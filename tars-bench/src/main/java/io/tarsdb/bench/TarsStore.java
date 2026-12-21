package io.tarsdb.bench;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.envreal.EventLoop;
import io.tarsdb.envreal.RealStorage;
import io.tarsdb.envreal.ThreadTaskRunner;
import io.tarsdb.storage.KvIterator;
import io.tarsdb.storage.LsmEngine;
import io.tarsdb.storage.WriteBatch;
import io.tarsdb.storage.WriteStall;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.HdrHistogram.Histogram;

/**
 * TarsDB's engine on real files, driven the way a node drives it: every call on the event loop, durability
 * reported by the listener, back-pressure obeyed (design 5.5, 6.11).
 *
 * <p>Clients are simulated on the loop. Each has one operation in flight: a read completes at once, a write
 * when the log's group commit reports it durable, and the client then starts its next operation. So with
 * many clients, writes share fsyncs, exactly as concurrent clients' writes would (design 7.6).
 */
final class TarsStore implements Store {

    private final Path directory;
    private final LsmEngine.Options options;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private EventLoop loop;
    private ThreadTaskRunner runner;
    private LsmEngine engine;
    private long benchUserBytes;

    // Touched only on the loop while a workload runs.
    private Running running;

    TarsStore(Path directory, LsmEngine.Options options) throws Exception {
        this.directory = directory;
        this.options = options;
        open();
    }

    @Override
    public String name() {
        return "TarsDB";
    }

    private void open() throws Exception {
        loop = new EventLoop("tars-loop");
        runner = new ThreadTaskRunner(loop, "tars-worker");
        engine = loop.call(() -> LsmEngine.open(new RealStorage(directory), runner, options, PlantedBugs.none()));
        loop.call(() -> {
            engine.setListener(new LsmEngine.Listener() {
                @Override
                public void onDurable(long sequence) {
                    if (running != null) {
                        running.durable(sequence);
                    }
                }

                @Override
                public void onFailure(Exception error) {
                    if (running != null) {
                        running.done.completeExceptionally(error);
                    }
                }

                @Override
                public void onWriteStall(WriteStall stall) {
                    if (running != null && stall != WriteStall.STOP) {
                        running.releaseStalled();
                    }
                }
            });
            return null;
        });
    }

    @Override
    public Phase run(Workload workload) throws Exception {
        Running run = new Running(workload);
        loop.call(() -> {
            running = run;
            for (int client = 0; client < workload.clients(); client++) {
                run.next(client);
            }
            return null;
        });
        run.done.get();
        loop.call(() -> {
            running = null;
            return null;
        });
        return new Phase(run.measured, run.endNanos - run.measureStartNanos, run.writes, run.reads, run.stalledWrites);
    }

    /** One workload in progress. Every method runs on the loop. */
    private final class Running {

        private record PendingWrite(long sequence, long startNanos, boolean measured, int client) {}

        /** A write held back while the engine asks writes to stop. */
        private record StalledWrite(int client, byte[] key, byte[] value, boolean measured) {}

        final Workload workload;
        final List<SplittableRandom> randoms = new ArrayList<>();
        final ArrayDeque<PendingWrite> pending = new ArrayDeque<>(); // in sequence order
        final ArrayDeque<StalledWrite> stalled = new ArrayDeque<>();
        final Histogram writes = new Histogram(3);
        final Histogram reads = new Histogram(3);
        final CompletableFuture<Void> done = new CompletableFuture<>();
        long issued;
        long completed;
        long measured;
        long stalledWrites;
        long measureStartNanos = System.nanoTime();
        long endNanos;

        Running(Workload workload) {
            this.workload = workload;
            SplittableRandom root = new SplittableRandom(workload.name().hashCode());
            for (int i = 0; i < workload.clients(); i++) {
                randoms.add(root.split());
            }
        }

        /** Starts the client's next operation, unless every operation has been issued. */
        void next(int client) {
            if (done.isDone() || issued >= workload.operations()) {
                return;
            }
            long index = issued++;
            if (index == workload.warmup()) {
                measureStartNanos = System.nanoTime();
            }
            boolean measure = index >= workload.warmup();
            SplittableRandom random = randoms.get(client);
            byte[] key = workload.keyFor(index, random);
            if (random.nextDouble() < workload.writeFraction()) {
                write(client, key, workload.value(random), measure, false);
            } else {
                long start = System.nanoTime();
                try {
                    engine.get(Bytes.ofOwned(key));
                } catch (Exception e) {
                    done.completeExceptionally(e);
                    return;
                }
                if (measure) {
                    reads.recordValue(Math.max(1, (System.nanoTime() - start) / 1_000));
                }
                finished(measure);
                loop.post(() -> next(client)); // a fresh loop task: no recursion
            }
        }

        private void write(int client, byte[] key, byte[] value, boolean measure, boolean delayedAlready) {
            WriteStall stall = engine.writeStall();
            if (stall == WriteStall.STOP) {
                stalledWrites++;
                stalled.add(new StalledWrite(client, key, value, measure));
                return;
            }
            if (stall == WriteStall.SLOWDOWN && !delayedAlready) {
                stalledWrites++;
                timer.schedule(
                        () -> loop.post(() -> write(client, key, value, measure, true)),
                        WriteStall.SLOWDOWN_DELAY_MICROS,
                        TimeUnit.MICROSECONDS);
                return;
            }
            long sequence = engine.lastSequence() + 1;
            long start = System.nanoTime();
            engine.write(WriteBatch.of(new WriteBatch.Put(Bytes.ofOwned(key), Bytes.ofOwned(value))), sequence);
            benchUserBytes += key.length + value.length;
            pending.add(new PendingWrite(sequence, start, measure, client));
        }

        void releaseStalled() {
            while (!stalled.isEmpty()) {
                StalledWrite write = stalled.poll();
                loop.post(() -> write(write.client(), write.key(), write.value(), write.measured(), false));
            }
        }

        void durable(long sequence) {
            long now = System.nanoTime();
            while (!pending.isEmpty() && pending.peek().sequence() <= sequence) {
                PendingWrite write = pending.poll();
                if (write.measured()) {
                    writes.recordValue(Math.max(1, (now - write.startNanos()) / 1_000));
                }
                finished(write.measured());
                next(write.client());
            }
        }

        private void finished(boolean wasMeasured) {
            completed++;
            if (wasMeasured) {
                measured++;
            }
            if (completed == workload.operations()) {
                endNanos = System.nanoTime();
                done.complete(null);
            }
        }
    }

    @Override
    public long scanAll() throws Exception {
        return loop.call(() -> {
            long count = 0;
            try (KvIterator it = engine.iterator()) {
                for (it.seekToFirst(); it.isValid(); it.next()) {
                    count++;
                }
            }
            return count;
        });
    }

    @Override
    public long reopen() throws Exception {
        closeEngine();
        long start = System.nanoTime();
        open();
        return System.nanoTime() - start;
    }

    @Override
    public Counters counters() throws Exception {
        LsmEngine.Stats stats = loop.call(engine::stats);
        return new Counters(
                benchUserBytes,
                stats.logBytesWritten() + stats.flushBytesWritten() + stats.compactionBytesWritten(),
                stats.pointReads(),
                stats.filesChecked(),
                stats.blockCacheHits() + stats.blockCacheMisses(),
                stats.filterNegatives());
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

    /** Waits for background work to finish, then closes. Unflushed memtables stay in the log. */
    private void closeEngine() throws Exception {
        while (loop.call(engine::backgroundBusy)) {
            Thread.sleep(1);
        }
        loop.call(() -> {
            engine.close();
            return null;
        });
        runner.close();
        loop.close();
    }

    /** Waits until no flush or compaction is due or running, so the next workload starts from rest. */
    @Override
    public void settle() throws Exception {
        while (loop.call(() -> engine.backgroundBusy() || engine.backgroundWorkPending())) {
            Thread.sleep(5);
        }
    }

    @Override
    public void close() throws IOException {
        try {
            closeEngine();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while closing", e);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        } finally {
            timer.shutdown();
        }
    }
}
