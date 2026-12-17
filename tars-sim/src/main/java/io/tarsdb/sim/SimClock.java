package io.tarsdb.sim;

import io.tarsdb.env.Clock;

/**
 * One simulated machine's clock (design 12.5). It follows the simulator's virtual time, but can run fast or
 * slow by a factor (clock skew) and leap forward (clock jump). It belongs to the machine, so it survives the
 * node's crashes and restarts, as a real machine's clock does.
 *
 * <p>Local time is {@code anchorLocal + (virtual - anchorVirtual) * rate}: each change of rate re-anchors,
 * so the clock never goes backward.
 */
public final class SimClock implements Clock {

    private final Clock virtual;
    private long anchorVirtual;
    private long anchorLocal;
    private double rate = 1.0;

    public SimClock(Clock virtual) {
        this.virtual = virtual;
        this.anchorVirtual = virtual.nanoTime();
        this.anchorLocal = anchorVirtual;
    }

    @Override
    public long nanoTime() {
        return anchorLocal + (long) ((virtual.nanoTime() - anchorVirtual) * rate);
    }

    /** From now on the clock runs at {@code rate} times virtual time: above 1 fast, below 1 slow. */
    public void setRate(double newRate) {
        if (!(newRate > 0)) {
            throw new IllegalArgumentException("a clock rate must be positive: " + newRate);
        }
        anchorLocal = nanoTime();
        anchorVirtual = virtual.nanoTime();
        rate = newRate;
    }

    public double rate() {
        return rate;
    }

    /** The clock leaps forward by {@code nanos}. */
    public void jump(long nanos) {
        if (nanos < 0) {
            throw new IllegalArgumentException("clocks only jump forward here: " + nanos);
        }
        anchorLocal += nanos;
    }

    /** How much virtual time passes while this clock advances by {@code localNanos}, at its current rate. */
    long virtualDelay(long localNanos) {
        return (long) Math.ceil(localNanos / rate);
    }
}
