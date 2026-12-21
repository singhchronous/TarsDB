package io.tarsdb.server;

import static io.tarsdb.common.metrics.PrometheusText.Type.COUNTER;
import static io.tarsdb.common.metrics.PrometheusText.Type.GAUGE;
import static io.tarsdb.common.metrics.PrometheusText.Type.HISTOGRAM;

import com.sun.management.GarbageCollectionNotificationInfo;
import io.tarsdb.common.metrics.Histogram;
import io.tarsdb.common.metrics.PrometheusText;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.util.TreeMap;
import javax.management.Notification;
import javax.management.NotificationEmitter;
import javax.management.NotificationListener;
import javax.management.openmbean.CompositeData;

/**
 * The JVM's part of the metrics page (design 16.2, ADR 0055): garbage-collection pauses, heap and off-heap
 * memory. The tuning experiments on collectors and off-heap memory (design 15.5) read these.
 *
 * <p>The JVM reports each collection to a listener on its own thread, so the histograms are guarded by this
 * object's lock; the event loop never touches them.
 */
final class JvmMetrics implements NotificationListener {

    // Per collector, as the JVM names it: "G1 Young Generation", "ZGC Pauses", ...
    private final TreeMap<String, Histogram> durations = new TreeMap<>();

    JvmMetrics() {
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (gc instanceof NotificationEmitter emitter) {
                emitter.addNotificationListener(this, null, null);
            }
        }
    }

    @Override
    public void handleNotification(Notification notification, Object handback) {
        if (!GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION.equals(notification.getType())) {
            return;
        }
        GarbageCollectionNotificationInfo info =
                GarbageCollectionNotificationInfo.from((CompositeData) notification.getUserData());
        long nanos = info.getGcInfo().getDuration() * 1_000_000L; // the JVM reports milliseconds
        synchronized (this) {
            durations
                    .computeIfAbsent(info.getGcName(), n -> Histogram.latency())
                    .record(nanos);
        }
    }

    void write(PrometheusText out) {
        out.family(
                "tars_jvm_gc_seconds",
                HISTOGRAM,
                "Duration of each collection, by collector. For G1 and ZGC the 'Pauses' and 'Young' collectors"
                        + " stop the application; concurrent cycles do not.");
        synchronized (this) {
            durations.forEach((gc, h) -> out.histogram("tars_jvm_gc_seconds", h, 9, "collector", gc));
        }
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        MemoryUsage nonHeap = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage();
        out.family("tars_jvm_memory_used_bytes", GAUGE, "Memory in use: heap, and non-heap (code, metadata).");
        out.sample("tars_jvm_memory_used_bytes", heap.getUsed(), "area", "heap");
        out.sample("tars_jvm_memory_used_bytes", nonHeap.getUsed(), "area", "nonheap");
        out.single("tars_jvm_heap_max_bytes", GAUGE, "Largest heap the JVM may grow to.", heap.getMax());
        out.family("tars_jvm_buffer_bytes", GAUGE, "Off-heap buffers in use: direct and memory-mapped.");
        for (BufferPoolMXBean pool : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
            out.sample("tars_jvm_buffer_bytes", pool.getMemoryUsed(), "pool", pool.getName());
        }
        // Counted per platform thread; virtual threads' allocations land on their carriers, so nothing is missed.
        // The tuning experiments divide it by requests served (design 15.5).
        if (ManagementFactory.getThreadMXBean() instanceof com.sun.management.ThreadMXBean threads
                && threads.isThreadAllocatedMemoryEnabled()) {
            out.single(
                    "tars_jvm_allocated_bytes_total",
                    COUNTER,
                    "Bytes allocated on the heap by all threads since the process started.",
                    threads.getTotalThreadAllocatedBytes());
        }
        out.single(
                "tars_jvm_threads",
                GAUGE,
                "Platform threads alive (virtual threads are not counted).",
                ManagementFactory.getThreadMXBean().getThreadCount());
        long cpuNanos = ManagementFactory.getPlatformMXBean(com.sun.management.OperatingSystemMXBean.class)
                .getProcessCpuTime();
        out.family("tars_process_cpu_seconds_total", COUNTER, "Processor time used by this process.");
        out.scaled("tars_process_cpu_seconds_total", cpuNanos, 9);
    }
}
