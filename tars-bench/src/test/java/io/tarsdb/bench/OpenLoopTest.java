package io.tarsdb.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.common.Bytes;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** The generator must count a stall against every operation that was due during it (design 15.2). */
class OpenLoopTest {

    /**
     * Answers after 1 ms, except that it stops answering for {@code stallMillis} starting
     * {@code stallAfterMillis} in: everything waiting is answered when the stall ends. One answer at a time, like
     * a single-threaded server.
     */
    private static final class StallingTarget implements KvTarget {
        private final ScheduledExecutorService answers = Executors.newSingleThreadScheduledExecutor();
        private final long stallFrom;
        private final long stallUntil;

        StallingTarget(long stallAfterMillis, long stallMillis) {
            long now = System.nanoTime();
            stallFrom = now + TimeUnit.MILLISECONDS.toNanos(stallAfterMillis);
            stallUntil = stallFrom + TimeUnit.MILLISECONDS.toNanos(stallMillis);
        }

        @Override
        public void put(Bytes key, Bytes value, Consumer<Outcome> done) {
            long now = System.nanoTime();
            long answerAt = now >= stallFrom && now < stallUntil ? stallUntil : now + 1_000_000;
            answers.schedule(() -> done.accept(Outcome.OK), answerAt - now, TimeUnit.NANOSECONDS);
        }

        @Override
        public void get(Bytes key, Consumer<Outcome> done) {
            put(key, key, done);
        }

        @Override
        public String describe() {
            return "stalling";
        }

        @Override
        public void close() {
            answers.shutdownNow();
        }
    }

    @Test
    void aStallShowsInTheTailForEveryOperationDueDuringIt() throws Exception {
        // 1,000/s for 2 s, with a 500 ms stall 1 s in: about 500 operations were due during the stall. Each waits
        // until it ends, so the 400 due in its first 400 ms wait over 100 ms (the first, about 500 ms). Allow
        // for timer slack: at least 300. A closed-loop generator would have recorded one slow operation.
        try (StallingTarget target = new StallingTarget(1_000, 500)) {
            OpenLoop.Result r = new OpenLoop(target, OpenLoop.Mix.parse("write"), 100, 10, 1)
                    .run(1_000, 0, TimeUnit.SECONDS.toNanos(2), TimeUnit.SECONDS.toNanos(2), 1);
            long slow = r.writes().getCountBetweenValues(100_000_000, Long.MAX_VALUE / 2);
            assertTrue(slow >= 300, "operations over 100 ms: " + slow);
            assertTrue(
                    r.writes().getMaxValue() >= 450_000_000, "max " + r.writes().getMaxValue());
            assertTrue(
                    r.writes().getValueAtPercentile(50) < 50_000_000,
                    "p50 " + r.writes().getValueAtPercentile(50));
            assertEquals(0, r.unfinished());
        }
    }

    @Test
    void theWarmUpIsNotCounted() throws Exception {
        // The stall happens during the warm-up, so the measured part is all fast.
        try (StallingTarget target = new StallingTarget(100, 300)) {
            OpenLoop.Result r = new OpenLoop(target, OpenLoop.Mix.parse("write"), 100, 10, 1)
                    .run(500, TimeUnit.SECONDS.toNanos(1), TimeUnit.SECONDS.toNanos(1), TimeUnit.SECONDS.toNanos(2), 1);
            assertTrue(r.ok() >= 450 && r.ok() <= 550, "measured " + r.ok());
            assertTrue(
                    r.writes().getMaxValue() < 100_000_000, "max " + r.writes().getMaxValue());
        }
    }
}
