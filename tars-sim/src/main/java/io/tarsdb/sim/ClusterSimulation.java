package io.tarsdb.sim;

import io.tarsdb.check.InvariantViolation;
import io.tarsdb.check.LinearizabilityChecker;
import io.tarsdb.check.Operation;
import io.tarsdb.check.RaftInvariants;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.DecodeException;
import io.tarsdb.common.PlantedBug;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.common.protocol.ReadMode;
import io.tarsdb.env.Network;
import io.tarsdb.env.Timers;
import io.tarsdb.node.MessageCodec;
import io.tarsdb.node.RaftNode;
import io.tarsdb.raft.HardState;
import io.tarsdb.raft.Message;
import io.tarsdb.raft.RaftOptions;
import io.tarsdb.raft.Role;
import io.tarsdb.sim.FaultPlan.Fault;
import io.tarsdb.sim.FaultPlan.Phase;
import io.tarsdb.storage.CompactionOptions;
import io.tarsdb.storage.LsmEngine;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * A whole cluster in one thread, driven by one seed (design 12): 3 or 5 nodes, each with its own simulated
 * disk, on a simulated network, running a {@link FaultPlan}, with simulated clients writing and reading
 * through the real client library ({@link Workload}).
 *
 * <ul>
 *   <li>After every event, the Raft invariants are checked (design 13.1).
 *   <li>Each calm phase must end with one leader that every node follows, every node caught up, every older
 *       client operation finished, and a fresh write and read served (design 13.3).
 *   <li>After the last calm phase, every client reads every key, and the whole history must be linearizable
 *       (design 13.2).
 *   <li>Nodes that have applied the same entries must hold the same data, whether they applied each entry or
 *       installed a snapshot (ADR 0050).
 * </ul>
 */
public final class ClusterSimulation {

    /** Raft timing: the design's defaults (design 8.2). */
    public static final RaftOptions RAFT = RaftOptions.defaults();

    /** design 13.3: a calm phase may take up to twenty (longest) election timeouts to settle. */
    public static final long CALM_LIMIT_NANOS = 20L * RAFT.electionTicksMax() * RaftOptions.TICK_NANOS;

    /** A calm phase is over once one leader has been followed by every node for this long (ADR 0038). */
    public static final long STABLE_NANOS = (long) RAFT.electionTicksMax() * RaftOptions.TICK_NANOS;

    /**
     * The batch limit a seed may pick instead of the default 1 MiB: one entry per message, so a new leader's
     * older entries can reach a majority before its no-op does (ADR 0044).
     */
    public static final long SMALL_BATCH_BYTES = 1;

    /** Tiny engine settings, so flushes and compactions happen constantly and restarts re-apply (design 12.8). */
    public static final RaftNode.Options NODE = new RaftNode.Options(
            RAFT,
            new LsmEngine.Options(
                    "engine",
                    4096,
                    8 << 10,
                    256,
                    16 << 10,
                    8,
                    64 << 10,
                    new CompactionOptions(2, 6, 10, 4096, 2, 4096),
                    false),
            100,
            64,
            4096,
            1024,
            512,
            true);

    /** How likely each fsync fails while a {@code sync-fail} fault lasts. */
    public static final double SYNC_FAILURE_PROBABILITY = 0.2;

    /** How soon a node that stopped after an injected fsync failure is restarted. */
    private static final long RESTART_AFTER_SYNC_FAILURE_NANOS = 200_000_000L;

    /** A {@code crash-install} fault crashes the node before one of its next this many disk operations. */
    private static final int INSTALL_CRASH_STEPS = 40;

    /** Search steps the linearizability checker may take per key before it reports "unknown". */
    public static final long CHECK_STEPS = 5_000_000L;

    /** Usual message loss during chaos (design 12.3). */
    public static final double BASE_LOSS = 0.01;

    /** How long a background task (here, an fsync of the log) takes. */
    private static final long MIN_TASK_NANOS = 500_000L;

    private static final long MAX_TASK_NANOS = 5_000_000L;

    /**
     * What a run did.
     *
     * @param plan the fault plan, as text; with the seed, it reproduces the run
     * @param failure what went wrong, if anything
     * @param lan whether the seed chose a data-centre network (0.05 to 0.5 ms) over the default 1 to 10 ms
     * @param smallBatches whether the seed chose tiny AppendEntries batches over the default 1 MiB
     * @param shortLogs whether the seed keeps only 4 to 64 log entries, so snapshots are common (ADR 0050)
     * @param readMode how the clients' reads are served: ReadIndex or leases (ADR 0046)
     * @param keys keys the clients share
     * @param operations client operations with a definite outcome
     * @param indeterminate client writes whose outcome stayed unknown
     * @param committed the highest log index committed
     * @param faults faults applied (crashes included)
     * @param crashes node crashes
     * @param linkFaults partitions, cuts, bridges and isolated leaders
     * @param timeFaults pauses, clock skews and clock jumps
     * @param terms the highest term any node reached
     * @param leaders terms that had a leader
     * @param diskFaults fsync-failure, install-crash and bit-flip faults applied
     * @param lostNodes nodes that refused to start after a bit flip, and stayed down
     * @param snapshots how often the snapshot paths ran, summed over every node (design 14.5)
     * @param slowestCalmNanos the longest any calm phase took to reach a stable leader
     * @param traceHash a hash of every event, to check the run is deterministic (design 13.4)
     */
    public record Result(
            long seed,
            String plan,
            Optional<String> failure,
            boolean lan,
            boolean smallBatches,
            boolean shortLogs,
            ReadMode readMode,
            int nodes,
            int clients,
            int keys,
            long operations,
            long indeterminate,
            long committed,
            int chaosPhases,
            int faults,
            int crashes,
            int linkFaults,
            int timeFaults,
            int diskFaults,
            int lostNodes,
            RaftNode.Counters snapshots,
            long terms,
            int leaders,
            long messages,
            long lost,
            long duplicated,
            long slowestCalmNanos,
            long events,
            long traceHash,
            Optional<Failure> report) {

        public boolean passed() {
            return failure.isEmpty();
        }

        /** The name of the check that failed, such as "leader completeness"; empty if the run passed. */
        public String checker() {
            return report.map(Failure::checker).orElse("");
        }
    }

    /**
     * What a failure report holds beyond the plan and configuration (design 13.6, ADR 0047).
     *
     * @param checker the check that failed, such as "linearizability" or "leader completeness"
     * @param atNanos the virtual time of the violation
     * @param event the number of the event after which it was found
     * @param trace the events before it: messages, state changes, disk operations, client results. For a
     *     linearizability failure, which is found only when the run ends, these are instead the events while
     *     the operations that cannot be ordered ran, found by replaying the seed.
     * @param operations for a linearizability failure, a small set of operations that cannot be ordered
     */
    public record Failure(String checker, long atNanos, long event, List<String> trace, List<String> operations) {

        public Failure {
            trace = List.copyOf(trace);
            operations = List.copyOf(operations);
        }
    }

    /** The whole failure report as text (design 13.6); empty if the run passed. */
    public static String report(Result result) {
        if (result.report().isEmpty()) {
            return "";
        }
        Failure f = result.report().get();
        StringBuilder out = new StringBuilder();
        out.append("FAILED: ").append(result.failure().orElseThrow()).append('\n');
        out.append("checker: ").append(f.checker()).append('\n');
        out.append("seed ")
                .append(result.seed())
                .append(", event ")
                .append(f.event())
                .append(" at ")
                .append(FaultPlan.seconds(f.atNanos()))
                .append('\n');
        out.append("configuration: ")
                .append(result.nodes())
                .append(" nodes, ")
                .append(result.clients())
                .append(" clients on ")
                .append(result.keys())
                .append(" keys, reads by ")
                .append(result.readMode())
                .append(", ")
                .append(result.lan() ? "data-centre" : "default")
                .append(" network, ")
                .append(result.smallBatches() ? "one-entry" : "1 MiB")
                .append(" batches, ")
                .append(result.shortLogs() ? "short" : "long")
                .append(" logs\n");
        if (!f.operations().isEmpty()) {
            out.append("operations that cannot be ordered:\n");
            f.operations().forEach(op -> out.append("  ").append(op).append('\n'));
        }
        out.append("plan:\n").append(result.plan());
        out.append(f.operations().isEmpty() ? "last " : "while they ran, ")
                .append(f.trace().size())
                .append(" events:\n");
        f.trace().forEach(line -> out.append("  ").append(line).append('\n'));
        return out.toString();
    }

    /** A check failed: the run stops. */
    private static final class CheckFailed extends RuntimeException {
        private static final long serialVersionUID = 1L;

        CheckFailed(String message) {
            super(message, null, false, false);
        }
    }

    /** One node: its disk outlives its processes. */
    private final class Node {
        final int id;
        final SimDisk disk;
        final SplitMix64 random;
        final SplitMix64 taskRandom;
        final SimClock clock = new SimClock(kernel); // the machine's: it outlives the node's processes
        final TreeMap<Integer, Double> skews = new TreeMap<>(); // fault number -> clock rate
        int pauses; // pause faults now active
        Optional<Double> leaderSkew = Optional.empty(); // from a clock-leader fault, while this node leads
        final SplitMix64 faultRandom; // where flips land and when install crashes come
        boolean lostForGood; // refused to start after a bit flip: it stays down (ADR 0050)
        boolean flipped; // a bit of its log was flipped
        boolean crashOnInstall; // a crash-install fault waits for this node's next install
        long installCrashRestartNanos;
        long syncFailuresAtStart; // the disk's count when this process started
        RaftNode.Counters pastCounters = RaftNode.Counters.ZERO; // of earlier processes
        String lastState = ""; // for the trace: role, term and commit index when last seen
        Role lastRole = Role.FOLLOWER;
        long lastTerm = -1;
        SimProcess process;
        Optional<RaftNode> raft = Optional.empty();

        Node(int id, SplitMix64 root) {
            this.id = id;
            this.disk = new SimDisk(root.fork("disk " + id), SimDisk.Faults.none(), trace, "disk " + id + ": ");
            this.random = root.fork("node " + id);
            this.taskRandom = root.fork("tasks " + id);
            this.faultRandom = root.fork("disk faults " + id);
        }

        void start() {
            SimProcess started = new SimProcess(kernel, "node " + id, clock);
            process = started;
            Network endpoint = network.endpoint(id);
            Network gated = new Network() {
                @Override
                public void send(Network.Endpoint to, byte[] message) {
                    endpoint.send(to, message);
                }

                @Override
                public void setReceiver(Network.Receiver receiver) {
                    // Messages wait while the process is paused, like everything else it would do.
                    endpoint.setReceiver((from, bytes) -> started.run(() -> receiver.onMessage(from, bytes)));
                }
            };
            SimEnv env = new SimEnv(
                    clock,
                    process,
                    random,
                    disk,
                    gated,
                    new SimTaskRunner(process, taskRandom, MIN_TASK_NANOS, MAX_TASK_NANOS));
            syncFailuresAtStart = disk.syncFailuresInjected();
            try {
                RaftNode node = RaftNode.start(env, id, members, nodeOptions, bugs);
                node.setObserver(new RaftNode.Observer() {
                    @Override
                    public void applied(int n, io.tarsdb.raft.Entry entry) {
                        invariants.applied(n, entry.index(), entry.term(), entry.command());
                    }

                    @Override
                    public void installing(int n) {
                        if (crashOnInstall) {
                            crashOnInstall = false;
                            disk.crashBeforeOperation(1 + faultRandom.nextInt(INSTALL_CRASH_STEPS));
                        }
                    }
                });
                raft = Optional.of(node);
            } catch (CorruptionException e) {
                if (!flipped) {
                    throw new CheckFailed("node failure: node " + id + " could not start from its disk: " + e);
                }
                // design 7.8: a damaged log stops the node; an operator would rebuild it (ADR 0050)
                trace.record("node " + id + " refuses to start from its damaged log: " + e.getMessage());
                lostForGood = true;
                stop();
            } catch (IOException | RuntimeException e) {
                if (disk.syncFailuresInjected() == syncFailuresAtStart) {
                    throw new CheckFailed("node failure: node " + id + " could not start from its disk: " + e);
                }
                // an injected fsync failure during startup: the node stops, and is started again later
                trace.record("node " + id + " failed to start after an injected fsync failure");
                stop();
                restartLater(this, RESTART_AFTER_SYNC_FAILURE_NANOS);
            }
        }

        /** Ends a process that failed to start: what it began on disk is subject to a crash. */
        private void stop() {
            process.kill();
            network.detach(id);
            disk.crash();
        }

        void pause() {
            pauses++;
            process.pause();
        }

        void resume() {
            pauses = Math.max(0, pauses - 1);
            if (pauses == 0) {
                process.resume();
            }
        }

        /** The clock runs at a leader's skew, else the newest skew still active, else true time. */
        void updateClockRate() {
            clock.setRate(
                    leaderSkew.orElse(skews.isEmpty() ? 1.0 : skews.lastEntry().getValue()));
        }

        /** design 12.6: calm undoes every time fault; the clock keeps whatever jumps it made. */
        void calmTime() {
            pauses = 0;
            process.resume();
            skews.clear();
            leaderSkew = Optional.empty();
            updateClockRate();
        }

        void crash() {
            invariants.crashed(id);
            raft.ifPresent(r -> pastCounters = pastCounters.plus(r.counters()));
            crashOnInstall = false;
            pauses = 0;
            process.kill();
            network.detach(id);
            disk.crash();
            raft = Optional.empty();
        }
    }

    private final long seed;
    private final FaultPlan plan;
    private final PlantedBugs bugs;
    private final Trace trace = new Trace();
    private final SimKernel kernel = new SimKernel(0, trace);
    private final SimNetwork network;
    private final boolean lan;
    private final boolean smallBatches;
    private final boolean shortLogs;
    private final ReadMode readMode;
    private final RaftNode.Options nodeOptions;
    private final RaftInvariants invariants = new RaftInvariants();
    private final Workload workload;
    private final List<String> counterexample = new ArrayList<>(); // for the failure report
    private final long[] window = new long[2]; // virtual time span to replay for a linearizability failure
    private boolean noReplay; // set in a replay for a report, which must not replay again, and by the minimiser
    private final List<Integer> members = new ArrayList<>();
    private final TreeMap<Integer, Node> nodes = new TreeMap<>();
    private final List<Timers.Cancellable> pending = new ArrayList<>(); // fault endings and restarts
    private final TreeMap<Integer, Double> activeLoss = new TreeMap<>(); // fault number -> probability
    private int faultNumber;
    private int churning; // churn faults now active
    private final TreeMap<Integer, Double> leaderSkews = new TreeMap<>(); // fault number -> rate, clock-leader
    private final SplitMix64 churnRandom;
    // term -> its leader's commit index when churn first saw it, or -1 once churn has dealt with that term
    private final TreeMap<Long, Long> churnedTerms = new TreeMap<>();

    private int chaosPhases;
    private int faults;
    private int crashes;
    private int linkFaults;
    private int timeFaults;
    private int diskFaults;
    private long slowestCalmNanos;

    private ClusterSimulation(long seed, FaultPlan plan, PlantedBugs bugs) {
        this.seed = seed;
        this.plan = plan;
        this.bugs = bugs;
        this.readMode = readMode(seed, bugs);
        SplitMix64 root = new SplitMix64(seed);
        // design 12.2, stage 1: the seed picks the configuration; here, the network's speed (ADR 0038)
        this.lan = root.fork("config").chance(0.5);
        this.smallBatches = root.fork("batches").chance(0.5);
        this.churnRandom = root.fork("churn");
        // design 12.2, stage 1: on half the seeds short logs, small segments and small chunks, so snapshots are
        // common; on the rest the log is kept, as in production. Snapshots on every seed made B7 ten times
        // rarer: a peer being sent a snapshot gets no heartbeats, which shortens the leases B7 abuses (ADR 0050).
        SplitMix64 snapshots = root.fork("snapshots");
        this.shortLogs = snapshots.chance(0.5);
        long retention = 4 + snapshots.nextInt(61);
        this.nodeOptions = new RaftNode.Options(
                smallBatches ? RAFT.withMaxBatchBytes(SMALL_BATCH_BYTES) : RAFT,
                NODE.engine(),
                NODE.maxSessions(),
                shortLogs ? retention : RaftNode.Options.defaults().logRetention(),
                1024L << snapshots.nextInt(4),
                512 << snapshots.nextInt(4),
                snapshots.chance(0.5) ? 256 << snapshots.nextInt(4) : 0, // ADR 0060: zeros ahead, or none
                true);
        this.network = new SimNetwork(
                kernel, root.fork("network"), lan ? SimNetwork.Settings.lan() : SimNetwork.Settings.defaults());
        network.setObserver(this::observe);
        for (int id = 1; id <= plan.nodes(); id++) {
            members.add(id);
        }
        for (int id : members) {
            nodes.put(id, new Node(id, root));
        }
        // design 12.7: 3 to 10 clients on 5 to 20 keys (ADR 0046)
        SplitMix64 shape = root.fork("clients");
        int clients = 3 + shape.nextInt(8);
        int keys = 5 + shape.nextInt(16);
        this.workload = new Workload(kernel, trace, network, root.fork("workload"), members, clients, keys, readMode);
    }

    /** Runs the plan the seed generates (design 12.2). */
    public static Result run(long seed, PlantedBugs bugs) {
        return run(seed, generatePlan(seed, bugs), bugs);
    }

    /** How often the snapshot paths ran so far, summed over every node and process. */
    private RaftNode.Counters snapshotCounters() {
        RaftNode.Counters total = RaftNode.Counters.ZERO;
        for (Node node : nodes.values()) {
            total = total.plus(node.pastCounters);
            if (node.raft.isPresent()) {
                total = total.plus(node.raft.get().counters());
            }
        }
        return total;
    }

    /**
     * The plan a seed generates. Seeds whose clients read by lease get clocks that behave as leases assume;
     * B7 gives them wild clocks anyway (design 13.5, ADR 0046).
     */
    public static FaultPlan generatePlan(long seed, PlantedBugs bugs) {
        boolean wellBehaved = readMode(seed, bugs) == ReadMode.LEASE && !bugs.isOn(PlantedBug.B7);
        return FaultPlan.generate(
                        new SplitMix64(seed).fork("plan"),
                        wellBehaved ? FaultPlan.Clocks.WELL_BEHAVED : FaultPlan.Clocks.WILD)
                .withDiskFaults(new SplitMix64(seed).fork("disk plan"));
    }

    /** design 12.2, stage 1: half the seeds read by ReadIndex, half by lease; B7 always uses leases. */
    static ReadMode readMode(long seed, PlantedBugs bugs) {
        if (bugs.isOn(PlantedBug.B7)) {
            return ReadMode.LEASE;
        }
        if (bugs.isOn(PlantedBug.B6)) {
            return ReadMode.READ_INDEX; // B6 breaks the ReadIndex path
        }
        return new SplitMix64(seed).fork("reads").chance(0.5) ? ReadMode.LEASE : ReadMode.READ_INDEX;
    }

    /** Runs a given plan; the seed drives everything else (latencies, timeouts, what a crash keeps). */
    public static Result run(long seed, FaultPlan plan, PlantedBugs bugs) {
        return new ClusterSimulation(seed, plan, bugs).run();
    }

    /**
     * Runs a given plan and hands every step to {@code eachStep} as it happens, numbered from 1: the full
     * event log of {@code replay --trace} (design 12.9).
     */
    public static Result run(long seed, FaultPlan plan, PlantedBugs bugs, Consumer<String> eachStep) {
        ClusterSimulation simulation = new ClusterSimulation(seed, plan, bugs);
        simulation.trace.setListener(eachStep);
        return simulation.run();
    }

    /** A run's result and its client history, for the nightly Porcupine cross-check (design 14.4, ADR 0054). */
    public record WithHistory(Result result, List<Operation> history) {}

    /** Runs the plan the seed generates and keeps the history the clients recorded, whether or not it passed. */
    public static WithHistory runKeepingHistory(long seed, PlantedBugs bugs) {
        ClusterSimulation simulation = new ClusterSimulation(seed, generatePlan(seed, bugs), bugs);
        simulation.noReplay = true;
        Result result = simulation.run();
        return new WithHistory(result, simulation.workload.history());
    }

    /**
     * Runs a given plan without replaying it for the failure report's window: the minimiser runs a plan
     * hundreds of times and needs only to know which checker failed.
     */
    static Result runWithoutReplay(long seed, FaultPlan plan, PlantedBugs bugs) {
        ClusterSimulation simulation = new ClusterSimulation(seed, plan, bugs);
        simulation.noReplay = true;
        return simulation.run();
    }

    private Result run() {
        Optional<String> failure = Optional.empty();
        Optional<Failure> report = Optional.empty();
        try {
            for (Node node : nodes.values()) {
                node.start();
            }
            workload.start();
            for (Phase phase : plan.phases()) {
                switch (phase) {
                    case Phase.Chaos chaos -> chaos(chaos);
                    case Phase.Calm _ -> calm();
                }
            }
            finish();
        } catch (CheckFailed | InvariantViolation e) {
            failure =
                    Optional.of("seed " + seed + " at " + FaultPlan.seconds(kernel.nanoTime()) + ": " + e.getMessage());
            String message = e.getMessage();
            String checker = message.contains(":") ? message.substring(0, message.indexOf(':')) : message;
            List<String> around = trace.tail();
            if (!counterexample.isEmpty() && !noReplay) {
                around = new ClusterSimulation(seed, plan, bugs).eventsBetween(window[0], window[1]);
            }
            report = Optional.of(new Failure(checker, kernel.nanoTime(), trace.count(), around, counterexample));
        }
        long terms = 0;
        for (Node node : nodes.values()) {
            terms = Math.max(terms, node.raft.map(RaftNode::term).orElse(0L));
        }
        return new Result(
                seed,
                plan.format(),
                failure,
                lan,
                smallBatches,
                shortLogs,
                readMode,
                plan.nodes(),
                workload.clients(),
                workload.keys(),
                workload.completed(),
                workload.indeterminate(),
                invariants.highestCommitted(),
                chaosPhases,
                faults,
                crashes,
                linkFaults,
                timeFaults,
                diskFaults,
                (int) nodes.values().stream().filter(n -> n.lostForGood).count(),
                snapshotCounters(),
                terms,
                invariants.leaders().size(),
                network.sent(),
                network.lost(),
                network.duplicated(),
                slowestCalmNanos,
                trace.count(),
                trace.hash(),
                report);
    }

    // ---- Phases (design 12.6) ----

    private void chaos(Phase.Chaos chaos) {
        chaosPhases++;
        network.setDuplicates(true);
        updateLoss();
        long phaseEnd = kernel.nanoTime() + chaos.durationNanos();
        boolean[] over = {false};
        kernel.schedule(chaos.durationNanos(), "chaos ends", () -> over[0] = true);
        for (FaultPlan.Timed timed : chaos.faults()) {
            // A fault ends after its duration or with its phase, whichever comes first.
            long endsIn = Math.min(duration(timed.fault()), phaseEnd - kernel.nanoTime() - timed.atNanos());
            pending.add(kernel.schedule(timed.atNanos(), "fault", () -> apply(timed.fault(), endsIn)));
        }
        while (!over[0]) {
            step();
        }
    }

    private void calm() {
        for (Timers.Cancellable p : pending) {
            p.cancel();
        }
        pending.clear(); // this cancels the step that ends each churn fault, so end churn here too
        churning = 0;
        leaderSkews.clear();
        for (Node node : nodes.values()) {
            node.calmTime();
            node.disk.setFaults(SimDisk.Faults.none());
            node.crashOnInstall = false;
            node.disk.crashBeforeOperation(0);
        }
        network.healAll();
        activeLoss.clear();
        network.setLossProbability(0);
        network.setDuplicates(false);
        for (Node node : nodes.values()) {
            if (node.raft.isEmpty() && !node.lostForGood) {
                node.start();
            }
        }
        long start = kernel.nanoTime();
        long stableSince = -1;
        long commitWhenStable = 0;
        while (true) {
            step();
            long now = kernel.nanoTime();
            Optional<Integer> leader = stableLeader();
            if (leader.isPresent()) {
                if (stableSince < 0) {
                    stableSince = now;
                    commitWhenStable =
                            nodes.get(leader.get()).raft.orElseThrow().commitIndex();
                }
                if (now - stableSince >= STABLE_NANOS && recovered(start, commitWhenStable)) {
                    slowestCalmNanos = Math.max(slowestCalmNanos, stableSince - start);
                    checkConvergence(false);
                    return;
                }
            } else {
                stableSince = -1;
            }
            if (now - start > CALM_LIMIT_NANOS) {
                throw new CheckFailed("liveness: the cluster did not recover " + FaultPlan.seconds(CALM_LIMIT_NANOS)
                        + " into a calm phase (" + (stableSince < 0 ? "no stable leader" : "leader stable") + ", "
                        + (workload.servedSince(start) ? "clients served" : "no fresh write and read") + "); "
                        + describe());
            }
        }
    }

    /**
     * design 13.3, beyond a stable leader: every node has applied what was committed when the leader became
     * stable, every client operation begun before the calm phase has finished, and a write and a read begun
     * since have succeeded.
     */
    private boolean recovered(long calmStart, long commitWhenStable) {
        for (Node node : nodes.values()) {
            if (!node.lostForGood && node.raft.orElseThrow().appliedIndex() < commitWhenStable) {
                return false;
            }
        }
        return workload.oldestInProgress().map(t -> t >= calmStart).orElse(true) && workload.servedSince(calmStart);
    }

    /**
     * design 12.6: after the last calm phase the clients stop, every client reads every key, and the whole
     * history is checked for linearizability (design 13.2).
     */
    private void finish() {
        workload.stop();
        runUntilClientsIdle("finishing their last operations");
        workload.finalReads();
        runUntilClientsIdle("reading every key");
        converge();
        switch (LinearizabilityChecker.check(workload.history(), CHECK_STEPS)) {
            case LinearizabilityChecker.Verdict.Linearizable _ -> {}
            case LinearizabilityChecker.Verdict.NotLinearizable bad -> {
                List<Operation> shrunk = LinearizabilityChecker.shrink(bad.operations(), CHECK_STEPS);
                long lastInvoke = 0;
                long lastComplete = 0;
                for (Operation op : shrunk) {
                    counterexample.add(describe(op));
                    lastInvoke = Math.max(lastInvoke, op.invokeNanos());
                    lastComplete = Math.max(lastComplete, op.completeNanos().orElse(op.invokeNanos()));
                }
                // the events from a little before the last of them began until it ended (design 13.6)
                window[0] = Math.max(0, lastInvoke - WINDOW_BEFORE_NANOS);
                window[1] = lastComplete;
                throw new CheckFailed("linearizability: no order explains what clients saw for key "
                        + bad.key().asUtf8() + " (" + bad.operations().size() + " operations; these "
                        + shrunk.size() + " alone cannot be ordered)");
            }
            case LinearizabilityChecker.Verdict.Unknown unknown ->
                throw new CheckFailed("linearizability: unknown; the search for key "
                        + unknown.key().asUtf8()
                        + " ran out of steps (never reported as a pass, design 13.2, ADR 0042)");
        }
    }

    /**
     * With the clients stopped, waits until every running node has applied everything committed, then checks
     * that they all hold the same data (ADR 0050).
     */
    private void converge() {
        long start = kernel.nanoTime();
        while (true) {
            long commit = 0;
            long lowest = Long.MAX_VALUE;
            for (Node node : nodes.values()) {
                if (node.raft.isPresent()) {
                    commit = Math.max(commit, node.raft.get().commitIndex());
                    lowest = Math.min(lowest, node.raft.get().appliedIndex());
                }
            }
            if (lowest == commit && checkConvergence(true)) {
                return;
            }
            step();
            if (kernel.nanoTime() - start > CALM_LIMIT_NANOS) {
                throw new CheckFailed("liveness: the nodes did not all apply the last committed entry within "
                        + FaultPlan.seconds(CALM_LIMIT_NANOS) + "; " + describe());
            }
        }
    }

    /**
     * ADR 0050: two nodes that have applied the same entries hold the same keys and values, however they got
     * there. A node whose state cannot be read yet (an install waiting) is skipped, or, if {@code all}, makes
     * this return false.
     */
    private boolean checkConvergence(boolean all) {
        TreeMap<Long, long[]> seen = new TreeMap<>(); // applied index -> {node, digest}
        for (Node node : nodes.values()) {
            if (node.raft.isEmpty()) {
                continue;
            }
            RaftNode raft = node.raft.get();
            Optional<Long> digest;
            try {
                digest = raft.stateDigest();
            } catch (IOException e) {
                throw new CheckFailed("node failure: node " + node.id + " could not read its state: " + e);
            }
            if (digest.isEmpty()) {
                if (all) {
                    return false;
                }
                continue;
            }
            long[] first = seen.putIfAbsent(raft.appliedIndex(), new long[] {node.id, digest.get()});
            if (first != null && first[1] != digest.get()) {
                throw new CheckFailed("convergence: nodes " + first[0] + " and " + node.id
                        + " have both applied through index " + raft.appliedIndex() + " but hold different data");
            }
        }
        return true;
    }

    private void runUntilClientsIdle(String what) {
        long start = kernel.nanoTime();
        while (!workload.idle()) {
            step();
            if (kernel.nanoTime() - start > CALM_LIMIT_NANOS) {
                throw new CheckFailed("liveness: clients still busy " + what + " after "
                        + FaultPlan.seconds(CALM_LIMIT_NANOS) + "; " + describe());
            }
        }
    }

    /** The leader every running node follows in one term, if there is one. */
    private Optional<Integer> stableLeader() {
        Optional<Integer> leader = Optional.empty();
        long term = -1;
        for (Node node : nodes.values()) {
            if (node.lostForGood) {
                continue;
            }
            if (node.raft.isEmpty()) {
                return Optional.empty();
            }
            RaftNode raft = node.raft.get();
            if (raft.leaderId().isEmpty()) {
                return Optional.empty();
            }
            if (term < 0) {
                term = raft.term();
                leader = raft.leaderId();
            } else if (raft.term() != term || !raft.leaderId().equals(leader)) {
                return Optional.empty();
            }
        }
        int id = leader.orElseThrow();
        // the leader they name may be down, or lost for good, and they not know it yet
        Optional<RaftNode> named = nodes.get(id).raft;
        return named.isPresent() && named.get().role() == Role.LEADER ? leader : Optional.empty();
    }

    private String describe() {
        StringBuilder out = new StringBuilder();
        for (Node node : nodes.values()) {
            out.append("node ").append(node.id).append(": ");
            node.raft.ifPresentOrElse(
                    r -> out.append(r.role())
                            .append(" term ")
                            .append(r.term())
                            .append(" leader ")
                            .append(r.leaderId().map(String::valueOf).orElse("-")),
                    () -> out.append(node.lostForGood ? "lost for good" : "down"));
            out.append("; ");
        }
        return out.toString();
    }

    // ---- Faults ----

    private void apply(Fault fault, long endsIn) {
        faults++;
        trace.record("apply " + fault);
        switch (fault) {
            case Fault.Partition p -> {
                linkFaults++;
                cutBetween(p.left(), p.right(), endsIn);
            }
            case Fault.Cut c -> {
                linkFaults++;
                network.cut(c.from(), c.to());
                later(endsIn, () -> network.restore(c.from(), c.to()));
            }
            case Fault.Bridge b -> {
                linkFaults++;
                cutBetween(b.left(), b.right(), endsIn);
            }
            case Fault.IsolateLeader _ -> {
                Optional<Integer> leader = currentLeader();
                if (leader.isPresent()) {
                    linkFaults++;
                    List<Integer> others = members.stream()
                            .filter(m -> !m.equals(leader.get()))
                            .toList();
                    cutBetween(List.of(leader.get()), others, endsIn);
                }
            }
            case Fault.Churn _ -> {
                linkFaults++;
                churning++;
                later(endsIn, () -> churning--);
            }
            case Fault.Slow s -> {
                network.slowDown(s.from(), s.to(), s.factor());
                later(endsIn, () -> network.speedUp(s.from(), s.to()));
            }
            case Fault.Loss l -> {
                int number = faultNumber++;
                activeLoss.put(number, l.probability());
                updateLoss();
                later(endsIn, () -> {
                    activeLoss.remove(number);
                    updateLoss();
                });
            }
            case Fault.Pause p -> {
                timeFaults++;
                Node node = nodes.get(p.node());
                node.pause();
                later(endsIn, node::resume);
            }
            case Fault.ClockSkew k -> skew(nodes.get(k.node()), k.rate(), endsIn);
            case Fault.ClockSkewLeader k -> {
                timeFaults++;
                int number = faultNumber++;
                leaderSkews.put(number, k.rate());
                skewLeaders();
                later(endsIn, () -> {
                    leaderSkews.remove(number);
                    skewLeaders();
                });
            }
            case Fault.ClockJump j -> {
                timeFaults++;
                nodes.get(j.node()).clock.jump(j.jumpNanos());
            }
            case Fault.Crash c -> {
                Node node = nodes.get(c.node());
                if (node.raft.isPresent()) {
                    crashes++;
                    node.crash();
                    restartLater(node, c.restartAfterNanos());
                }
            }
            case Fault.SyncFail f -> {
                diskFaults++;
                Node node = nodes.get(f.node());
                node.disk.setFaults(new SimDisk.Faults(0, SYNC_FAILURE_PROBABILITY));
                later(endsIn, () -> {
                    node.disk.setFaults(SimDisk.Faults.none());
                    // What a failed fsync dropped is gone after a crash: a node that trusted it shows it now.
                    if (node.raft.isPresent()) {
                        crashes++;
                        node.crash();
                        node.start();
                    }
                });
            }
            case Fault.CrashInstall c -> {
                diskFaults++;
                Node node = nodes.get(c.node());
                node.crashOnInstall = true;
                node.installCrashRestartNanos = c.restartAfterNanos();
            }
            case Fault.Flip f -> {
                Node node = nodes.get(f.node());
                if (!node.lostForGood) {
                    diskFaults++;
                    if (node.raft.isPresent()) {
                        crashes++;
                        node.crash();
                    }
                    flipLogBit(node);
                    restartLater(node, f.restartAfterNanos());
                }
            }
        }
    }

    /** Starts a down node after a delay, unless it is running again by then or lost for good. */
    private void restartLater(Node node, long delay) {
        pending.add(kernel.schedule(delay, "restart " + node.id, () -> {
            if (node.raft.isEmpty() && !node.lostForGood) {
                node.start();
            }
        }));
    }

    /**
     * Flips one bit in a Raft log segment other than the newest, so valid records follow the damage and it
     * cannot be taken for a torn write (design 7.8). The node is down, so its disk is fully durable.
     */
    private void flipLogBit(Node node) {
        try {
            List<String> segments = new ArrayList<>();
            for (String name : node.disk.list(RaftNode.LOG_DIRECTORY)) {
                if (name.endsWith(RaftNode.LOG_SUFFIX)) {
                    segments.add(RaftNode.LOG_DIRECTORY + "/" + name);
                }
            }
            segments.sort(null);
            if (segments.size() < 2) {
                trace.record("flip on node " + node.id + ": no older segment to damage");
                return;
            }
            String path = segments.get(node.faultRandom.nextInt(segments.size() - 1));
            long size = node.disk.size(path);
            if (size == 0) {
                return;
            }
            node.disk.flipBit(path, node.faultRandom.nextLong(size), node.faultRandom.nextInt(8));
            node.flipped = true;
        } catch (IOException e) {
            throw new CheckFailed("simulator: could not flip a bit on node " + node.id + ": " + e);
        }
    }

    private void skew(Node node, double rate, long endsIn) {
        timeFaults++;
        int number = faultNumber++;
        node.skews.put(number, rate);
        node.updateClockRate();
        later(endsIn, () -> {
            node.skews.remove(number);
            node.updateClockRate();
        });
    }

    private static long duration(Fault fault) {
        return switch (fault) {
            case Fault.Partition p -> p.durationNanos();
            case Fault.Cut c -> c.durationNanos();
            case Fault.Bridge b -> b.durationNanos();
            case Fault.IsolateLeader i -> i.durationNanos();
            case Fault.Churn c -> c.durationNanos();
            case Fault.Slow s -> s.durationNanos();
            case Fault.Loss l -> l.durationNanos();
            case Fault.Pause p -> p.durationNanos();
            case Fault.ClockSkew k -> k.durationNanos();
            case Fault.ClockSkewLeader k -> k.durationNanos();
            case Fault.ClockJump _ -> 0;
            case Fault.Crash _ -> Long.MAX_VALUE; // the restart is scheduled separately
            case Fault.SyncFail f -> f.durationNanos();
            case Fault.CrashInstall _ -> Long.MAX_VALUE; // waits for an install, until calm
            case Fault.Flip _ -> Long.MAX_VALUE;
        };
    }

    private void cutBetween(List<Integer> left, List<Integer> right, long endsIn) {
        for (int a : left) {
            for (int b : right) {
                network.cut(a, b);
                network.cut(b, a);
            }
        }
        later(endsIn, () -> {
            for (int a : left) {
                for (int b : right) {
                    network.restore(a, b);
                    network.restore(b, a);
                }
            }
        });
    }

    private void later(long delay, Runnable undo) {
        pending.add(kernel.schedule(delay, "fault ends", undo));
    }

    private void updateLoss() {
        double loss = BASE_LOSS;
        for (double p : activeLoss.values()) {
            loss = Math.max(loss, p);
        }
        network.setLossProbability(loss);
    }

    /** The running leader with the highest term, if any. */
    private Optional<Integer> currentLeader() {
        Optional<Integer> leader = Optional.empty();
        long term = -1;
        for (Node node : nodes.values()) {
            if (node.raft.isPresent()
                    && node.raft.get().role() == Role.LEADER
                    && node.raft.get().term() > term) {
                term = node.raft.get().term();
                leader = Optional.of(node.id);
            }
        }
        return leader;
    }

    // ---- Checking (design 13.1) ----

    /** Runs one event, then checks every invariant. */
    private void step() {
        try {
            if (!kernel.step()) {
                throw new CheckFailed("simulator: the simulation ran out of events");
            }
        } catch (SimulatedCrash crash) {
            // a crash-install fault fired part-way through an install (design 10.5)
            Node node = nodes.values().stream()
                    .filter(n -> n.disk.crashTriggered())
                    .findFirst()
                    .orElseThrow(() -> crash);
            trace.record("node " + node.id + " " + crash.getMessage());
            crashes++;
            node.crash();
            restartLater(node, node.installCrashRestartNanos);
        }
        if (trace.count() > MAX_EVENTS) {
            // A message storm: under some planted bugs (B3), a leader and a follower reject each other
            // forever, and duplicated messages multiply the exchanges. Counted in events, not wall time, so
            // the outcome is the same on every machine (ADR 0047).
            throw new CheckFailed("simulator: more than " + MAX_EVENTS + " events; " + describe());
        }
        List<RaftInvariants.NodeView> views = new ArrayList<>(nodes.size());
        for (Node node : nodes.values()) {
            if (node.raft.isEmpty()) {
                continue;
            }
            RaftNode raft = node.raft.get();
            String state = raft.role() + " term " + raft.term() + " commit " + raft.commitIndex();
            if (!state.equals(node.lastState)) {
                // state changes go in the trace, so a failure report can tell the story (design 13.6)
                if (!raft.role().equals(node.lastRole) || raft.term() != node.lastTerm) {
                    trace.record("node " + node.id + " is " + raft.role() + " in term " + raft.term());
                }
                node.lastState = state;
                node.lastRole = raft.role();
                node.lastTerm = raft.term();
            }
            if (raft.failure().isPresent()) {
                if (node.disk.syncFailuresInjected() == node.syncFailuresAtStart) {
                    throw new CheckFailed("node failure: node " + node.id + " stopped: "
                            + raft.failure().get());
                }
                // design 7.7: it stopped after an injected fsync failure, as it must; restart it like a crash
                trace.record("node " + node.id + " stopped after an injected fsync failure");
                crashes++;
                node.crash();
                restartLater(node, RESTART_AFTER_SYNC_FAILURE_NANOS);
                continue;
            }
            views.add(new RaftInvariants.NodeView(
                    node.id,
                    raft.role() == Role.LEADER,
                    raft.term(),
                    raft.durableHardState().term(),
                    raft.commitIndex(),
                    raft.appliedIndex(),
                    new RaftInvariants.LogView() {
                        @Override
                        public long snapshotIndex() {
                            return raft.snapshotIndex();
                        }

                        @Override
                        public long lastIndex() {
                            return raft.lastIndex();
                        }

                        @Override
                        public long termAt(long index) {
                            return raft.termAt(index);
                        }

                        @Override
                        public long hashAfterSnapshot(long index) {
                            return raft.hashAfterSnapshot(index);
                        }
                    }));
        }
        invariants.check(views);
        if (churning > 0) {
            churn();
        }
        skewLeaders();
    }

    /**
     * While a {@code clock-leader} fault lasts, every node that thinks it leads runs on the skewed clock, and
     * drops back to its own rate once it no longer does (ADR 0046). A leader cut off meanwhile keeps both
     * its belief and its wrong clock, which is when a lease can outlast its leadership.
     */
    private void skewLeaders() {
        Optional<Double> rate = leaderSkews.isEmpty()
                ? Optional.empty()
                : Optional.of(leaderSkews.lastEntry().getValue());
        for (Node node : nodes.values()) {
            boolean leads = node.raft.isPresent() && node.raft.get().role() == Role.LEADER;
            Optional<Double> wanted = leads ? rate : Optional.empty();
            if (!wanted.equals(node.leaderSkew)) {
                node.leaderSkew = wanted;
                node.updateClockRate();
            }
        }
    }

    /**
     * A churn fault is active: cut off each new leader soon after it wins (ADR 0044). For each term the seed
     * picks when: at once, before its first messages arrive, so its no-op stays its own; or the moment its
     * commit index first moves, before the next round of messages spreads what it just committed.
     */
    private void churn() {
        for (Node node : nodes.values()) {
            if (node.raft.isEmpty() || node.raft.get().role() != Role.LEADER) {
                continue;
            }
            RaftNode raft = node.raft.get();
            long term = raft.term();
            Long commitAtWin = churnedTerms.get(term);
            if (commitAtWin == null) {
                boolean atOnce = churnRandom.chance(0.5);
                churnedTerms.put(term, atOnce ? -1L : raft.commitIndex());
                if (atOnce) {
                    isolateForChurn(node.id, churnRandom.nextLong(1_000_000L));
                }
            } else if (commitAtWin >= 0 && raft.commitIndex() > commitAtWin) {
                churnedTerms.put(term, -1L);
                isolateForChurn(node.id, 0);
            }
        }
    }

    private void isolateForChurn(int id, long after) {
        // up to 5 s: long enough that a cut-off leader can miss whole elections (1 to 2 s each)
        long lasting = churnRandom.nextLongBetween(200_000_000L, 5_000_000_000L);
        List<Integer> others = members.stream().filter(m -> m != id).toList();
        if (after == 0) {
            cutBetween(List.of(id), others, lasting);
        } else {
            pending.add(kernel.schedule(after, "churn " + id, () -> cutBetween(List.of(id), others, lasting)));
        }
    }

    /** A run that takes more steps than this fails; the heaviest of 2,000 correct seeds took 1.74 million. */
    static final long MAX_EVENTS = 10_000_000L;

    /** How long before the last unorderable operation began the replayed events start. */
    private static final long WINDOW_BEFORE_NANOS = 1_000_000_000L;

    /** How many replayed events a report keeps at most: the last ones. */
    private static final int WINDOW_EVENTS = 1_000;

    /**
     * Runs this simulation again and returns the steps taken between two virtual times, each with its time.
     * Raw event-queue steps are left out: the messages, state changes, faults and client results they cause
     * are recorded too, and say more.
     */
    private List<String> eventsBetween(long fromNanos, long toNanos) {
        noReplay = true;
        ArrayDeque<String> kept = new ArrayDeque<>();
        trace.setListener(numbered -> {
            long now = kernel.nanoTime();
            String step = numbered.substring(numbered.indexOf(' ') + 1);
            if (now < fromNanos || now > toNanos || Character.isDigit(step.charAt(0))) {
                return;
            }
            kept.addLast(FaultPlan.seconds(now) + " " + numbered);
            if (kept.size() > WINDOW_EVENTS) {
                kept.removeFirst();
            }
        });
        run();
        return List.copyOf(kept);
    }

    /** An operation in a line, such as {@code client 2 Get k1 [1.204s, 1.230s] -> Read[value=...]}. */
    private static String describe(Operation op) {
        return "client " + op.client() + " " + op.call() + " " + op.key().asUtf8() + " ["
                + FaultPlan.seconds(op.invokeNanos()) + ", "
                + (op.completeNanos().isPresent()
                        ? FaultPlan.seconds(op.completeNanos().getAsLong())
                        : "never") + "] -> "
                + op.response().map(Object::toString).orElse("unknown");
    }

    /** A message in a line: commands are summarised by their index and term (design 13.6, the event trace). */
    private static String describe(Message message) {
        return switch (message) {
            case Message.AppendEntries ae ->
                "AppendEntries(term " + ae.term() + ", prev " + ae.prevLogIndex() + "/" + ae.prevLogTerm()
                        + ", entries "
                        + (ae.entries().isEmpty()
                                ? "none"
                                : ae.entries().getFirst().index() + ".."
                                        + ae.entries().getLast().index() + " of term "
                                        + ae.entries().getLast().term())
                        + ", commit " + ae.leaderCommit() + ", round " + ae.readContext() + ")";
            default -> message.toString();
        };
    }

    /** Sees every message between nodes as it leaves; a vote or a success must already be on the sender's disk. */
    private void observe(int from, int to, byte[] bytes) {
        Message message;
        try {
            message = MessageCodec.decode(bytes);
        } catch (DecodeException e) {
            throw new CheckFailed("node failure: node " + from + " sent an undecodable message: " + e.getMessage());
        }
        trace.record("message " + from + "->" + to + " " + describe(message));
        RaftNode sender = nodes.get(from).raft.orElseThrow();
        if (message instanceof Message.RequestVoteReply reply && reply.granted() && !reply.preVote()) {
            HardState durable = sender.durableHardState();
            invariants.voteGranted(from, reply.term(), to, durable.term(), durable.votedFor());
        }
        if (message instanceof Message.AppendEntriesReply reply && reply.success()) {
            invariants.appendAcknowledged(from, reply.matchIndex(), sender.durableIndex());
        }
    }
}
