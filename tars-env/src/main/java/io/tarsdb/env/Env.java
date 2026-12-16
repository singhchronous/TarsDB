package io.tarsdb.env;

/**
 * Everything non-deterministic a node can touch, behind one interface (design section 5.2, ADR 0002).
 *
 * <p>The database logic (storage engine, Raft, state machine, client library) never calls a real clock,
 * creates a thread, opens a socket or opens a file. It reaches the outside world only through an {@code Env}.
 * There are exactly two implementations:
 *
 * <table>
 *   <caption>The two environments</caption>
 *   <tr><th>Part</th><th>Real ({@code tars-env-real})</th><th>Simulated ({@code tars-sim})</th></tr>
 *   <tr><td>{@link #clock()}</td><td>{@code System.nanoTime()}</td><td>virtual time plus per-node skew</td></tr>
 *   <tr><td>{@link #timers()}</td><td>a scheduled executor</td><td>events in the simulator's queue</td></tr>
 *   <tr><td>{@link #random()}</td><td>seeded from secure randomness</td><td>derived from the run's seed</td></tr>
 *   <tr><td>{@link #storage()}</td><td>{@code FileChannel} with {@code force()}</td><td>in-memory files with crash semantics</td></tr>
 *   <tr><td>{@link #network()}</td><td>TCP connections</td><td>a message queue with loss, delay and partitions</td></tr>
 *   <tr><td>{@link #background()}</td><td>background threads</td><td>tasks run as simulator events</td></tr>
 * </table>
 *
 * <p>Because the simulator implements this same interface, it tests the very code that runs in production.
 * That single rule is what makes every simulated run reproducible from its seed.
 *
 * <p><b>Threading contract.</b> One {@code Env} belongs to one node. Every callback an {@code Env} invokes
 * (a timer firing, a message arriving, a background task finishing) runs on that node's event loop, one at
 * a time (design 5.5). Core code therefore never needs a lock.
 */
public interface Env {

    /** The node's local clock. */
    Clock clock();

    /** Callbacks after a delay. */
    Timers timers();

    /** Random numbers. In the simulator they derive from the run's seed. */
    RandomSource random();

    /** Files and directories, with explicit control over what is durable. */
    Storage storage();

    /** Sending messages to other nodes and clients. */
    Network network();

    /** Heavy work off the event loop: flushes, compactions, snapshot files. */
    TaskRunner background();
}
