package io.tarsdb.envreal;

import io.tarsdb.env.Timers;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link Timers} on a real scheduler (design 5.2): one timer thread waits, then posts the callback to the event
 * loop, so the callback runs on the loop like everything else (design 5.5).
 */
public final class RealTimers implements Timers, AutoCloseable {

    private final EventLoop loop;
    private final ScheduledExecutorService scheduler;

    public RealTimers(EventLoop loop, String name) {
        this.loop = loop;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name(name).daemon().factory());
    }

    @Override
    public Cancellable schedule(long delayNanos, Runnable callback) {
        // Cancelling the scheduler's task is not enough: it may already have posted the callback to the
        // loop. The flag is checked on the loop, where cancel() is also called, so the two cannot race.
        AtomicBoolean cancelled = new AtomicBoolean();
        ScheduledFuture<?> task = scheduler.schedule(
                () -> loop.post(() -> {
                    if (!cancelled.get()) {
                        callback.run();
                    }
                }),
                Math.max(0, delayNanos),
                TimeUnit.NANOSECONDS);
        return () -> {
            cancelled.set(true);
            task.cancel(false);
        };
    }

    /** Stops the timer thread; callbacks not yet due never run. */
    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
