package io.tarsdb.server.faults;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Real network faults through Toxiproxy's HTTP API (design 14.3). Each node sends to each peer through its own
 * proxy, {@code nodeA-to-nodeB} (deploy/toxiproxy.json), so one direction of one link can be cut or slowed.
 */
final class Toxiproxy {

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    /** Cuts {@code node} off from every peer, both ways; clients still reach it directly. */
    void isolate(int node) throws Exception {
        for (int other = 1; other <= DockerCluster.NODES; other++) {
            if (other != node) {
                enable(link(node, other), false);
                enable(link(other, node), false);
            }
        }
    }

    /**
     * Slows and breaks every link: each message waits {@code latencyMillis} plus up to {@code jitterMillis},
     * and a share of connections is reset after a while, losing what was in flight.
     */
    void degradeAll(int latencyMillis, int jitterMillis, double resetShare) throws Exception {
        for (int a = 1; a <= DockerCluster.NODES; a++) {
            for (int b = 1; b <= DockerCluster.NODES; b++) {
                if (a == b) {
                    continue;
                }
                String proxy = link(a, b);
                post(
                        "/proxies/" + proxy + "/toxics",
                        "{\"name\":\"slow\",\"type\":\"latency\",\"attributes\":" + "{\"latency\":" + latencyMillis
                                + ",\"jitter\":" + jitterMillis + "}}");
                post(
                        "/proxies/" + proxy + "/toxics",
                        "{\"name\":\"loss\",\"type\":\"reset_peer\",\"toxicity\":" + resetShare
                                + ",\"attributes\":{\"timeout\":500}}");
            }
        }
    }

    /** Every link up, every toxic gone. */
    void heal() throws Exception {
        post("/reset", "");
    }

    private static String link(int from, int to) {
        return "node" + from + "-to-node" + to;
    }

    private void enable(String proxy, boolean enabled) throws Exception {
        post("/proxies/" + proxy, "{\"enabled\":" + enabled + "}");
    }

    private void post(String path, String json) throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:8474" + path))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json))
                        .timeout(Duration.ofSeconds(5))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new IOException("toxiproxy " + path + ": " + response.statusCode() + " " + response.body());
        }
    }
}
