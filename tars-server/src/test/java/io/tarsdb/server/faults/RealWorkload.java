package io.tarsdb.server.faults;

import io.tarsdb.check.Operation;
import io.tarsdb.check.Operation.Call;
import io.tarsdb.check.Operation.Response;
import io.tarsdb.client.TarsClient;
import io.tarsdb.client.TarsClient.Outcome;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.protocol.Result;
import io.tarsdb.server.ClientConfig;
import io.tarsdb.server.RealClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.SplittableRandom;

/**
 * Clients against the real cluster (design 14.3), recording what they see in the simulator's history format
 * (design 12.7) so the same linearizability checker can judge it, here with real time.
 *
 * <p>Each client is a thread with its own {@link RealClient}, running one operation at a time on a few shared
 * keys: puts of fresh values, deletes, compare-and-sets and reads. Times are {@link System#nanoTime()}: one
 * clock for every client, since they share this process.
 */
final class RealWorkload {

    private final ClientConfig config;
    private final int keys;
    private final List<Operation> history = new ArrayList<>(); // guarded by this
    private final List<Thread> threads = new ArrayList<>();
    private volatile boolean stopping;

    RealWorkload(ClientConfig config, int keys) {
        this.config = config;
        this.keys = keys;
    }

    /** Starts {@code clients} clients. */
    void start(int clients, long seed) {
        for (int c = 1; c <= clients; c++) {
            int number = c;
            SplittableRandom random = new SplittableRandom(seed * 31 + c);
            threads.add(Thread.ofPlatform().name("client-" + c).start(() -> run(number, random)));
        }
    }

    private void run(int client, SplittableRandom random) {
        int writes = 0;
        try (RealClient library = new RealClient(config, TarsClient.Options.defaults())) {
            while (!stopping) {
                Bytes key = Bytes.ofUtf8("k" + random.nextInt(keys));
                int roll = random.nextInt(100);
                Call call;
                if (roll < 40) {
                    call = new Call.Put(Bytes.ofUtf8("c" + client + "-" + ++writes));
                } else if (roll < 50) {
                    call = new Call.Delete();
                } else if (roll < 65) {
                    Optional<Bytes> expected = random.nextInt(3) > 0 ? recentValue(key) : Optional.empty();
                    call = new Call.CompareAndSet(expected, Bytes.ofUtf8("c" + client + "-" + ++writes));
                } else {
                    call = new Call.Get();
                }
                long invoke = System.nanoTime();
                Outcome outcome = switch (call) {
                    case Call.Put put -> library.put(key, put.value());
                    case Call.Delete _ -> library.delete(key);
                    case Call.CompareAndSet cas -> library.compareAndSet(key, cas.expected(), cas.value());
                    case Call.Get _ -> library.get(key);
                };
                record(client, key, call, invoke, System.nanoTime(), outcome);
                Thread.sleep(random.nextInt(20));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** A value some client wrote or read for {@code key} recently, if any: compare-and-sets then often succeed. */
    private synchronized Optional<Bytes> recentValue(Bytes key) {
        for (int i = history.size() - 1; i >= 0 && i >= history.size() - 20; i--) {
            Operation op = history.get(i);
            if (op.key().equals(key) && op.call() instanceof Call.Put put) {
                return Optional.of(put.value());
            }
        }
        return Optional.empty();
    }

    /** The same mapping as the simulator's workload: a write with no definite answer is indeterminate. */
    private synchronized void record(int client, Bytes key, Call call, long invoke, long complete, Outcome outcome) {
        Optional<Response> response = switch (outcome) {
            case Outcome.Indeterminate _ -> Optional.empty();
            case Outcome.Done done ->
                switch (done.result()) {
                    case Result.Ok ok ->
                        Optional.of(call instanceof Call.Get ? new Response.Read(ok.value()) : new Response.Ok());
                    case Result.NotFound _ -> Optional.of(new Response.Read(Optional.empty()));
                    case Result.CasFailed failed -> Optional.of(new Response.CasFailed(failed.current()));
                    case Result.SessionExpired _ -> Optional.empty();
                    default -> throw new IllegalStateException("client " + client + " got " + done.result());
                };
        };
        if (response.isPresent()) {
            history.add(Operation.completed(client, key, call, invoke, complete, response.get()));
        } else if (!(call instanceof Call.Get)) {
            history.add(Operation.indeterminate(client, key, call, invoke));
        }
    }

    /** Stops every client after its current operation; returns the history. */
    List<Operation> stop() throws InterruptedException {
        stopping = true;
        for (Thread thread : threads) {
            thread.join();
        }
        return history();
    }

    synchronized List<Operation> history() {
        return List.copyOf(history);
    }

    /** Operations with a definite answer that completed between the two times. */
    synchronized long completedBetween(long fromNanos, long toNanos) {
        return history.stream()
                .filter(op -> op.completeNanos().isPresent())
                .filter(op -> op.completeNanos().getAsLong() >= fromNanos
                        && op.completeNanos().getAsLong() < toNanos)
                .count();
    }

    /** One last read of every key, after the faults (design 12.6): what survived is then in the history too. */
    List<Operation> finalReads() {
        List<Operation> reads = new ArrayList<>();
        try (RealClient library = new RealClient(config, TarsClient.Options.defaults())) {
            for (int k = 0; k < keys; k++) {
                Bytes key = Bytes.ofUtf8("k" + k);
                long invoke = System.nanoTime();
                Outcome outcome = library.get(key);
                long complete = System.nanoTime();
                Optional<Bytes> value = switch (outcome) {
                    case Outcome.Done(Result.Ok ok) -> ok.value();
                    case Outcome.Done(Result.NotFound _) -> Optional.empty();
                    default -> throw new AssertionError("the final read of " + key + " failed: " + outcome);
                };
                reads.add(Operation.completed(0, key, new Call.Get(), invoke, complete, new Response.Read(value)));
            }
        }
        return reads;
    }
}
