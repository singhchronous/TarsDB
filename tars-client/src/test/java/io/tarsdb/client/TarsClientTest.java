package io.tarsdb.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.protocol.ClientCodec;
import io.tarsdb.common.protocol.ClientRequest;
import io.tarsdb.common.protocol.ReadMode;
import io.tarsdb.common.protocol.Result;
import io.tarsdb.env.Clock;
import io.tarsdb.env.Network;
import io.tarsdb.env.RandomSource;
import io.tarsdb.env.Timers;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * The client library on its own (design 9.6): which node it asks, when it retries, how it numbers writes,
 * and when it gives up. The test is the cluster: it reads each request the client sends and answers by hand.
 */
class TarsClientTest {

    private static final long MS = 1_000_000L;
    private static final Bytes K = Bytes.ofUtf8("k");
    private static final Bytes V = Bytes.ofUtf8("v");

    /** Time moves only when the test says so; timers fire in time order. */
    private final class FakeTime implements Clock, Timers {
        long now;
        long sequence;
        final TreeMap<List<Long>, Runnable> due = new TreeMap<>((a, b) -> {
            int c = Long.compare(a.get(0), b.get(0));
            return c != 0 ? c : Long.compare(a.get(1), b.get(1));
        });

        @Override
        public long nanoTime() {
            return now;
        }

        @Override
        public Cancellable schedule(long delayNanos, Runnable callback) {
            List<Long> key = List.of(now + delayNanos, sequence++);
            due.put(key, callback);
            return () -> due.remove(key);
        }

        void advance(long nanos) {
            long until = now + nanos;
            while (!due.isEmpty() && due.firstKey().get(0) <= until) {
                var next = due.pollFirstEntry();
                now = next.getKey().get(0);
                next.getValue().run();
            }
            now = until;
        }
    }

    /** What the client sent, and to whom. */
    private record Sent(int node, ClientRequest request) {}

    private final FakeTime time = new FakeTime();
    private final List<Sent> sent = new ArrayList<>();
    private Network.Receiver receiver;
    private final Network network = new Network() {
        @Override
        public void send(Endpoint to, byte[] message) {
            sent.add(new Sent(((Endpoint.Node) to).id(), ClientCodec.decodeRequest(message)));
        }

        @Override
        public void setReceiver(Receiver r) {
            receiver = r;
        }
    };
    private final RandomSource random = () -> 0L; // first contact node 1; jitter always the shortest
    private final List<TarsClient.Outcome> outcomes = new ArrayList<>();

    private TarsClient client(TarsClient.Options options) {
        return new TarsClient(time, time, random, network, List.of(1, 2, 3), options);
    }

    private TarsClient client() {
        return client(TarsClient.Options.defaults());
    }

    private Sent last() {
        return sent.getLast();
    }

    private void answer(int from, Result result) {
        receiver.onMessage(
                new Network.Endpoint.Node(from),
                ClientCodec.encode(new ClientRequest.Reply(last().request().requestId(), result)));
    }

    /** Registers the session, as every first write does, and answers it with client id 7. */
    private void register(TarsClient c) {
        c.put(K, V, outcomes::add);
        assertInstanceOf(ClientRequest.Register.class, last().request());
        answer(last().node(), new Result.Registered(7));
    }

    @Test
    void aNotLeaderHintSendsTheRetryStraightToTheNodeNamed() {
        TarsClient c = client();
        c.get(K, outcomes::add);
        assertEquals(1, last().node());
        answer(1, new Result.NotLeader(Optional.of(3)));
        assertEquals(3, last().node(), "no backoff: the hint is fresh");
        assertEquals(2, sent.size());
        answer(3, new Result.Ok(Optional.of(V)));
        assertEquals(List.of(new TarsClient.Outcome.Done(new Result.Ok(Optional.of(V)))), outcomes);
        c.get(K, outcomes::add);
        assertEquals(3, last().node(), "the leader is remembered");
    }

    @Test
    void withNoLeaderKnownItBacksOffAndTriesTheNextNode() {
        TarsClient c = client();
        c.get(K, outcomes::add);
        answer(1, new Result.NotLeader(Optional.empty()));
        assertEquals(1, sent.size(), "it waits before retrying");
        time.advance(25 * MS); // the first backoff, 50 ms, with jitter is 25 to 50 ms
        assertEquals(2, sent.size());
        assertEquals(2, last().node());
    }

    @Test
    void aWriteKeepsItsSequenceNumberAcrossRetriesAndTheNextWriteTakesTheNext() {
        TarsClient c = client();
        register(c);
        ClientRequest.Put first = (ClientRequest.Put) last().request();
        assertEquals(7, first.clientId());
        assertEquals(1, first.sequence());
        time.advance(500 * MS); // no answer within the attempt timeout: try the next node
        ClientRequest.Put retry = (ClientRequest.Put) last().request();
        assertEquals(2, last().node());
        assertEquals(1, retry.sequence(), "a retry must look like the same write (design 9.2)");
        assertTrue(retry.requestId() != first.requestId(), "but it is a new attempt");
        answer(2, Result.Ok.EMPTY);
        c.delete(K, outcomes::add);
        assertEquals(2, ((ClientRequest.Delete) last().request()).sequence());
    }

    @Test
    void anAnswerToAnEarlierAttemptIsIgnored() {
        TarsClient c = client();
        c.get(K, outcomes::add);
        long firstId = last().request().requestId();
        time.advance(500 * MS);
        receiver.onMessage(
                new Network.Endpoint.Node(1),
                ClientCodec.encode(new ClientRequest.Reply(firstId, new Result.Ok(Optional.of(V)))));
        assertEquals(List.of(), outcomes);
        assertTrue(c.busy());
    }

    @Test
    void anOperationWithNoDefiniteAnswerByItsDeadlineIsIndeterminateAndItsNumberIsNotReused() {
        TarsClient c = client();
        register(c);
        assertEquals(1, ((ClientRequest.Put) last().request()).sequence());
        time.advance(10_000 * MS);
        assertEquals(List.of(new TarsClient.Outcome.Indeterminate()), outcomes);
        c.put(K, V, outcomes::add);
        assertEquals(2, ((ClientRequest.Put) last().request()).sequence(), "a late copy of 1 must not count as 2");
    }

    @Test
    void anExpiredSessionEndsTheWriteAndTheNextWriteRegistersAgain() {
        TarsClient c = client();
        register(c);
        answer(last().node(), new Result.SessionExpired());
        assertEquals(List.of(new TarsClient.Outcome.Done(new Result.SessionExpired())), outcomes);
        c.put(K, V, outcomes::add);
        assertInstanceOf(ClientRequest.Register.class, last().request());
    }

    @Test
    void readsAskForTheReadModeInTheOptions() {
        client(TarsClient.Options.defaults().withReadMode(ReadMode.LEASE)).get(K, outcomes::add);
        assertEquals(ReadMode.LEASE, ((ClientRequest.Get) last().request()).mode());
    }

    @Test
    void oneOperationAtATime() {
        TarsClient c = client();
        c.get(K, outcomes::add);
        assertThrows(IllegalStateException.class, () -> c.get(K, outcomes::add));
    }
}
