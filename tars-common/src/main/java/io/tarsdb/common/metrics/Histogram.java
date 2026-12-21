package io.tarsdb.common.metrics;

import java.util.Arrays;

/**
 * Counts of values in fixed buckets, for latency and size distributions (design 16.2, ADR 0055).
 *
 * <p>Each bucket has an upper bound; a value goes into the first bucket whose bound is at least the value,
 * or into the overflow bucket past the last bound. Recording is an array increment, so the event loop can
 * afford it on every request. Like every counter in the node, a histogram is changed only on the event loop
 * and read there too: no locks.
 *
 * <p>Fixed buckets lose precision inside a bucket: a p99 read from them is only known to lie within one
 * bucket. The benchmarks therefore keep exact latencies in their own HdrHistograms (design 15.2); these are
 * for watching a running node.
 */
public final class Histogram {

    /** Latency bounds in nanoseconds: 50 µs to 10 s, roughly 1-2.5-5 per decade. */
    public static final long[] LATENCY_NANOS = {
        50_000L,
        100_000L,
        250_000L,
        500_000L,
        1_000_000L,
        2_500_000L,
        5_000_000L,
        10_000_000L,
        25_000_000L,
        50_000_000L,
        100_000_000L,
        250_000_000L,
        500_000_000L,
        1_000_000_000L,
        2_500_000_000L,
        5_000_000_000L,
        10_000_000_000L
    };

    /** Bounds for counts of things, such as records per fsync: powers of two up to 4,096. */
    public static final long[] COUNTS = {1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 1024, 2048, 4096};

    private final long[] bounds;
    private final long[] counts; // counts[i] for values ≤ bounds[i] (and > bounds[i-1]); the last is overflow
    private long count;
    private long sum;

    public Histogram(long[] bounds) {
        for (int i = 1; i < bounds.length; i++) {
            if (bounds[i] <= bounds[i - 1]) {
                throw new IllegalArgumentException("bounds must increase: " + Arrays.toString(bounds));
            }
        }
        this.bounds = bounds.clone();
        this.counts = new long[bounds.length + 1];
    }

    public static Histogram latency() {
        return new Histogram(LATENCY_NANOS);
    }

    public static Histogram counts() {
        return new Histogram(COUNTS);
    }

    public void record(long value) {
        int i = Arrays.binarySearch(bounds, value);
        counts[i >= 0 ? i : -i - 1]++;
        count++;
        sum += value;
    }

    /** The upper bounds, without the overflow bucket. */
    public long[] bounds() {
        return bounds.clone();
    }

    /** How many values were at most {@code bounds()[i]}: cumulative, as Prometheus reports buckets. */
    public long cumulativeCount(int i) {
        long total = 0;
        for (int b = 0; b <= i; b++) {
            total += counts[b];
        }
        return total;
    }

    public long count() {
        return count;
    }

    public long sum() {
        return sum;
    }
}
