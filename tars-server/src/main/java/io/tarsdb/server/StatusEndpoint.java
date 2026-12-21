package io.tarsdb.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.tarsdb.envreal.EventLoop;
import io.tarsdb.node.RaftNode;
import io.tarsdb.raft.Role;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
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

    StatusEndpoint(int port, EventLoop loop, RaftNode node) throws IOException {
        this.loop = loop;
        this.node = node;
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
        server.start();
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
