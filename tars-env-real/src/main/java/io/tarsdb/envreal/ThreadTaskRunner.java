package io.tarsdb.envreal;

import io.tarsdb.env.TaskRunner;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * {@link TaskRunner} on real threads: tasks run on a small fixed pool, and their outcomes are posted back to
 * the event loop (design 5.7).
 *
 * <p>The design names one log-writer thread and two background workers. Here they share one pool of three
 * threads: the log keeps at most one flush task in flight (ADR 0024) and the engine at most one job plus one
 * file deletion (ADR 0034), so three threads are enough for all of them never to wait on each other.
 */
public final class ThreadTaskRunner implements TaskRunner, AutoCloseable {

    /** Log writer, one engine job, one file deletion. */
    public static final int THREADS = 3;

    private final EventLoop loop;
    private final ExecutorService pool;

    public ThreadTaskRunner(EventLoop loop, String name) {
        this.loop = loop;
        this.pool = Executors.newFixedThreadPool(
                THREADS, Thread.ofPlatform().name(name + "-", 1).factory());
    }

    @Override
    public <T> void submit(String name, Task<T> task, Consumer<Outcome<T>> onComplete) {
        pool.execute(() -> {
            Outcome<T> outcome;
            try {
                outcome = new Outcome.Success<>(task.run());
            } catch (Exception e) {
                outcome = new Outcome.Failure<>(e);
            }
            Outcome<T> result = outcome;
            loop.post(() -> onComplete.accept(result));
        });
    }

    /**
     * Lets running tasks finish, then stops the threads. If the caller is interrupted while waiting, the
     * interrupt is kept on its thread and the tasks are asked to stop.
     */
    @Override
    public void close() {
        pool.shutdown();
        try {
            if (!pool.awaitTermination(1, TimeUnit.MINUTES)) {
                pool.shutdownNow();
                throw new IllegalStateException("background tasks did not finish within a minute");
            }
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
