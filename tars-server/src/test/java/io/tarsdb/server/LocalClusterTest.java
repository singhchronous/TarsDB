package io.tarsdb.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.client.TarsClient;
import io.tarsdb.client.TarsClient.Outcome;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.protocol.ReadMode;
import io.tarsdb.common.protocol.Result;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.Properties;
import java.util.Random;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Three real servers in this JVM, on real sockets and real files (design 11): elections, writes and reads
 * through the client library, a stopped leader, a restart from disk, and the status endpoint.
 */
class LocalClusterTest {

    private static final long CLUSTER = 0x7a75db0c1d5e2f39L;

    @TempDir
    Path data;

    private final int[] peerPorts = new int[4];
    private final int[] clientPorts = new int[4];
    private final int[] statusPorts = new int[4];
    private final Server[] servers = new Server[4];
    private final HttpClient http = HttpClient.newHttpClient();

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

    private ServerConfig config(int id) throws Exception {
        StringBuilder peers = new StringBuilder();
        for (int n = 1; n <= 3; n++) {
            peers.append(n == 1 ? "" : ",").append(n).append("=localhost:").append(peerPorts[n]);
        }
        Properties p = new Properties();
        p.setProperty("node.id", String.valueOf(id));
        p.setProperty("cluster.id", Long.toHexString(CLUSTER));
        p.setProperty("cluster.peers", peers.toString());
        p.setProperty("data.dir", data.resolve("node" + id).toString());
        p.setProperty("listen.peer", String.valueOf(peerPorts[id]));
        p.setProperty("listen.client", String.valueOf(clientPorts[id]));
        p.setProperty("listen.metrics", String.valueOf(statusPorts[id]));
        p.setProperty("engine.memtableBytes", String.valueOf(64 << 10));
        return ServerConfig.parse(p);
    }

    private ClientConfig clientConfig() {
        TreeMap<Integer, InetSocketAddress> clients = new TreeMap<>();
        TreeMap<Integer, InetSocketAddress> status = new TreeMap<>();
        for (int n = 1; n <= 3; n++) {
            clients.put(n, InetSocketAddress.createUnresolved("localhost", clientPorts[n]));
            status.put(n, InetSocketAddress.createUnresolved("localhost", statusPorts[n]));
        }
        return new ClientConfig(CLUSTER, clients, status, ReadMode.READ_INDEX);
    }

    private void startAll() throws Exception {
        for (int n = 1; n <= 3; n++) {
            peerPorts[n] = freePort();
            clientPorts[n] = freePort();
            statusPorts[n] = freePort();
        }
        for (int n = 1; n <= 3; n++) {
            servers[n] = Server.start(config(n));
        }
    }

    @AfterEach
    void stopAll() {
        for (Server server : servers) {
            if (server != null) {
                server.close();
            }
        }
    }

    private String status(int node) throws Exception {
        return http.send(
                        HttpRequest.newBuilder(URI.create("http://localhost:" + statusPorts[node] + "/status"))
                                .timeout(Duration.ofSeconds(2))
                                .build(),
                        HttpResponse.BodyHandlers.ofString())
                .body();
    }

    /** The node that says it leads, once one does. */
    private int leader() throws Exception {
        for (int attempt = 0; attempt < 200; attempt++) {
            for (int n = 1; n <= 3; n++) {
                if (servers[n] != null && status(n).contains("\"role\":\"LEADER\"")) {
                    return n;
                }
            }
            Thread.sleep(50);
        }
        throw new AssertionError("no leader within 10 s");
    }

    private static Bytes b(String text) {
        return Bytes.ofUtf8(text);
    }

    @Test
    void aClusterServesWritesAndReadsAndSurvivesItsLeaderStoppingAndRestarting() throws Exception {
        startAll();
        try (RealClient client = new RealClient(clientConfig(), TarsClient.Options.defaults())) {
            assertEquals(new Outcome.Done(Result.Ok.EMPTY), client.put(b("k"), b("v1")));
            assertEquals(new Outcome.Done(new Result.Ok(Optional.of(b("v1")))), client.get(b("k")));
            assertEquals(
                    new Outcome.Done(new Result.CasFailed(Optional.of(b("v1")))),
                    client.compareAndSet(b("k"), Optional.of(b("wrong")), b("v2")));

            int leader = leader();
            servers[leader].close();
            servers[leader] = null;
            assertEquals(new Outcome.Done(Result.Ok.EMPTY), client.put(b("k"), b("v2")), "two of three still commit");

            servers[leader] = Server.start(config(leader)); // from its own disk
            assertEquals(new Outcome.Done(new Result.Ok(Optional.of(b("v2")))), client.get(b("k")));
            for (int attempt = 0;
                    attempt < 200 && !status(leader).contains("\"appliedIndex\":" + appliedOfLeader());
                    attempt++) {
                Thread.sleep(50);
            }
            assertTrue(
                    status(leader).contains("\"appliedIndex\":" + appliedOfLeader()), "the restarted node caught up");
        }
    }

    private String appliedOfLeader() throws Exception {
        String s = status(leader());
        int at = s.indexOf("\"appliedIndex\":") + "\"appliedIndex\":".length();
        return s.substring(at, s.indexOf(',', at));
    }

    @Test
    void theMetricsPageCountsWhatHappened() throws Exception {
        startAll();
        try (RealClient client = new RealClient(clientConfig(), TarsClient.Options.defaults())) {
            for (int i = 0; i < 5; i++) {
                client.put(b("k" + i), b("v"));
            }
            client.get(b("k0"));
        }
        int leader = leader();
        String page = http.send(
                        HttpRequest.newBuilder(URI.create("http://localhost:" + statusPorts[leader] + "/metrics"))
                                .build(),
                        HttpResponse.BodyHandlers.ofString())
                .body();
        String node = "node=\"" + leader + "\"";
        assertTrue(page.contains("tars_raft_role{" + node + ",role=\"leader\"} 1"), page);
        assertTrue(page.contains("tars_requests_total{" + node + ",op=\"put\",result=\"ok\"} 5"), page);
        assertTrue(page.contains("tars_request_seconds_count{" + node + ",op=\"put\"} 5"), page);
        assertTrue(page.contains("tars_read_wait_seconds_count{" + node + ",mode=\"read_index\"} 1"), page);
        assertTrue(page.contains("# TYPE tars_log_flush_seconds histogram"), page);
        assertTrue(page.contains("tars_raft_follower_lag{" + node + ",peer="), page);
        assertTrue(page.contains("tars_net_sent_total{" + node + ",peer="), page);
        assertTrue(page.contains("tars_jvm_memory_used_bytes{" + node + ",area=\"heap\"}"), page);
    }

    @Test
    void theStatusEndpointsAnswer() throws Exception {
        startAll();
        int leader = leader();
        String status = status(leader);
        assertTrue(status.startsWith("{\"node\":" + leader + ",\"role\":\"LEADER\""), status);
        HttpResponse<String> health = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + statusPorts[leader] + "/healthz"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, health.statusCode());
    }

    @Test
    void aNodeThatCannotTakeItsPortReleasesItsDirectory() throws Exception {
        startAll();
        servers[3].close();
        servers[3] = null;
        try (ServerSocket taken = new ServerSocket(clientPorts[3])) {
            assertTrue(taken.isBound());
            IOException e = assertThrows(IOException.class, () -> Server.start(config(3)));
            assertTrue(e.getMessage().contains("Address already in use"), e.getMessage());
        }
        servers[3] = Server.start(config(3)); // the lock was released: the directory can be used again
    }

    @Test
    void aNodeRefusesADataDirectoryThatIsAnothersAndALockedOne() throws Exception {
        startAll();
        ServerConfig node2OnNode1sDirectory = new ServerConfig(
                2,
                CLUSTER,
                config(2).peers(),
                config(1).dataDirectory(),
                0,
                0,
                0,
                config(2).node());
        IOException locked = assertThrows(IOException.class, () -> Server.start(node2OnNode1sDirectory));
        assertTrue(locked.getMessage().contains("locked"), locked.getMessage());

        servers[1].close();
        servers[1] = null;
        IOException other = assertThrows(IOException.class, () -> Server.start(node2OnNode1sDirectory));
        assertInstanceOf(NodeIdentity.MismatchException.class, other);
    }
}
