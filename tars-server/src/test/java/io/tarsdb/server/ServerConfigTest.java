package io.tarsdb.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** design 11.6: the configuration file, with its defaults and its mistakes. */
class ServerConfigTest {

    private static Properties properties(String text) throws IOException {
        Properties p = new Properties();
        p.load(new StringReader(text));
        return p;
    }

    private static final String MINIMAL = """
            node.id=2
            cluster.id=7a75db0c1d5e2f39
            cluster.peers=1=node1:7001, 2=node2:7001, 3=node3:7001
            data.dir=/var/lib/tars
            """;

    @Test
    void theFourRequiredSettingsAreEnoughAndEverythingElseHasTheDesignsDefault() throws Exception {
        ServerConfig config = ServerConfig.parse(properties(MINIMAL));
        assertEquals(2, config.nodeId());
        assertEquals(0x7a75db0c1d5e2f39L, config.clusterId());
        assertEquals(List.of(1, 2, 3), config.members());
        assertEquals(List.of(1, 3), List.copyOf(config.otherPeers().keySet()), "a node does not dial itself");
        assertEquals("node3", config.peers().get(3).getHostString());
        assertEquals(Path.of("/var/lib/tars"), config.dataDirectory());
        assertEquals(7001, config.peerPort());
        assertEquals(7101, config.clientPort());
        assertEquals(7201, config.metricsPort());
        assertEquals(5, config.node().raft().heartbeatTicks());
        assertEquals(50, config.node().raft().electionTicksMin());
        assertEquals(100, config.node().raft().electionTicksMax());
        assertEquals(100_000, config.node().logRetention());
        assertEquals(16L << 20, config.node().engine().memtableBytes());
    }

    @Test
    void settingsOverrideTheDefaults() throws Exception {
        ServerConfig config = ServerConfig.parse(properties(MINIMAL + """
                listen.client=9000
                raft.electionTicks=10-20
                raft.logRetention=500
                engine.memtableBytes=1048576
                """));
        assertEquals(9000, config.clientPort());
        assertEquals(10, config.node().raft().electionTicksMin());
        assertEquals(20, config.node().raft().electionTicksMax());
        assertEquals(500, config.node().logRetention());
        assertEquals(1 << 20, config.node().engine().memtableBytes());
    }

    @Test
    void mistakesAreCaughtAtStartupWithTheSettingNamed() {
        assertMistake(MINIMAL + "raft.electionTick=10-20", "unknown settings: raft.electionTick");
        assertMistake(MINIMAL.replace("node.id=2", ""), "node.id is required");
        assertMistake(MINIMAL.replace("node.id=2", "node.id=4"), "cluster.peers does not list this node, 4");
        assertMistake(MINIMAL.replace("2=node2:7001", "2=node2"), "cluster.peers: expected id=host:port, got 2=node2");
        assertMistake(MINIMAL.replace("3=node3", "2=node3"), "cluster.peers: node 2 is listed twice");
        assertMistake(MINIMAL.replace("7a75db0c1d5e2f39", "not-hex"), "cluster.id must be up to 16 hex digits");
        assertMistake(MINIMAL + "listen.peer=70000", "listen.peer must be from 0 to 65535: 70000");
        assertMistake(MINIMAL + "raft.electionTicks=100-50", "raft settings");
    }

    private static void assertMistake(String text, String expected) {
        ServerConfig.ConfigException e =
                assertThrows(ServerConfig.ConfigException.class, () -> ServerConfig.parse(properties(text)));
        assertTrue(e.getMessage().startsWith(expected), e.getMessage());
    }
}
