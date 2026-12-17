package io.tarsdb.sim;

import io.tarsdb.env.Network;
import io.tarsdb.env.RandomSource;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The cluster's network, harsher than TCP (design 12.3): every message gets its own latency, so messages
 * overtake each other; some are lost, some delivered twice; links can be cut in one direction or both, or
 * made a hundred times slower. A design that is correct here is correct against any real transport.
 *
 * <p>Faults overlap freely: each cut or slowdown is counted, and a link is cut while any fault cuts it.
 *
 * <p>Clients connect to every node. Their messages see the same latency, loss and duplication, but faults
 * between nodes never cut them off: a client can still reach a node the rest of the cluster cannot, which is
 * exactly when a stale read would show (ADR 0042).
 */
public final class SimNetwork {

    /**
     * @param minLatencyNanos the shortest delivery time
     * @param maxLatencyNanos the longest usual delivery time; latencies are uniform in between
     * @param tailProbability the chance a message is in the long tail instead
     * @param tailMaxNanos the longest delivery time in the tail
     * @param duplicateProbability the chance a delivered message arrives a second time
     */
    public record Settings(
            long minLatencyNanos,
            long maxLatencyNanos,
            double tailProbability,
            long tailMaxNanos,
            double duplicateProbability) {

        /** Design 12.3: 1 to 10 ms, with an occasional long tail. */
        public static Settings defaults() {
            return new Settings(1_000_000L, 10_000_000L, 0.01, 200_000_000L, 0.005);
        }

        /**
         * A data-centre network: 0.05 to 0.5 ms, far below one 20 ms Raft tick. Nodes whose timers fire on
         * the same tick then stay in step, which is what exposes identical election timeouts (B16, ADR 0038).
         */
        public static Settings lan() {
            return new Settings(50_000L, 500_000L, 0.01, 20_000_000L, 0.005);
        }
    }

    /** Sees every message as it is sent, before its fate is decided. */
    @FunctionalInterface
    public interface Observer {
        void sent(int from, int to, byte[] message);
    }

    private final SimKernel kernel;
    private final RandomSource random;
    private final Settings settings;
    private final TreeMap<Integer, Network.Receiver> receivers = new TreeMap<>(); // nodes, by id
    private final TreeMap<Long, Network.Receiver> clients = new TreeMap<>(); // clients, by connection id
    private final TreeMap<String, Integer> cuts = new TreeMap<>(); // "from>to" -> how many faults cut it
    private final TreeMap<String, Integer> slow = new TreeMap<>(); // "from>to" -> factor
    private double lossProbability;
    private boolean duplicates = true;
    private Optional<Observer> observer = Optional.empty();

    private long sent;
    private long delivered;
    private long lost;
    private long duplicated;

    public SimNetwork(SimKernel kernel, RandomSource random, Settings settings) {
        this.kernel = kernel;
        this.random = random;
        this.settings = settings;
    }

    public void setObserver(Observer observer) {
        this.observer = Optional.of(observer);
    }

    /** The network as node {@code id} sees it: what it sends is from {@code id}. */
    public Network endpoint(int id) {
        return new Network() {
            @Override
            public void send(Endpoint to, byte[] message) {
                switch (to) {
                    case Endpoint.Node node -> SimNetwork.this.send(id, node.id(), message);
                    case Endpoint.Client client -> toClient(id, client.connectionId(), message);
                }
            }

            @Override
            public void setReceiver(Receiver receiver) {
                receivers.put(id, receiver);
            }
        };
    }

    /** The network as client {@code connectionId} sees it: it reaches every node. */
    public Network clientEndpoint(long connectionId) {
        return new Network() {
            @Override
            public void send(Endpoint to, byte[] message) {
                if (to instanceof Endpoint.Node node) {
                    fromClient(connectionId, node.id(), message);
                }
            }

            @Override
            public void setReceiver(Receiver receiver) {
                clients.put(connectionId, receiver);
            }
        };
    }

    private void fromClient(long client, int to, byte[] message) {
        sent++;
        if (random.chance(lossProbability)) {
            lost++;
            return;
        }
        int copies = duplicates && random.chance(settings.duplicateProbability()) ? 2 : 1;
        duplicated += copies - 1;
        for (int i = 0; i < copies; i++) {
            kernel.schedule(latency(1), "deliver c" + client + ">" + to, () -> {
                Network.Receiver receiver = receivers.get(to);
                if (receiver == null) {
                    lost++;
                    return;
                }
                delivered++;
                receiver.onMessage(new Network.Endpoint.Client(client), message);
            });
        }
    }

    private void toClient(int from, long client, byte[] message) {
        sent++;
        if (random.chance(lossProbability)) {
            lost++;
            return;
        }
        int copies = duplicates && random.chance(settings.duplicateProbability()) ? 2 : 1;
        duplicated += copies - 1;
        for (int i = 0; i < copies; i++) {
            kernel.schedule(latency(1), "deliver " + from + ">c" + client, () -> {
                Network.Receiver receiver = clients.get(client);
                if (receiver == null) {
                    lost++;
                    return;
                }
                delivered++;
                receiver.onMessage(new Network.Endpoint.Node(from), message);
            });
        }
    }

    private long latency(int factor) {
        long latency = random.chance(settings.tailProbability())
                ? random.nextLongBetween(settings.maxLatencyNanos(), settings.tailMaxNanos())
                : random.nextLongBetween(settings.minLatencyNanos(), settings.maxLatencyNanos());
        return latency * factor;
    }

    /** The node has crashed: messages to it are lost until a new incarnation sets a receiver. */
    public void detach(int id) {
        receivers.remove(id);
    }

    private void send(int from, int to, byte[] message) {
        sent++;
        observer.ifPresent(o -> o.sent(from, to, message));
        if (isCut(from, to) || random.chance(lossProbability)) {
            lost++;
            return;
        }
        schedule(from, to, message);
        if (duplicates && random.chance(settings.duplicateProbability())) {
            duplicated++;
            schedule(from, to, message);
        }
    }

    private void schedule(int from, int to, byte[] message) {
        long latency = latency(slow.getOrDefault(from + ">" + to, 1));
        kernel.schedule(latency, "deliver " + from + ">" + to, () -> {
            Network.Receiver receiver = receivers.get(to);
            // A cut that started while the message was in flight loses it too.
            if (receiver == null || isCut(from, to)) {
                lost++;
                return;
            }
            delivered++;
            receiver.onMessage(new Network.Endpoint.Node(from), message);
        });
    }

    private boolean isCut(int from, int to) {
        return cuts.containsKey(from + ">" + to);
    }

    // ---- Faults ----

    /** Messages from {@code from} to {@code to} are lost until {@link #restore} is called as many times. */
    public void cut(int from, int to) {
        cuts.merge(from + ">" + to, 1, Integer::sum);
    }

    public void restore(int from, int to) {
        cuts.computeIfPresent(from + ">" + to, (k, v) -> v == 1 ? null : v - 1);
    }

    /** Messages from {@code from} to {@code to} take {@code factor} times as long. */
    public void slowDown(int from, int to, int factor) {
        slow.put(from + ">" + to, factor);
    }

    public void speedUp(int from, int to) {
        slow.remove(from + ">" + to);
    }

    public void setLossProbability(double probability) {
        this.lossProbability = probability;
    }

    public void setDuplicates(boolean on) {
        this.duplicates = on;
    }

    /** Removes every cut and slowdown (calm, design 12.6). */
    public void healAll() {
        cuts.clear();
        slow.clear();
    }

    public long sent() {
        return sent;
    }

    public long delivered() {
        return delivered;
    }

    public long lost() {
        return lost;
    }

    public long duplicated() {
        return duplicated;
    }
}
