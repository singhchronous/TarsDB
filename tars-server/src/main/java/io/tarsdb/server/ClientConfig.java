package io.tarsdb.server;

import io.tarsdb.common.protocol.ReadMode;
import java.io.IOException;
import java.io.Reader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * What the {@code tars} client commands need to find a cluster (ADR 0053): its id, each node's client
 * address, and each node's status address. Java properties, like the server's file:
 *
 * <pre>
 *   cluster.id=7a75db0c1d5e2f39
 *   cluster.clients=1=localhost:7101,2=localhost:7102,3=localhost:7103
 *   cluster.status=1=localhost:7201,2=localhost:7202,3=localhost:7203
 *   read.mode=READ_INDEX
 * </pre>
 *
 * @param readMode how {@code get} reads (design 9.4, 11.6: {@code read.mode}); READ_INDEX by default
 */
public record ClientConfig(
        long clusterId,
        Map<Integer, InetSocketAddress> clients,
        Map<Integer, InetSocketAddress> status,
        ReadMode readMode) {

    public ClientConfig {
        clients = new TreeMap<>(clients);
        status = new TreeMap<>(status);
    }

    /** Reads and checks a client configuration file. */
    public static ClientConfig read(Path file) throws IOException, ServerConfig.ConfigException {
        Properties p = new Properties();
        try (Reader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            p.load(in);
        }
        TreeSet<String> unknown = new TreeSet<>(p.stringPropertyNames());
        unknown.removeAll(java.util.List.of("cluster.id", "cluster.clients", "cluster.status", "read.mode"));
        if (!unknown.isEmpty()) {
            throw new ServerConfig.ConfigException("unknown settings: " + String.join(", ", unknown));
        }
        ReadMode mode;
        try {
            mode = ReadMode.valueOf(p.getProperty("read.mode", "READ_INDEX").trim());
        } catch (IllegalArgumentException e) {
            throw new ServerConfig.ConfigException("read.mode must be one of READ_INDEX, LEASE, UNSAFE_LOCAL, STALE");
        }
        return new ClientConfig(
                ServerConfig.hex(ServerConfig.required(p, "cluster.id"), "cluster.id"),
                ServerConfig.addresses(ServerConfig.required(p, "cluster.clients"), "cluster.clients"),
                ServerConfig.addresses(ServerConfig.required(p, "cluster.status"), "cluster.status"),
                mode);
    }
}
