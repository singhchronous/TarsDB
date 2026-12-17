package io.tarsdb.sim;

import io.tarsdb.env.Timers;

/**
 * One run of one simulated node, from start to crash (design 12.5).
 *
 * <p>Everything the process schedules (timers, background tasks and their results) goes through here, and
 * is silently dropped once the process has crashed: a dead process does nothing more. A restart builds a new
 * process from the surviving disk.
 */
public final class SimProcess implements Timers, Scheduler {

    private final SimKernel kernel;
    private final String name;
    private boolean alive = true;

    public SimProcess(SimKernel kernel, String name) {
        this.kernel = kernel;
        this.name = name;
    }

    @Override
    public Cancellable schedule(long delayNanos, Runnable callback) {
        return schedule(delayNanos, name + " timer", callback);
    }

    @Override
    public Cancellable schedule(long delayNanos, String label, Runnable action) {
        return kernel.schedule(delayNanos, label, () -> {
            if (alive) {
                action.run();
            }
        });
    }

    /** The process has crashed; nothing it scheduled will run. */
    public void kill() {
        alive = false;
    }

    public boolean isAlive() {
        return alive;
    }
}
