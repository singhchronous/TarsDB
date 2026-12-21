package io.tarsdb.common.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class MetricsTest {

    @Test
    void valuesFallIntoTheFirstBucketThatHoldsThem() {
        Histogram h = new Histogram(new long[] {10, 100, 1000});
        h.record(10); // on a bound: that bucket
        h.record(11);
        h.record(100);
        h.record(5000); // past the last bound: overflow
        assertEquals(1, h.cumulativeCount(0));
        assertEquals(3, h.cumulativeCount(1));
        assertEquals(3, h.cumulativeCount(2));
        assertEquals(4, h.count());
        assertEquals(5121, h.sum());
        assertThrows(IllegalArgumentException.class, () -> new Histogram(new long[] {5, 5}));
    }

    @Test
    void theTextFormatIsWhatPrometheusParses() {
        Histogram latency = new Histogram(new long[] {1_000_000, 10_000_000});
        latency.record(500_000);
        latency.record(2_000_000);
        PrometheusText text = new PrometheusText("node", "1")
                .single("tars_raft_term", PrometheusText.Type.GAUGE, "The current Raft term.", 7)
                .family("tars_requests_total", PrometheusText.Type.COUNTER, "Requests answered.")
                .sample("tars_requests_total", 3, "op", "put", "result", "ok")
                .family("tars_request_seconds", PrometheusText.Type.HISTOGRAM, "Request latency.")
                .histogram("tars_request_seconds", latency, 9, "op", "put");
        assertEquals("""
                # HELP tars_raft_term The current Raft term.
                # TYPE tars_raft_term gauge
                tars_raft_term{node="1"} 7
                # HELP tars_requests_total Requests answered.
                # TYPE tars_requests_total counter
                tars_requests_total{node="1",op="put",result="ok"} 3
                # HELP tars_request_seconds Request latency.
                # TYPE tars_request_seconds histogram
                tars_request_seconds_bucket{node="1",op="put",le="0.001"} 1
                tars_request_seconds_bucket{node="1",op="put",le="0.01"} 2
                tars_request_seconds_bucket{node="1",op="put",le="+Inf"} 2
                tars_request_seconds_sum{node="1",op="put"} 0.0025
                tars_request_seconds_count{node="1",op="put"} 2
                """, text.toString());
    }

    @Test
    void labelValuesAndHelpAreEscaped() {
        String text = new PrometheusText()
                .family("m", PrometheusText.Type.GAUGE, "a \\ b\nc")
                .sample("m", 1, "path", "say \"hi\"")
                .toString();
        assertEquals("# HELP m a \\\\ b\\nc\n# TYPE m gauge\nm{path=\"say \\\"hi\\\"\"} 1\n", text);
        assertEquals("0", PrometheusText.plain(0, 9));
        assertEquals("10", PrometheusText.plain(10_000_000_000L, 9));
    }
}
