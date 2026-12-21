package io.tarsdb.server.faults;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.tarsdb.check.LinearizabilityChecker;
import io.tarsdb.check.Operation;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * The real-process fault tests (design 14.3, ADR 0054): three real servers in Docker, attacked from outside
 * while clients run, and judged by the simulator's linearizability checker on real time.
 *
 * <p>They are slow and not reproducible, a cross-check on the simulator rather than a replacement. They run
 * only when asked: {@code deploy/fault-tests.sh}, which builds the jar first, or nightly in CI. Docker must be
 * running.
 */
@Tag("real-process")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RealProcessFaultTest {

    private static final Path COMPOSE =
            Path.of("..", "deploy", "compose.yaml").toAbsolutePath().normalize();
    private static final int CLIENTS = 5;
    private static final int KEYS = 5;
    private static final long CHECK_STEPS = 50_000_000L;

    private final DockerCluster cluster = new DockerCluster(COMPOSE);
    private final Toxiproxy toxiproxy = new Toxiproxy();

    @BeforeEach
    void freshCluster() throws Exception {
        cluster.startFresh();
    }

    /** Each test's container logs, kept by the nightly job if it fails. */
    @AfterEach
    void saveLogs(TestInfo test) throws Exception {
        String name = test.getTestMethod().orElseThrow().getName();
        cluster.saveLogs(Path.of("target", "real-process-logs", name + ".log"));
    }

    @AfterAll
    static void tearDown() throws Exception {
        new DockerCluster(COMPOSE).stopAll();
    }

    /** Every acknowledged write present, every answer explained by one order of the operations (design 13.2). */
    private static void assertLinearizable(List<Operation> history, List<Operation> finalReads) {
        List<Operation> all = new ArrayList<>(history);
        all.addAll(finalReads);
        switch (LinearizabilityChecker.check(all, CHECK_STEPS)) {
            case LinearizabilityChecker.Verdict.Linearizable _ -> {}
            case LinearizabilityChecker.Verdict.NotLinearizable bad -> {
                StringBuilder report = new StringBuilder("not linearizable for key " + bad.key() + ":\n");
                LinearizabilityChecker.shrink(bad.operations(), CHECK_STEPS)
                        .forEach(op -> report.append("  ").append(op).append('\n'));
                fail(report.toString());
            }
            case LinearizabilityChecker.Verdict.Unknown unknown ->
                fail("the check ran out of steps on " + unknown.key());
        }
    }

    private static long definite(List<Operation> history) {
        return history.stream().filter(op -> !op.isIndeterminate()).count();
    }

    @Test
    @Order(1)
    void leaderKill() throws Exception {
        // design 14.3: kill -9 the leader every few seconds during load
        RealWorkload load = new RealWorkload(DockerCluster.clientConfig(), KEYS);
        load.start(CLIENTS, 1);
        for (int round = 0; round < 5; round++) {
            Thread.sleep(3_000);
            int leader = cluster.awaitLeader(Duration.ofSeconds(20));
            cluster.kill(leader);
            Thread.sleep(2_000);
            cluster.start(leader);
        }
        Thread.sleep(3_000);
        List<Operation> history = load.stop();
        assertTrue(definite(history) > 100, "clients made progress: " + definite(history) + " answers");
        assertLinearizable(history, load.finalReads());
    }

    @Test
    @Order(2)
    void rollingRestart() throws Exception {
        // design 14.3: restart each node in turn; the cluster stays available throughout
        RealWorkload load = new RealWorkload(DockerCluster.clientConfig(), KEYS);
        load.start(CLIENTS, 2);
        Thread.sleep(2_000);
        for (int node = 1; node <= DockerCluster.NODES; node++) {
            cluster.restart(node);
            int n = node;
            DockerCluster.await(
                    "node " + n + " back",
                    Duration.ofSeconds(30),
                    () -> cluster.status(n).isPresent());
            Thread.sleep(2_000);
        }
        List<Operation> history = load.stop();
        long unknown = history.size() - definite(history);
        assertEquals(0, unknown, "every operation got an answer within its deadline: the cluster stayed available");
        assertLinearizable(history, load.finalReads());
    }

    @Test
    @Order(3)
    void fullClusterCrash() throws Exception {
        // design 14.3: kill all nodes at once, restart; every acknowledged write is still there
        RealWorkload load = new RealWorkload(DockerCluster.clientConfig(), KEYS);
        load.start(CLIENTS, 3);
        Thread.sleep(5_000);
        cluster.killAll();
        List<Operation> history = load.stop();
        cluster.start(1, 2, 3);
        cluster.awaitLeader(Duration.ofSeconds(30));
        assertTrue(definite(history) > 50, "clients made progress: " + definite(history) + " answers");
        assertLinearizable(history, load.finalReads());
    }

    @Test
    @Order(4)
    void partitionedLeader() throws Exception {
        // design 14.3: the leader cut off from its peers; a new leader, no stale reads, the old one steps down
        RealWorkload load = new RealWorkload(DockerCluster.clientConfig(), KEYS);
        load.start(CLIENTS, 4);
        Thread.sleep(2_000);
        int old = cluster.awaitLeader(Duration.ofSeconds(20));
        toxiproxy.isolate(old);
        DockerCluster.await("a new leader among the others", Duration.ofSeconds(20), () -> otherLeads(old));
        DockerCluster.await(
                "node " + old + " steps down (CheckQuorum)", Duration.ofSeconds(20), () -> !cluster.isLeader(old));
        Thread.sleep(3_000); // clients keep reaching the old leader directly: it must not answer them
        toxiproxy.heal();
        Thread.sleep(3_000);
        List<Operation> history = load.stop();
        assertLinearizable(history, load.finalReads());
    }

    private boolean otherLeads(int old) {
        for (int n = 1; n <= DockerCluster.NODES; n++) {
            if (n != old && cluster.isLeader(n)) {
                return true;
            }
        }
        return false;
    }

    @Test
    @Order(5)
    void slowNetwork() throws Exception {
        // design 14.3: latency and loss between nodes; linearizable, and throughput recovers afterwards
        RealWorkload load = new RealWorkload(DockerCluster.clientConfig(), KEYS);
        load.start(CLIENTS, 5);
        Thread.sleep(2_000);
        long before = System.nanoTime();
        Thread.sleep(5_000);
        long baseline = load.completedBetween(before, System.nanoTime());
        toxiproxy.degradeAll(50, 50, 0.2);
        Thread.sleep(15_000);
        toxiproxy.heal();
        Thread.sleep(3_000); // reconnects and a possible election
        long after = System.nanoTime();
        Thread.sleep(5_000);
        long recovered = load.completedBetween(after, System.nanoTime());
        List<Operation> history = load.stop();
        assertTrue(
                recovered * 2 >= baseline,
                "throughput recovered: " + recovered + " answers in 5 s after, " + baseline + " before");
        assertLinearizable(history, load.finalReads());
    }
}
