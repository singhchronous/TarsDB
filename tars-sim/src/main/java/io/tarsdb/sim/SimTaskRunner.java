package io.tarsdb.sim;

import io.tarsdb.env.RandomSource;
import io.tarsdb.env.TaskRunner;
import java.util.function.Consumer;

/**
 * Background tasks as simulator events (design 5.2).
 *
 * <p>A task runs as one event after a random delay, the time a real background thread would take to get
 * to it and do the work. Its {@code onComplete} runs as a separate, later event, as it would when the real
 * thread posts the result back to the event loop. Other events, including crashes, can fall between the
 * two, and the simulator explores those orders like any others.
 */
public final class SimTaskRunner implements TaskRunner {

    private final Scheduler kernel;
    private final RandomSource random;
    private final long minDelayNanos;
    private final long maxDelayNanos;

    /**
     * @param kernel where tasks and their results are scheduled: the kernel, or a process, so that a crash
     *     drops them
     */
    public SimTaskRunner(Scheduler kernel, RandomSource random, long minDelayNanos, long maxDelayNanos) {
        this.kernel = kernel;
        this.random = random;
        this.minDelayNanos = minDelayNanos;
        this.maxDelayNanos = maxDelayNanos;
    }

    @Override
    public <T> void submit(String name, Task<T> task, Consumer<Outcome<T>> onComplete) {
        long delay = random.nextLongBetween(minDelayNanos, maxDelayNanos);
        kernel.schedule(delay, "run " + name, () -> {
            Outcome<T> outcome;
            try {
                outcome = new Outcome.Success<>(task.run());
            } catch (Exception e) {
                outcome = new Outcome.Failure<>(e);
            }
            // A SimulatedCrash is an Error, so it is not caught here: it ends the process.
            Outcome<T> result = outcome;
            kernel.schedule(
                    random.nextLongBetween(0, minDelayNanos), "complete " + name, () -> onComplete.accept(result));
        });
    }
}
