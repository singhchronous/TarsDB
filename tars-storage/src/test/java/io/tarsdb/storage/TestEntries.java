package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;

/**
 * Generators for the format tests: sorted lists of internal entries whose keys collide and share prefixes,
 * because that is where prefix compression and "newest version first" can go wrong.
 */
final class TestEntries {

    private TestEntries() {}

    /** User keys of 1 to 6 bytes from a 3-letter alphabet: many shared prefixes, many repeats. */
    static Arbitrary<Bytes> userKeys() {
        return Arbitraries.strings()
                .withChars('a', 'b', 'c')
                .ofMinLength(1)
                .ofMaxLength(6)
                .map(Bytes::ofUtf8);
    }

    static Arbitrary<Entry> entries() {
        return Combinators.combine(
                        userKeys(),
                        Arbitraries.longs().between(0, InternalKey.MAX_SEQUENCE),
                        Arbitraries.of(ValueType.class),
                        Arbitraries.strings().ofMaxLength(40))
                .as((key, sequence, type, value) -> new Entry(
                        new InternalKey(key, sequence, type),
                        type == ValueType.DELETE ? Bytes.EMPTY : Bytes.ofUtf8(value)));
    }

    /** Distinct entries in internal-key order. */
    static Arbitrary<List<Entry>> sorted(int maxSize) {
        return entries().list().ofMaxSize(maxSize).map(TestEntries::sortAndDedupe);
    }

    static List<Entry> sortAndDedupe(List<Entry> entries) {
        TreeMap<InternalKey, Entry> byKey = new TreeMap<>();
        for (Entry entry : entries) {
            // One version per (key, sequence): a real engine never writes a key twice at one sequence.
            byKey.putIfAbsent(new InternalKey(entry.key().userKey(), entry.key().sequence(), ValueType.PUT), entry);
        }
        TreeMap<InternalKey, Entry> sorted = new TreeMap<>();
        for (Entry entry : byKey.values()) {
            sorted.put(entry.key(), entry);
        }
        return new ArrayList<>(sorted.values());
    }
}
