package io.tarsdb.node;

import io.tarsdb.common.metrics.Histogram;
import java.util.TreeMap;

/**
 * What a node counts about its clients and its elections (design 16.2, ADR 0055). Changed and read only on
 * the event loop, so plain fields suffice; maps are sorted so the metrics page lists them in a stable order.
 */
final class NodeMetrics {

    /** Latency from a request's arrival to its answer, per operation. */
    final TreeMap<String, Histogram> requestNanos = new TreeMap<>();

    /** Answers given, per operation and then per result. */
    final TreeMap<String, TreeMap<String, Long>> answers = new TreeMap<>();

    /** For a read that waits on the leader's check (ReadIndex) or lease: the wait, per mode. */
    final TreeMap<String, Histogram> readWaitNanos = new TreeMap<>();

    long electionsStarted;
    long leaderChanges;

    void answered(String op, String result, long nanos) {
        requestNanos.computeIfAbsent(op, o -> Histogram.latency()).record(nanos);
        answers.computeIfAbsent(op, o -> new TreeMap<>()).merge(result, 1L, Long::sum);
    }

    void readWaited(String mode, long nanos) {
        readWaitNanos.computeIfAbsent(mode, m -> Histogram.latency()).record(nanos);
    }
}
