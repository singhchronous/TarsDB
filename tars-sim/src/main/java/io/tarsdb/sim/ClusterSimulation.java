package io.tarsdb.sim;

import io.tarsdb.check.InvariantViolation;
import io.tarsdb.check.RaftInvariants;
import io.tarsdb.common.DecodeException;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.env.Timers;
import io.tarsdb.node.MessageCodec;
import io.tarsdb.node.RaftNode;
import io.tarsdb.raft.Entry;
import io.tarsdb.raft.HardState;
import io.tarsdb.raft.Message;
import io.tarsdb.raft.RaftOptions;
import io.tarsdb.raft.Role;
import io.tarsdb.sim.FaultPlan.Fault;
import io.tarsdb.sim.FaultPlan.Phase;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

/**
 * A whole cluster in one thread, driven by one seed (design 12): 3 or 5 Raft nodes, each with its own
 * simulated disk, on a simulated network, running a {@link FaultPlan}. After every event the Raft invariants
 * are checked (design 13.1); at the end of every calm phase the cluster must have one leader that every node
 * follows (design 13.3).
 *
 * <p>Milestone 4: elections only. Clients, replication and the linearizability checker join in milestone 5.
 */
public final class ClusterSimulation {

    /** Raft timing: the design's defaults (design 8.2). */
    public static final RaftOptions RAFT = RaftOptions.defaults();

    /** design 13.3: a calm phase may take up to twenty (longest) election timeouts to settle. */
    public static final long CALM_LIMIT_NANOS = 20L * RAFT.electionTicksMax() * RaftOptions.TICK_NANOS;

    /** A calm phase is over once one leader has been followed by every node for this long (ADR 0038). */
    public static final long STABLE_NANOS = (long) RAFT.electionTicksMax() * RaftOptions.TICK_NANOS;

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
            int nodes,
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
                raft = Optional.of(RaftNode.start(env, id, members, RAFT, bugs));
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
    private final RaftInvariants invariants = new RaftInvariants();
    private final List<Integer> members = new ArrayList<>();
    private final TreeMap<Integer, Node> nodes = new TreeMap<>();
    private final List<Timers.Cancellable> pending = new ArrayList<>(); // fault endings and restarts
    private final TreeMap<Integer, Double> activeLoss = new TreeMap<>(); // fault number -> probability
    private int faultNumber;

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
        this.network = new SimNetwork(
                kernel, root.fork("network"), lan ? SimNetwork.Settings.lan() : SimNetwork.Settings.defaults());
        network.setObserver(this::observe);
        for (int id = 1; id <= plan.nodes(); id++) {
            members.add(id);
        }
        for (int id : members) {
            nodes.put(id, new Node(id, root));
        }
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
            for (Phase phase : plan.phases()) {
                switch (phase) {
                    case Phase.Chaos chaos -> chaos(chaos);
                    case Phase.Calm _ -> calm();
                }
            }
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
                plan.nodes(),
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
        pending.clear();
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
        while (true) {
            step();
            long now = kernel.nanoTime();
            if (stableLeader().isPresent()) {
                if (stableSince < 0) {
                    stableSince = now;
                }
                if (now - stableSince >= STABLE_NANOS) {
                    slowestCalmNanos = Math.max(slowestCalmNanos, stableSince - start);
                    return;
                }
            } else {
                stableSince = -1;
            }
            if (now - start > CALM_LIMIT_NANOS) {
                throw new CheckFailed("liveness: no stable leader " + FaultPlan.seconds(CALM_LIMIT_NANOS)
                        + " into a calm phase; " + describe());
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
            List<RaftInvariants.EntryId> log = new ArrayList<>();
            for (Entry entry : raft.log()) {
                log.add(new RaftInvariants.EntryId(entry.index(), entry.term()));
            }
            views.add(new RaftInvariants.NodeView(
                    node.id,
                    raft.role() == Role.LEADER,
                    raft.term(),
                    raft.durableHardState().term(),
                    log));
        }
        invariants.check(views);
    }

    /** Sees every message as it leaves its node; a vote grant must already be on the voter's disk. */
    private void observe(int from, int to, byte[] bytes) {
        Message message;
        try {
            message = MessageCodec.decode(bytes);
        } catch (DecodeException e) {
            throw new CheckFailed("node " + from + " sent an undecodable message: " + e.getMessage());
        }
        if (message instanceof Message.RequestVoteReply reply && reply.granted() && !reply.preVote()) {
            HardState durable = nodes.get(from).raft.orElseThrow().durableHardState();
            invariants.voteGranted(from, reply.term(), to, durable.term(), durable.votedFor());
        }
    }
}
