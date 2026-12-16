package io.tarsdb.envreal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.env.TaskRunner.Outcome;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Tasks run off the loop; their outcomes come back on it (design 5.7). */
class ThreadTaskRunnerTest {

    @Test
    void tasksRunInTheBackgroundAndCompleteOnTheLoop() throws Exception {
        try (EventLoop loop = new EventLoop("test-loop");
                ThreadTaskRunner runner = new ThreadTaskRunner(loop, "test-worker")) {
            List<Outcome<String>> outcomes = new ArrayList<>(); // touched only on the loop
            List<Boolean> completedOnLoop = new ArrayList<>();
            CountDownLatch done = new CountDownLatch(2);
            loop.post(() -> {
                runner.<String>submit(
                        "ok",
                        () -> {
                            assertFalse(loop.inLoop(), "a task must not run on the loop");
                            return "result";
                        },
                        outcome -> {
                            outcomes.add(outcome);
                            completedOnLoop.add(loop.inLoop());
                            done.countDown();
                        });
                runner.<String>submit(
                        "fails",
                        () -> {
                            throw new IOException("disk full");
                        },
                        outcome -> {
                            outcomes.add(outcome);
                            completedOnLoop.add(loop.inLoop());
                            done.countDown();
                        });
            });
            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertEquals(List.of(true, true), loop.call(() -> List.copyOf(completedOnLoop)));
            List<Outcome<String>> seen = loop.call(() -> List.copyOf(outcomes));
            assertEquals(2, seen.size());
            assertTrue(seen.contains(new Outcome.Success<>("result")));
            assertInstanceOf(
                    IOException.class,
                    seen.stream()
                            .filter(o -> o instanceof Outcome.Failure<String>)
                            .map(o -> ((Outcome.Failure<String>) o).error())
                            .findFirst()
                            .orElseThrow());
        }
    }
}
