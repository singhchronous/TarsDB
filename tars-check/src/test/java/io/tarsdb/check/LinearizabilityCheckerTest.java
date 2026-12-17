package io.tarsdb.check;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import io.tarsdb.check.LinearizabilityChecker.Verdict;
import io.tarsdb.check.Operation.Call;
import io.tarsdb.check.Operation.Response;
import io.tarsdb.common.Bytes;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.statistics.Statistics;
import org.junit.jupiter.api.Test;

/**
 * Checking the checker (design 13.2): hand-written histories with known verdicts, including the classic stale
 * read and lost update, and a comparison with a brute-force search that tries every order (ADR 0042).
 */
class LinearizabilityCheckerTest {

    private static final Bytes K = Bytes.ofUtf8("k");
    private static final long BUDGET = 1_000_000;

    private static Optional<Bytes> v(String s) {
        return Optional.of(Bytes.ofUtf8(s));
    }

    private static Operation put(int client, String value, long from, long to) {
        return Operation.completed(client, K, new Call.Put(Bytes.ofUtf8(value)), from, to, new Response.Ok());
    }

    private static Operation get(int client, Optional<Bytes> seen, long from, long to) {
        return Operation.completed(client, K, new Call.Get(), from, to, new Response.Read(seen));
    }

    private static Operation cas(int client, Optional<Bytes> expected, String value, long from, long to, Response r) {
        return Operation.completed(client, K, new Call.CompareAndSet(expected, Bytes.ofUtf8(value)), from, to, r);
    }

    private static boolean linearizable(Operation... ops) {
        Verdict verdict = LinearizabilityChecker.check(List.of(ops), BUDGET);
        return verdict instanceof Verdict.Linearizable;
    }

    @Test
    void aFailureShrinksToTheOperationsThatCannotBeOrdered() {
        // A stale read buried among unrelated, harmless operations.
        List<Operation> history = new ArrayList<>();
        history.add(put(1, "a", 0, 10));
        for (int i = 0; i < 10; i++) {
            history.add(get(3, v("a"), 11 + i, 12 + i)); // harmless reads of a
        }
        history.add(put(1, "b", 30, 40));
        history.add(get(2, v("a"), 50, 60)); // stale: b finished before this began
        history.add(put(4, "c", 70, 80));
        history.add(get(4, v("c"), 90, 95));
        List<Operation> shrunk = LinearizabilityChecker.shrink(history, 1_000_000);
        assertEquals(List.of(put(1, "a", 0, 10), put(1, "b", 30, 40), get(2, v("a"), 50, 60)), shrunk);
    }

    @Test
    void aReadSeesTheLastCompletedWrite() {
        assertEquals(true, linearizable(put(1, "a", 0, 10), get(2, v("a"), 20, 30)));
        assertEquals(true, linearizable(get(2, Optional.empty(), 0, 5), put(1, "a", 10, 20)));
    }

    @Test
    void aStaleReadIsCaught() {
        // b was acknowledged before the read began, yet the read returned a.
        assertEquals(false, linearizable(put(1, "a", 0, 10), put(1, "b", 20, 30), get(2, v("a"), 40, 50)));
    }

    @Test
    void aReadConcurrentWithAWriteMaySeeEitherValue() {
        assertEquals(true, linearizable(put(1, "a", 0, 10), put(1, "b", 20, 60), get(2, v("a"), 30, 40)));
        assertEquals(true, linearizable(put(1, "a", 0, 10), put(1, "b", 20, 60), get(2, v("b"), 30, 40)));
    }

    @Test
    void aLostUpdateIsCaught() {
        // Two compare-and-sets from "absent" both succeeded, one after the other: the second must have failed.
        assertEquals(
                false,
                linearizable(
                        cas(1, Optional.empty(), "x", 0, 10, new Response.Ok()),
                        cas(2, Optional.empty(), "y", 20, 30, new Response.Ok())));
        assertEquals(
                true,
                linearizable(
                        cas(1, Optional.empty(), "x", 0, 10, new Response.Ok()),
                        cas(2, Optional.empty(), "y", 20, 30, new Response.CasFailed(v("x")))));
    }

    @Test
    void aFailedCompareAndSetMustReportTheValueThere() {
        assertEquals(
                false, linearizable(put(1, "a", 0, 10), cas(2, v("b"), "c", 20, 30, new Response.CasFailed(v("z")))));
    }

    @Test
    void aTimedOutWriteMayTakeEffectLaterOrNever() {
        Operation timedOut = Operation.indeterminate(1, K, new Call.Put(Bytes.ofUtf8("a")), 0);
        assertEquals(true, linearizable(timedOut, get(2, v("a"), 100, 110)), "it took effect late");
        assertEquals(true, linearizable(timedOut, get(2, Optional.empty(), 100, 110)), "it never took effect");
        assertEquals(
                false,
                linearizable(timedOut, get(2, v("a"), 10, 20), get(2, Optional.empty(), 30, 40)),
                "once seen, it cannot vanish");
    }

    @Test
    void aDeleteMakesTheKeyAbsent() {
        Operation delete = Operation.completed(1, K, new Call.Delete(), 20, 30, new Response.Ok());
        assertEquals(true, linearizable(put(1, "a", 0, 10), delete, get(2, Optional.empty(), 40, 50)));
        assertEquals(false, linearizable(put(1, "a", 0, 10), delete, get(2, v("a"), 40, 50)));
    }

    @Test
    void keysAreCheckedSeparately() {
        Operation other = Operation.completed(
                3, Bytes.ofUtf8("other"), new Call.Get(), 0, 1, new Response.Read(v("never written")));
        Verdict verdict = LinearizabilityChecker.check(List.of(put(1, "a", 0, 10), other), BUDGET);
        assertEquals(
                Bytes.ofUtf8("other"),
                assertInstanceOf(Verdict.NotLinearizable.class, verdict).key());
    }

    @Test
    void aSearchOverItsBudgetIsUnknownNotAPass() {
        List<Operation> ops = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            ops.add(put(i, "v" + i, 0, 100)); // all concurrent
        }
        assertInstanceOf(Verdict.Unknown.class, LinearizabilityChecker.check(ops, 5));
    }

    // ---- Against brute force ----

    /** A tiny seeded generator, so a failing case can be replayed from its seed. */
    private static final class Rng {
        private long state;

        Rng(long seed) {
            state = seed;
        }

        int next(int bound) {
            long z = (state += 0x9E3779B97F4A7C15L);
            z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
            z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
            return (int) Long.remainderUnsigned(z ^ (z >>> 31), bound);
        }
    }

    /**
     * Random small histories, half run for real against a register (so usually linearizable), half with made-up
     * responses (usually not). Values repeat on purpose, which makes the search harder.
     */
    private static List<Operation> randomHistory(long seed) {
        Rng rng = new Rng(seed);
        boolean real = rng.next(2) == 0;
        int count = 1 + rng.next(6);
        List<Operation> ops = new ArrayList<>();
        Optional<Bytes> register = Optional.empty();
        long at = 0;
        for (int i = 0; i < count; i++) {
            Optional<Bytes> anyValue = rng.next(3) == 0 ? Optional.empty() : v("v" + rng.next(3));
            Call call = switch (rng.next(4)) {
                case 0 -> new Call.Put(Bytes.ofUtf8("v" + rng.next(3)));
                case 1 -> new Call.Delete();
                case 2 -> new Call.CompareAndSet(anyValue, Bytes.ofUtf8("v" + rng.next(3)));
                default -> new Call.Get();
            };
            // The real effect happens at time "at"; the operation's interval spans it, possibly widely.
            at += rng.next(10);
            long invoke = Math.max(0, at - rng.next(30));
            long complete = at + rng.next(30);
            Response response;
            if (real) {
                Operation probe = Operation.completed(
                        0,
                        K,
                        call,
                        0,
                        0,
                        switch (call) {
                            case Call.Get _ -> new Response.Read(register);
                            case Call.CompareAndSet c ->
                                register.equals(c.expected()) ? new Response.Ok() : new Response.CasFailed(register);
                            default -> new Response.Ok();
                        });
                response = probe.response().orElseThrow();
                register = LinearizabilityChecker.step(register, probe).orElseThrow();
            } else {
                response = switch (call) {
                    case Call.Get _ -> new Response.Read(rng.next(2) == 0 ? Optional.empty() : v("v" + rng.next(3)));
                    case Call.CompareAndSet _ ->
                        rng.next(2) == 0 ? new Response.Ok() : new Response.CasFailed(anyValue);
                    default -> new Response.Ok();
                };
            }
            boolean timedOut = !(call instanceof Call.Get) && rng.next(5) == 0;
            ops.add(
                    timedOut
                            ? Operation.indeterminate(i, K, call, invoke)
                            : Operation.completed(i, K, call, invoke, complete, response));
        }
        return ops;
    }

    /** Tries every order that respects real time; indeterminate writes may also be left out. */
    private static boolean bruteForce(List<Operation> remaining, Optional<Bytes> register) {
        if (remaining.stream().allMatch(Operation::isIndeterminate)) {
            return true;
        }
        for (int i = 0; i < remaining.size(); i++) {
            Operation candidate = remaining.get(i);
            boolean mustWait = remaining.stream()
                    .anyMatch(o -> o != candidate
                            && o.completeNanos().isPresent()
                            && o.completeNanos().getAsLong() < candidate.invokeNanos());
            if (mustWait) {
                continue;
            }
            Optional<Optional<Bytes>> after = LinearizabilityChecker.step(register, candidate);
            if (after.isPresent()) {
                List<Operation> rest = new ArrayList<>(remaining);
                rest.remove(i);
                if (bruteForce(rest, after.get())) {
                    return true;
                }
            }
        }
        return false;
    }

    @Property(tries = 3000)
    void agreesWithBruteForce(@ForAll long seed) {
        List<Operation> history = randomHistory(seed);
        boolean expected = bruteForce(history, Optional.empty());
        Statistics.label("verdict").collect(expected ? "linearizable" : "not linearizable");
        Statistics.label("indeterminate").collect(history.stream().anyMatch(Operation::isIndeterminate));
        assertEquals(expected, LinearizabilityChecker.checkKey(history, BUDGET).orElseThrow(), history::toString);
    }
}
