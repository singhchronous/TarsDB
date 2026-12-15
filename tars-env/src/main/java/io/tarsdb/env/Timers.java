package io.tarsdb.env;

/**
 * Runs a callback after a delay of local time (design 5.2).
 *
 * <p>The callback runs on the node's event loop. The real runtime uses a scheduled executor; the simulator
 * puts an event in its queue at the right virtual time, so no real time passes while a simulated node
 * "waits".
 */
public interface Timers {

    /**
     * Schedules {@code callback} to run once, at least {@code delayNanos} of local time from now.
     *
     * @return a handle that can cancel the callback before it runs
     */
    Cancellable schedule(long delayNanos, Runnable callback);

    /** A scheduled callback that has not necessarily run yet. */
    @FunctionalInterface
    interface Cancellable {

        /** Prevents the callback from running, if it has not run already. Calling it twice is harmless. */
        void cancel();
    }
}
