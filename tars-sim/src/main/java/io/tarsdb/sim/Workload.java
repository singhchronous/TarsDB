package io.tarsdb.sim;

import io.tarsdb.check.Operation;
import io.tarsdb.check.Operation.Call;
import io.tarsdb.check.Operation.Response;
import io.tarsdb.client.TarsClient;
import io.tarsdb.client.TarsClient.Outcome;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.protocol.ReadMode;
import io.tarsdb.common.protocol.Result;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Simulated clients using the real client library over the simulated network (design 12.7). Each runs one
 * operation at a time on a few shared keys, pausing briefly between them, and records every operation's
 * invocation time, completion time and result: the history the linearizability checker examines.
 *
 * <p>Every value written is unique ("c2-17": client 2's 17th write), so a read shows exactly which write it
 * saw. Several clients on few keys make operations on a key overlap often (design 12.7, ADR 0046).
 */
final class Workload {

    /** The longest pause between one client's operations. */
    static final long MAX_THINK_NANOS = 100_000_000L;

    /** One simulated client and its state. */
    private final class Client {
        final int number;
        final TarsClient library;
        final SplitMix64 random;
        int writes;
        boolean running = true;
        long lastInvoke = -1; // the operation in progress started then; -1 if none

        Client(int number, TarsClient library, SplitMix64 random) {
            this.number = number;
            this.library = library;
            this.random = random;
        }
    }

    private final SimKernel kernel;
    private final Trace trace;
    private final int[] weights = new int[4]; // get, put, delete, compare-and-set
    private final List<Bytes> keys = new ArrayList<>();
    private final List<Client> clients = new ArrayList<>();
    private final List<Operation> history = new ArrayList<>();
    private long completed;
    private long indeterminate;
    private long lastReadInvoke = -1; // the latest start of a read that succeeded
    private long lastWriteInvoke = -1; // the latest start of a write with a definite outcome

    Workload(
            SimKernel kernel,
            Trace trace,
            SimNetwork network,
            SplitMix64 random,
            List<Integer> nodes,
            int clientCount,
            int keyCount,
            ReadMode readMode) {
        this.kernel = kernel;
        this.trace = trace;
        // design 12.7: the operation mix is drawn per seed, each kind weighted 1 to 10
        SplitMix64 mix = random.fork("mix");
        for (int kind = 0; kind < 4; kind++) {
            weights[kind] = 1 + mix.nextInt(10);
        }
        for (int k = 0; k < keyCount; k++) {
            keys.add(Bytes.ofUtf8("k" + k));
        }
        for (int c = 1; c <= clientCount; c++) {
            SimProcess process = new SimProcess(kernel, "client " + c); // clients never crash
            SplitMix64 clientRandom = random.fork("client " + c);
            TarsClient library = new TarsClient(
                    kernel,
                    process,
                    clientRandom.fork("library"),
                    network.clientEndpoint(c),
                    nodes,
                    TarsClient.Options.defaults().withReadMode(readMode));
            clients.add(new Client(c, library, clientRandom));
        }
    }

    /** Every client starts its loop after a short random pause. */
    void start() {
        for (Client client : clients) {
            kernel.schedule(client.random.nextLong(MAX_THINK_NANOS), "client " + client.number, () -> next(client));
        }
    }

    /** Clients finish their current operation and start no more. */
    void stop() {
        for (Client client : clients) {
            client.running = false;
        }
    }

    /** True once no client has an operation in progress. */
    boolean idle() {
        return clients.stream().noneMatch(c -> c.library.busy());
    }

    /** The earliest start of an operation still in progress; empty if none is. */
    Optional<Long> oldestInProgress() {
        return clients.stream()
                .filter(c -> c.library.busy())
                .map(c -> c.lastInvoke)
                .min(Long::compare);
    }

    /** design 12.6: after the final calm phase every client reads every key, to pin down the end state. */
    void finalReads() {
        for (Client client : clients) {
            readAll(client, 0);
        }
    }

    private void readAll(Client client, int key) {
        if (key < keys.size()) {
            run(client, keys.get(key), new Call.Get(), () -> readAll(client, key + 1));
        }
    }

    private void next(Client client) {
        if (!client.running) {
            return;
        }
        Bytes key = keys.get(client.random.nextInt(keys.size()));
        int roll = client.random.nextInt(weights[0] + weights[1] + weights[2] + weights[3]);
        Call call;
        if (roll < weights[0]) {
            call = new Call.Get();
        } else if (roll < weights[0] + weights[1]) {
            call = new Call.Put(freshValue(client));
        } else if (roll < weights[0] + weights[1] + weights[2]) {
            call = new Call.Delete();
        } else {
            // Expect absent, or some value already written to the key by anyone: some succeed, some fail.
            Optional<Bytes> expected = Optional.empty();
            if (client.random.nextInt(3) > 0) {
                expected = recentValue(key);
            }
            call = new Call.CompareAndSet(expected, freshValue(client));
        }
        run(
                client,
                key,
                call,
                () -> kernel.schedule(
                        client.random.nextLong(MAX_THINK_NANOS), "client " + client.number, () -> next(client)));
    }

    private Bytes freshValue(Client client) {
        return Bytes.ofUtf8("c" + client.number + "-" + ++client.writes);
    }

    /** A value some client saw or wrote for {@code key} recently, if any. */
    private Optional<Bytes> recentValue(Bytes key) {
        for (int i = history.size() - 1; i >= 0 && i >= history.size() - 20; i--) {
            Operation op = history.get(i);
            if (!op.key().equals(key)) {
                continue;
            }
            if (op.call() instanceof Call.Put put) {
                return Optional.of(put.value());
            }
            if (op.response().isPresent()
                    && op.response().get() instanceof Response.Read read
                    && read.value().isPresent()) {
                return read.value();
            }
        }
        return Optional.empty();
    }

    /** Runs one operation through the client library and records it. */
    private void run(Client client, Bytes key, Call call, Runnable then) {
        long invoke = kernel.nanoTime();
        client.lastInvoke = invoke;
        Consumer<Outcome> done = outcome -> {
            record(client.number, key, call, invoke, outcome);
            then.run();
        };
        switch (call) {
            case Call.Put put -> client.library.put(key, put.value(), done);
            case Call.Delete _ -> client.library.delete(key, done);
            case Call.CompareAndSet cas -> client.library.compareAndSet(key, cas.expected(), cas.value(), done);
            case Call.Get _ -> client.library.get(key, done);
        }
    }

    private void record(int client, Bytes key, Call call, long invoke, Outcome outcome) {
        Optional<Response> response = switch (outcome) {
            case Outcome.Indeterminate _ -> Optional.empty();
            case Outcome.Done done ->
                switch (done.result()) {
                    case Result.Ok ok ->
                        Optional.of(call instanceof Call.Get ? new Response.Read(ok.value()) : new Response.Ok());
                    case Result.NotFound _ -> Optional.of(new Response.Read(Optional.empty()));
                    case Result.CasFailed failed -> Optional.of(new Response.CasFailed(failed.current()));
                    // A write whose session expired may or may not have been applied before: unknown.
                    case Result.SessionExpired _ -> Optional.empty();
                    default ->
                        throw new IllegalStateException("client " + client + " got " + done.result() + " for " + call);
                };
        };
        trace.record("client " + client + " " + call + " " + key.asUtf8() + " -> "
                + response.map(Object::toString).orElse("unknown"));
        if (response.isPresent()) {
            completed++;
            if (call instanceof Call.Get) {
                lastReadInvoke = Math.max(lastReadInvoke, invoke);
            } else {
                lastWriteInvoke = Math.max(lastWriteInvoke, invoke);
            }
            history.add(Operation.completed(client, key, call, invoke, kernel.nanoTime(), response.get()));
        } else if (!(call instanceof Call.Get)) {
            indeterminate++;
            history.add(Operation.indeterminate(client, key, call, invoke));
        }
        // A read without an answer tells nothing and stays out of the history (design 13.2).
    }

    /** True if a read and a write that both started at or after {@code since} have succeeded (design 13.3). */
    boolean servedSince(long since) {
        return lastReadInvoke >= since && lastWriteInvoke >= since;
    }

    List<Operation> history() {
        return List.copyOf(history);
    }

    long completed() {
        return completed;
    }

    long indeterminate() {
        return indeterminate;
    }

    int keys() {
        return keys.size();
    }

    int clients() {
        return clients.size();
    }
}
