package io.tarsdb.common.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.DecodeException;
import java.util.Arrays;
import java.util.Optional;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Test;

/** Every request and reply survives the client protocol's encoding, and damaged bytes are refused (ADR 0041). */
class ClientCodecTest {

    @Property(tries = 2_000)
    void everyRequestSurvivesEncoding(@ForAll("requests") ClientRequest request) {
        assertEquals(request, ClientCodec.decodeRequest(ClientCodec.encode(request)));
    }

    @Property(tries = 2_000)
    void everyReplySurvivesEncoding(@ForAll("ids") long requestId, @ForAll("results") Result result) {
        ClientRequest.Reply reply = new ClientRequest.Reply(requestId, result);
        assertEquals(reply, ClientCodec.decodeReply(ClientCodec.encode(reply)));
        assertEquals(result, ClientCodec.decodeResult(ClientCodec.encode(result)));
    }

    @Property(tries = 1_000)
    void aCutShortRequestIsRefused(@ForAll("requests") ClientRequest request) {
        byte[] bytes = ClientCodec.encode(request);
        for (int length = 0; length < bytes.length; length++) {
            byte[] cut = Arrays.copyOf(bytes, length);
            assertThrows(DecodeException.class, () -> ClientCodec.decodeRequest(cut), "length " + length);
        }
    }

    @Test
    void anUnknownTypeIsRefused() {
        assertThrows(DecodeException.class, () -> ClientCodec.decodeRequest(new byte[] {99, 0}));
        assertThrows(DecodeException.class, () -> ClientCodec.decodeResult(Bytes.copyOf(new byte[] {99})));
    }

    @Provide
    Arbitrary<Long> ids() {
        return Arbitraries.oneOf(
                Arbitraries.longs().between(0, 1_000), Arbitraries.longs().greaterOrEqual(0));
    }

    private static Arbitrary<Bytes> bytes() {
        return Arbitraries.bytes().array(byte[].class).ofMaxSize(40).map(Bytes::copyOf);
    }

    private static Arbitrary<Optional<Bytes>> maybeBytes() {
        return bytes().optional(0.7);
    }

    @Provide
    Arbitrary<ClientRequest> requests() {
        Arbitrary<Long> id = ids();
        return Arbitraries.oneOf(
                id.map(ClientRequest.Register::new),
                Combinators.combine(id, id, id, bytes(), bytes()).as(ClientRequest.Put::new),
                Combinators.combine(id, id, id, bytes()).as(ClientRequest.Delete::new),
                Combinators.combine(id, id, id, bytes(), maybeBytes(), bytes()).as(ClientRequest.CompareAndSet::new),
                Combinators.combine(id, bytes(), Arbitraries.of(ReadMode.class)).as(ClientRequest.Get::new));
    }

    @Provide
    Arbitrary<Result> results() {
        return Arbitraries.oneOf(
                maybeBytes().map(Result.Ok::new),
                Arbitraries.just(new Result.NotFound()),
                maybeBytes().map(Result.CasFailed::new),
                ids().map(Result.Registered::new),
                Arbitraries.integers().between(1, 5).optional(0.5).map(Result.NotLeader::new),
                Arbitraries.just(new Result.Busy()),
                Arbitraries.just(new Result.SessionExpired()),
                Arbitraries.just(new Result.KeyTooLarge()),
                Arbitraries.just(new Result.ValueTooLarge()));
    }
}
