package io.tarsdb.sim;

import io.tarsdb.common.PlantedBugs;
import io.tarsdb.sim.FaultPlan.Fault;
import io.tarsdb.sim.FaultPlan.Phase;
import io.tarsdb.sim.FaultPlan.Timed;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Shrinks the fault plan of a failing run (design 12.2): "the tool removes fault events one at a time and
 * re-runs, keeping each removal that still reproduces the failure".
 *
 * <p><b>What counts as the same failure.</b> The same checker must fail, named by the part of the failure
 * before its first ':', such as "linearizability" or "leader completeness" (ADR 0047). The node, the index
 * and the time may change. Asking for the exact same message would keep almost nothing, because removing
 * any fault moves every later event; accepting any failure would let a linearizability bug shrink into an
 * unrelated liveness timeout.
 *
 * <p><b>The passes</b>, repeated until a whole round changes nothing:
 *
 * <ol>
 *   <li>drop a whole chaos phase, with the calm phase after it;
 *   <li>drop one fault, last first;
 *   <li>halve one fault's duration, down to {@link #SHORTEST_NANOS};
 *   <li>end a chaos phase just after its last fault starts.
 * </ol>
 *
 * <p>The seed stays the same, so the configuration, the workload and the network's randomness are drawn
 * as before. Every attempt is a full run; a plan of twenty faults takes some hundred runs.
 */
public final class Minimizer {

    /** No fault is shortened below this. */
    static final long SHORTEST_NANOS = 100_000_000L;

    /** What a minimisation found. */
    public record Minimized(FaultPlan plan, ClusterSimulation.Result result, int faultsBefore, int runs) {

        /** How many faults the minimised plan has. */
        public int faultsAfter() {
            return countFaults(plan);
        }
    }

    private final long seed;
    private final PlantedBugs bugs;
    private final String checker;
    private int runs;

    private Minimizer(long seed, PlantedBugs bugs, ClusterSimulation.Result failed) {
        this.seed = seed;
        this.bugs = bugs;
        this.checker = failed.checker();
    }

    /** Runs the seed's own plan and, if it fails, shrinks it. Empty if the seed passes. */
    public static Optional<Minimized> minimize(long seed, PlantedBugs bugs) {
        return minimize(seed, ClusterSimulation.generatePlan(seed, bugs), bugs);
    }

    /** Runs {@code plan} with the seed and, if it fails, shrinks it. Empty if the run passes. */
    public static Optional<Minimized> minimize(long seed, FaultPlan plan, PlantedBugs bugs) {
        ClusterSimulation.Result first = ClusterSimulation.runWithoutReplay(seed, plan, bugs);
        if (first.passed()) {
            return Optional.empty();
        }
        Minimizer m = new Minimizer(seed, bugs, first);
        FaultPlan smallest = m.shrink(plan);
        // once more with the full report, events window included
        ClusterSimulation.Result last = ClusterSimulation.run(seed, smallest, bugs);
        return Optional.of(new Minimized(smallest, last, countFaults(plan), m.runs + 2));
    }

    private FaultPlan shrink(FaultPlan plan) {
        FaultPlan current = plan;
        boolean changed = true;
        while (changed) {
            changed = false;
            for (FaultPlan candidate : dropPhases(current)) {
                if (stillFails(candidate)) {
                    current = candidate;
                    changed = true;
                    break;
                }
            }
            if (changed) {
                continue; // fewer phases: start the round again
            }
            for (int i = countFaults(current) - 1; i >= 0; i--) {
                FaultPlan candidate = mapFault(current, i, Optional.empty());
                if (stillFails(candidate)) {
                    current = candidate;
                    changed = true;
                }
            }
            for (int i = 0; i < countFaults(current); i++) {
                Optional<Fault> shorter = halve(faultAt(current, i));
                while (shorter.isPresent()) {
                    FaultPlan candidate = mapFault(current, i, shorter);
                    if (!stillFails(candidate)) {
                        break;
                    }
                    current = candidate;
                    changed = true;
                    shorter = halve(shorter.get());
                }
            }
            FaultPlan trimmed = trimPhases(current);
            if (!trimmed.equals(current) && stillFails(trimmed)) {
                current = trimmed;
                changed = true;
            }
        }
        return current;
    }

    private boolean stillFails(FaultPlan candidate) {
        runs++;
        ClusterSimulation.Result result = ClusterSimulation.runWithoutReplay(seed, candidate, bugs);
        return !result.passed() && result.checker().equals(checker);
    }

    // ---- Plan edits --------------------------------------------------------------------------------------

    /** Every plan with one chaos phase, and the calm phase after it, left out; never the last chaos phase. */
    static List<FaultPlan> dropPhases(FaultPlan plan) {
        List<FaultPlan> out = new ArrayList<>();
        List<Phase> phases = plan.phases();
        long chaosPhases = phases.stream().filter(p -> p instanceof Phase.Chaos).count();
        if (chaosPhases <= 1) {
            return out;
        }
        for (int i = 0; i < phases.size(); i++) {
            if (phases.get(i) instanceof Phase.Chaos && i + 1 < phases.size()) {
                List<Phase> rest = new ArrayList<>(phases);
                rest.remove(i + 1); // the calm after it
                rest.remove(i);
                out.add(new FaultPlan(plan.nodes(), rest));
            }
        }
        return out;
    }

    static int countFaults(FaultPlan plan) {
        int n = 0;
        for (Phase phase : plan.phases()) {
            if (phase instanceof Phase.Chaos chaos) {
                n += chaos.faults().size();
            }
        }
        return n;
    }

    private static Fault faultAt(FaultPlan plan, int index) {
        int n = 0;
        for (Phase phase : plan.phases()) {
            if (phase instanceof Phase.Chaos chaos) {
                if (index < n + chaos.faults().size()) {
                    return chaos.faults().get(index - n).fault();
                }
                n += chaos.faults().size();
            }
        }
        throw new IndexOutOfBoundsException(index);
    }

    /** The plan with fault {@code index}, counted across phases, replaced; or removed if {@code with} is empty. */
    static FaultPlan mapFault(FaultPlan plan, int index, Optional<Fault> with) {
        List<Phase> phases = new ArrayList<>();
        int n = 0;
        for (Phase phase : plan.phases()) {
            if (phase instanceof Phase.Chaos chaos) {
                List<Timed> faults = new ArrayList<>();
                for (Timed timed : chaos.faults()) {
                    if (n++ != index) {
                        faults.add(timed);
                    } else if (with.isPresent()) {
                        faults.add(new Timed(timed.atNanos(), with.get()));
                    }
                }
                phases.add(new Phase.Chaos(chaos.durationNanos(), faults));
            } else {
                phases.add(phase);
            }
        }
        return new FaultPlan(plan.nodes(), phases);
    }

    /** Each chaos phase ends just after its last fault starts; an empty one lasts {@link #SHORTEST_NANOS}. */
    static FaultPlan trimPhases(FaultPlan plan) {
        List<Phase> phases = new ArrayList<>();
        for (Phase phase : plan.phases()) {
            if (phase instanceof Phase.Chaos chaos) {
                long last =
                        chaos.faults().stream().mapToLong(Timed::atNanos).max().orElse(0);
                long length = Math.min(chaos.durationNanos(), last + SHORTEST_NANOS);
                phases.add(new Phase.Chaos(length, chaos.faults()));
            } else {
                phases.add(phase);
            }
        }
        return new FaultPlan(plan.nodes(), phases);
    }

    /** The fault lasting half as long, or empty if it is already short or has no duration. */
    static Optional<Fault> halve(Fault fault) {
        long d = switch (fault) {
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
            case Fault.ClockJump j -> j.jumpNanos();
            case Fault.Crash c -> c.restartAfterNanos();
            case Fault.SyncFail f -> f.durationNanos();
            case Fault.CrashInstall c -> c.restartAfterNanos();
            case Fault.Flip f -> f.restartAfterNanos();
        };
        long h = d / 2;
        if (h < SHORTEST_NANOS) {
            return Optional.empty();
        }
        return Optional.of(
                switch (fault) {
                    case Fault.Partition p -> new Fault.Partition(p.left(), p.right(), h);
                    case Fault.Cut c -> new Fault.Cut(c.from(), c.to(), h);
                    case Fault.Bridge b -> new Fault.Bridge(b.bridge(), b.left(), b.right(), h);
                    case Fault.IsolateLeader _ -> new Fault.IsolateLeader(h);
                    case Fault.Churn _ -> new Fault.Churn(h);
                    case Fault.Slow s -> new Fault.Slow(s.from(), s.to(), s.factor(), h);
                    case Fault.Loss l -> new Fault.Loss(l.probability(), h);
                    case Fault.Pause p -> new Fault.Pause(p.node(), h);
                    case Fault.ClockSkew k -> new Fault.ClockSkew(k.node(), k.rate(), h);
                    case Fault.ClockSkewLeader k -> new Fault.ClockSkewLeader(k.rate(), h);
                    case Fault.ClockJump j -> new Fault.ClockJump(j.node(), h);
                    case Fault.Crash c -> new Fault.Crash(c.node(), h);
                    case Fault.SyncFail f -> new Fault.SyncFail(f.node(), h);
                    case Fault.CrashInstall c -> new Fault.CrashInstall(c.node(), h);
                    case Fault.Flip f -> new Fault.Flip(f.node(), h);
                });
    }
}
