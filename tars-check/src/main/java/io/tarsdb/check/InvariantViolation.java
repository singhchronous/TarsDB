package io.tarsdb.check;

/** A checker found a broken guarantee. The simulator stops the run and reports the seed. */
public final class InvariantViolation extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public InvariantViolation(String message) {
        super(message);
    }
}
