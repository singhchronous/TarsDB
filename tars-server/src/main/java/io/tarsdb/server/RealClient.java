package io.tarsdb.server;

import io.tarsdb.client.TarsClient;
import io.tarsdb.client.TarsClient.Outcome;
import io.tarsdb.common.Bytes;
import io.tarsdb.envreal.EventLoop;
import io.tarsdb.envreal.RealClock;
import io.tarsdb.envreal.RealTimers;
import io.tarsdb.envreal.SeededRandom;
import io.tarsdb.envreal.TcpClientNetwork;
import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;

/**
 * The client library on real parts (design 9.6, ADR 0053): {@link TarsClient}, unchanged from the simulator's,
 * on its own event loop with a real clock, timers and TCP. Each call blocks until the operation has an outcome:
 * a definite answer, or {@link Outcome.Indeterminate} once its deadline passes.
 *
 * <p>One operation at a time, as the client library requires; for concurrent load, use one {@code RealClient}
 * per simulated user.
 */
public final class RealClient implements AutoCloseable {

    private final EventLoop loop;
    private final RealTimers timers;
    private final TcpClientNetwork network;
    private final TarsClient client;

    public RealClient(ClientConfig config, TarsClient.Options options) {
        this.loop = new EventLoop("client");
        this.timers = new RealTimers(loop, "client-timers");
        this.network = new TcpClientNetwork(loop, config.clients(), config.clusterId(), event -> {});
        this.client = new TarsClient(
                new RealClock(),
                timers,
                new SeededRandom(),
                network,
                new ArrayList<>(config.clients().keySet()),
                options.withReadMode(config.readMode()));
    }

    public Outcome put(Bytes key, Bytes value) {
        return run(done -> client.put(key, value, done));
    }

    public Outcome delete(Bytes key) {
        return run(done -> client.delete(key, done));
    }

    public Outcome compareAndSet(Bytes key, Optional<Bytes> expected, Bytes value) {
        return run(done -> client.compareAndSet(key, expected, value, done));
    }

    public Outcome get(Bytes key) {
        return run(done -> client.get(key, done));
    }

    private Outcome run(Consumer<Consumer<Outcome>> operation) {
        CompletableFuture<Outcome> outcome = new CompletableFuture<>();
        loop.post(() -> operation.accept(outcome::complete));
        try {
            return outcome.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for the cluster", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("the client failed", e.getCause());
        }
    }

    @Override
    public void close() {
        loop.post(network::close);
        timers.close();
        loop.close();
    }
}
