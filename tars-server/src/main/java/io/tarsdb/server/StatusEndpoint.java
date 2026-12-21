package io.tarsdb.server;

import static io.tarsdb.common.metrics.PrometheusText.Type.COUNTER;
import static io.tarsdb.common.metrics.PrometheusText.Type.GAUGE;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.tarsdb.common.metrics.PrometheusText;
import io.tarsdb.envreal.EventLoop;
import io.tarsdb.envreal.TcpNetwork;
import io.tarsdb.node.RaftNode;
import io.tarsdb.raft.Role;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Health and status over HTTP on the metrics port (design 16.3, ADR 0053):
 *
 * <ul>
 *   <li>{@code /healthz}: 200 if the process is up and its event loop answers within a second.
 *   <li>{@code /readyz}: 200 if the node knows a leader and has applied up to its commit index.
 *   <li>{@code /status}: one JSON object: role, term, leader, commit, applied and log positions. {@code tars
 *       status} reads it from every node.
 *   <li>{@code /metrics}: every counter, gauge and histogram in the Prometheus text format (design 16.2).
 * </ul>
 *
 * <p>Every answer is read on the event loop, the only thread that may touch the node (design 5.5).
 */
final class StatusEndpoint implements AutoCloseable {

    /** What {@code /status} reports. */
    record Status(
            int node,
            Role role,
            long term,
            Optional<Integer> leader,
            long commitIndex,
            long appliedIndex,
            long lastIndex,
            long snapshotIndex,
            Optional<String> failure) {

        static Status of(RaftNode node) {
            return new Status(
                    node.id(),
                    node.role(),
                    node.term(),
                    node.leaderId(),
                    node.commitIndex(),
                    node.appliedIndex(),
                    node.lastIndex(),
                    node.snapshotIndex(),
                    node.failure().map(e -> String.valueOf(e.getMessage())));
        }

        boolean ready() {
            return failure.isEmpty() && leader.isPresent() && appliedIndex >= commitIndex;
        }

        String toJson() {
            return "{\"node\":" + node + ",\"role\":\"" + role + "\",\"term\":" + term + ",\"leader\":"
                    + leader.map(String::valueOf).orElse("null") + ",\"commitIndex\":" + commitIndex
                    + ",\"appliedIndex\":" + appliedIndex + ",\"lastIndex\":" + lastIndex + ",\"snapshotIndex\":"
                    + snapshotIndex + ",\"failure\":"
                    + failure.map(StatusEndpoint::quote).orElse("null") + "}";
        }
    }

    private static final long LOOP_TIMEOUT_MILLIS = 1_000;

    private final HttpServer server;
    private final EventLoop loop;
    private final RaftNode node;
    private final TcpNetwork network;
    private final JvmMetrics jvm = new JvmMetrics();

    StatusEndpoint(int port, EventLoop loop, RaftNode node, TcpNetwork network) throws IOException {
        this.loop = loop;
        this.node = node;
        this.network = network;
        this.server = HttpServer.create(new InetSocketAddress(port), 16);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/healthz", exchange -> {
            Optional<Status> status = status();
            answer(exchange, status.isPresent() ? 200 : 503, status.isPresent() ? "ok\n" : "event loop stuck\n");
        });
        server.createContext("/readyz", exchange -> {
            boolean ready = status().map(Status::ready).orElse(false);
            answer(exchange, ready ? 200 : 503, ready ? "ready\n" : "not ready\n");
        });
        server.createContext("/status", exchange -> {
            Optional<Status> status = status();
            answer(
                    exchange,
                    status.isPresent() ? 200 : 503,
                    status.map(Status::toJson).orElse("{}") + "\n");
        });
        server.createContext("/metrics", exchange -> {
            Optional<String> page = metrics();
            exchange.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4; charset=utf-8");
            answer(exchange, page.isPresent() ? 200 : 503, page.orElse("event loop stuck\n"));
        });
        server.start();
    }

    /**
     * The metrics page (design 16.2, ADR 0055): the node's part read on its event loop, so Raft, log, engine
     * and request figures are from one moment; then the network's and the JVM's, which keep their own.
     */
    private Optional<String> metrics() {
        CompletableFuture<PrometheusText> result = new CompletableFuture<>();
        try {
            loop.post(() -> {
                PrometheusText text = new PrometheusText("node", String.valueOf(node.id()));
                node.writeMetrics(text);
                result.complete(text);
            });
            PrometheusText text = result.get(LOOP_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
            writeNetwork(text);
            jvm.write(text);
            return Optional.of(text.toString());
        } catch (IllegalStateException | ExecutionException | TimeoutException e) {
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    private void writeNetwork(PrometheusText out) {
        List<TcpNetwork.PeerStats> peers = network.peerStats();
        out.family("tars_net_sent_total", COUNTER, "Frames written to each peer.");
        peers.forEach(p -> out.sample("tars_net_sent_total", p.sent(), "peer", String.valueOf(p.peer())));
        out.family("tars_net_sent_bytes_total", COUNTER, "Bytes of frames written to each peer.");
        peers.forEach(p -> out.sample("tars_net_sent_bytes_total", p.sentBytes(), "peer", String.valueOf(p.peer())));
        out.family("tars_net_received_total", COUNTER, "Frames received from each peer.");
        peers.forEach(p -> out.sample("tars_net_received_total", p.received(), "peer", String.valueOf(p.peer())));
        out.family("tars_net_dropped_total", COUNTER, "Frames dropped from a full outbox, per peer (design 11.2).");
        peers.forEach(p -> out.sample("tars_net_dropped_total", p.dropped(), "peer", String.valueOf(p.peer())));
        out.family("tars_net_connects_total", COUNTER, "Connections made to each peer; above 1, reconnects.");
        peers.forEach(p -> out.sample("tars_net_connects_total", p.connects(), "peer", String.valueOf(p.peer())));
        out.family("tars_net_queued", GAUGE, "Frames waiting in each peer's outbox now.");
        peers.forEach(p -> out.sample("tars_net_queued", p.queued(), "peer", String.valueOf(p.peer())));
        out.single("tars_net_client_connections", GAUGE, "Client connections open now.", network.clientConnections());
    }

    int port() {
        return server.getAddress().getPort();
    }

    /** The node's status, read on its event loop; empty if the loop does not answer in time. */
    private Optional<Status> status() {
        CompletableFuture<Status> result = new CompletableFuture<>();
        try {
            loop.post(() -> result.complete(Status.of(node)));
            return Optional.of(result.get(LOOP_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
        } catch (IllegalStateException | ExecutionException | TimeoutException e) {
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    private static void answer(HttpExchange exchange, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", body.startsWith("{") ? "application/json" : "text/plain");
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    static String quote(String text) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : text.toCharArray()) {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
