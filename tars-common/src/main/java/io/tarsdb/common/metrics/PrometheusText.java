package io.tarsdb.common.metrics;

import java.math.BigDecimal;

/**
 * Writes metrics in the Prometheus text format (design 16.2, ADR 0055): what the {@code /metrics} endpoint
 * returns and Prometheus scrapes.
 *
 * <pre>
 * # HELP tars_raft_term The current Raft term.
 * # TYPE tars_raft_term gauge
 * tars_raft_term{node="1"} 7
 * </pre>
 *
 * <p>A metric family is announced once with {@link #family}, then any number of samples follow, each with its
 * own labels. Labels are given as name-value pairs, {@code "op", "put", "result", "ok"}. Counters end in
 * {@code _total} and latencies are in seconds, as Prometheus expects.
 */
public final class PrometheusText {

    public enum Type {
        COUNTER,
        GAUGE,
        HISTOGRAM;

        String text() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    private final StringBuilder out = new StringBuilder(8192);
    private final String[] common;

    /** {@code commonLabels} go on every sample, such as {@code "node", "1"}. */
    public PrometheusText(String... commonLabels) {
        checkPairs(commonLabels);
        this.common = commonLabels.clone();
    }

    /** Announces a family: its help line and type. */
    public PrometheusText family(String name, Type type, String help) {
        out.append("# HELP ").append(name).append(' ').append(escapeHelp(help)).append('\n');
        out.append("# TYPE ").append(name).append(' ').append(type.text()).append('\n');
        return this;
    }

    public PrometheusText sample(String name, long value, String... labels) {
        line(name, labels, "", "", Long.toString(value));
        return this;
    }

    /** A sample recorded in units of 10^-decimals of the reported unit, such as nanoseconds as seconds. */
    public PrometheusText scaled(String name, long value, int decimals, String... labels) {
        line(name, labels, "", "", plain(value, decimals));
        return this;
    }

    /** A family with one sample and no labels of its own. */
    public PrometheusText single(String name, Type type, String help, long value) {
        return family(name, type, help).sample(name, value);
    }

    /**
     * The samples of one histogram: a cumulative bucket per bound, the {@code +Inf} bucket, the sum and the
     * count. Values were recorded in units of 10^-decimals of the reported unit: 9 for nanoseconds reported
     * as seconds, 0 for plain counts.
     */
    public PrometheusText histogram(String name, Histogram h, int decimals, String... labels) {
        long[] bounds = h.bounds();
        for (int i = 0; i < bounds.length; i++) {
            line(name + "_bucket", labels, "le", plain(bounds[i], decimals), Long.toString(h.cumulativeCount(i)));
        }
        line(name + "_bucket", labels, "le", "+Inf", Long.toString(h.count()));
        line(name + "_sum", labels, "", "", plain(h.sum(), decimals));
        line(name + "_count", labels, "", "", Long.toString(h.count()));
        return this;
    }

    @Override
    public String toString() {
        return out.toString();
    }

    private void line(String name, String[] labels, String extraName, String extraValue, String value) {
        checkPairs(labels);
        out.append(name);
        boolean any = common.length + labels.length > 0 || !extraName.isEmpty();
        if (any) {
            out.append('{');
            boolean first = true;
            first = appendPairs(common, first);
            first = appendPairs(labels, first);
            if (!extraName.isEmpty()) {
                appendPair(extraName, extraValue, first);
            }
            out.append('}');
        }
        out.append(' ').append(value).append('\n');
    }

    private boolean appendPairs(String[] pairs, boolean first) {
        for (int i = 0; i < pairs.length; i += 2) {
            appendPair(pairs[i], pairs[i + 1], first);
            first = false;
        }
        return first;
    }

    private void appendPair(String name, String value, boolean first) {
        if (!first) {
            out.append(',');
        }
        out.append(name).append("=\"").append(escapeLabel(value)).append('"');
    }

    private static void checkPairs(String[] pairs) {
        if (pairs.length % 2 != 0) {
            throw new IllegalArgumentException("labels come in name-value pairs");
        }
    }

    /** {@code 2500000} with 9 decimals is {@code 0.0025}: exact, never in exponent form. */
    static String plain(long value, int decimals) {
        return BigDecimal.valueOf(value, decimals).stripTrailingZeros().toPlainString();
    }

    // The format's escapes: in help text, backslash and newline; in label values, also the double quote.
    private static String escapeHelp(String text) {
        return text.replace("\\", "\\\\").replace("\n", "\\n");
    }

    private static String escapeLabel(String text) {
        return escapeHelp(text).replace("\"", "\\\"");
    }
}
