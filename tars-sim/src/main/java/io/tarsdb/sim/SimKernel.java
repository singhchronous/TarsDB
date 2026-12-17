package io.tarsdb.sim;

import io.tarsdb.env.Clock;
import io.tarsdb.env.Timers;
import java.util.Comparator;
import java.util.PriorityQueue;

/**
 * The heart of the simulator: virtual time and a queue of future events (design 12.1).
 *
 * <pre>
 * while there is an event:
 *     take the earliest one
 *     jump virtual time to it
 *     run it (it may schedule more)
 * </pre>
 *
 * <p>Rules that make a run reproducible:
 *
 * <ul>
 *   <li>Events run in order of time, then of the order they were scheduled, so two events at the same
 *       instant always run in the same order.
 *   <li>Time advances only by jumping to the next event. No real waiting: an hour of simulated time takes
 *       milliseconds.
 *   <li>One thread runs everything.
 * </ul>
 *
 * <p>The kernel is the simulated process's {@link Clock} and {@link Timers}.
 */
public final class SimKernel implements Clock, Timers, Scheduler {

    private static final class Event {
        final long time;
        final long order;
        final String label;
        final Runnable action;
        boolean cancelled;

        Event(long time, long order, String label, Runnable action) {
            this.time = time;
            this.order = order;
            this.label = label;
            this.action = action;
        }
    }

    private final PriorityQueue<Event> queue =
            new PriorityQueue<>(Comparator.comparingLong((Event e) -> e.time).thenComparingLong(e -> e.order));
    private final Trace trace;
    private long now;
    private long scheduled;

    /**
     * @param startTime the virtual time to start from, so time keeps moving forward across restarts
     * @param trace where every event run is recorded
     */
    public SimKernel(long startTime, Trace trace) {
        this.now = startTime;
        this.trace = trace;
    }

    @Override
    public long nanoTime() {
        return now;
    }

    @Override
    public Cancellable schedule(long delayNanos, Runnable callback) {
        return schedule(delayNanos, "timer", callback);
    }

    /** Schedules {@code action} to run {@code delayNanos} from now; {@code label} names it in the trace. */
    @Override
    public Cancellable schedule(long delayNanos, String label, Runnable action) {
        if (delayNanos < 0) {
            throw new IllegalArgumentException("negative delay: " + delayNanos);
        }
        Event event = new Event(now + delayNanos, scheduled++, label, action);
        queue.add(event);
        return () -> event.cancelled = true;
    }

    /**
     * Runs the next event, if any.
     *
     * @return false if there was nothing left to run
     */
    public boolean step() {
        while (!queue.isEmpty()) {
            Event event = queue.poll();
            if (event.cancelled) {
                continue;
            }
            now = event.time;
            trace.record(now + " " + event.label);
            event.action.run();
            return true;
        }
        return false;
    }

    /** Runs events until none are left. */
    public void runUntilIdle() {
        while (step()) {
            // each step may schedule more
        }
    }

    /** True if an event is waiting. */
    public boolean hasPendingEvents() {
        for (Event event : queue) {
            if (!event.cancelled) {
                return true;
            }
        }
        return false;
    }
}
