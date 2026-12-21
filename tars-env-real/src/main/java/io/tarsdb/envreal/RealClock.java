package io.tarsdb.envreal;

import io.tarsdb.env.Clock;

/** The process's monotonic clock (design 5.2): {@link System#nanoTime()}. */
public final class RealClock implements Clock {

    @Override
    public long nanoTime() {
        return System.nanoTime();
    }
}
