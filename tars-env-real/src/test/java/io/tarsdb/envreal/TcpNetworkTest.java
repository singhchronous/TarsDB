package io.tarsdb.envreal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.env.Network.Endpoint;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Messages cross real TCP between nodes and clients; strangers are refused (design 11.1, 11.2). */
class TcpNetworkTest {

    private static final long CLUSTER = 0x7a75_dbL;

    /** What one side received, and from whom. */
    private record Received(Endpoint from, byte[] message) {}

    /** Ports already handed out in this JVM, so two picks never return the same one. */
    private static final TreeSet<Integer> PICKED = new TreeSet<>();

    /**
     * A port nothing listens on, picked below 32768. A port the kernel hands out for port 0 comes from its
     * ephemeral range, which is also where outgoing connections take their local ports: once one node dials
     * its peers, a connection can take a port picked for another node before that node binds it (seen on
     * CI as "Address already in use"). Below the common ephemeral ranges (Linux 32768-60999, macOS
     * 49152-65535) only another listener can collide, and the bind below checks for one.
     */
    private static synchronized int freePort() throws IOException {
        Random random = new Random();
        for (int attempt = 0; attempt < 1000; attempt++) {
            int port = 20_000 + random.nextInt(12_000);
            if (PICKED.contains(port)) {
                continue;
            }
            try (ServerSocket socket = new ServerSocket(port)) {
                PICKED.add(port);
                return socket.getLocalPort();
            } catch (IOException taken) {
                // something listens there: try another
            }
        }
        throw new IOException("no free port below 32768");
    }

    private static InetSocketAddress local(int port) {
        return new InetSocketAddress(InetAddress.getLoopbackAddress(), port);
    }

    private static TcpNetwork node(
            EventLoop loop, int id, int peerPort, int clientPort, Map<Integer, InetSocketAddress> peers) {
        return new TcpNetwork(
                loop, new TcpNetwork.Settings(id, CLUSTER, peers, local(peerPort), local(clientPort), 16), event -> {});
    }

    @Test
    void nodesExchangeMessagesAndAClientGetsItsReply() throws Exception {
        int p1 = freePort();
        int p2 = freePort();
        int c2 = freePort();
        BlockingQueue<Received> at2 = new LinkedBlockingQueue<>();
        BlockingQueue<Received> atClient = new LinkedBlockingQueue<>();
        try (EventLoop loop1 = new EventLoop("n1");
                EventLoop loop2 = new EventLoop("n2");
                EventLoop clientLoop = new EventLoop("client");
                TcpNetwork n1 = node(loop1, 1, p1, freePort(), Map.of(2, local(p2)));
                TcpNetwork n2 = node(loop2, 2, p2, c2, Map.of(1, local(p1)));
                TcpClientNetwork client = new TcpClientNetwork(clientLoop, Map.of(2, local(c2)), CLUSTER, e -> {})) {
            n2.setReceiver((from, message) -> {
                at2.add(new Received(from, message));
                if (from instanceof Endpoint.Client) {
                    n2.send(from, new byte[] {42}); // answer on the same connection
                }
            });
            client.setReceiver((from, message) -> atClient.add(new Received(from, message)));
            n1.start();
            n2.start();

            loop1.post(() -> n1.send(new Endpoint.Node(2), new byte[] {1, 2, 3}));
            Received fromPeer = at2.poll(10, TimeUnit.SECONDS);
            assertEquals(new Endpoint.Node(1), fromPeer.from());
            assertArrayEquals(new byte[] {1, 2, 3}, fromPeer.message());

            clientLoop.post(() -> client.send(new Endpoint.Node(2), new byte[] {7}));
            Received request = at2.poll(10, TimeUnit.SECONDS);
            assertTrue(request.from() instanceof Endpoint.Client, "a client is named by its connection");
            Received reply = atClient.poll(10, TimeUnit.SECONDS);
            assertEquals(new Endpoint.Node(2), reply.from());
            assertArrayEquals(new byte[] {42}, reply.message());
        }
    }

    @Test
    void aClientOfAnotherClusterIsRefused() throws Exception {
        int c1 = freePort();
        BlockingQueue<Received> at1 = new LinkedBlockingQueue<>();
        try (EventLoop loop = new EventLoop("n1");
                EventLoop clientLoop = new EventLoop("client");
                TcpNetwork n1 = node(loop, 1, freePort(), c1, Map.of());
                TcpClientNetwork stranger = new TcpClientNetwork(clientLoop, Map.of(1, local(c1)), 999, e -> {})) {
            n1.setReceiver((from, message) -> at1.add(new Received(from, message)));
            n1.start();
            clientLoop.post(() -> stranger.send(new Endpoint.Node(1), new byte[] {1}));
            assertNull(at1.poll(1, TimeUnit.SECONDS), "a message from another cluster must never arrive");
        }
    }

    @Test
    void aPeerThatRestartsIsReachedAgain() throws Exception {
        int p1 = freePort();
        int p2 = freePort();
        int c2 = freePort();
        BlockingQueue<Received> at2 = new LinkedBlockingQueue<>();
        try (EventLoop loop1 = new EventLoop("n1");
                EventLoop loop2 = new EventLoop("n2");
                TcpNetwork n1 = node(loop1, 1, p1, freePort(), Map.of(2, local(p2)))) {
            n1.start();
            TcpNetwork first = node(loop2, 2, p2, c2, Map.of(1, local(p1)));
            first.setReceiver((from, message) -> at2.add(new Received(from, message)));
            first.start();
            loop1.post(() -> n1.send(new Endpoint.Node(2), new byte[] {1}));
            assertArrayEquals(new byte[] {1}, at2.poll(10, TimeUnit.SECONDS).message());
            first.close();

            try (TcpNetwork second = node(loop2, 2, p2, c2, Map.of(1, local(p1)))) {
                second.setReceiver((from, message) -> at2.add(new Received(from, message)));
                second.start();
                // Raft would resend, so the test does too: a frame written into the dead connection is lost.
                Received again = null;
                for (int i = 0; i < 100 && again == null; i++) {
                    loop1.post(() -> n1.send(new Endpoint.Node(2), new byte[] {2}));
                    again = at2.poll(100, TimeUnit.MILLISECONDS);
                }
                assertArrayEquals(new byte[] {2}, again.message());
            }
        }
    }
}
