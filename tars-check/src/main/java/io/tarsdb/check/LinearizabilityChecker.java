package io.tarsdb.check;

import io.tarsdb.check.Operation.Call;
import io.tarsdb.check.Operation.Response;
import io.tarsdb.common.Bytes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Decides whether a history of client operations is linearizable (design 13.2): whether there is one order of
 * the operations, consistent with real time, in which each key behaves as a single register and every
 * operation returns exactly what its client saw.
 *
 * <p><b>Per key.</b> Linearizability is local: a history is linearizable exactly when each key's operations
 * alone are. So each key is checked on its own, which keeps every search small.
 *
 * <p><b>The search</b> (Wing and Gong, with Lowe's cache, as in Porcupine and Knossos). Turn each operation
 * into a call event at its invocation and a return event at its completion, sorted by time. Walk the events:
 * at a call, try to place that operation next; it is legal if the register allows its response. Placing it
 * removes both its events, and the walk starts over from the first event left. Reaching a return event
 * means an operation that had already finished was never placed before it, so the last placement was wrong:
 * undo it and try the next candidate. All events gone: linearizable. Nothing left to undo: not. The cache
 * remembers every (set of operations placed, register value) already explored, so no state is searched twice.
 *
 * <p><b>Indeterminate writes</b> return at the end of time: they may be placed anywhere after their
 * invocation, and placing one last is the same as its never having happened.
 *
 * <p><b>Cost.</b> The problem is hard in general; unique written values and few concurrent clients keep it
 * fast here. A search that exceeds its step budget is reported as {@link Verdict.Unknown}, never as a pass.
 */
public final class LinearizabilityChecker {

    /** The result of a check. */
    public sealed interface Verdict {
        record Linearizable() implements Verdict {}

        /** No order explains what the clients saw for {@code key}; {@code operations} are that key's. */
        record NotLinearizable(Bytes key, List<Operation> operations) implements Verdict {}

        /** The search for {@code key} ran out of steps. */
        record Unknown(Bytes key) implements Verdict {}
    }

    private LinearizabilityChecker() {}

    /**
     * A small set of one key's operations that still cannot be ordered: the client-visible evidence of a
     * failure (design 13.6). Starting from {@code operations}, which must not be linearizable, it drops one
     * operation at a time, last first, keeping each drop after which the rest is still not linearizable.
     *
     * <p>A write is never dropped while a remaining operation saw or expected its value. Otherwise the
     * evidence would shrink to "a read saw a value nobody wrote", which is true of the smaller set but says
     * nothing about the bug.
     */
    public static List<Operation> shrink(List<Operation> operations, long maxSteps) {
        if (!checkKey(operations, maxSteps).equals(Optional.of(false))) {
            throw new IllegalArgumentException("only a set that is not linearizable can be shrunk");
        }
        List<Operation> kept = new ArrayList<>(operations);
        boolean dropped = true;
        while (dropped) {
            dropped = false;
            for (int i = kept.size() - 1; i >= 0; i--) {
                Operation candidate = kept.get(i);
                List<Operation> rest = new ArrayList<>(kept);
                rest.remove(i);
                if (isSeenBy(candidate, rest)) {
                    continue;
                }
                if (checkKey(rest, maxSteps).equals(Optional.of(false))) {
                    kept = rest;
                    dropped = true;
                }
            }
        }
        return kept;
    }

    /** Whether {@code op} wrote a value some operation in {@code others} read, saw or expected. */
    private static boolean isSeenBy(Operation op, List<Operation> others) {
        Optional<Bytes> written = switch (op.call()) {
            case Operation.Call.Put put -> Optional.of(put.value());
            case Operation.Call.CompareAndSet cas -> Optional.of(cas.value());
            default -> Optional.empty();
        };
        if (written.isEmpty()) {
            return false;
        }
        for (Operation other : others) {
            if (other.call() instanceof Operation.Call.CompareAndSet cas
                    && cas.expected().equals(written)) {
                return true;
            }
            if (other.response().isPresent()) {
                Optional<Bytes> seen = switch (other.response().get()) {
                    case Operation.Response.Read read -> read.value();
                    case Operation.Response.CasFailed failed -> failed.current();
                    case Operation.Response.Ok _ -> Optional.empty();
                };
                if (seen.equals(written)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Checks every key's operations; at most {@code maxStepsPerKey} search steps per key. */
    public static Verdict check(List<Operation> history, long maxStepsPerKey) {
        TreeMap<Bytes, List<Operation>> byKey = new TreeMap<>();
        for (Operation op : history) {
            byKey.computeIfAbsent(op.key(), k -> new ArrayList<>()).add(op);
        }
        for (var key : byKey.entrySet()) {
            Optional<Boolean> ok = checkKey(key.getValue(), maxStepsPerKey);
            if (ok.isEmpty()) {
                return new Verdict.Unknown(key.getKey());
            }
            if (!ok.get()) {
                return new Verdict.NotLinearizable(key.getKey(), List.copyOf(key.getValue()));
            }
        }
        return new Verdict.Linearizable();
    }

    /**
     * The effect of {@code op} on a register holding {@code value} (empty: absent), or empty if its response
     * is impossible from that value (design 13.2's table).
     */
    static Optional<Optional<Bytes>> step(Optional<Bytes> value, Operation op) {
        Optional<Optional<Bytes>> illegal = Optional.empty();
        if (op.isIndeterminate()) {
            return Optional.of(
                    switch (op.call()) {
                        case Call.Put put -> Optional.of(put.value());
                        case Call.Delete _ -> Optional.empty();
                        case Call.CompareAndSet cas -> value.equals(cas.expected()) ? Optional.of(cas.value()) : value;
                        case Call.Get _ -> value;
                    });
        }
        Response response = op.response().orElseThrow();
        return switch (op.call()) {
            case Call.Put put -> response instanceof Response.Ok ? Optional.of(Optional.of(put.value())) : illegal;
            case Call.Delete _ -> response instanceof Response.Ok ? Optional.of(Optional.empty()) : illegal;
            case Call.CompareAndSet cas ->
                switch (response) {
                    case Response.Ok _ ->
                        value.equals(cas.expected()) ? Optional.of(Optional.of(cas.value())) : illegal;
                    case Response.CasFailed failed ->
                        value.equals(failed.current()) && !value.equals(cas.expected()) ? Optional.of(value) : illegal;
                    case Response.Read _ -> illegal;
                };
            case Call.Get _ ->
                response instanceof Response.Read read && read.value().equals(value) ? Optional.of(value) : illegal;
        };
    }

    /** True or false for one key, or empty if the budget ran out. */
    static Optional<Boolean> checkKey(List<Operation> ops, long maxSteps) {
        int n = ops.size();
        // Events 0 .. 2n-1: event 2i is operation i's call, 2i + 1 its return.
        Integer[] order = new Integer[2 * n];
        for (int e = 0; e < 2 * n; e++) {
            order[e] = e;
        }
        Arrays.sort(order, Comparator.comparingLong((Integer e) -> time(ops, e)).thenComparingInt(e -> e % 2));
        // A doubly linked list over the events in time order, with a head at slot 2n; -1 ends it.
        int head = 2 * n;
        int[] next = new int[2 * n + 1];
        int[] prev = new int[2 * n + 1];
        int last = head;
        for (int e : order) {
            next[last] = e;
            prev[e] = last;
            last = e;
        }
        next[last] = -1;

        TreeSet<CacheKey> cache = new TreeSet<>();
        BitSet placed = new BitSet(n);
        List<Integer> undo = new ArrayList<>(); // the call events placed, in order
        List<Optional<Bytes>> valuesBefore = new ArrayList<>();
        Optional<Bytes> value = Optional.empty();
        int event = next[head];
        long steps = 0;
        while (next[head] != -1) {
            if (++steps > maxSteps) {
                return Optional.empty();
            }
            if (event == -1) {
                throw new IllegalStateException("walked past the last event");
            }
            if (event % 2 == 0) { // a call: try to place this operation now
                int op = event / 2;
                Optional<Optional<Bytes>> after = step(value, ops.get(op));
                if (after.isPresent()) {
                    placed.set(op);
                    if (cache.add(new CacheKey(placed.toLongArray(), after.get()))) {
                        undo.add(event);
                        valuesBefore.add(value);
                        value = after.get();
                        lift(event, next, prev);
                        event = next[head];
                        continue;
                    }
                    placed.clear(op);
                }
                event = next[event];
            } else { // a return: an operation that had finished was not placed in time
                if (undo.isEmpty()) {
                    return Optional.of(false);
                }
                int call = undo.removeLast();
                value = valuesBefore.removeLast();
                placed.clear(call / 2);
                unlift(call, next, prev);
                event = next[call];
            }
        }
        return Optional.of(true);
    }

    private static long time(List<Operation> ops, int event) {
        Operation op = ops.get(event / 2);
        if (event % 2 == 0) {
            return op.invokeNanos();
        }
        return op.completeNanos().orElse(Long.MAX_VALUE);
    }

    /** Removes a call event and its return event from the list. */
    private static void lift(int call, int[] next, int[] prev) {
        int ret = call + 1;
        next[prev[call]] = next[call];
        if (next[call] != -1) {
            prev[next[call]] = prev[call];
        }
        next[prev[ret]] = next[ret];
        if (next[ret] != -1) {
            prev[next[ret]] = prev[ret];
        }
    }

    /** Puts them back, in the reverse order. */
    private static void unlift(int call, int[] next, int[] prev) {
        int ret = call + 1;
        next[prev[ret]] = ret;
        if (next[ret] != -1) {
            prev[next[ret]] = ret;
        }
        next[prev[call]] = call;
        if (next[call] != -1) {
            prev[next[call]] = call;
        }
    }

    /** A state of the search already explored: which operations are placed, and the register's value. */
    private record CacheKey(long[] placed, Optional<Bytes> value) implements Comparable<CacheKey> {
        @Override
        public int compareTo(CacheKey other) {
            int c = Arrays.compare(placed, other.placed);
            if (c != 0) {
                return c;
            }
            if (value.isEmpty() || other.value.isEmpty()) {
                return Boolean.compare(value.isPresent(), other.value.isPresent());
            }
            return value.get().compareTo(other.value.get());
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof CacheKey k && compareTo(k) == 0;
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(placed) * 31 + value.hashCode();
        }
    }
}
