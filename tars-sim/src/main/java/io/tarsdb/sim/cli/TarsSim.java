package io.tarsdb.sim.cli;

import io.tarsdb.check.HistoryJson;
import io.tarsdb.check.LinearizabilityChecker;
import io.tarsdb.common.PlantedBug;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.node.RaftNode;
import io.tarsdb.sim.ClusterSimulation;
import io.tarsdb.sim.FaultPlan;
import io.tarsdb.sim.Minimizer;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * The simulator's command line (design 12.9).
 *
 * <pre>
 *   tars-sim run --seeds 1..2000            many seeds, in parallel
 *   tars-sim replay --seed 48213 --trace    one seed, with its full event log
 *   tars-sim minimize --seed 48213          shrink its fault plan
 *   tars-sim plan --seed 48213              print the plan a seed generates
 *   tars-sim export --seeds 1..200 --out d  write each seed's client history as JSON, for Porcupine
 * </pre>
 *
 * <p>Every command takes {@code --bug B7} (or {@code --bug B6,B8}) to switch planted bugs on; {@code replay}
 * and {@code minimize} take {@code --plan FILE} to run a saved plan instead of the seed's own.
 *
 * <p>This is the one part of tars-sim outside the determinism rules (ADR 0047): it prints, reads plan
 * files, and runs seeds on a thread pool. "Seeds run in parallel across processor cores, one simulation
 * per thread, with nothing shared between them" (design 12.9): each {@link ClusterSimulation} builds its
 * own kernel, network, disks and random streams from its seed, so a seed's result does not depend on which
 * thread ran it or what ran beside it.
 */
public final class TarsSim {

    private final PrintStream out;

    TarsSim(PrintStream out) {
        this.out = out;
    }

    public static void main(String[] args) {
        System.exit(new TarsSim(System.out).execute(args));
    }

    /** Runs one command; returns the exit status: 0 passed, 1 a seed failed, 2 bad arguments. */
    int execute(String[] args) {
        try {
            if (args.length == 0) {
                throw new Usage("no command");
            }
            Arguments a = Arguments.parse(args);
            return switch (args[0]) {
                case "run" -> run(a);
                case "replay" -> replay(a);
                case "minimize" -> minimize(a);
                case "plan" -> plan(a);
                case "export" -> export(a);
                default -> throw new Usage("unknown command " + args[0]);
            };
        } catch (Usage | IllegalArgumentException e) {
            out.println("error: " + e.getMessage());
            out.println(USAGE);
            return 2;
        } catch (IOException e) {
            out.println("error: " + e.getMessage());
            return 2;
        }
    }

    private static final String USAGE = """
            usage:
              tars-sim run --seeds A..B [--bug B7] [--threads N]
              tars-sim replay --seed N [--bug B7] [--plan FILE] [--trace]
              tars-sim minimize --seed N [--bug B7] [--plan FILE] [--out FILE]
              tars-sim plan --seed N [--bug B7]
              tars-sim export --seeds A..B --out DIR [--threads N]""";

    // ---- Commands ----------------------------------------------------------------------------------------

    private int run(Arguments a) {
        long[] range = a.seeds();
        PlantedBugs bugs = a.bugs();
        int threads = a.intOption("threads", Runtime.getRuntime().availableProcessors());
        long start = System.nanoTime();
        List<ClusterSimulation.Result> results = runSeeds(range[0], range[1], bugs, threads);
        int failed = 0;
        long operations = 0;
        TreeMap<String, Integer> byChecker = new TreeMap<>();
        for (ClusterSimulation.Result r : results) {
            operations += r.operations();
            if (!r.passed()) {
                failed++;
                byChecker.merge(r.checker(), 1, Integer::sum);
                out.println("FAILED " + r.failure().orElseThrow());
            }
        }
        long millis = (System.nanoTime() - start) / 1_000_000;
        out.printf(
                "%d seeds, %d failed, %d operations, %.1f s on %d threads%n",
                results.size(), failed, operations, millis / 1000.0, threads);
        byChecker.forEach((checker, n) -> out.println("  " + checker + ": " + n));
        // design 14.5: how often the rare paths ran; a count of zero means a path went untested
        RaftNode.Counters c = RaftNode.Counters.ZERO;
        long diskFaults = 0;
        long lostNodes = 0;
        for (ClusterSimulation.Result r : results) {
            c = c.plus(r.snapshots());
            diskFaults += r.diskFaults();
            lostNodes += r.lostNodes();
        }
        out.printf(
                "snapshots: %d installed, %d install recoveries, %d sent, %d checkpoints, %d chunks resent,"
                        + " %d transfers restarted; log: %d truncations, %d segment drops;"
                        + " disk faults: %d, nodes lost to bit flips: %d%n",
                c.installs(),
                c.installRecoveries(),
                c.snapshotsSent(),
                c.checkpoints(),
                c.chunksResent(),
                c.transfersRestarted(),
                c.logTruncations(),
                c.segmentDrops(),
                diskFaults,
                lostNodes);
        if (failed > 0) {
            out.println("replay one with: tars-sim replay --seed N" + bugFlag(bugs));
        }
        return failed == 0 ? 0 : 1;
    }

    /** Runs seeds {@code first..last} on a pool of threads and returns their results in seed order. */
    public static List<ClusterSimulation.Result> runSeeds(long first, long last, PlantedBugs bugs, int threads) {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<ClusterSimulation.Result>> futures = new ArrayList<>();
            for (long seed = first; seed <= last; seed++) {
                long s = seed;
                futures.add(pool.submit(() -> ClusterSimulation.run(s, bugs)));
            }
            List<ClusterSimulation.Result> results = new ArrayList<>();
            for (Future<ClusterSimulation.Result> f : futures) {
                results.add(f.get());
            }
            return results;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("a simulation threw: " + e.getCause(), e.getCause());
        } finally {
            pool.shutdownNow();
        }
    }

    private int replay(Arguments a) throws IOException {
        long seed = a.seed();
        PlantedBugs bugs = a.bugs();
        FaultPlan plan = a.plan(seed, bugs);
        ClusterSimulation.Result r = a.flag("trace")
                ? ClusterSimulation.run(seed, plan, bugs, out::println)
                : ClusterSimulation.run(seed, plan, bugs);
        if (r.passed()) {
            out.printf(
                    "seed %d passed: %d operations, %d events, trace hash %016x%n",
                    seed, r.operations(), r.events(), r.traceHash());
            return 0;
        }
        out.print(ClusterSimulation.report(r));
        return 1;
    }

    private int minimize(Arguments a) throws IOException {
        long seed = a.seed();
        PlantedBugs bugs = a.bugs();
        Optional<Minimizer.Minimized> found = Minimizer.minimize(seed, a.plan(seed, bugs), bugs);
        if (found.isEmpty()) {
            out.println("seed " + seed + " passes; nothing to minimise");
            return 0;
        }
        Minimizer.Minimized m = found.get();
        out.printf(
                "%d faults reduced to %d in %d runs; the same checker still fails: %s%n%n",
                m.faultsBefore(), m.faultsAfter(), m.runs(), m.result().checker());
        out.print(ClusterSimulation.report(m.result()));
        Optional<String> file = a.option("out");
        if (file.isPresent()) {
            Files.writeString(Path.of(file.get()), m.plan().format(), StandardCharsets.UTF_8);
            out.println("plan written to " + file.get() + "; replay it with: tars-sim replay --seed " + seed
                    + bugFlag(bugs) + " --plan " + file.get());
        }
        return 1;
    }

    /**
     * Writes each seed's client history, with our checker's verdict, as {@code DIR/seed-N.json} (ADR 0054):
     * the nightly job checks them again with Porcupine and fails on any disagreement (design 14.4).
     */
    private int export(Arguments a) throws IOException {
        long[] range = a.seeds();
        Path dir = Path.of(a.option("out").orElseThrow(() -> new Usage("--out DIR is needed")));
        Files.createDirectories(dir);
        int threads = a.intOption("threads", Runtime.getRuntime().availableProcessors());
        PlantedBugs bugs = a.bugs();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (long seed = range[0]; seed <= range[1]; seed++) {
                long s = seed;
                futures.add(pool.submit(() -> {
                    ClusterSimulation.WithHistory run = ClusterSimulation.runKeepingHistory(s, bugs);
                    LinearizabilityChecker.Verdict verdict =
                            LinearizabilityChecker.check(run.history(), ClusterSimulation.CHECK_STEPS);
                    Files.writeString(
                            dir.resolve("seed-" + s + ".json"),
                            HistoryJson.write(s, verdict, run.history()),
                            StandardCharsets.UTF_8);
                    return run.history().size();
                }));
            }
            long operations = 0;
            for (Future<Integer> f : futures) {
                operations += f.get();
            }
            out.printf("%d histories, %d operations, written to %s%n", futures.size(), operations, dir);
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("a simulation threw: " + e.getCause(), e.getCause());
        } finally {
            pool.shutdownNow();
        }
    }

    private int plan(Arguments a) {
        out.print(ClusterSimulation.generatePlan(a.seed(), a.bugs()).format());
        return 0;
    }

    private static String bugFlag(PlantedBugs bugs) {
        String names = bugs.names();
        return names.isEmpty() ? "" : " --bug " + names;
    }

    // ---- Arguments ---------------------------------------------------------------------------------------

    /** Bad arguments: the usage is printed. */
    private static final class Usage extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Usage(String message) {
            super(message);
        }
    }

    /** {@code --name value} options and {@code --name} flags after the command. */
    private record Arguments(TreeMap<String, String> options) {

        static final List<String> FLAGS = List.of("trace");

        static Arguments parse(String[] args) {
            TreeMap<String, String> options = new TreeMap<>();
            for (int i = 1; i < args.length; i++) {
                if (!args[i].startsWith("--")) {
                    throw new Usage("unexpected " + args[i]);
                }
                String name = args[i].substring(2);
                if (FLAGS.contains(name)) {
                    options.put(name, "");
                } else if (i + 1 < args.length) {
                    options.put(name, args[++i]);
                } else {
                    throw new Usage("--" + name + " needs a value");
                }
            }
            return new Arguments(options);
        }

        Optional<String> option(String name) {
            return Optional.ofNullable(options.get(name));
        }

        boolean flag(String name) {
            return options.containsKey(name);
        }

        int intOption(String name, int otherwise) {
            return option(name).map(Integer::parseInt).orElse(otherwise);
        }

        long seed() {
            return Long.parseLong(option("seed").orElseThrow(() -> new Usage("--seed N is needed")));
        }

        /** {@code --seeds 1..2000}, or one seed. */
        long[] seeds() {
            String text = option("seeds").orElseThrow(() -> new Usage("--seeds A..B is needed"));
            int dots = text.indexOf("..");
            long first = Long.parseLong(dots < 0 ? text : text.substring(0, dots));
            long last = dots < 0 ? first : Long.parseLong(text.substring(dots + 2));
            if (last < first) {
                throw new Usage("empty range " + text);
            }
            return new long[] {first, last};
        }

        PlantedBugs bugs() {
            Optional<String> names = option("bug");
            if (names.isEmpty()) {
                return PlantedBugs.none();
            }
            List<PlantedBug> bugs = new ArrayList<>();
            for (String name : names.get().split(",")) {
                bugs.add(PlantedBug.valueOf(name.trim()));
            }
            return PlantedBugs.of(bugs.toArray(PlantedBug[]::new));
        }

        FaultPlan plan(long seed, PlantedBugs bugs) throws IOException {
            Optional<String> file = option("plan");
            return file.isPresent()
                    ? FaultPlan.parse(Files.readString(Path.of(file.get()), StandardCharsets.UTF_8))
                    : ClusterSimulation.generatePlan(seed, bugs);
        }
    }
}
