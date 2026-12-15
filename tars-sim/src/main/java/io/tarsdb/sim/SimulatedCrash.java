package io.tarsdb.sim;

/**
 * Thrown to make a simulated process die at an exact instant, such as just before its fifth disk operation.
 *
 * <p>It is an {@link Error}, not an {@link Exception}, on purpose: the code under test catches {@code
 * Exception} to handle I/O failures (a {@link io.tarsdb.env.TaskRunner} task does), and a crash must not be
 * "handled". It unwinds everything up to the simulation, which then applies the crash to the disk.
 */
public final class SimulatedCrash extends Error {

    private static final long serialVersionUID = 1L;

    public SimulatedCrash(String where) {
        super("simulated crash: " + where, null, false, false); // no stack trace: it is not a bug
    }
}
