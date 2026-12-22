package io.tarsdb.bench;

import io.tarsdb.client.TarsClient;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.protocol.Result;
import io.tarsdb.envreal.EventLoop;
import io.tarsdb.envreal.RealClock;
import io.tarsdb.envreal.RealTimers;
import io.tarsdb.envreal.SeededRandom;
import io.tarsdb.envreal.TcpClientNetwork;
import io.tarsdb.server.ClientConfig;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * TarsDB under load: many sessions of the real client library (design 9.6), spread over a few event loops.
 *
 * <p>The library runs one operation at a time per session, as a real client would, so concurrency comes from
 * sessions. An operation arriving when every session of its loop is busy waits in that loop's queue; the
 * load generator times it from when it should have started, so that wait counts (design 15.2).
 */
final class TarsTarget implements KvTarget {

    private final List<Lane> lanes = new ArrayList<>();
    private final AtomicInteger next = new AtomicInteger();
    private final String description;

    /** One event loop with its share of the sessions. Touched only on its loop. */
    private static final class Lane {
        final EventLoop loop;
        final RealTimers timers;
        final List<TcpClientNetwork> networks = new ArrayList<>();
        final ArrayDeque<TarsClient> idle = new ArrayDeque<>();
        final ArrayDeque<Consumer<TarsClient>> waiting = new ArrayDeque<>();
        boolean closed; // once set, no operation starts: closing must not feed an overloaded queue to stopped timers

        Lane(int number) {
            loop = new EventLoop("bench-client-" + number);
            timers = new RealTimers(loop, "bench-timers-" + number);
        }

        void run(Consumer<TarsClient> operation) {
            if (closed) {
                return;
            }
            TarsClient client = idle.pollFirst();
            if (client == null) {
                waiting.addLast(operation);
            } else {
                operation.accept(client);
            }
        }

        /** A session finished an operation: give it the next waiting one, or let it rest. */
        void release(TarsClient client) {
            Consumer<TarsClient> operation = closed ? null : waiting.pollFirst();
            if (operation == null) {
                idle.addLast(client);
            } else {
                operation.accept(client);
            }
        }
    }

    TarsTarget(ClientConfig config, TarsClient.Options options, int sessions, int loops) {
        int perLoop = Math.max(1, sessions / loops);
        for (int l = 0; l < loops; l++) {
            Lane lane = new Lane(l);
            for (int s = 0; s < perLoop; s++) {
                TcpClientNetwork network =
                        new TcpClientNetwork(lane.loop, config.clients(), config.clusterId(), e -> {});
                lane.networks.add(network);
                lane.idle.add(new TarsClient(
                        new RealClock(),
                        lane.timers,
                        new SeededRandom(),
                        network,
                        new ArrayList<>(config.clients().keySet()),
                        options.withReadMode(config.readMode())));
            }
            lanes.add(lane);
        }
        this.description = "TarsDB, " + perLoop * loops + " client sessions on " + loops + " event loops, reads by "
                + config.readMode();
    }

    @Override
    public void put(Bytes key, Bytes value, Consumer<Outcome> done) {
        Lane lane = lane();
        lane.loop.post(() -> lane.run(client -> client.put(key, value, outcome -> {
            done.accept(outcome(outcome));
            lane.release(client);
        })));
    }

    @Override
    public void get(Bytes key, Consumer<Outcome> done) {
        Lane lane = lane();
        lane.loop.post(() -> lane.run(client -> client.get(key, outcome -> {
            done.accept(outcome(outcome));
            lane.release(client);
        })));
    }

    private Lane lane() {
        return lanes.get(Math.floorMod(next.getAndIncrement(), lanes.size()));
    }

    private static Outcome outcome(TarsClient.Outcome outcome) {
        return switch (outcome) {
            case TarsClient.Outcome.Indeterminate _ -> Outcome.TIMEOUT;
            case TarsClient.Outcome.Done done ->
                switch (done.result()) {
                    case Result.Ok _, Result.NotFound _ -> Outcome.OK;
                    default -> Outcome.FAILED;
                };
        };
    }

    @Override
    public String describe() {
        return description;
    }

    @Override
    public void close() {
        for (Lane lane : lanes) {
            // On the lane's own loop, and waited for: only once no operation can start and no reply can arrive
            // may its timers stop. Stopping them first made queued operations fail against stopped timers
            // after an overloaded run, and the generator never exited.
            try {
                lane.loop.call(() -> {
                    lane.closed = true;
                    lane.waiting.clear();
                    lane.networks.forEach(TcpClientNetwork::close);
                    return null;
                });
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                throw new IllegalStateException("closing a client lane", e);
            }
            lane.timers.close();
            lane.loop.close();
        }
    }
}
