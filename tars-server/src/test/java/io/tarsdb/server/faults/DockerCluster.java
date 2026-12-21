package io.tarsdb.server.faults;

import io.tarsdb.common.protocol.ReadMode;
import io.tarsdb.server.ClientConfig;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * The local Docker Compose cluster (design 11.8), driven from a test: start it fresh, kill, stop and start
 * nodes, and read each node's status. Every action is a {@code docker compose} command, as an operator would
 * type it.
 */
final class DockerCluster {

    static final int NODES = 3;
    static final long CLUSTER_ID = 0x7a75db0c1d5e2f39L;

    private final Path compose;
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();

    DockerCluster(Path compose) {
        this.compose = compose;
    }

    /** What a client on this machine needs to reach the cluster (deploy/tars.conf). */
    static ClientConfig clientConfig() {
        TreeMap<Integer, InetSocketAddress> clients = new TreeMap<>();
        TreeMap<Integer, InetSocketAddress> status = new TreeMap<>();
        for (int n = 1; n <= NODES; n++) {
            clients.put(n, InetSocketAddress.createUnresolved("localhost", 7100 + n));
            status.put(n, InetSocketAddress.createUnresolved("localhost", 7200 + n));
        }
        return new ClientConfig(CLUSTER_ID, clients, status, ReadMode.READ_INDEX);
    }

    /** A fresh cluster: empty volumes, the image rebuilt from the current jar, and a leader elected. */
    void startFresh() throws Exception {
        compose("down", "--volumes", "--remove-orphans");
        compose("up", "--detach", "--build");
        awaitLeader(Duration.ofSeconds(60));
    }

    void stopAll() throws Exception {
        compose("down", "--volumes", "--remove-orphans");
    }

    /** kill -9 (design 14.3): the process vanishes; nothing is flushed. */
    void kill(int node) throws Exception {
        compose("kill", "--signal", "KILL", "node" + node);
    }

    void killAll() throws Exception {
        List<String> args = new ArrayList<>(List.of("kill", "--signal", "KILL"));
        for (int n = 1; n <= NODES; n++) {
            args.add("node" + n);
        }
        compose(args.toArray(String[]::new));
    }

    /** SIGTERM, then start again: the polite stop (design 11.5). */
    void restart(int node) throws Exception {
        compose("restart", "node" + node);
    }

    void start(int... nodes) throws Exception {
        List<String> args = new ArrayList<>(List.of("start"));
        for (int n : nodes) {
            args.add("node" + n);
        }
        compose(args.toArray(String[]::new));
    }

    /** The node's {@code /status}, or empty if it does not answer. */
    Optional<String> status(int node) {
        try {
            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + (7200 + node) + "/status"))
                            .timeout(Duration.ofSeconds(2))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 ? Optional.of(response.body()) : Optional.empty();
        } catch (IOException e) {
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    boolean isLeader(int node) {
        return status(node).map(s -> s.contains("\"role\":\"LEADER\"")).orElse(false);
    }

    /** The node that says it leads, once one does; a node of an older term may still say so for a while. */
    Optional<Integer> leader() {
        for (int n = 1; n <= NODES; n++) {
            if (isLeader(n)) {
                return Optional.of(n);
            }
        }
        return Optional.empty();
    }

    int awaitLeader(Duration limit) throws InterruptedException {
        long deadline = System.nanoTime() + limit.toNanos();
        while (System.nanoTime() < deadline) {
            Optional<Integer> leader = leader();
            if (leader.isPresent()) {
                return leader.get();
            }
            Thread.sleep(100);
        }
        throw new AssertionError("no leader within " + limit);
    }

    /** Waits until {@code test} holds, or fails after {@code limit}. */
    static void await(String what, Duration limit, java.util.function.BooleanSupplier test)
            throws InterruptedException {
        long deadline = System.nanoTime() + limit.toNanos();
        while (!test.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("not within " + limit + ": " + what);
            }
            Thread.sleep(100);
        }
    }

    /** Writes every container's log to {@code file}: what a failed run leaves for diagnosis. */
    void saveLogs(Path file) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, compose("logs", "--no-color", "--timestamps"));
    }

    private String compose(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("docker", "compose", "--file", compose.toString()));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        byte[] output = process.getInputStream().readAllBytes();
        if (!process.waitFor(5, TimeUnit.MINUTES) || process.exitValue() != 0) {
            throw new IOException(
                    String.join(" ", command) + " failed:\n" + new String(output, StandardCharsets.UTF_8));
        }
        return new String(output, StandardCharsets.UTF_8);
    }
}
