package io.tarsdb.envreal;

import io.tarsdb.common.DecodeException;
import io.tarsdb.env.Network;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * A node's {@link Network} over TCP (design 11.1, 11.2, ADR 0052).
 *
 * <ul>
 *   <li><b>Peers.</b> One outbound connection per peer ({@link Dialer}), reconnecting with backoff, and an
 *       accepted inbound connection from each peer. Messages to a peer go out on ours; its messages to us
 *       arrive on its own.
 *   <li><b>Clients.</b> A client connects to the client port; replies go back on the same connection, which
 *       {@link Network.Endpoint.Client} names by a number this node gives it.
 *   <li><b>Handshake.</b> The first frame of every connection names the protocol version, the cluster and the
 *       sender (design 11.1). A wrong version or cluster, an unknown peer, or a client on the peer port is
 *       refused: the connection is closed, which keeps one cluster's nodes from talking to another's.
 *   <li><b>Threads.</b> Every connection reads and writes on virtual threads, with plain blocking calls. A
 *       message read is handed to the event loop, so the node sees it on the loop like everything else (design
 *       5.5). Sending only adds to an {@link Outbox}, so it never blocks the loop (design 11.2).
 * </ul>
 *
 * <p>Raft assumes nothing about delivery (design 11.2), and the network promises nothing: a message can be
 * dropped from a full outbox, or lost with a connection.
 */
public final class TcpNetwork implements Network, AutoCloseable {

    /**
     * Where this node listens and who its peers are.
     *
     * @param selfId this node's id
     * @param clusterId the cluster's id, sent and checked in every handshake
     * @param peers every other node's peer address, by id
     * @param peerListen where to accept peers (design 11.6: {@code listen.peer})
     * @param clientListen where to accept clients ({@code listen.client})
     * @param outboxFrames frames held per connection before the oldest is dropped
     */
    public record Settings(
            int selfId,
            long clusterId,
            Map<Integer, InetSocketAddress> peers,
            InetSocketAddress peerListen,
            InetSocketAddress clientListen,
            int outboxFrames) {

        public Settings {
            peers = new TreeMap<>(peers);
            if (peers.containsKey(selfId)) {
                throw new IllegalArgumentException("node " + selfId + " is listed as its own peer");
            }
        }
    }

    /** A connected client: replies queue in its outbox for its writer thread. */
    private record ClientConnection(Outbox outbox, Thread writer) {}

    /** Frames queued per connection by default: well over a heartbeat interval's worth of traffic. */
    public static final int DEFAULT_OUTBOX_FRAMES = 1024;

    private static final int HANDSHAKE_TIMEOUT_MILLIS = 5_000;

    private final EventLoop loop;
    private final Settings settings;
    private final Consumer<String> events;
    private final TreeMap<Integer, Dialer> peers = new TreeMap<>();
    private final Map<Long, ClientConnection> clients = new ConcurrentHashMap<>();
    private final Set<Socket> accepted = ConcurrentHashMap.newKeySet();
    private final Map<Integer, AtomicLong> receivedFrom = new ConcurrentHashMap<>();
    private final AtomicLong nextClientId = new AtomicLong(1);
    private final List<Thread> acceptors = new ArrayList<>();
    private volatile Receiver receiver;
    private volatile boolean closed;
    private ServerSocket peerServer;
    private ServerSocket clientServer;

    /**
     * @param events notes for the log: connections made, lost and refused
     */
    public TcpNetwork(EventLoop loop, Settings settings, Consumer<String> events) {
        this.loop = loop;
        this.settings = settings;
        this.events = events;
        Frames.Handshake hello = new Frames.Handshake(Frames.PROTOCOL_VERSION, settings.clusterId(), settings.selfId());
        settings.peers()
                .forEach((id, address) ->
                        peers.put(id, new Dialer("peer-" + id, address, hello, settings.outboxFrames(), null, events)));
    }

    /**
     * Starts listening and connecting (design 11.4, step 6). Call after the receiver is set, so no message
     * arrives with nowhere to go.
     *
     * @throws IOException if a port cannot be bound
     */
    public void start() throws IOException {
        peerServer = bind(settings.peerListen());
        clientServer = bind(settings.clientListen());
        acceptors.add(Thread.ofVirtual().name("accept-peers").start(() -> accept(peerServer, true)));
        acceptors.add(Thread.ofVirtual().name("accept-clients").start(() -> accept(clientServer, false)));
        peers.values().forEach(Dialer::start);
    }

    private static ServerSocket bind(InetSocketAddress address) throws IOException {
        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true); // a restarted node can listen at once, even with old connections closing
        server.bind(address);
        return server;
    }

    /** The bound peer port; useful when port 0 asked the system for any. */
    public int peerPort() {
        return peerServer.getLocalPort();
    }

    /** The bound client port. */
    public int clientPort() {
        return clientServer.getLocalPort();
    }

    @Override
    public void setReceiver(Receiver receiver) {
        this.receiver = receiver;
    }

    @Override
    public void send(Endpoint to, byte[] message) {
        switch (to) {
            case Endpoint.Node node -> {
                Dialer peer = peers.get(node.id());
                if (peer != null) {
                    peer.send(message);
                }
            }
            case Endpoint.Client client -> {
                ClientConnection connection = clients.get(client.connectionId());
                if (connection != null) { // a client that has gone needs no answer
                    connection.outbox().add(Frames.message(message));
                }
            }
        }
    }

    /** Frames dropped from full outboxes towards peers, for metrics. */
    public long droppedToPeers() {
        return peers.values().stream().mapToLong(Dialer::dropped).sum();
    }

    /**
     * One peer's traffic (design 16.2): frames sent to it and received from it, frames dropped from its
     * outbox, connections made to it (more than one means it was reconnected), and frames queued now.
     */
    public record PeerStats(
            int peer, long sent, long sentBytes, long received, long dropped, long connects, int queued) {}

    public List<PeerStats> peerStats() {
        List<PeerStats> stats = new ArrayList<>();
        peers.forEach((id, d) -> stats.add(new PeerStats(
                id,
                d.sent(),
                d.sentBytes(),
                receivedFrom.getOrDefault(id, new AtomicLong()).get(),
                d.dropped(),
                d.connects(),
                d.queued())));
        return stats;
    }

    /** Client connections open now. */
    public int clientConnections() {
        return clients.size();
    }

    private void accept(ServerSocket server, boolean peerPort) {
        while (!closed) {
            Socket socket;
            try {
                socket = server.accept();
            } catch (IOException e) {
                if (!closed) {
                    events.accept("accepting on port " + server.getLocalPort() + " failed: " + e.getMessage());
                }
                return;
            }
            accepted.add(socket);
            Thread.ofVirtual().name(peerPort ? "peer-in" : "client-in").start(() -> serve(socket, peerPort));
        }
    }

    private void serve(Socket socket, boolean peerPort) {
        long clientId = 0;
        Thread writer = null;
        try {
            socket.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(socket.getInputStream(), Dialer.BUFFER_BYTES);
            socket.setSoTimeout(HANDSHAKE_TIMEOUT_MILLIS); // a silent connection must not sit here for ever
            Frames.Handshake hello = Frames.readHandshake(in);
            socket.setSoTimeout(0);
            String refusal = check(hello, peerPort);
            if (!refusal.isEmpty()) {
                events.accept("refused a connection from " + socket.getRemoteSocketAddress() + ": " + refusal);
                return;
            }
            Endpoint from;
            if (peerPort) {
                from = new Endpoint.Node(hello.nodeId());
            } else {
                clientId = nextClientId.getAndIncrement();
                Outbox outbox = new Outbox(settings.outboxFrames());
                writer = Thread.ofVirtual().name("client-out").start(() -> write(socket, outbox));
                clients.put(clientId, new ClientConnection(outbox, writer));
                from = new Endpoint.Client(clientId);
            }
            AtomicLong received = from instanceof Endpoint.Node n
                    ? receivedFrom.computeIfAbsent(n.id(), id -> new AtomicLong())
                    : new AtomicLong();
            while (true) {
                byte[] message = Frames.readMessage(in);
                received.incrementAndGet();
                Receiver r = receiver;
                if (r != null) {
                    loop.post(() -> r.onMessage(from, message));
                }
            }
        } catch (EOFException e) {
            // the other end closed the connection
        } catch (IOException | DecodeException e) {
            if (!closed) {
                events.accept("connection from " + socket.getRemoteSocketAddress() + " closed: " + e.getMessage());
            }
        } catch (IllegalStateException e) {
            // the event loop has stopped: the node is shutting down or has failed
        } finally {
            if (clientId != 0) {
                clients.remove(clientId);
            }
            if (writer != null) {
                writer.interrupt(); // it may be waiting for a reply that will never come
            }
            accepted.remove(socket);
            Dialer.closeQuietly(socket);
        }
    }

    /** Why a handshake is refused, or empty if it is accepted (design 11.1). */
    private String check(Frames.Handshake hello, boolean peerPort) {
        if (hello.version() != Frames.PROTOCOL_VERSION) {
            return "protocol version " + hello.version() + ", expected " + Frames.PROTOCOL_VERSION;
        }
        if (hello.clusterId() != settings.clusterId()) {
            return "cluster " + Long.toHexString(hello.clusterId()) + " is not this node's cluster "
                    + Long.toHexString(settings.clusterId());
        }
        if (peerPort && !settings.peers().containsKey(hello.nodeId())) {
            return "node " + hello.nodeId() + " is not a peer of node " + settings.selfId();
        }
        if (!peerPort && hello.nodeId() != Frames.Handshake.CLIENT) {
            return "node " + hello.nodeId() + " connected to the client port";
        }
        return "";
    }

    /** A client connection's writer: replies, in order, until the connection ends. */
    private static void write(Socket socket, Outbox outbox) {
        try {
            OutputStream out = new BufferedOutputStream(socket.getOutputStream(), Dialer.BUFFER_BYTES);
            while (true) {
                out.write(outbox.take());
                if (outbox.isEmpty()) {
                    out.flush();
                }
            }
        } catch (IOException | InterruptedException e) {
            Dialer.closeQuietly(socket); // the reader then ends too
        }
    }

    /** Stops listening and closes every connection. Messages still queued are dropped. */
    @Override
    public void close() {
        closed = true;
        for (ServerSocket server : new ServerSocket[] {peerServer, clientServer}) {
            if (server != null) {
                try {
                    server.close();
                } catch (IOException e) {
                    // closing anyway
                }
            }
        }
        peers.values().forEach(Dialer::close);
        accepted.forEach(Dialer::closeQuietly);
        acceptors.forEach(Thread::interrupt);
    }
}
