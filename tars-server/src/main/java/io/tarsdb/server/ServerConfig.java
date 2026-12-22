package io.tarsdb.server;

import io.tarsdb.node.RaftNode;
import io.tarsdb.raft.RaftOptions;
import io.tarsdb.storage.LsmEngine;
import java.io.IOException;
import java.io.Reader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * A node's configuration file (design 11.6, ADR 0053): Java properties, one {@code name=value} per line.
 *
 * <pre>
 *   node.id=1
 *   cluster.id=7a75db0c1d5e2f39
 *   cluster.peers=1=node1:7001,2=node2:7001,3=node3:7001
 *   data.dir=/var/lib/tars
 * </pre>
 *
 * <p>The four above are required; everything else has the design's default. {@code cluster.peers} lists every
 * node, this one included, as {@code id=host:port} of its peer port. An unknown setting is an error, so a
 * misspelt one is caught at startup instead of being silently ignored.
 *
 * @param nodeId this node, 1 to N
 * @param clusterId the cluster's random 64-bit id, written in hex
 * @param peers every node's peer address, this one's included
 * @param dataDirectory where the node keeps its files (design 11.3)
 * @param peerPort design 11.6: {@code listen.peer}
 * @param clientPort {@code listen.client}
 * @param metricsPort {@code listen.metrics}: health and status (design 16.3)
 * @param node the Raft, log and engine settings
 */
public record ServerConfig(
        int nodeId,
        long clusterId,
        Map<Integer, InetSocketAddress> peers,
        Path dataDirectory,
        int peerPort,
        int clientPort,
        int metricsPort,
        RaftNode.Options node) {

    /** A setting that is missing, malformed or unknown. */
    public static final class ConfigException extends Exception {
        private static final long serialVersionUID = 1L;

        public ConfigException(String message) {
            super(message);
        }
    }

    private static final List<String> KNOWN = List.of(
            "node.id",
            "cluster.id",
            "cluster.peers",
            "data.dir",
            "listen.peer",
            "listen.client",
            "listen.metrics",
            "raft.heartbeatTicks",
            "raft.electionTicks",
            "raft.maxBatchBytes",
            "raft.logRetention",
            "raft.segmentBytes",
            "raft.preallocateBytes",
            "raft.groupCommit",
            "engine.memtableBytes",
            "engine.blockCacheBytes",
            "engine.blockBytes");

    public ServerConfig {
        peers = new TreeMap<>(peers);
    }

    /** Every member's id, this node's included. */
    public List<Integer> members() {
        return new ArrayList<>(peers.keySet());
    }

    /** The other nodes' peer addresses. */
    public Map<Integer, InetSocketAddress> otherPeers() {
        TreeMap<Integer, InetSocketAddress> others = new TreeMap<>(peers);
        others.remove(nodeId);
        return others;
    }

    /** Reads and checks a configuration file. */
    public static ServerConfig read(Path file) throws IOException, ConfigException {
        Properties properties = new Properties();
        try (Reader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(in);
        }
        return parse(properties);
    }

    static ServerConfig parse(Properties p) throws ConfigException {
        TreeSet<String> unknown = new TreeSet<>(p.stringPropertyNames());
        KNOWN.forEach(unknown::remove);
        if (!unknown.isEmpty()) {
            throw new ConfigException("unknown settings: " + String.join(", ", unknown));
        }
        int nodeId = (int) number(p, "node.id", -1, 1, 255);
        long clusterId = hex(required(p, "cluster.id"), "cluster.id");
        Map<Integer, InetSocketAddress> peers = addresses(required(p, "cluster.peers"), "cluster.peers");
        if (!peers.containsKey(nodeId)) {
            throw new ConfigException("cluster.peers does not list this node, " + nodeId);
        }
        Path data = Path.of(required(p, "data.dir"));

        RaftOptions defaults = RaftOptions.defaults();
        int heartbeat = (int) number(p, "raft.heartbeatTicks", defaults.heartbeatTicks(), 1, 1_000);
        int[] election = range(p, "raft.electionTicks", defaults.electionTicksMin(), defaults.electionTicksMax());
        long batch = number(p, "raft.maxBatchBytes", defaults.maxBatchBytes(), 1, 2L << 20);
        RaftOptions raft;
        try {
            raft = new RaftOptions(heartbeat, election[0], election[1], batch);
        } catch (IllegalArgumentException e) {
            throw new ConfigException("raft settings: " + e.getMessage());
        }

        RaftNode.Options d = RaftNode.Options.defaults();
        LsmEngine.Options e = d.engine();
        LsmEngine.Options engine = new LsmEngine.Options(
                e.directory(),
                e.logSegmentBytes(),
                number(p, "engine.memtableBytes", e.memtableBytes(), 64 << 10, 1L << 30),
                (int) number(p, "engine.blockBytes", e.blockBytes(), 512, 1 << 20),
                number(p, "engine.blockCacheBytes", e.blockCacheBytes(), 0, 1L << 40),
                e.tableCacheFiles(),
                e.manifestBytes(),
                e.compaction(),
                e.writeAheadLog());
        RaftNode.Options node = new RaftNode.Options(
                raft,
                engine,
                d.maxSessions(),
                number(p, "raft.logRetention", d.logRetention(), 0, Long.MAX_VALUE),
                number(p, "raft.segmentBytes", d.logSegmentBytes(), 4 << 10, 1L << 30),
                d.snapshotChunkBytes(),
                (int) number(p, "raft.preallocateBytes", d.logPreallocateBytes(), 0, 64L << 20), // ADR 0060
                bool(p, "raft.groupCommit", d.logGroupCommit())); // ADR 0061

        return new ServerConfig(
                nodeId,
                clusterId,
                peers,
                data,
                (int) number(p, "listen.peer", 7001, 0, 65535),
                (int) number(p, "listen.client", 7101, 0, 65535),
                (int) number(p, "listen.metrics", 7201, 0, 65535),
                node);
    }

    static String required(Properties p, String name) throws ConfigException {
        String value = p.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new ConfigException(name + " is required");
        }
        return value.trim();
    }

    static long hex(String value, String name) throws ConfigException {
        try {
            return Long.parseUnsignedLong(value, 16);
        } catch (NumberFormatException e) {
            throw new ConfigException(name + " must be up to 16 hex digits: " + value);
        }
    }

    private static boolean bool(Properties p, String name, boolean fallback) throws ConfigException {
        String value = p.getProperty(name);
        if (value == null) {
            return fallback;
        }
        return switch (value.trim()) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new ConfigException(name + " must be true or false: " + value);
        };
    }

    private static long number(Properties p, String name, long fallback, long min, long max) throws ConfigException {
        String value = p.getProperty(name);
        if (value == null) {
            if (fallback < min) {
                throw new ConfigException(name + " is required");
            }
            return fallback;
        }
        try {
            long n = Long.parseLong(value.trim());
            if (n < min || n > max) {
                throw new ConfigException(name + " must be from " + min + " to " + max + ": " + n);
            }
            return n;
        } catch (NumberFormatException e) {
            throw new ConfigException(name + " is not a number: " + value);
        }
    }

    /** {@code 50-100}: an election timeout drawn from this range of ticks (design 8.2). */
    private static int[] range(Properties p, String name, int min, int max) throws ConfigException {
        String value = p.getProperty(name);
        if (value == null) {
            return new int[] {min, max};
        }
        String[] parts = value.trim().split("-");
        try {
            if (parts.length != 2) {
                throw new NumberFormatException();
            }
            return new int[] {Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim())};
        } catch (NumberFormatException e) {
            throw new ConfigException(name + " must be a range such as 50-100: " + value);
        }
    }

    /** {@code 1=host:port,2=host:port}: addresses by node id. */
    static Map<Integer, InetSocketAddress> addresses(String value, String name) throws ConfigException {
        TreeMap<Integer, InetSocketAddress> result = new TreeMap<>();
        for (String item : value.split(",")) {
            String[] idAndAddress = item.trim().split("=", 2);
            int colon = idAndAddress.length == 2 ? idAndAddress[1].lastIndexOf(':') : -1;
            if (colon < 1) {
                throw new ConfigException(name + ": expected id=host:port, got " + item.trim());
            }
            try {
                int id = Integer.parseInt(idAndAddress[0].trim());
                String host = idAndAddress[1].substring(0, colon).trim();
                int port = Integer.parseInt(idAndAddress[1].substring(colon + 1).trim());
                if (id < 1 || port < 1 || port > 65535) {
                    throw new NumberFormatException();
                }
                if (result.put(id, InetSocketAddress.createUnresolved(host, port)) != null) {
                    throw new ConfigException(name + ": node " + id + " is listed twice");
                }
            } catch (NumberFormatException e) {
                throw new ConfigException(name + ": bad id or port in " + item.trim());
            }
        }
        return result;
    }
}
