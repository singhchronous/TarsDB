package io.tarsdb.env;

import java.util.function.Consumer;

/**
 * Runs slow work off the event loop: flushing the log (design 7.6), building SSTables for a flush or
 * compaction, preparing snapshot files (design 5.7).
 *
 * <p>Rules for a task, which keep the core free of data races:
 *
 * <ul>
 *   <li>it reads only immutable inputs (frozen memtables, existing SSTables, byte arrays handed to it) and
 *       writes only files that nothing else touches while it runs: new files, or the log segment that the
 *       log's single flush task owns (design 7.6, ADR 0024);
 *   <li>it never touches the event loop's state;
 *   <li>it returns a result, which the event loop installs when {@code onComplete} runs.
 * </ul>
 *
 * <p>In the real runtime the task runs on a background thread. In the simulator it runs as an ordinary
 * event, so its timing relative to crashes and messages is explored like everything else.
 */
public interface TaskRunner {

    /**
     * Runs {@code task} in the background, then calls {@code onComplete} on the event loop with its outcome.
     *
     * @param name short description for logs and simulator traces, such as {@code "flush 000012"}
     */
    <T> void submit(String name, Task<T> task, Consumer<Outcome<T>> onComplete);

    /** Background work that produces a result or fails. */
    @FunctionalInterface
    interface Task<T> {
        T run() throws Exception;
    }

    /** How a task ended. A sealed interface, so a {@code switch} must handle both cases. */
    sealed interface Outcome<T> {

        /** The task returned {@code value}. */
        record Success<T>(T value) implements Outcome<T> {}

        /** The task threw {@code error}. */
        record Failure<T>(Exception error) implements Outcome<T> {}
    }
}
