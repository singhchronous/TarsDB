package io.tarsdb.sim;

import io.tarsdb.env.RandomSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

/**
 * What goes wrong in a cluster run, and when: plain data that can be saved, read back, edited and
 * minimised (design 12.2, ADR 0038).
 *
 * <p>A run alternates chaos and calm phases (design 12.6). During chaos, the listed faults happen at their
 * times, measured from the start of the phase. Calm heals every fault, restarts every crashed node and
 * turns message loss off; it lasts until the cluster has a stable leader, and fails the run if that takes
 * too long. The text form, one fault per line:
 *
 * <pre>
 * tarsdb-fault-plan 1
 * nodes 3
 * chaos 8.000s
 *   at 0.731s partition 1 | 2 3 for 2.140s     two groups that cannot reach each other
 *   at 1.200s cut 2 -> 1 for 1.500s            messages from 2 to 1 are lost; 1 still reaches 2
 *   at 2.000s bridge 2 joins 1 | 3 for 2.000s  1 and 3 cannot reach each other; 2 reaches both
 *   at 3.000s isolate-leader for 1.000s        whichever node leads at 3.000s is cut off from all
 *   at 3.500s churn for 2.000s                 each new leader is cut off from all soon after it wins
 *   at 4.000s slow 1 -> 3 x100 for 2.000s      messages from 1 to 3 take 100 times longer
 *   at 5.000s loss 0.200 for 3.000s            each message is lost with probability 0.2
 *   at 6.000s crash 3 restart-after 0.800s     node 3 crashes, and restarts 0.8 s later
 *   at 6.500s pause 2 for 1.200s               node 2 freezes; what came due runs when it wakes
 *   at 7.000s clock 1 x1.050 for 2.000s        node 1's clock runs 5% fast
 *   at 7.200s clock-leader x0.400 for 9.000s   while it lasts, any node that leads has its clock at 0.4
 *   at 7.500s clock-jump 3 +1.500s             node 3's clock leaps 1.5 s forward
 *   at 7.600s sync-fail 2 for 1.000s           node 2's fsyncs may fail; it is then restarted
 *   at 7.700s crash-install 1 restart-after 0.300s  node 1 crashes part-way through its next snapshot install
 *   at 7.800s flip 3 restart-after 0.500s      node 3 crashes, and a bit of its Raft log flips
 * calm
 * </pre>
 *
 * <p>Times are seconds with exactly three decimals. Lines starting with {@code #} are comments. A fault
 * whose duration runs past the end of its chaos phase ends with the phase. Every {@code flip} in a plan names the
 * same node: a correct node refuses to start from a damaged log, so the plan loses that node for good, and
 * one is all a cluster of three can spare (ADR 0050).
 */
public record FaultPlan(int nodes, List<Phase> phases) {

    /** The first line of every plan; the number is the format's version. */
    public static final String HEADER = "tarsdb-fault-plan 1";

    public FaultPlan {
        phases = List.copyOf(phases);
        if (nodes < 1 || nodes > 9) {
            throw new IllegalArgumentException("nodes must be 1 to 9: " + nodes);
        }
        if (phases.isEmpty() || !(phases.getLast() instanceof Phase.Calm)) {
            throw new IllegalArgumentException("a plan must end with a calm phase");
        }
        TreeSet<Integer> flipped = new TreeSet<>();
        for (Phase phase : phases) {
            if (phase instanceof Phase.Chaos chaos) {
                for (Timed timed : chaos.faults()) {
                    timed.fault().nodesNamed().forEach(n -> {
                        if (n < 1 || n > nodes) {
                            throw new IllegalArgumentException("no node " + n + " in a cluster of " + nodes);
                        }
                    });
                    if (timed.fault() instanceof Fault.Flip flip) {
                        flipped.add(flip.node());
                    }
                }
            }
        }
        if (flipped.size() > 1) {
            throw new IllegalArgumentException("every flip in a plan must name the same node: " + flipped);
        }
    }

    /** One phase of a run. */
    public sealed interface Phase {

        /** Faults happen. */
        record Chaos(long durationNanos, List<Timed> faults) implements Phase {

            public Chaos {
                faults = List.copyOf(faults);
                if (durationNanos <= 0) {
                    throw new IllegalArgumentException("a chaos phase needs a positive duration");
                }
                for (Timed timed : faults) {
                    if (timed.atNanos() < 0 || timed.atNanos() >= durationNanos) {
                        throw new IllegalArgumentException("fault at " + seconds(timed.atNanos())
                                + " is outside its phase of " + seconds(durationNanos));
                    }
                }
            }
        }

        /** Everything heals; the cluster must settle on one leader. */
        record Calm() implements Phase {}
    }

    /** A fault and when it starts, from the start of its chaos phase. */
    public record Timed(long atNanos, Fault fault) {}

    /** One kind of fault (design 12.3, 12.5). */
    public sealed interface Fault {

        /** The node ids the fault names, for validation. */
        List<Integer> nodesNamed();

        /** Two groups of nodes cannot reach each other. */
        record Partition(List<Integer> left, List<Integer> right, long durationNanos) implements Fault {

            public Partition {
                left = List.copyOf(left);
                right = List.copyOf(right);
                requireDisjoint(left, right);
            }

            @Override
            public List<Integer> nodesNamed() {
                return concat(left, right);
            }
        }

        /** Messages from {@code from} to {@code to} are lost; the other direction still works. */
        record Cut(int from, int to, long durationNanos) implements Fault {

            public Cut {
                if (from == to) {
                    throw new IllegalArgumentException("a cut needs two different nodes");
                }
            }

            @Override
            public List<Integer> nodesNamed() {
                return List.of(from, to);
            }
        }

        /** The groups cannot reach each other, but the bridge node reaches both. */
        record Bridge(int bridge, List<Integer> left, List<Integer> right, long durationNanos) implements Fault {

            public Bridge {
                left = List.copyOf(left);
                right = List.copyOf(right);
                requireDisjoint(left, right);
                if (left.contains(bridge) || right.contains(bridge)) {
                    throw new IllegalArgumentException("the bridge node is in neither group");
                }
            }

            @Override
            public List<Integer> nodesNamed() {
                List<Integer> all = new ArrayList<>(concat(left, right));
                all.add(bridge);
                return all;
            }
        }

        /** Whichever node leads when the fault starts is cut off from every other node. */
        record IsolateLeader(long durationNanos) implements Fault {

            @Override
            public List<Integer> nodesNamed() {
                return List.of();
            }
        }

        /**
         * A flapping leader: while this lasts, every node that becomes leader is cut off from every other node
         * soon after it wins, for a while. How soon and for how long the seed decides. It leaves behind
         * leaders of many terms with entries no one else has, which is what the commit rule guards against
         * (design 8.6, Figure 8 of the Raft paper; ADR 0044).
         */
        record Churn(long durationNanos) implements Fault {

            @Override
            public List<Integer> nodesNamed() {
                return List.of();
            }
        }

        /** Messages from {@code from} to {@code to} take {@code factor} times as long. */
        record Slow(int from, int to, int factor, long durationNanos) implements Fault {

            public Slow {
                if (from == to || factor < 2) {
                    throw new IllegalArgumentException("a slow link needs two nodes and a factor of 2 or more");
                }
            }

            @Override
            public List<Integer> nodesNamed() {
                return List.of(from, to);
            }
        }

        /** Every message is lost with this probability, instead of the usual 1%. */
        record Loss(double probability, long durationNanos) implements Fault {

            public Loss {
                if (!(probability >= 0 && probability <= 1)) {
                    throw new IllegalArgumentException("loss probability must be 0 to 1: " + probability);
                }
            }

            @Override
            public List<Integer> nodesNamed() {
                return List.of();
            }
        }

        /**
         * The node freezes: it handles nothing until the pause ends, then catches up on what came due
         * (design 12.5: garbage-collection and virtual-machine freezes). It wakes with stale beliefs.
         */
        record Pause(int node, long durationNanos) implements Fault {

            @Override
            public List<Integer> nodesNamed() {
                return List.of(node);
            }
        }

        /**
         * The node's clock runs at {@code rate} times real time (design 12.5: clock skew). Its timers fire
         * early or late; lease reads stay safe only while the rate is within {@code RaftOptions.MAX_CLOCK_DRIFT}
         * of 1.
         */
        record ClockSkew(int node, double rate, long durationNanos) implements Fault {

            public ClockSkew {
                if (!(rate > 0)) {
                    throw new IllegalArgumentException("a clock rate must be positive: " + rate);
                }
            }

            @Override
            public List<Integer> nodesNamed() {
                return List.of(node);
            }
        }

        /**
         * While this lasts, every node that believes it leads runs on a clock at {@code rate}, as
         * {@link Churn} follows leadership. A slow leader's clock is what makes a lease outlast its leadership
         * (ADR 0046).
         */
        record ClockSkewLeader(double rate, long durationNanos) implements Fault {

            public ClockSkewLeader {
                if (!(rate > 0)) {
                    throw new IllegalArgumentException("a clock rate must be positive: " + rate);
                }
            }

            @Override
            public List<Integer> nodesNamed() {
                return List.of();
            }
        }

        /** The node's clock leaps forward (design 12.5: clock jump): every timer due meanwhile fires at once. */
        record ClockJump(int node, long jumpNanos) implements Fault {

            public ClockJump {
                if (jumpNanos <= 0) {
                    throw new IllegalArgumentException("a clock jump must be forward: " + jumpNanos);
                }
            }

            @Override
            public List<Integer> nodesNamed() {
                return List.of(node);
            }
        }

        /** The node crashes: its memory is lost and its disk keeps only what a crash leaves (design 12.4). */
        record Crash(int node, long restartAfterNanos) implements Fault {

            @Override
            public List<Integer> nodesNamed() {
                return List.of(node);
            }
        }

        /**
         * While this lasts, each fsync on the node's disk fails with some probability, and loses what it was
         * to write (design 12.4). A correct node stops at the first failure (design 7.7) and is restarted; when
         * the fault ends, the node crashes and restarts anyway, so writes it wrongly trusted are lost
         * (planted bug B15).
         */
        record SyncFail(int node, long durationNanos) implements Fault {

            @Override
            public List<Integer> nodesNamed() {
                return List.of(node);
            }
        }

        /**
         * The next time the node installs a snapshot, it crashes at a disk operation the seed picks, part-way
         * through the install or the clean-up after it, and restarts after the delay (design 10.5; planted bug
         * B14).
         */
        record CrashInstall(int node, long restartAfterNanos) implements Fault {

            @Override
            public List<Integer> nodesNamed() {
                return List.of(node);
            }
        }

        /**
         * The node crashes, one bit in the middle of its Raft log flips (design 12.4), and it restarts after the
         * delay. A correct node refuses to start (design 7.8) and stays down; planted bug B13 takes the damage
         * for a torn tail and runs on without what followed it.
         */
        record Flip(int node, long restartAfterNanos) implements Fault {

            @Override
            public List<Integer> nodesNamed() {
                return List.of(node);
            }
        }
    }

    // ---- Text form ----

    /** The plan as text, in the form {@link #parse} reads. */
    public String format() {
        StringBuilder out = new StringBuilder(HEADER).append('\n');
        out.append("nodes ").append(nodes).append('\n');
        for (Phase phase : phases) {
            switch (phase) {
                case Phase.Calm _ -> out.append("calm\n");
                case Phase.Chaos chaos -> {
                    out.append("chaos ").append(seconds(chaos.durationNanos())).append('\n');
                    for (Timed timed : chaos.faults()) {
                        out.append("  at ")
                                .append(seconds(timed.atNanos()))
                                .append(' ')
                                .append(format(timed.fault()))
                                .append('\n');
                    }
                }
            }
        }
        return out.toString();
    }

    private static String format(Fault fault) {
        return switch (fault) {
            case Fault.Partition p ->
                "partition " + ids(p.left()) + " | " + ids(p.right()) + " for " + seconds(p.durationNanos());
            case Fault.Cut c -> "cut " + c.from() + " -> " + c.to() + " for " + seconds(c.durationNanos());
            case Fault.Bridge b ->
                "bridge " + b.bridge() + " joins " + ids(b.left()) + " | " + ids(b.right()) + " for "
                        + seconds(b.durationNanos());
            case Fault.IsolateLeader i -> "isolate-leader for " + seconds(i.durationNanos());
            case Fault.Churn c -> "churn for " + seconds(c.durationNanos());
            case Fault.Slow s ->
                "slow " + s.from() + " -> " + s.to() + " x" + s.factor() + " for " + seconds(s.durationNanos());
            case Fault.Loss l ->
                String.format(Locale.ROOT, "loss %.3f for %s", l.probability(), seconds(l.durationNanos()));
            case Fault.Crash c -> "crash " + c.node() + " restart-after " + seconds(c.restartAfterNanos());
            case Fault.Pause p -> "pause " + p.node() + " for " + seconds(p.durationNanos());
            case Fault.ClockSkew k ->
                String.format(Locale.ROOT, "clock %d x%.3f for %s", k.node(), k.rate(), seconds(k.durationNanos()));
            case Fault.ClockJump j -> "clock-jump " + j.node() + " +" + seconds(j.jumpNanos());
            case Fault.ClockSkewLeader k ->
                String.format(Locale.ROOT, "clock-leader x%.3f for %s", k.rate(), seconds(k.durationNanos()));
            case Fault.SyncFail f -> "sync-fail " + f.node() + " for " + seconds(f.durationNanos());
            case Fault.CrashInstall c ->
                "crash-install " + c.node() + " restart-after " + seconds(c.restartAfterNanos());
            case Fault.Flip f -> "flip " + f.node() + " restart-after " + seconds(f.restartAfterNanos());
        };
    }

    /**
     * Reads a plan from its text form.
     *
     * @throws IllegalArgumentException naming the line, if the text is not a valid plan
     */
    public static FaultPlan parse(String text) {
        List<String> lines = new ArrayList<>();
        List<Integer> numbers = new ArrayList<>();
        String[] raw = text.split("\n", -1);
        for (int i = 0; i < raw.length; i++) {
            String line = raw[i].strip();
            if (!line.isEmpty() && !line.startsWith("#")) {
                lines.add(line);
                numbers.add(i + 1);
            }
        }
        int at = 0;
        try {
            if (lines.isEmpty() || !lines.get(at).equals(HEADER)) {
                throw new IllegalArgumentException("the first line must be '" + HEADER + "'");
            }
            at++;
            String[] nodesLine = words(lines.get(at));
            if (nodesLine.length != 2 || !nodesLine[0].equals("nodes")) {
                throw new IllegalArgumentException("expected 'nodes N'");
            }
            int nodes = Integer.parseInt(nodesLine[1]);
            at++;
            List<Phase> phases = new ArrayList<>();
            while (at < lines.size()) {
                String[] w = words(lines.get(at));
                if (w[0].equals("calm") && w.length == 1) {
                    phases.add(new Phase.Calm());
                    at++;
                } else if (w[0].equals("chaos") && w.length == 2) {
                    long duration = parseSeconds(w[1]);
                    at++;
                    List<Timed> faults = new ArrayList<>();
                    while (at < lines.size() && lines.get(at).startsWith("at ")) {
                        String[] f = words(lines.get(at));
                        faults.add(new Timed(parseSeconds(f[1]), parseFault(f)));
                        at++;
                    }
                    phases.add(new Phase.Chaos(duration, faults));
                } else {
                    throw new IllegalArgumentException("expected 'chaos DURATION' or 'calm'");
                }
            }
            return new FaultPlan(nodes, phases);
        } catch (RuntimeException e) {
            String where = at < numbers.size() ? "line " + numbers.get(at) + ": " : "at the end: ";
            throw new IllegalArgumentException(where + e.getMessage(), e);
        }
    }

    /** Parses the words of an {@code at} line, from the fault's name on. */
    private static Fault parseFault(String[] w) {
        String kind = w[2];
        return switch (kind) {
            case "partition" -> {
                // at T partition A.. | B.. for D
                int bar = indexOf(w, "|");
                int forAt = expectFor(w);
                yield new Fault.Partition(parseIds(w, 3, bar), parseIds(w, bar + 1, forAt), parseSeconds(w[forAt + 1]));
            }
            case "cut" -> {
                expect(w, 4, "->");
                int forAt = expectFor(w);
                expectLength(w, forAt + 2);
                yield new Fault.Cut(Integer.parseInt(w[3]), Integer.parseInt(w[5]), parseSeconds(w[forAt + 1]));
            }
            case "bridge" -> {
                expect(w, 4, "joins");
                int bar = indexOf(w, "|");
                int forAt = expectFor(w);
                yield new Fault.Bridge(
                        Integer.parseInt(w[3]),
                        parseIds(w, 5, bar),
                        parseIds(w, bar + 1, forAt),
                        parseSeconds(w[forAt + 1]));
            }
            case "isolate-leader" -> {
                int forAt = expectFor(w);
                expectLength(w, forAt + 2);
                yield new Fault.IsolateLeader(parseSeconds(w[forAt + 1]));
            }
            case "churn" -> {
                int forAt = expectFor(w);
                expectLength(w, forAt + 2);
                yield new Fault.Churn(parseSeconds(w[forAt + 1]));
            }
            case "slow" -> {
                expect(w, 4, "->");
                if (!w[6].startsWith("x")) {
                    throw new IllegalArgumentException("expected a factor like x100");
                }
                int forAt = expectFor(w);
                expectLength(w, forAt + 2);
                yield new Fault.Slow(
                        Integer.parseInt(w[3]),
                        Integer.parseInt(w[5]),
                        Integer.parseInt(w[6].substring(1)),
                        parseSeconds(w[forAt + 1]));
            }
            case "loss" -> {
                int forAt = expectFor(w);
                expectLength(w, forAt + 2);
                yield new Fault.Loss(Double.parseDouble(w[3]), parseSeconds(w[forAt + 1]));
            }
            case "crash" -> {
                expect(w, 4, "restart-after");
                expectLength(w, 6);
                yield new Fault.Crash(Integer.parseInt(w[3]), parseSeconds(w[5]));
            }
            case "sync-fail" -> {
                expect(w, 4, "for");
                expectLength(w, 6);
                yield new Fault.SyncFail(Integer.parseInt(w[3]), parseSeconds(w[5]));
            }
            case "crash-install" -> {
                expect(w, 4, "restart-after");
                expectLength(w, 6);
                yield new Fault.CrashInstall(Integer.parseInt(w[3]), parseSeconds(w[5]));
            }
            case "flip" -> {
                expect(w, 4, "restart-after");
                expectLength(w, 6);
                yield new Fault.Flip(Integer.parseInt(w[3]), parseSeconds(w[5]));
            }
            case "pause" -> {
                expect(w, 4, "for");
                expectLength(w, 6);
                yield new Fault.Pause(Integer.parseInt(w[3]), parseSeconds(w[5]));
            }
            case "clock" -> {
                if (!w[4].startsWith("x")) {
                    throw new IllegalArgumentException("expected a rate like x1.050");
                }
                expect(w, 5, "for");
                expectLength(w, 7);
                yield new Fault.ClockSkew(
                        Integer.parseInt(w[3]), Double.parseDouble(w[4].substring(1)), parseSeconds(w[6]));
            }
            case "clock-leader" -> {
                if (!w[3].startsWith("x")) {
                    throw new IllegalArgumentException("expected a rate like x0.400");
                }
                expect(w, 4, "for");
                expectLength(w, 6);
                yield new Fault.ClockSkewLeader(Double.parseDouble(w[3].substring(1)), parseSeconds(w[5]));
            }
            case "clock-jump" -> {
                if (!w[4].startsWith("+")) {
                    throw new IllegalArgumentException("expected a jump like +1.500s");
                }
                expectLength(w, 5);
                yield new Fault.ClockJump(Integer.parseInt(w[3]), parseSeconds(w[4].substring(1)));
            }
            default -> throw new IllegalArgumentException("unknown fault '" + kind + "'");
        };
    }

    // ---- Generation from a seed (design 12.2, stage 2) ----

    /** How badly the plan's clocks may behave. */
    public enum Clocks {
        /**
         * Skew within {@code RaftOptions.MAX_CLOCK_DRIFT} (rates 0.900 to 1.100) and no jumps: what lease reads
         * assume (ADR 0046).
         */
        WELL_BEHAVED,
        /** Rates from 0.25 to 4 and forward jumps up to 5 s: safety must not depend on time (design 12.5). */
        WILD
    }

    /** A plan whose clocks may behave as badly as Raft allows. */
    public static FaultPlan generate(RandomSource random) {
        return generate(random, Clocks.WILD);
    }

    /**
     * A plan drawn from {@code random}: 3 or 5 nodes, one to three chaos phases of 3 to 15 seconds each
     * followed by calm, with a fault intensity drawn per plan.
     */
    public static FaultPlan generate(RandomSource random, Clocks clocks) {
        int nodes = random.chance(0.5) ? 3 : 5;
        double faultsPerSecond = 0.2 + random.nextDouble() * 1.3;
        List<Phase> phases = new ArrayList<>();
        int rounds = 1 + random.nextInt(3);
        for (int round = 0; round < rounds; round++) {
            long duration = millis(random.nextLongBetween(3_000, 15_000));
            int count = (int) Math.round(faultsPerSecond * duration / 1e9);
            List<Timed> faults = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                faults.add(
                        new Timed(millis(random.nextLong(duration / 1_000_000)), randomFault(random, nodes, clocks)));
            }
            faults.sort((a, b) -> Long.compare(a.atNanos(), b.atNanos()));
            phases.add(new Phase.Chaos(duration, faults));
            phases.add(new Phase.Calm());
        }
        return new FaultPlan(nodes, phases);
    }

    /**
     * This plan with disk faults added to its chaos phases (ADR 0050): fsync failures, crashes aimed at
     * snapshot installs, and, in a third of plans, bit flips on one node. Drawn from their own random source,
     * so the other faults of a seed's plan stay as they were before disk faults existed.
     */
    public FaultPlan withDiskFaults(RandomSource random) {
        boolean flips = random.chance(1.0 / 3);
        int victim = 1 + random.nextInt(nodes);
        List<Phase> changed = new ArrayList<>();
        for (Phase phase : phases) {
            if (!(phase instanceof Phase.Chaos chaos)) {
                changed.add(phase);
                continue;
            }
            long ms = chaos.durationNanos() / 1_000_000L;
            List<Timed> faults = new ArrayList<>(chaos.faults());
            int count = random.nextInt(4);
            for (int i = 0; i < count; i++) {
                int node = 1 + random.nextInt(nodes);
                long restart = millis(random.nextLongBetween(100, 3_000));
                Fault fault = switch (random.nextInt(4)) {
                    case 0 -> new Fault.SyncFail(node, millis(random.nextLongBetween(200, 3_000)));
                    case 1 -> flips ? new Fault.Flip(victim, restart) : new Fault.CrashInstall(node, restart);
                    default -> new Fault.CrashInstall(node, restart);
                };
                faults.add(new Timed(millis(random.nextLong(ms)), fault));
            }
            faults.sort((a, b) -> Long.compare(a.atNanos(), b.atNanos()));
            changed.add(new Phase.Chaos(chaos.durationNanos(), faults));
        }
        return new FaultPlan(nodes, changed);
    }

    private static Fault randomFault(RandomSource random, int nodes, Clocks clocks) {
        long duration = millis(random.nextLongBetween(200, 5_000));
        int a = 1 + random.nextInt(nodes);
        int b = 1 + (a + random.nextInt(nodes - 1)) % nodes; // a different node
        boolean wild = clocks == Clocks.WILD;
        return switch (random.nextInt(17)) {
            case 0, 1 -> {
                List<Integer> left = new ArrayList<>();
                List<Integer> right = new ArrayList<>();
                for (int n = 1; n <= nodes; n++) {
                    (random.chance(0.5) ? left : right).add(n);
                }
                if (left.isEmpty() || right.isEmpty()) {
                    left.clear();
                    right.clear();
                    left.add(a);
                    for (int n = 1; n <= nodes; n++) {
                        if (n != a) {
                            right.add(n);
                        }
                    }
                }
                yield new Fault.Partition(left, right, duration);
            }
            case 2 -> new Fault.Cut(a, b, duration);
            case 3 -> {
                List<Integer> left = new ArrayList<>();
                List<Integer> right = new ArrayList<>();
                for (int n = 1; n <= nodes; n++) {
                    if (n != a) {
                        (left.size() <= right.size() ? left : right).add(n);
                    }
                }
                yield new Fault.Bridge(a, left, right, duration);
            }
            case 4 -> new Fault.IsolateLeader(duration);
            case 5 -> new Fault.Slow(a, b, 100, duration);
            // whole thousandths, so the text form (three decimals) holds the exact value
            case 6 -> new Fault.Loss((50 + random.nextInt(451)) / 1000.0, duration);
            // longer than other faults: the damage needs several leaders in a row (ADR 0044)
            case 7, 8 -> new Fault.Churn(millis(random.nextLongBetween(5_000, 20_000)));
            case 9 -> new Fault.Pause(a, duration);
            // whole thousandths, as the text form holds them
            case 10 ->
                new Fault.ClockSkew(a, wild ? wildRate(random) : random.nextLongBetween(900, 1_100) / 1000.0, duration);
            case 11 ->
                wild
                        ? new Fault.ClockJump(a, millis(random.nextLongBetween(100, 5_000)))
                        : new Fault.ClockSkew(a, random.nextLongBetween(900, 1_100) / 1000.0, duration);
            // long, like churn: the damage needs the leader cut off while its clock is wrong (ADR 0046)
            case 12, 13 ->
                new Fault.ClockSkewLeader(
                        wild ? slowRate(random) : random.nextLongBetween(900, 1_100) / 1000.0,
                        millis(random.nextLongBetween(5_000, 20_000)));
            default -> new Fault.Crash(a, millis(random.nextLongBetween(100, 5_000)));
        };
    }

    /**
     * A rate from 0.25 to 4, even on a log scale, so a clock is as likely to run at half speed as at double
     * (ADR 0046); in whole thousandths, as the text form holds them.
     */
    private static double wildRate(RandomSource random) {
        double rate = Math.exp(Math.log(0.25) + random.nextDouble() * Math.log(16));
        return Math.max(250, Math.min(4_000, Math.round(rate * 1000))) / 1000.0;
    }

    /**
     * A rate from 0.25 to 1, even on a log scale. A leader's clock running fast only shortens its leases; a
     * slow one is what lets a lease outlast its leadership (ADR 0046).
     */
    private static double slowRate(RandomSource random) {
        double rate = Math.exp(Math.log(0.25) * (1 - random.nextDouble()));
        return Math.max(250, Math.min(1_000, Math.round(rate * 1000))) / 1000.0;
    }

    // ---- Small helpers ----

    private static long millis(long ms) {
        return ms * 1_000_000L;
    }

    /** Nanoseconds as seconds with three decimals, such as {@code 4.200s}. */
    static String seconds(long nanos) {
        long ms = nanos / 1_000_000L;
        return String.format(Locale.ROOT, "%d.%03ds", ms / 1000, ms % 1000);
    }

    static long parseSeconds(String text) {
        if (!text.matches("\\d+\\.\\d{3}s")) {
            throw new IllegalArgumentException("expected seconds like 4.200s, got '" + text + "'");
        }
        String digits = text.substring(0, text.length() - 1).replace(".", "");
        return Long.parseLong(digits) * 1_000_000L;
    }

    private static String[] words(String line) {
        return line.split("\\s+");
    }

    private static String ids(List<Integer> ids) {
        return String.join(" ", ids.stream().map(String::valueOf).toList());
    }

    private static List<Integer> parseIds(String[] w, int from, int to) {
        if (from >= to) {
            throw new IllegalArgumentException("a group needs at least one node");
        }
        List<Integer> ids = new ArrayList<>();
        for (int i = from; i < to; i++) {
            ids.add(Integer.parseInt(w[i]));
        }
        return ids;
    }

    private static int indexOf(String[] w, String word) {
        for (int i = 0; i < w.length; i++) {
            if (w[i].equals(word)) {
                return i;
            }
        }
        throw new IllegalArgumentException("expected '" + word + "'");
    }

    private static int expectFor(String[] w) {
        int at = indexOf(w, "for");
        expectLength(w, at + 2);
        return at;
    }

    private static void expect(String[] w, int index, String word) {
        if (w.length <= index || !w[index].equals(word)) {
            throw new IllegalArgumentException("expected '" + word + "'");
        }
    }

    private static void expectLength(String[] w, int length) {
        if (w.length != length) {
            throw new IllegalArgumentException("expected " + length + " words, got " + w.length);
        }
    }

    private static void requireDisjoint(List<Integer> left, List<Integer> right) {
        if (left.isEmpty() || right.isEmpty()) {
            throw new IllegalArgumentException("both groups need at least one node");
        }
        TreeSet<Integer> all = new TreeSet<>(left);
        all.addAll(right);
        if (all.size() != left.size() + right.size()) {
            throw new IllegalArgumentException("a node is in both groups, or twice in one");
        }
    }

    private static List<Integer> concat(List<Integer> a, List<Integer> b) {
        List<Integer> all = new ArrayList<>(a);
        all.addAll(b);
        return all;
    }
}
