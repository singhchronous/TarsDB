package io.tarsdb.client;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.DecodeException;
import io.tarsdb.common.protocol.ClientCodec;
import io.tarsdb.common.protocol.ClientRequest;
import io.tarsdb.common.protocol.ReadMode;
import io.tarsdb.common.protocol.Result;
import io.tarsdb.env.Clock;
import io.tarsdb.env.Network;
import io.tarsdb.env.RandomSource;
import io.tarsdb.env.Timers;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.LongFunction;

/**
 * The client library (design 9.6): one operation at a time, sent to the node believed to be leader, retried
 * until it has a definite outcome or its deadline passes.
 *
 * <ul>
 *   <li>It remembers the last known leader and tries it first; a {@code NOT_LEADER} answer names the next one.
 *   <li>It retries with exponential backoff and random jitter, from 50 ms up to 1 s.
 *   <li>Each operation has a deadline, 10 s by default. If it passes with no definite outcome, the operation
 *       is reported as {@link Outcome.Indeterminate}: a write may or may not have happened.
 *   <li>Writes carry the session's id and a sequence number, which never changes across retries, so the
 *       state machine applies a write at most once (design 9.2). The client registers its session before its
 *       first write.
 * </ul>
 *
 * <p>Like core code, it runs on one event loop and does nothing on its own thread: it reaches time, timers,
 * randomness and the network through the given interfaces, so the simulator can run real clients.
 */
public final class TarsClient {

    /**
     * Timing, and how reads are served.
     *
     * @param attemptTimeoutNanos how long one attempt waits for an answer before trying the next node
     * @param firstBackoffNanos the first pause before a retry; each one doubles
     * @param maxBackoffNanos the longest pause
     * @param deadlineNanos how long an operation may take in all
     * @param readMode how {@link #get} asks nodes to serve reads (design 9.4)
     */
    public record Options(
            long attemptTimeoutNanos,
            long firstBackoffNanos,
            long maxBackoffNanos,
            long deadlineNanos,
            ReadMode readMode) {

        public Options {
            if (attemptTimeoutNanos <= 0
                    || firstBackoffNanos <= 0
                    || maxBackoffNanos < firstBackoffNanos
                    || deadlineNanos <= 0) {
                throw new IllegalArgumentException("impossible client options");
            }
        }

        /** design 9.6: backoff from 50 ms to 1 s, a 10 s deadline; 500 ms per attempt (ADR 0042). */
        public static Options defaults() {
            return new Options(500_000_000L, 50_000_000L, 1_000_000_000L, 10_000_000_000L, ReadMode.READ_INDEX);
        }

        /** The same, with reads served another way. */
        public Options withReadMode(ReadMode mode) {
            return new Options(attemptTimeoutNanos, firstBackoffNanos, maxBackoffNanos, deadlineNanos, mode);
        }
    }

    /** How an operation ended. */
    public sealed interface Outcome {

        /** A definite answer (design 9.5), or {@code SESSION_EXPIRED}. */
        record Done(Result result) implements Outcome {}

        /** The deadline passed with no definite answer: a write may or may not have happened. */
        record Indeterminate() implements Outcome {}
    }

    /** The operation in progress. */
    private final class Operation {
        final boolean write;
        final LongFunction<ClientRequest> request; // request id -> the request to send
        final Consumer<Outcome> done;
        final long deadline;
        boolean registering; // registering a session first, for a write
        int backoffs;
        long requestId;
        Optional<Timers.Cancellable> timer = Optional.empty();

        Operation(boolean write, LongFunction<ClientRequest> request, Consumer<Outcome> done) {
            this.write = write;
            this.request = request;
            this.done = done;
            this.deadline = clock.nanoTime() + options.deadlineNanos();
        }
    }

    private final Clock clock;
    private final Timers timers;
    private final RandomSource random;
    private final Network network;
    private final List<Integer> nodes;
    private final Options options;

    private int leader; // the node tried first
    private Optional<Long> clientId = Optional.empty(); // the session, once registered
    private long sequence; // the current write's number in the session
    private long nextRequestId = 1;
    private Optional<Operation> current = Optional.empty();

    /**
     * @param network this client's connection to the cluster; replies arrive on it
     * @param nodes the cluster's node ids
     */
    public TarsClient(
            Clock clock, Timers timers, RandomSource random, Network network, List<Integer> nodes, Options options) {
        if (nodes.isEmpty()) {
            throw new IllegalArgumentException("no nodes");
        }
        this.clock = clock;
        this.timers = timers;
        this.random = random;
        this.network = network;
        this.nodes = List.copyOf(nodes);
        this.options = options;
        this.leader = this.nodes.get(random.nextInt(this.nodes.size())); // spread first contacts
        network.setReceiver(this::onReply);
    }

    // ---- Operations ----

    public void put(Bytes key, Bytes value, Consumer<Outcome> done) {
        startWrite(id -> new ClientRequest.Put(id, clientId.orElseThrow(), sequence, key, value), done);
    }

    public void delete(Bytes key, Consumer<Outcome> done) {
        startWrite(id -> new ClientRequest.Delete(id, clientId.orElseThrow(), sequence, key), done);
    }

    /** Sets {@code key} to {@code value} if it holds {@code expected}; empty {@code expected}: if it is absent. */
    public void compareAndSet(Bytes key, Optional<Bytes> expected, Bytes value, Consumer<Outcome> done) {
        startWrite(
                id -> new ClientRequest.CompareAndSet(id, clientId.orElseThrow(), sequence, key, expected, value),
                done);
    }

    /** A read, served as {@link Options#readMode} says: by default linearizable (design 9.3). */
    public void get(Bytes key, Consumer<Outcome> done) {
        ReadMode mode = options.readMode();
        start(new Operation(false, id -> new ClientRequest.Get(id, key, mode), done));
    }

    /** True while an operation is in progress; a client does one at a time (design 9.2, step 2). */
    public boolean busy() {
        return current.isPresent();
    }

    /** The session id, once registered. */
    public Optional<Long> clientId() {
        return clientId;
    }

    private void startWrite(LongFunction<ClientRequest> request, Consumer<Outcome> done) {
        Operation operation = new Operation(true, request, done);
        operation.registering = clientId.isEmpty();
        start(operation);
    }

    private void start(Operation operation) {
        if (current.isPresent()) {
            throw new IllegalStateException("one operation at a time");
        }
        current = Optional.of(operation);
        attempt(operation);
    }

    // ---- Attempts ----

    private void attempt(Operation operation) {
        operation.requestId = nextRequestId++;
        ClientRequest request = operation.registering
                ? new ClientRequest.Register(operation.requestId)
                : operation.request.apply(operation.requestId);
        operation.timer.ifPresent(Timers.Cancellable::cancel);
        operation.timer = Optional.of(timers.schedule(options.attemptTimeoutNanos(), () -> {
            // No answer: the node may be down or cut off. Try the next one at once, time permitting.
            leader = after(leader);
            if (clock.nanoTime() >= operation.deadline) {
                giveUp(operation);
            } else {
                attempt(operation);
            }
        }));
        network.send(new Network.Endpoint.Node(leader), ClientCodec.encode(request));
    }

    private void onReply(Network.Endpoint from, byte[] bytes) {
        ClientRequest.Reply reply;
        try {
            reply = ClientCodec.decodeReply(bytes);
        } catch (DecodeException e) {
            return;
        }
        if (current.isEmpty() || current.get().requestId != reply.requestId()) {
            return; // a late answer to an earlier attempt, or to a finished operation
        }
        Operation operation = current.get();
        operation.timer.ifPresent(Timers.Cancellable::cancel);
        int replier = from instanceof Network.Endpoint.Node node ? node.id() : leader;
        switch (reply.result()) {
            case Result.NotLeader notLeader -> {
                if (notLeader.hint().isPresent() && notLeader.hint().get() != replier) {
                    leader = notLeader.hint().get();
                    attempt(operation); // a fresh hint: go there at once
                } else {
                    leader = after(replier);
                    retryLater(operation); // no leader known yet: an election is likely under way
                }
            }
            case Result.Busy _ -> retryLater(operation);
            case Result.Registered registered
            when operation.registering -> {
                clientId = Optional.of(registered.clientId());
                sequence = 1;
                operation.registering = false;
                operation.backoffs = 0;
                attempt(operation);
            }
            case Result.SessionExpired expired -> {
                clientId = Optional.empty(); // the next write registers again (design 9.2)
                finish(operation, new Outcome.Done(expired));
            }
            default -> {
                if (operation.write) {
                    sequence++; // design 9.6: the next number only after a definite outcome
                }
                finish(operation, new Outcome.Done(reply.result()));
            }
        }
    }

    /** Waits a backoff with jitter, unless that passes the deadline. */
    private void retryLater(Operation operation) {
        long pause =
                Math.min(options.maxBackoffNanos(), options.firstBackoffNanos() << Math.min(operation.backoffs, 20));
        operation.backoffs++;
        pause = pause / 2 + random.nextLong(pause / 2 + 1); // jitter, so clients do not retry in step
        if (clock.nanoTime() + pause >= operation.deadline) {
            giveUp(operation);
            return;
        }
        operation.timer = Optional.of(timers.schedule(pause, () -> attempt(operation)));
    }

    private void giveUp(Operation operation) {
        if (operation.write && !operation.registering) {
            // The write may still be applied later. Its number must not be reused for a different write,
            // or that write would be taken for its retry; a late copy of this one is then ignored as stale.
            sequence++;
        }
        finish(operation, new Outcome.Indeterminate());
    }

    private void finish(Operation operation, Outcome outcome) {
        operation.timer.ifPresent(Timers.Cancellable::cancel);
        current = Optional.empty();
        operation.done.accept(outcome); // may start the next operation
    }

    private int after(int node) {
        int i = nodes.indexOf(node);
        return nodes.get((i + 1) % nodes.size());
    }
}
