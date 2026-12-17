package io.tarsdb.sim;

import io.tarsdb.check.InvariantViolation;
import io.tarsdb.check.LinearizabilityChecker;
import io.tarsdb.check.RaftInvariants;
import io.tarsdb.common.DecodeException;
import io.tarsdb.common.PlantedBugs;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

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
            100);

    /** Keys the clients share; few, so operations on each key overlap often. */
    public static final int KEYS = 3;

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
     * @param operations client operations with a definite outcome
     * @param indeterminate client writes whose outcome stayed unknown
     * @param committed the highest log index committed
     * @param faults faults applied (crashes included)
     * @param crashes node crashes
     * @param linkFaults partitions, cuts, bridges and isolated leaders
     * @param terms the highest term any node reached
     * @param leaders terms that had a leader
     * @param slowestCalmNanos the longest any calm phase took to reach a stable leader
     * @param traceHash a hash of every event, to check the run is deterministic (design 13.4)
     */
    public record Result(
            long seed,
            String plan,
            Optional<String> failure,
            boolean lan,
            boolean smallBatches,
            int nodes,
            int clients,
            long operations,
            long indeterminate,
            long committed,
            int chaosPhases,
            int faults,
            int crashes,
            int linkFaults,
            long terms,
            int leaders,
            long messages,
            long lost,
            long duplicated,
            long slowestCalmNanos,
            long events,
            long traceHash) {

        public boolean passed() {
            return failure.isEmpty();
        }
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
        SimProcess process;
        Optional<RaftNode> raft = Optional.empty();

        Node(int id, SplitMix64 root) {
            this.id = id;
            this.disk = new SimDisk(root.fork("disk " + id), SimDisk.Faults.none(), trace);
            this.random = root.fork("node " + id);
            this.taskRandom = root.fork("tasks " + id);
        }

        void start() {
            process = new SimProcess(kernel, "node " + id);
            SimEnv env = new SimEnv(
                    kernel,
                    process,
                    random,
                    disk,
                    network.endpoint(id),
                    new SimTaskRunner(process, taskRandom, MIN_TASK_NANOS, MAX_TASK_NANOS));
            try {
                RaftNode node = RaftNode.start(env, id, members, nodeOptions, bugs);
                node.setObserver((n, entry) -> invariants.applied(n, entry.index(), entry.term(), entry.command()));
                raft = Optional.of(node);
            } catch (IOException | RuntimeException e) {
                throw new CheckFailed("node " + id + " could not start from its disk: " + e);
            }
        }

        void crash() {
            invariants.crashed(id);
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
    private final RaftNode.Options nodeOptions;
    private final RaftInvariants invariants = new RaftInvariants();
    private final Workload workload;
    private final List<Integer> members = new ArrayList<>();
    private final TreeMap<Integer, Node> nodes = new TreeMap<>();
    private final List<Timers.Cancellable> pending = new ArrayList<>(); // fault endings and restarts
    private final TreeMap<Integer, Double> activeLoss = new TreeMap<>(); // fault number -> probability
    private int faultNumber;
    private int churning; // churn faults now active
    private final SplitMix64 churnRandom;
    // term -> its leader's commit index when churn first saw it, or -1 once churn has dealt with that term
    private final TreeMap<Long, Long> churnedTerms = new TreeMap<>();

    private int chaosPhases;
    private int faults;
    private int crashes;
    private int linkFaults;
    private long slowestCalmNanos;

    private ClusterSimulation(long seed, FaultPlan plan, PlantedBugs bugs) {
        this.seed = seed;
        this.plan = plan;
        this.bugs = bugs;
        SplitMix64 root = new SplitMix64(seed);
        // design 12.2, stage 1: the seed picks the configuration; here, the network's speed (ADR 0038)
        this.lan = root.fork("config").chance(0.5);
        this.smallBatches = root.fork("batches").chance(0.5);
        this.churnRandom = root.fork("churn");
        this.nodeOptions = smallBatches
                ? new RaftNode.Options(RAFT.withMaxBatchBytes(SMALL_BATCH_BYTES), NODE.engine(), NODE.maxSessions())
                : NODE;
        this.network = new SimNetwork(
                kernel, root.fork("network"), lan ? SimNetwork.Settings.lan() : SimNetwork.Settings.defaults());
        network.setObserver(this::observe);
        for (int id = 1; id <= plan.nodes(); id++) {
            members.add(id);
        }
        for (int id : members) {
            nodes.put(id, new Node(id, root));
        }
        int clients = 3 + root.fork("clients").nextInt(3); // 3 to 5
        this.workload = new Workload(kernel, network, root.fork("workload"), members, clients, KEYS);
    }

    /** Runs the plan the seed generates (design 12.2). */
    public static Result run(long seed, PlantedBugs bugs) {
        return run(seed, FaultPlan.generate(new SplitMix64(seed).fork("plan")), bugs);
    }

    /** Runs a given plan; the seed drives everything else (latencies, timeouts, what a crash keeps). */
    public static Result run(long seed, FaultPlan plan, PlantedBugs bugs) {
        return new ClusterSimulation(seed, plan, bugs).run();
    }

    private Result run() {
        Optional<String> failure = Optional.empty();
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
                plan.nodes(),
                workload.clients(),
                workload.completed(),
                workload.indeterminate(),
                invariants.highestCommitted(),
                chaosPhases,
                faults,
                crashes,
                linkFaults,
                terms,
                invariants.leaders().size(),
                network.sent(),
                network.lost(),
                network.duplicated(),
                slowestCalmNanos,
                trace.count(),
                trace.hash());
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
        network.healAll();
        activeLoss.clear();
        network.setLossProbability(0);
        network.setDuplicates(false);
        for (Node node : nodes.values()) {
            if (node.raft.isEmpty()) {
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
            if (node.raft.orElseThrow().appliedIndex() < commitWhenStable) {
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
        switch (LinearizabilityChecker.check(workload.history(), CHECK_STEPS)) {
            case LinearizabilityChecker.Verdict.Linearizable _ -> {}
            case LinearizabilityChecker.Verdict.NotLinearizable bad ->
                throw new CheckFailed("linearizability: no order explains what clients saw for key "
                        + bad.key().asUtf8() + " (" + bad.operations().size() + " operations)");
            case LinearizabilityChecker.Verdict.Unknown unknown ->
                throw new CheckFailed("linearizability: unknown; the search for key "
                        + unknown.key().asUtf8()
                        + " ran out of steps (never reported as a pass, design 13.2, ADR 0042)");
        }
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
        return nodes.get(id).raft.get().role() == Role.LEADER ? leader : Optional.empty();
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
                    () -> out.append("down"));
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
            case Fault.Crash c -> {
                Node node = nodes.get(c.node());
                if (node.raft.isPresent()) {
                    crashes++;
                    node.crash();
                    pending.add(kernel.schedule(c.restartAfterNanos(), "restart " + c.node(), () -> {
                        if (node.raft.isEmpty()) {
                            node.start();
                        }
                    }));
                }
            }
        }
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
            case Fault.Crash _ -> Long.MAX_VALUE; // the restart is scheduled separately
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
        if (!kernel.step()) {
            throw new CheckFailed("the simulation ran out of events");
        }
        List<RaftInvariants.NodeView> views = new ArrayList<>(nodes.size());
        for (Node node : nodes.values()) {
            if (node.raft.isEmpty()) {
                continue;
            }
            RaftNode raft = node.raft.get();
            if (raft.failure().isPresent()) {
                throw new CheckFailed(
                        "node " + node.id + " stopped: " + raft.failure().get());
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
                        public long lastIndex() {
                            return raft.lastIndex();
                        }

                        @Override
                        public long termAt(long index) {
                            return raft.termAt(index);
                        }

                        @Override
                        public long prefixHash(long index) {
                            return raft.prefixHash(index);
                        }
                    }));
        }
        invariants.check(views);
        if (churning > 0) {
            churn();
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

    /** Sees every message between nodes as it leaves; a vote or a success must already be on the sender's disk. */
    private void observe(int from, int to, byte[] bytes) {
        Message message;
        try {
            message = MessageCodec.decode(bytes);
        } catch (DecodeException e) {
            throw new CheckFailed("node " + from + " sent an undecodable message: " + e.getMessage());
        }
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
