package io.tarsdb.bench;

import io.tarsdb.common.Bytes;
import java.util.Queue;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import org.HdrHistogram.Recorder;

/**
 * An open-loop load generator (design 15.2): sends operations at a fixed rate whatever the replies do, and
 * times each from the moment it was <em>due</em>, not the moment it went out.
 *
 * <p>Why it matters, with a cluster that stalls for one second while sending 1,000 operations a second:
 *
 * <ul>
 *   <li>A closed-loop generator (send, wait for the reply, send the next) stops sending during the stall. It
 *       records one operation of about 1 s and then fast ones again: the p99 looks fine.
 *   <li>Real users keep arriving. 1,000 of them were due during that second; the first waited about 1 s, the
 *       last almost nothing, on average 0.5 s each. This generator records all 1,000, so the stall shows in the
 *       tail where it belongs. Ignoring them is called coordinated omission.
 * </ul>
 *
 * <p>If the generator itself falls behind (a pause in its own JVM), it sends the late operations at once and
 * still times them from when they were due: its own lateness counts against the system, never for it.
 */
final class OpenLoop {

    /** What to send. */
    record Mix(String name, double readFraction) {
        static Mix parse(String text) {
            return switch (text) {
                case "write" -> new Mix("write", 0.0);
                case "read" -> new Mix("read", 1.0);
                case "ycsb-a" -> new Mix("ycsb-a (50% reads, 50% updates)", 0.5);
                case "ycsb-b" -> new Mix("ycsb-b (95% reads, 5% updates)", 0.95);
                default -> throw new IllegalArgumentException("mix: write, read, ycsb-a or ycsb-b, not " + text);
            };
        }
    }

    /** One step of a sweep: the latencies in nanoseconds, from when each operation was due. */
    record Result(
            long offeredPerSecond,
            long measuredNanos,
            org.HdrHistogram.Histogram reads,
            org.HdrHistogram.Histogram writes,
            long ok,
            long failed,
            long timeouts,
            long unfinished) {

        double achievedPerSecond() {
            return ok / (measuredNanos / 1e9);
        }
    }

    private final KvTarget target;
    private final Mix mix;
    private final long keys;
    private final Bytes value;
    private long slowNanos = Long.MAX_VALUE;
    private Queue<String> slow = new ConcurrentLinkedQueue<>();

    OpenLoop(KvTarget target, Mix mix, long keys, int valueBytes, long seed) {
        this.target = target;
        this.mix = mix;
        this.keys = keys;
        byte[] v = new byte[valueBytes];
        new SplittableRandom(seed).nextBytes(v); // random, so no layer can compress it away
        this.value = Bytes.ofOwned(v);
    }

    /**
     * From now on, every measured operation that succeeds but takes {@code thresholdNanos} or more is also
     * written to {@code into} as "due time in epoch milliseconds,latency in microseconds,r or w", so the slow
     * moments can be lined up with what the nodes were doing (ADR 0059).
     */
    void recordSlow(long thresholdNanos, Queue<String> into) {
        slowNanos = thresholdNanos;
        slow = into;
    }

    static Bytes key(long n) {
        return Bytes.ofUtf8(String.format("key%017d", n)); // 20 bytes, as in the engine benchmarks
    }

    /**
     * Sends at {@code perSecond} for {@code warmupNanos} (recorded, then thrown away: the JIT is still
     * compiling) and then for {@code measureNanos}; waits up to {@code drainNanos} for the last answers.
     */
    Result run(long perSecond, long warmupNanos, long measureNanos, long drainNanos, long seed)
            throws InterruptedException {
        Recorder reads = new Recorder(3);
        Recorder writes = new Recorder(3);
        AtomicLong ok = new AtomicLong();
        AtomicLong failed = new AtomicLong();
        AtomicLong timeouts = new AtomicLong();
        AtomicLong outstanding = new AtomicLong();
        SplittableRandom random = new SplittableRandom(seed);

        long interval = 1_000_000_000L / perSecond;
        long start = System.nanoTime();
        long epochOffsetNanos = System.currentTimeMillis() * 1_000_000L - start; // nanoTime to wall clock
        long measureFrom = start + warmupNanos;
        long end = measureFrom + measureNanos;
        boolean measuring = false;
        for (long i = 0; ; i++) {
            long due = start + i * interval;
            if (due >= end) {
                break;
            }
            if (!measuring && due >= measureFrom) {
                // Throw away the warm-up: from here on, only operations due inside the measured window count.
                measuring = true;
                reads.reset();
                writes.reset();
                ok.set(0);
                failed.set(0);
                timeouts.set(0);
            }
            long wait = due - System.nanoTime();
            if (wait > 0) {
                LockSupport.parkNanos(wait);
            }
            boolean counted = measuring;
            boolean read = random.nextDouble() < mix.readFraction();
            Bytes key = key(random.nextLong(keys));
            Recorder into = read ? reads : writes;
            outstanding.incrementAndGet();
            Consumer<KvTarget.Outcome> done = outcome -> {
                long latency = System.nanoTime() - due;
                if (counted) {
                    switch (outcome) {
                        case OK -> {
                            ok.incrementAndGet();
                            into.recordValue(latency);
                            if (latency >= slowNanos) {
                                slow.add((due + epochOffsetNanos) / 1_000_000L + "," + latency / 1_000 + ","
                                        + (read ? "r" : "w"));
                            }
                        }
                        case FAILED -> failed.incrementAndGet();
                        case TIMEOUT -> timeouts.incrementAndGet();
                    }
                }
                outstanding.decrementAndGet();
            };
            if (read) {
                target.get(key, done);
            } else {
                target.put(key, value, done);
            }
        }
        long drainUntil = System.nanoTime() + drainNanos;
        while (outstanding.get() > 0 && System.nanoTime() < drainUntil) {
            Thread.sleep(10);
        }
        return new Result(
                perSecond,
                measureNanos,
                reads.getIntervalHistogram(),
                writes.getIntervalHistogram(),
                ok.get(),
                failed.get(),
                timeouts.get(),
                outstanding.get());
    }

    /** Writes every key once, a bounded number at a time, so reads find data. */
    void preload(int inFlight) throws InterruptedException {
        Semaphore slots = new Semaphore(inFlight);
        for (long n = 0; n < keys; n++) {
            slots.acquire();
            target.put(key(n), value, outcome -> slots.release());
        }
        slots.acquire(inFlight);
    }
}
