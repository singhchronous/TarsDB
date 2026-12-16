package io.tarsdb.envreal;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * The single thread that runs all core logic of one node (design 5.5).
 *
 * <p>Everything that touches the engine's state runs here, one task at a time, in the order posted:
 * background tasks post their results here, and callers outside the loop hand work to it with {@link
 * #post} or {@link #call}. That is what lets the core be written as single-threaded code with no locks.
 */
public final class EventLoop implements AutoCloseable {

    private static final Runnable STOP = () -> {};

    private final BlockingQueue<Runnable> queue = new LinkedBlockingQueue<>();
    private final Thread thread;
    private volatile Throwable failure;

    /** Starts the loop's thread. */
    public EventLoop(String name) {
        thread = Thread.ofPlatform().name(name).start(this::loop);
    }

    /** Runs {@code task} on the loop, later. */
    public void post(Runnable task) {
        if (failure != null) {
            throw new IllegalStateException("the event loop stopped after an error", failure);
        }
        queue.add(task);
    }

    /** Runs {@code task} on the loop and waits for its result; rethrows what it throws. */
    public <T> T call(Callable<T> task) throws Exception {
        if (Thread.currentThread() == thread) {
            return task.call();
        }
        CompletableFuture<T> result = new CompletableFuture<>();
        post(() -> {
            try {
                result.complete(task.call());
            } catch (Exception | Error e) {
                result.completeExceptionally(e);
            }
        });
        try {
            return result.get();
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw e;
        }
    }

    /** True if the calling thread is the loop's own. */
    public boolean inLoop() {
        return Thread.currentThread() == thread;
    }

    private void loop() {
        try {
            while (true) {
                Runnable task = queue.take();
                if (task == STOP) {
                    return;
                }
                task.run();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException | Error e) {
            // A task that throws breaks the single-writer state: stop, and make every later post fail.
            failure = e;
        }
    }

    /**
     * Runs everything already posted, then stops the thread. If the caller is interrupted while waiting,
     * the interrupt is kept on its thread and the loop finishes on its own.
     */
    @Override
    public void close() {
        queue.add(STOP);
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        if (failure != null) {
            throw new IllegalStateException("the event loop stopped after an error", failure);
        }
    }
}
