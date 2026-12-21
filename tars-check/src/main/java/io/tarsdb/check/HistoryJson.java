package io.tarsdb.check;

import io.tarsdb.check.Operation.Call;
import io.tarsdb.check.Operation.Response;
import io.tarsdb.common.Bytes;
import java.util.List;
import java.util.Optional;

/**
 * A history as JSON, for the nightly cross-check against Porcupine (design 13.2, 14.4; ADR 0014, ADR 0054).
 * The Go program in {@code tools/porcupine-check} reads these files, checks each history with Porcupine, and
 * fails if its verdict differs from ours.
 *
 * <pre>
 * {"seed":7,"verdict":"linearizable","operations":[
 *   {"client":1,"key":"6b30","op":"cas","expected":null,"value":"63312d31","invoke":100,"complete":250,
 *    "outcome":"cas-failed","observed":"63322d34"}, ...]}
 * </pre>
 *
 * <p>Keys and values are hex, so any bytes survive. {@code null} means absent: a compare-and-set expecting
 * no value, a read that found nothing, a failed compare-and-set that found nothing. A write whose outcome is
 * unknown has {@code "complete":null} and {@code "outcome":"unknown"}. The verdict is ours:
 * {@code linearizable}, {@code not-linearizable} or {@code unknown}.
 */
public final class HistoryJson {

    private HistoryJson() {}

    public static String write(long seed, LinearizabilityChecker.Verdict verdict, List<Operation> history) {
        StringBuilder json = new StringBuilder(64 + 160 * history.size());
        json.append("{\"seed\":").append(seed).append(",\"verdict\":\"").append(name(verdict));
        json.append("\",\"operations\":[");
        for (int i = 0; i < history.size(); i++) {
            json.append(i == 0 ? "\n" : ",\n");
            operation(json, history.get(i));
        }
        return json.append("\n]}\n").toString();
    }

    private static String name(LinearizabilityChecker.Verdict verdict) {
        return switch (verdict) {
            case LinearizabilityChecker.Verdict.Linearizable _ -> "linearizable";
            case LinearizabilityChecker.Verdict.NotLinearizable _ -> "not-linearizable";
            case LinearizabilityChecker.Verdict.Unknown _ -> "unknown";
        };
    }

    private static void operation(StringBuilder json, Operation op) {
        json.append("{\"client\":").append(op.client());
        json.append(",\"key\":").append(hex(Optional.of(op.key())));
        switch (op.call()) {
            case Call.Put put -> json.append(",\"op\":\"put\",\"value\":").append(hex(Optional.of(put.value())));
            case Call.Delete _ -> json.append(",\"op\":\"delete\"");
            case Call.CompareAndSet cas ->
                json.append(",\"op\":\"cas\",\"expected\":")
                        .append(hex(cas.expected()))
                        .append(",\"value\":")
                        .append(hex(Optional.of(cas.value())));
            case Call.Get _ -> json.append(",\"op\":\"get\"");
        }
        json.append(",\"invoke\":").append(op.invokeNanos());
        json.append(",\"complete\":")
                .append(
                        op.completeNanos().isPresent()
                                ? String.valueOf(op.completeNanos().getAsLong())
                                : "null");
        switch (op.response().orElse(null)) {
            case null -> json.append(",\"outcome\":\"unknown\"");
            case Response.Ok _ -> json.append(",\"outcome\":\"ok\"");
            case Response.CasFailed failed ->
                json.append(",\"outcome\":\"cas-failed\",\"observed\":").append(hex(failed.current()));
            case Response.Read read ->
                json.append(",\"outcome\":\"read\",\"observed\":").append(hex(read.value()));
        }
        json.append('}');
    }

    private static final char[] DIGITS = "0123456789abcdef".toCharArray();

    private static String hex(Optional<Bytes> value) {
        if (value.isEmpty()) {
            return "null";
        }
        Bytes b = value.get();
        StringBuilder s = new StringBuilder(2 + 2 * b.length()).append('"');
        for (int i = 0; i < b.length(); i++) {
            s.append(DIGITS[b.byteAt(i) >>> 4]).append(DIGITS[b.byteAt(i) & 0xf]);
        }
        return s.append('"').toString();
    }
}
