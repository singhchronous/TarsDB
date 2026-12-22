package io.tarsdb.bench;

import io.tarsdb.client.TarsClient;
import io.tarsdb.common.protocol.ReadMode;
import io.tarsdb.server.ClientConfig;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.HdrHistogram.Histogram;

/**
 * The cluster benchmarks of design 15.4, against a running cluster: TarsDB, or etcd as the reference.
 *
 * <pre>
 *   java -jar tars-bench.jar cluster [--target tars|etcd] [--config deploy/tars.conf] [--etcd URL,URL,...]
 *        [--rates 200,400,800] [--warmup 5] [--duration 20] [--mix write|read|ycsb-a|ycsb-b]
 *        [--value BYTES] [--keys N] [--sessions N] [--loops N] [--read-mode READ_INDEX|LEASE|...]
 *        [--failover TRIALS] [--compose deploy/compose.yaml] [--kill CMD --restart CMD] [--note TEXT]
 *        [--slow-ms N --slow-out FILE] [--out FILE]
 * </pre>
 *
 * <p>A sweep runs the open-loop generator ({@link OpenLoop}) at each offered rate in turn and prints one row
 * per rate: what was asked, what was achieved, and the latency percentiles. Where achieved falls below
 * offered, or the tail grows by orders of magnitude, the system has saturated.
 *
 * <p>{@code --failover N} instead kills the leader's container N times and times each from the kill to the
 * first successful write that started after it (design 15.4: "failover time"). For a cluster of plain
 * processes, such as the one on cloud machines (ADR 0058), {@code --kill} and {@code --restart} give shell
 * commands instead, with {@code {node}} replaced by the leader's id.
 *
 * <p>{@code --slow-out} writes every operation of a sweep that took {@code --slow-ms} (default 10) or more
 * to a file, one line each: offered rate, due time in epoch milliseconds, latency in microseconds, r or w.
 * Lined up with the nodes' GC logs and counters, it shows what the slow moments coincide with (ADR 0059).
 *
 * <p>{@code --note} adds a line to the method, for what the command line cannot show: where the generator
 * runs, which machines the nodes are.
 *
 * <p>The report states the method first (design 15.1). Runs anywhere but Linux are labelled "not comparable"
 * (ADR 0056): the Docker cluster's fsync, inside Docker Desktop's Linux VM, returns in about 0.14 ms where a
 * real flush on the same Mac takes about 4 ms, and the cluster shares one laptop's processors with the
 * generator.
 */
public final class ClusterBench {

    private final List<String> lines = new ArrayList<>();
    private final Map<String, String> flags;

    private ClusterBench(Map<String, String> flags) {
        this.flags = flags;
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> flags = new java.util.TreeMap<>();
        for (int i = 0; i < args.length; i++) {
            String flag = args[i];
            if (flag.equals("--help")) {
                usage("");
            }
            if (!flag.startsWith("--") || i + 1 == args.length) {
                usage("expected --flag value, got " + flag);
            }
            flags.put(flag.substring(2), args[++i]);
        }
        new ClusterBench(flags).run(String.join(" ", args));
        // The report is written; client threads still busy after an overloaded run must not keep the process alive.
        System.exit(0);
    }

    private static void usage(String problem) {
        System.err.println(problem);
        System.err.println("usage: java -jar tars-bench.jar cluster [--target tars|etcd] [--config FILE] [--etcd URLS]"
                + " [--rates R,R,...] [--warmup S] [--duration S] [--mix write|read|ycsb-a|ycsb-b] [--value BYTES]"
                + " [--keys N] [--sessions N] [--loops N] [--read-mode MODE] [--failover TRIALS] [--compose FILE]"
                + " [--kill CMD --restart CMD] [--note TEXT] [--slow-ms N --slow-out FILE] [--out FILE]");
        System.exit(2);
    }

    private String flag(String name, String otherwise) {
        return flags.getOrDefault(name, otherwise);
    }

    private void run(String arguments) throws Exception {
        String targetName = flag("target", "tars");
        int valueBytes = Integer.parseInt(flag("value", "100"));
        long keys = Long.parseLong(flag("keys", "10000"));
        OpenLoop.Mix mix = OpenLoop.Mix.parse(flag("mix", "write"));
        KvTarget target = switch (targetName) {
            case "tars" ->
                new TarsTarget(
                        tarsConfig(),
                        TarsClient.Options.defaults(),
                        Integer.parseInt(flag("sessions", "64")),
                        Integer.parseInt(flag("loops", "4")));
            case "etcd" ->
                new EtcdTarget(
                        Arrays.asList(flag("etcd", "http://localhost:2379").split(",")));
            default -> throw new IllegalArgumentException("target: tars or etcd, not " + targetName);
        };
        try {
            method(arguments, target, mix, valueBytes, keys);
            if (flags.containsKey("failover")) {
                if (!targetName.equals("tars")) {
                    throw new IllegalArgumentException("--failover runs against a TarsDB cluster");
                }
                failover(target, tarsConfig(), Integer.parseInt(flags.get("failover")));
            } else {
                sweep(target, mix, valueBytes, keys);
            }
            writeReport(); // before closing the clients, so a slow close cannot lose the results
        } finally {
            closeWithin(target, 10);
        }
    }

    /** Closes the clients, but gives up after {@code seconds}: the results are already written. */
    private static void closeWithin(KvTarget target, int seconds) throws InterruptedException {
        Thread closer = Thread.ofPlatform().daemon().name("bench-close").start(() -> {
            try {
                target.close();
            } catch (RuntimeException e) {
                System.err.println("closing the clients: " + e);
            }
        });
        closer.join(Duration.ofSeconds(seconds));
        if (closer.isAlive()) {
            System.err.println("the clients did not close within " + seconds + " s; exiting anyway");
        }
    }

    private void writeReport() throws Exception {
        if (flags.containsKey("out")) {
            Files.write(Path.of(flags.get("out")), lines);
        }
    }

    /** The TarsDB cluster's addresses; read only when the target is TarsDB, so etcd runs need no such file. */
    private ClientConfig tarsConfig() throws Exception {
        ClientConfig config = ClientConfig.read(Path.of(flag("config", "deploy/tars.conf")));
        if (flags.containsKey("read-mode")) {
            config = new ClientConfig(
                    config.clusterId(), config.clients(), config.status(), ReadMode.valueOf(flags.get("read-mode")));
        }
        return config;
    }

    // ---- The method (design 15.1) ----

    private void print(String line) {
        System.out.println(line);
        lines.add(line);
    }

    private void method(String arguments, KvTarget target, OpenLoop.Mix mix, int valueBytes, long keys) {
        boolean linux = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("linux");
        print("# TarsDB cluster benchmarks");
        print("");
        if (!linux) {
            print("**" + System.getProperty("os.name") + ", not comparable.** A cluster in Docker Desktop's VM"
                    + " may acknowledge fsync before the disk has the data, and the cluster, Docker and this"
                    + " generator share one machine's processors. These"
                    + " numbers show the harness and the shape of the curves, not what the system can do.");
            print("");
        }
        print("- date: " + LocalDate.now());
        print("- machine: " + System.getProperty("os.name") + " " + System.getProperty("os.version") + " ("
                + System.getProperty("os.arch") + "), " + Runtime.getRuntime().availableProcessors() + " CPUs");
        cpuModel().ifPresent(model -> print("- processor: " + model));
        print("- Java: " + System.getProperty("java.vm.name") + " " + System.getProperty("java.runtime.version"));
        print("- generator JVM flags: "
                + String.join(" ", ManagementFactory.getRuntimeMXBean().getInputArguments()));
        print("- command: java -jar tars-bench.jar cluster " + arguments);
        print("- system: " + target.describe());
        print("- load: open loop (design 15.2): fixed rate, each operation timed from when it was due; mix "
                + mix.name() + "; " + keys + " keys of 20 bytes, uniform; values " + valueBytes + " random bytes");
        print("- every write is on disk on a majority before it is acknowledged; latencies in microseconds");
        if (flags.containsKey("note")) {
            print("- setup: " + flags.get("note"));
        }
        print("");
    }

    /** The processor's name on Linux, where {@code /proc/cpuinfo} has it; cloud machines differ by model. */
    private static Optional<String> cpuModel() {
        try {
            return Files.readAllLines(Path.of("/proc/cpuinfo")).stream()
                    .filter(line -> line.startsWith("model name"))
                    .map(line -> line.substring(line.indexOf(':') + 1).trim())
                    .findFirst();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    // ---- Offered load against latency ----

    private void sweep(KvTarget target, OpenLoop.Mix mix, int valueBytes, long keys)
            throws InterruptedException, IOException {
        OpenLoop generator = new OpenLoop(target, mix, keys, valueBytes, 1);
        java.util.Queue<String> slow = new java.util.concurrent.ConcurrentLinkedQueue<>();
        List<String> slowLines = new ArrayList<>();
        if (flags.containsKey("slow-out")) {
            generator.recordSlow(TimeUnit.MILLISECONDS.toNanos(Long.parseLong(flag("slow-ms", "10"))), slow);
        }
        if (mix.readFraction() > 0) {
            System.err.println("writing " + keys + " keys so reads find them ...");
            generator.preload(64);
        }
        long warmup = TimeUnit.SECONDS.toNanos(Long.parseLong(flag("warmup", "5")));
        long duration = TimeUnit.SECONDS.toNanos(Long.parseLong(flag("duration", "20")));
        print("| offered/s | achieved/s | writes p50 / p99 / p99.9 / max | reads p50 / p99 / p99.9 / max"
                + " | failed | timed out | unfinished |");
        print("|---:|---:|---|---|---:|---:|---:|");
        long seed = 2;
        for (String rate : flag("rates", "200,400,800").split(",")) {
            System.err.println("offering " + rate + "/s ...");
            OpenLoop.Result r =
                    generator.run(Long.parseLong(rate.trim()), warmup, duration, TimeUnit.SECONDS.toNanos(12), seed++);
            print(String.format(
                    Locale.ROOT,
                    "| %,d | %,.0f | %s | %s | %d | %d | %d |",
                    r.offeredPerSecond(),
                    r.achievedPerSecond(),
                    percentiles(r.writes()),
                    percentiles(r.reads()),
                    r.failed(),
                    r.timeouts(),
                    r.unfinished()));
            for (String line = slow.poll(); line != null; line = slow.poll()) {
                slowLines.add(rate.trim() + "," + line);
            }
        }
        if (flags.containsKey("slow-out")) {
            Files.write(Path.of(flags.get("slow-out")), slowLines);
        }
    }

    private static String percentiles(Histogram h) {
        if (h.getTotalCount() == 0) {
            return "";
        }
        return micros(h.getValueAtPercentile(50)) + " / " + micros(h.getValueAtPercentile(99)) + " / "
                + micros(h.getValueAtPercentile(99.9)) + " / " + micros(h.getMaxValue());
    }

    private static String micros(long nanos) {
        return String.format(Locale.ROOT, "%,d", nanos / 1_000);
    }

    // ---- Failover time ----

    private static final Pattern LEADER = Pattern.compile("\"role\":\"LEADER\"");

    /**
     * Each trial: find the leader from {@code /status}, kill it with SIGKILL, then write once every 10 ms; the
     * failover time is from the kill to the first write, sent after the kill, that succeeds. The clock starts
     * when the kill command returns: the leader is dead by then, and the command's own time (an ssh connection
     * to a cloud machine, say) is not the cluster's. That time is shown beside each trial, as the uncertainty. The killed node
     * is restarted and the cluster left to settle before the next trial. By default the nodes are the Docker
     * cluster's containers; {@code --kill} and {@code --restart} replace that with any shell command.
     */
    private void failover(KvTarget target, ClientConfig config, int trials) throws Exception {
        String compose = flag("compose", "deploy/compose.yaml");
        String kill = flag("kill", "docker compose -f " + compose + " kill -s KILL node{node}");
        String restart = flag("restart", "docker compose -f " + compose + " start node{node}");
        HttpClient http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
        Histogram times = new Histogram(3);
        print("| trial | leader killed | failover ms | kill command ms |");
        print("|---:|---:|---:|---:|");
        for (int trial = 1; trial <= trials; trial++) {
            int leader = waitForLeader(http, config);
            long killStarted = System.nanoTime();
            shell(kill.replace("{node}", Integer.toString(leader)));
            long killedAt = System.nanoTime();
            long failover = -1;
            for (long n = 0; failover < 0; n++) {
                long sentAt = System.nanoTime();
                CompletableFuture<KvTarget.Outcome> outcome = new CompletableFuture<>();
                target.put(OpenLoop.key(n), OpenLoop.key(n), outcome::complete);
                if (outcome.get() == KvTarget.Outcome.OK) {
                    failover = System.nanoTime() - killedAt;
                } else if (System.nanoTime() - sentAt < 10_000_000) {
                    Thread.sleep(10);
                }
            }
            times.recordValue(failover);
            print(String.format(
                    Locale.ROOT,
                    "| %d | %d | %,.0f | %,.0f |",
                    trial,
                    leader,
                    failover / 1e6,
                    (killedAt - killStarted) / 1e6));
            shell(restart.replace("{node}", Integer.toString(leader)));
            waitUntilAllReady(http, config);
        }
        print("");
        print(String.format(
                Locale.ROOT,
                "Failover over %d trials, ms: p50 %,.0f, p99 %,.0f, max %,.0f",
                trials,
                times.getValueAtPercentile(50) / 1e6,
                times.getValueAtPercentile(99) / 1e6,
                times.getMaxValue() / 1e6));
    }

    private static int waitForLeader(HttpClient http, ClientConfig config) throws InterruptedException {
        while (true) {
            for (Map.Entry<Integer, InetSocketAddress> node : config.status().entrySet()) {
                Optional<String> status = get(http, node.getValue(), "/status");
                if (status.isPresent() && LEADER.matcher(status.get()).find()) {
                    return node.getKey();
                }
            }
            Thread.sleep(100);
        }
    }

    private static void waitUntilAllReady(HttpClient http, ClientConfig config) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < until) {
            boolean all = config.status().values().stream()
                    .allMatch(a -> get(http, a, "/readyz").isPresent());
            if (all) {
                return;
            }
            Thread.sleep(200);
        }
        throw new IllegalStateException("the cluster did not become ready within 60 s");
    }

    /** The body of a 200 answer, or empty. */
    private static Optional<String> get(HttpClient http, InetSocketAddress address, String path) {
        try {
            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(
                                    URI.create("http://" + address.getHostString() + ":" + address.getPort() + path))
                            .timeout(Duration.ofSeconds(2))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 ? Optional.of(response.body()) : Optional.empty();
        } catch (IOException e) {
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    private static void shell(String command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start();
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        if (process.waitFor() != 0) {
            throw new IOException(command + " failed: " + output);
        }
    }
}
