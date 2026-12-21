package io.tarsdb.envreal;

import io.tarsdb.env.Network;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * A client's {@link Network} over TCP (design 9.6, 11.1): one connection to each node's client port, opened
 * on first use and reopened after a failure. A node's reply arrives as a message from that node, on the
 * client's event loop, which is exactly what {@code TarsClient} expects of the simulated network too.
 */
public final class TcpClientNetwork implements Network, AutoCloseable {

    private final EventLoop loop;
    private final TreeMap<Integer, InetSocketAddress> nodes;
    private final Frames.Handshake hello;
    private final Consumer<String> events;
    private final TreeMap<Integer, Dialer> connections = new TreeMap<>();
    private volatile Receiver receiver;

    /**
     * @param nodes every node's client address, by id
     * @param clusterId the cluster's id; a node of another cluster refuses the connection
     */
    public TcpClientNetwork(
            EventLoop loop, Map<Integer, InetSocketAddress> nodes, long clusterId, Consumer<String> events) {
        this.loop = loop;
        this.nodes = new TreeMap<>(nodes);
        this.hello = new Frames.Handshake(Frames.PROTOCOL_VERSION, clusterId, Frames.Handshake.CLIENT);
        this.events = events;
    }

    @Override
    public void setReceiver(Receiver receiver) {
        this.receiver = receiver;
    }

    /** Called on the client's event loop only, so the map needs no lock. */
    @Override
    public void send(Endpoint to, byte[] message) {
        if (!(to instanceof Endpoint.Node node) || !nodes.containsKey(node.id())) {
            return; // a client talks only to the cluster's nodes
        }
        connections
                .computeIfAbsent(node.id(), id -> {
                    Dialer dialer = new Dialer(
                            "node-" + id,
                            nodes.get(id),
                            hello,
                            TcpNetwork.DEFAULT_OUTBOX_FRAMES,
                            reply -> deliver(id, reply),
                            events);
                    dialer.start();
                    return dialer;
                })
                .send(message);
    }

    private void deliver(int node, byte[] reply) {
        Receiver r = receiver;
        if (r != null) {
            loop.post(() -> r.onMessage(new Endpoint.Node(node), reply));
        }
    }

    /** Closes every connection. Call on the client's event loop, or after it has stopped. */
    @Override
    public void close() {
        connections.values().forEach(Dialer::close);
        connections.clear();
    }
}
