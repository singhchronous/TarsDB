package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;

/**
 * A group of puts and deletes applied atomically: after a crash, either all of them are present or none
 * (design 6.1). One batch is one log record, and a record is either valid or dropped as a whole.
 *
 * <p>All operations in a batch share one sequence number. If a key appears twice, the later operation
 * wins, and only it is kept: two versions of one key at one sequence number would be ambiguous. Operations
 * are stored in key order, so equal batches always encode to equal bytes.
 */
public final class WriteBatch {

    /** Maximum key size (design 3.6). */
    public static final int MAX_KEY_BYTES = 1024;

    /** Maximum value size (design 3.6). */
    public static final int MAX_VALUE_BYTES = 1 << 20;

    /** One change in a batch. */
    public sealed interface Op {
        Bytes key();
    }

    /** Set {@code key} to {@code value}. */
    public record Put(Bytes key, Bytes value) implements Op {
        public Put {
            checkKey(key);
            Objects.requireNonNull(value, "value");
            if (value.length() > MAX_VALUE_BYTES) {
                throw new IllegalArgumentException("value of " + value.length() + " bytes exceeds 1 MiB");
            }
        }
    }

    /** Remove {@code key}. */
    public record Delete(Bytes key) implements Op {
        public Delete {
            checkKey(key);
        }
    }

    private static final WriteBatch EMPTY = new WriteBatch(List.of());

    private final List<Op> ops;

    private WriteBatch(List<Op> ops) {
        this.ops = ops;
    }

    /** A batch holding just {@code op}. */
    public static WriteBatch of(Op op) {
        return new WriteBatch(List.of(op));
    }

    /** A batch with no operations. */
    public static WriteBatch empty() {
        return EMPTY;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** The operations, in key order, at most one per key. */
    public List<Op> ops() {
        return ops;
    }

    /** Bytes of keys and values in the batch: the user's data, against which write amplification is measured. */
    public long userBytes() {
        long total = 0;
        for (Op op : ops) {
            total += switch (op) {
                case Put put -> put.key().length() + put.value().length();
                case Delete delete -> delete.key().length();
            };
        }
        return total;
    }

    public int size() {
        return ops.size();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof WriteBatch batch && ops.equals(batch.ops);
    }

    @Override
    public int hashCode() {
        return ops.hashCode();
    }

    @Override
    public String toString() {
        return "WriteBatch" + ops;
    }

    private static void checkKey(Bytes key) {
        Objects.requireNonNull(key, "key");
        if (key.isEmpty() || key.length() > MAX_KEY_BYTES) {
            throw new IllegalArgumentException("key must be 1 to 1,024 bytes: " + key.length());
        }
    }

    /** Collects operations; the last one for each key wins. */
    public static final class Builder {

        private final TreeMap<Bytes, Op> byKey = new TreeMap<>();

        private Builder() {}

        public Builder put(Bytes key, Bytes value) {
            return add(new Put(key, value));
        }

        public Builder delete(Bytes key) {
            return add(new Delete(key));
        }

        public Builder add(Op op) {
            byKey.put(op.key(), op);
            return this;
        }

        public WriteBatch build() {
            return byKey.isEmpty() ? EMPTY : new WriteBatch(List.copyOf(byKey.values()));
        }
    }
}
