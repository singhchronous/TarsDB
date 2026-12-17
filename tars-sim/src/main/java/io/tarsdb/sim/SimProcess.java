package io.tarsdb.sim;

import io.tarsdb.env.Timers;
import java.util.ArrayList;
import java.util.List;

/**
 * One run of one simulated node, from start to crash (design 12.5).
 *
 * <p>Everything the process schedules (timers, background tasks and their results) and every message
 * delivered to it goes through here:
 *
 * <ul>
 *   <li>Once the process has crashed, it is silently dropped: a dead process does nothing more. A restart
 *       builds a new process from the surviving disk.
 *   <li>While the process is paused, it is held, and runs in its original order when the process resumes,
 *       as after a garbage-collection or virtual-machine freeze. Time, and the machine's clock, move on
 *       meanwhile.
 * </ul>
 *
 * <p>Timers count the machine's clock ({@link SimClock}), so they fire early on a fast clock and late on a
 * slow one. Background work ({@link Scheduler}) takes virtual time: the disk and CPU do not speed up with
 * the clock.
 */
public final class SimProcess implements Timers, Scheduler {

    private final SimKernel kernel;
    private final String name;
    private final SimClock clock;
    private boolean alive = true;
    private boolean paused;
    private final List<Runnable> held = new ArrayList<>();

    /** A process on a machine whose clock is virtual time itself. */
    public SimProcess(SimKernel kernel, String name) {
        this(kernel, name, new SimClock(kernel));
    }

    public SimProcess(SimKernel kernel, String name, SimClock clock) {
        this.kernel = kernel;
        this.name = name;
        this.clock = clock;
    }

    @Override
    public Cancellable schedule(long delayNanos, Runnable callback) {
        return kernel.schedule(clock.virtualDelay(delayNanos), name + " timer", () -> run(callback));
    }

    @Override
    public Cancellable schedule(long delayNanos, String label, Runnable action) {
        return kernel.schedule(delayNanos, label, () -> run(action));
    }

    /** Runs {@code action} in this process now, or holds it while paused; drops it once crashed. */
    public void run(Runnable action) {
        if (!alive) {
            return;
        }
        if (paused) {
            held.add(action);
        } else {
            action.run();
        }
    }

    public SimClock clock() {
        return clock;
    }

    /** The process freezes: nothing it is due to do happens until {@link #resume}. */
    public void pause() {
        paused = true;
    }

    /** The process runs again, first doing everything that came due while it was frozen, in order. */
    public void resume() {
        if (!paused) {
            return;
        }
        paused = false;
        List<Runnable> due = List.copyOf(held);
        held.clear();
        for (Runnable action : due) {
            run(action); // a held action may crash or pause the process again; run() checks each time
        }
    }

    public boolean isPaused() {
        return paused;
    }

    /** The process has crashed; nothing it scheduled will run. */
    public void kill() {
        alive = false;
        held.clear();
    }

    public boolean isAlive() {
        return alive;
    }
}
