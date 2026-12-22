package io.tarsdb.bench;

import io.tarsdb.storage.LsmEngine;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import org.HdrHistogram.Histogram;

/**
 * The single-node engine benchmarks of design 15.3, for TarsDB and for RocksDB as the reference.
 *
 * <pre>
 *   java -jar tars-bench.jar engine [--dir DIR] [--keys N] [--value BYTES] [--clients K] [--engines tars,rocks] [--bloom-bits N]
 *                            [--memtable BYTES]
 *                            [--out FILE]
 * </pre>
 *
 * <p>Each engine gets a fresh directory and runs, in order: a random fill (in its own directory), then a
 * sequential fill, overwrite, reopen, random reads with a cold and then a warm cache, reads of missing keys,
 * the warm and missing reads again with one client (so both engines read on one thread; ADR 0061), a full scan, the two YCSB mixes, and a reopen with unflushed writes in the log. The report states the
 * method (machine, Java, flags, command) beside the numbers.
 *
 * <p>These runs are closed loop: K clients, each with one operation in flight. That measures how fast the
 * engine serves requests, not what a stream of users at a fixed rate would see; the open-loop load generator
 * of design 15.2 comes with the cluster benchmarks (ADR 0035).
 *
 * <p>Numbers from anywhere but Linux are stamped "not a result" (ADR 0035, ADR 0056): the published numbers
 * come from the platform the system is meant for, and macOS flushes to disk differently.
 */
public final class EngineBench {

    private final Path root;
    private final long keys;
    private final int valueBytes;
    private final int clients;
    private final List<String> engines;
    private final int bloomBits;
    private final long memtableBytes;
    private final List<String> lines = new ArrayList<>();

    private EngineBench(
            Path root,
            long keys,
            int valueBytes,
            int clients,
            List<String> engines,
            int bloomBits,
            long memtableBytes) {
        this.bloomBits = bloomBits;
        this.memtableBytes = memtableBytes;
        this.root = root;
        this.keys = keys;
        this.valueBytes = valueBytes;
        this.clients = clients;
        this.engines = engines;
    }

    public static void main(String[] args) throws Exception {
        Path dir = null;
        long keys = 1_000_000;
        int value = 100;
        int clients = 16;
        List<String> engines = List.of("tars", "rocks");
        Path out = null;
        int bloomBits = 10;
        long memtableBytes = LsmEngine.Options.defaults().memtableBytes();
        for (int i = 0; i < args.length; i++) {
            String flag = args[i];
            if (i + 1 >= args.length) {
                usage("missing value after " + flag);
            }
            String arg = args[++i];
            switch (flag) {
                case "--dir" -> dir = Path.of(arg);
                case "--keys" -> keys = Long.parseLong(arg);
                case "--value" -> value = Integer.parseInt(arg);
                case "--clients" -> clients = Integer.parseInt(arg);
                case "--engines" -> engines = List.of(arg.split(","));
                case "--out" -> out = Path.of(arg);
                case "--bloom-bits" -> bloomBits = Integer.parseInt(arg);
                case "--memtable" -> memtableBytes = Long.parseLong(arg);
                default -> usage("unknown flag " + flag);
            }
        }
        if (dir == null) {
            dir = Files.createTempDirectory("tars-bench");
        }
        EngineBench bench = new EngineBench(dir, keys, value, clients, engines, bloomBits, memtableBytes);
        bench.method(String.join(" ", args));
        for (String engine : engines) {
            bench.runEngine(engine);
        }
        String report = String.join("\n", bench.lines) + "\n";
        if (out != null) {
            Files.writeString(out, report);
        }
    }

    private static void usage(String problem) {
        System.err.println(problem);
        System.err.println("usage: java -jar tars-bench.jar engine [--dir DIR] [--keys N] [--value BYTES] [--clients K]"
                + " [--engines tars,rocks] [--bloom-bits N] [--memtable BYTES] [--out FILE]");
        System.exit(2);
    }

    private void print(String line) {
        System.out.println(line);
        lines.add(line);
    }

    /** The method, printed before any number (design 15.1, principle 3). */
    private void method(String arguments) {
        String os = System.getProperty("os.name") + " " + System.getProperty("os.version") + " ("
                + System.getProperty("os.arch") + ")";
        boolean linux = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("linux");
        print("# TarsDB engine benchmarks");
        print("");
        if (!linux) {
            print("**" + System.getProperty("os.name") + ": not a result.** It flushes to disk differently from Linux,"
                    + " so these numbers only show that the harness runs. Publish numbers from native Linux only.");
            print("");
        }
        print("- date: " + LocalDate.now());
        print("- machine: " + os + ", " + Runtime.getRuntime().availableProcessors() + " CPUs");
        print("- Java: " + System.getProperty("java.vm.name") + " " + System.getProperty("java.runtime.version") + " ("
                + System.getProperty("java.vm.vendor") + ")");
        print("- JVM flags: "
                + String.join(" ", ManagementFactory.getRuntimeMXBean().getInputArguments()));
        print("- command: java -jar tars-bench.jar engine " + arguments);
        print("- data directory: " + root.toAbsolutePath());
        print("- keys: " + keys + " of 20 bytes; values: " + valueBytes + " random bytes; clients: " + clients
                + ", closed loop; every write synced before it is acknowledged");
        LsmEngine.Options o = settings();
        print("- settings (both engines): memtable " + o.memtableBytes() + " B, block " + o.blockBytes()
                + " B, block cache " + o.blockCacheBytes() + " B, bloom " + o.bloomBitsPerKey()
                + " bits/key, no compression, L0 trigger "
                + o.compaction().level0Trigger() + ", L1 " + o.compaction().level1Bytes() + " B, multiplier "
                + o.compaction().levelMultiplier() + ", target file "
                + o.compaction().targetFileBytes() + " B");
        print("");
    }

    private LsmEngine.Options settings() {
        LsmEngine.Options d = LsmEngine.Options.defaults();
        return new LsmEngine.Options(
                d.directory(),
                d.logSegmentBytes(),
                memtableBytes,
                d.blockBytes(),
                d.blockCacheBytes(),
                d.tableCacheFiles(),
                d.manifestBytes(),
                d.compaction(),
                d.writeAheadLog(),
                bloomBits);
    }

    private Store open(String engine, Path directory) throws Exception {
        Files.createDirectories(directory);
        return switch (engine) {
            case "tars" -> new TarsStore(directory, settings());
            case "rocks" -> new RocksStore(directory, settings());
            default -> throw new IllegalArgumentException("unknown engine " + engine + "; use tars or rocks");
        };
    }

    private Workload workload(String name, long operations, double writes, Workload.Keys keyMode) {
        return workload(name, operations, writes, keyMode, clients);
    }

    private Workload workload(String name, long operations, double writes, Workload.Keys keyMode, int clients) {
        return new Workload(
                name, operations, Math.min(operations / 10, 50_000), clients, writes, keyMode, keys, valueBytes);
    }

    private void runEngine(String engine) throws Exception {
        Path random = root.resolve(engine + "-fillrandom");
        Path main = root.resolve(engine);
        delete(random);
        delete(main);
        long reads = Math.max(1_000, keys / 10);

        try (Store store = open(engine, random)) {
            print("## " + store.name());
            print("");
            print("| workload | ops/s | write p50 / p99 / p99.9 (µs) | read p50 / p99 / p99.9 (µs) | notes |");
            print("|---|---:|---|---|---|");
            phase(store, workload("fillrandom", keys, 1.0, Workload.Keys.RANDOM), "");
        }
        delete(random);

        try (Store store = open(engine, main)) {
            Store.Counters start = store.counters();
            phase(store, workload("fillseq", keys, 1.0, Workload.Keys.SEQUENTIAL), "");
            store.settle();
            long live = keys * (20 + valueBytes);
            String space = String.format(Locale.ROOT, "space amp %.2f", (double) store.diskBytes() / live);
            phase(store, workload("overwrite", keys, 1.0, Workload.Keys.RANDOM), space + " after fillseq");
            store.settle();
            Store.Counters afterWrites = store.counters();
            String amplification = String.format(
                    Locale.ROOT,
                    "write amp %.2f, space amp %.2f",
                    (double) (afterWrites.diskBytesWritten() - start.diskBytesWritten())
                            / (afterWrites.userBytes() - start.userBytes()),
                    (double) store.diskBytes() / live);
            print("| (after overwrite) | | | | " + amplification + " |");

            long reopenNanos = store.reopen();
            print("| reopen, log flushed | | | | " + millis(reopenNanos) + " |");
            readPhase(store, workload("readrandom cold", reads, 0.0, Workload.Keys.RANDOM));
            readPhase(store, workload("readrandom warm", reads, 0.0, Workload.Keys.RANDOM));
            readPhase(store, workload("readmissing", reads, 0.0, Workload.Keys.MISSING));
            // TarsDB serves every call on one event loop (design 5.5); RocksDB's clients each read on their own
            // thread. One client compares the two on one thread each (ADR 0061).
            readPhase(store, workload("readrandom warm, 1 client", reads, 0.0, Workload.Keys.RANDOM, 1));
            readPhase(store, workload("readmissing, 1 client", reads, 0.0, Workload.Keys.MISSING, 1));

            long scanStart = System.nanoTime();
            long scanned = store.scanAll();
            long scanNanos = System.nanoTime() - scanStart;
            print("| scan | " + rate(scanned, scanNanos) + " | | | " + scanned + " keys in " + millis(scanNanos)
                    + " |");

            phase(store, workload("ycsb 50/50", reads, 0.5, Workload.Keys.RANDOM), "");
            phase(store, workload("ycsb 95/5", reads, 0.05, Workload.Keys.RANDOM), "");

            store.settle();
            phase(store, workload("unflushed writes", Math.max(1_000, keys / 20), 1.0, Workload.Keys.RANDOM), "");
            long logBytes = logBytes(main);
            long recoveryNanos = store.reopen();
            print("| reopen, log replayed | | | | " + millis(recoveryNanos) + " for " + logBytes / 1024
                    + " KiB of log |");
        }
        print("");
    }

    private void readPhase(Store store, Workload workload) throws Exception {
        Store.Counters before = store.counters();
        Store.Phase phase = store.run(workload);
        Store.Counters after = store.counters();
        long readsDone = after.pointReads() - before.pointReads();
        String files = after.filesChecked() < 0
                ? ""
                : String.format(
                        Locale.ROOT,
                        "%.2f files checked",
                        (double) (after.filesChecked() - before.filesChecked()) / readsDone);
        String blocks = String.format(
                Locale.ROOT, "%.2f blocks", (double) (after.blocksRead() - before.blocksRead()) / readsDone);
        String filter = "";
        long checked = after.filesChecked() - before.filesChecked();
        if (after.filterNegatives() >= 0 && checked > 0 && workload.name().startsWith("readmissing")) {
            // design 4.5: every file checked for a missing key is a chance of a false "maybe"
            long falseMaybes = checked - (after.filterNegatives() - before.filterNegatives());
            filter = String.format(Locale.ROOT, "; filter false positives %.3f%%", 100.0 * falseMaybes / checked);
        }
        row(
                workload.name(),
                phase,
                "read amp " + (files.isEmpty() ? blocks : files + ", " + blocks) + " per read" + filter);
    }

    private void phase(Store store, Workload workload, String notes) throws Exception {
        Store.Phase phase = store.run(workload);
        String stalls = phase.stalledWrites() > 0 ? phase.stalledWrites() + " writes held back" : "";
        row(workload.name(), phase, String.join(notes.isEmpty() || stalls.isEmpty() ? "" : "; ", notes, stalls));
    }

    private void row(String name, Store.Phase phase, String notes) {
        print("| " + name + " | " + rate(phase.measured(), phase.nanos()) + " | " + percentiles(phase.writes()) + " | "
                + percentiles(phase.reads()) + " | " + notes + " |");
    }

    private static String percentiles(Histogram histogram) {
        if (histogram.getTotalCount() == 0) {
            return "";
        }
        return histogram.getValueAtPercentile(50) + " / " + histogram.getValueAtPercentile(99) + " / "
                + histogram.getValueAtPercentile(99.9);
    }

    private static String rate(long operations, long nanos) {
        return String.format(Locale.ROOT, "%,.0f", operations / (nanos / 1e9));
    }

    private static String millis(long nanos) {
        return String.format(Locale.ROOT, "%.1f ms", nanos / 1e6);
    }

    /** Bytes of write-ahead log in the engine directory (TarsDB: *.wal; RocksDB: *.log). */
    private static long logBytes(Path directory) throws IOException {
        try (Stream<Path> files = Files.walk(directory)) {
            long total = 0;
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String name = file.getFileName().toString();
                if (name.endsWith(".wal") || name.matches("\\d+\\.log")) {
                    total += Files.size(file);
                }
            }
            return total;
        }
    }

    private static void delete(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (Stream<Path> files = Files.walk(directory)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }
}
