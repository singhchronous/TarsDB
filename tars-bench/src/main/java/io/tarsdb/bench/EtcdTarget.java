package io.tarsdb.bench;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KV;
import io.tarsdb.common.Bytes;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * etcd under the same load, through its Java client over gRPC (design 15.4, ADR 0055). etcd's reads are
 * linearizable by default, like TarsDB's ReadIndex reads, and its writes are acknowledged once a majority
 * has them on disk: the comparison is like for like.
 */
final class EtcdTarget implements KvTarget {

    private static final long DEADLINE_SECONDS = 10; // as the TarsDB client's (design 9.6)

    private final Client client;
    private final KV kv;
    private final String description;

    EtcdTarget(List<String> endpoints) {
        this.client = Client.builder()
                .endpoints(endpoints.toArray(String[]::new))
                .connectTimeout(Duration.ofSeconds(2))
                .build();
        this.kv = client.getKVClient();
        this.description = "etcd through jetcd, endpoints " + String.join(",", endpoints) + ", linearizable reads";
    }

    @Override
    public void put(Bytes key, Bytes value, Consumer<Outcome> done) {
        finish(kv.put(bytes(key), bytes(value)), done);
    }

    @Override
    public void get(Bytes key, Consumer<Outcome> done) {
        finish(kv.get(bytes(key)), done);
    }

    private static void finish(CompletableFuture<?> call, Consumer<Outcome> done) {
        call.orTimeout(DEADLINE_SECONDS, TimeUnit.SECONDS).whenComplete((result, error) -> {
            if (error == null) {
                done.accept(Outcome.OK);
            } else {
                Throwable cause = error.getCause() != null ? error.getCause() : error;
                done.accept(cause instanceof TimeoutException ? Outcome.TIMEOUT : Outcome.FAILED);
            }
        });
    }

    private static ByteSequence bytes(Bytes b) {
        return ByteSequence.from(b.toByteArray());
    }

    @Override
    public String describe() {
        return description;
    }

    @Override
    public void close() {
        client.close();
    }
}
