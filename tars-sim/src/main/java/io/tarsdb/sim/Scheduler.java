package io.tarsdb.sim;

import io.tarsdb.env.Timers;

/** Something that runs actions later in virtual time: the kernel itself, or one simulated process. */
public interface Scheduler {

    /** Runs {@code action} {@code delayNanos} from now; {@code label} names it in the trace. */
    Timers.Cancellable schedule(long delayNanos, String label, Runnable action);
}
