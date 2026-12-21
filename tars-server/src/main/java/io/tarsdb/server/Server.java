package io.tarsdb.server;

import io.tarsdb.common.PlantedBugs;
import io.tarsdb.env.Storage;
import io.tarsdb.envreal.EventLoop;
import io.tarsdb.envreal.RealClock;
import io.tarsdb.envreal.RealEnv;
import io.tarsdb.envreal.RealStorage;
import io.tarsdb.envreal.RealTimers;
import io.tarsdb.envreal.SeededRandom;
import io.tarsdb.envreal.TcpNetwork;
import io.tarsdb.envreal.ThreadTaskRunner;
import io.tarsdb.node.RaftNode;
import io.tarsdb.raft.Role;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * One running node: {@code tars server --config node1.conf} (design 11.4, 11.5, ADR 0053).
 *
 * <p>It puts the real parts together (files, TCP, clock, timers and threads), starts the same {@link RaftNode}
 * the simulator runs, and adds what only a process needs: a lock on the data directory, the node's identity
 * file, health and status endpoints, logs, and a polite stop on {@code SIGTERM}.
 */
public final class Server implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(Server.class);

    /** How often the server looks for role and term changes to log, and for a failed node. */
    private static final long WATCH_NANOS = 20_000_000L;

    /** A polite stop that takes longer than this is cut short; recovery copes, as after kill -9. */
    private static final long SHUTDOWN_MILLIS = 10_000;

    private final ServerConfig config;
    private final Storage.Lock lock;
    private final EventLoop loop;
    private final ThreadTaskRunner tasks;
    private final RealTimers timers;
    private final TcpNetwork network;
    private final RaftNode node;
    private final StatusEndpoint status;
    private final CountDownLatch stopped = new CountDownLatch(1);
    private volatile boolean failed;
    private boolean closed;

    // What the last log line said, so every line carries the node's term and role (design 16.1).
    private volatile long term;
    private volatile Role role = Role.FOLLOWER;
    private volatile Optional<Integer> leader = Optional.empty();

    private Server(ServerConfig config) throws IOException {
        this.config = config;
        // design 11.4, step 1: lock the directory, then check that it is this node's
        Files.createDirectories(config.dataDirectory());
        RealStorage storage = new RealStorage(config.dataDirectory());
        this.lock = storage.lock("LOCK");
        try {
            NodeIdentity.claimOrCheck(storage, config.nodeId(), config.clusterId());
        } catch (IOException | RuntimeException e) {
            lock.close();
            throw e;
        }

        this.loop = new EventLoop("node-" + config.nodeId());
        this.tasks = new ThreadTaskRunner(loop, "worker");
        this.timers = new RealTimers(loop, "timers");
        this.network = new TcpNetwork(
                loop,
                new TcpNetwork.Settings(
                        config.nodeId(),
                        config.clusterId(),
                        config.otherPeers(),
                        new InetSocketAddress(config.peerPort()),
                        new InetSocketAddress(config.clientPort()),
                        TcpNetwork.DEFAULT_OUTBOX_FRAMES),
                this::networkEvent);
        RealEnv env = new RealEnv(new RealClock(), timers, new SeededRandom(), storage, network, tasks);

        // design 11.4, steps 2 to 5: finish an install, open the engine and the log, start as a follower
        log("starting: recovering the engine and the Raft log from " + config.dataDirectory());
        try {
            this.node = loop.call(
                    () -> RaftNode.start(env, config.nodeId(), config.members(), config.node(), PlantedBugs.none()));
        } catch (IOException | RuntimeException e) {
            releaseAfterFailedStart();
            throw e;
        } catch (Exception e) {
            releaseAfterFailedStart();
            throw new IOException(e);
        }
        // design 11.4, step 6: listen only once the node can take what arrives
        try {
            network.start();
            this.status = new StatusEndpoint(config.metricsPort(), loop, node, network);
        } catch (IOException | RuntimeException e) {
            // a port in use: close the recovered node's log and engine (and their locks), then the rest
            network.close();
            CountDownLatch closed = new CountDownLatch(1);
            loop.post(() -> node.shutdown(closed::countDown));
            try {
                closed.await(SHUTDOWN_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            releaseAfterFailedStart();
            throw e;
        }
        loop.post(() -> {
            MDC.put("node", String.valueOf(config.nodeId()));
            timers.schedule(WATCH_NANOS, this::watch);
        });
        log("started: peers on port " + config.peerPort() + ", clients on " + config.clientPort() + ", status on "
                + config.metricsPort() + "; " + config.members().size() + " members");
    }

    /**
     * Recovery failed (a damaged file, a full disk): release the threads and the lock, or a process that should
     * exit with an error would wait on its threads instead.
     */
    private void releaseAfterFailedStart() {
        timers.close();
        tasks.close();
        loop.close();
        try {
            lock.close();
        } catch (IOException e) {
            LOG.warn("could not release the lock: {}", e.toString());
        }
    }

    /** Starts a node from its configuration. */
    public static Server start(ServerConfig config) throws IOException {
        return new Server(config);
    }

    /** On the event loop: log role, term and leader changes (design 16.1); notice a failed node. */
    private void watch() {
        Optional<Exception> failure = node.failure();
        if (failure.isPresent()) {
            failed = true;
            LOG.error(
                    "node stopped after a failure (design 7.7): {}",
                    failure.get().toString());
            stopped.countDown();
            return;
        }
        if (node.term() != term || node.role() != role || !node.leaderId().equals(leader)) {
            term = node.term();
            role = node.role();
            leader = node.leaderId();
            MDC.put("term", String.valueOf(term));
            MDC.put("role", role.toString());
            LOG.info(
                    "now {} in term {}, leader {}",
                    role,
                    term,
                    leader.map(String::valueOf).orElse("unknown"));
        }
        timers.schedule(WATCH_NANOS, this::watch);
    }

    private void networkEvent(String event) {
        log(event);
    }

    /** A log line from any thread, carrying the node's last known term and role. */
    private void log(String message) {
        MDC.put("node", String.valueOf(config.nodeId()));
        MDC.put("term", String.valueOf(term));
        MDC.put("role", role.toString());
        LOG.info(message);
    }

    /** Blocks until the node fails or the server is stopped; true if it failed. */
    public boolean awaitStop() throws InterruptedException {
        stopped.await();
        return failed;
    }

    /** The node's client port, as bound. */
    public int clientPort() {
        return network.clientPort();
    }

    /** The status port, as bound. */
    public int statusPort() {
        return status.port();
    }

    /**
     * A polite stop (design 11.5): the node finishes its log and flushes its engine, then everything closes.
     * Safe to call twice, and from a shutdown hook.
     */
    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        log("stopping");
        CountDownLatch done = new CountDownLatch(1);
        try {
            loop.post(() -> node.shutdown(done::countDown));
            if (!done.await(SHUTDOWN_MILLIS, TimeUnit.MILLISECONDS)) {
                log("the polite stop took too long; stopping anyway (recovery will replay the log)");
            }
        } catch (IllegalStateException e) {
            // the event loop already stopped after a failure
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        status.close();
        network.close();
        timers.close();
        tasks.close();
        try {
            loop.close();
        } catch (IllegalStateException e) {
            LOG.error("the event loop had stopped after an error", e);
        }
        try {
            lock.close();
        } catch (IOException e) {
            // the process is ending; the operating system releases the lock
        }
        log("stopped");
        stopped.countDown();
    }
}
