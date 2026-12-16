package io.tarsdb.storage;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.DecodeException;
import java.util.ArrayList;
import java.util.List;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Test;

/** A bloom filter never misses a key it holds, and rarely claims one it does not (design 6.5). */
class BloomFilterTest {

    @Property
    void neverMissesAnAddedKey(@ForAll @Size(max = 300) List<byte[]> keys) {
        List<Long> hashes = new ArrayList<>();
        for (byte[] key : keys) {
            hashes.add(BloomFilter.hash(Bytes.copyOf(key)));
        }
        BloomFilter filter = BloomFilter.decode(BloomFilter.build(hashes));
        for (byte[] key : keys) {
            assertTrue(filter.mayContain(Bytes.copyOf(key)));
        }
    }

    @Test
    void falsePositiveRateIsNearTheDesignedOne() {
        int keys = 10_000;
        List<Long> hashes = new ArrayList<>();
        for (int i = 0; i < keys; i++) {
            hashes.add(BloomFilter.hash(Bytes.ofUtf8("present-" + i)));
        }
        BloomFilter filter = BloomFilter.decode(BloomFilter.build(hashes));
        int falsePositives = 0;
        int probes = 100_000;
        for (int i = 0; i < probes; i++) {
            if (filter.mayContain(Bytes.ofUtf8("absent-" + i))) {
                falsePositives++;
            }
        }
        double rate = falsePositives / (double) probes;
        // Theory says about 0.82% for 10 bits per key and 7 probes.
        assertTrue(rate < 0.012, "false-positive rate " + rate);
        assertTrue(rate > 0.004, "suspiciously low false-positive rate " + rate);
    }

    @Test
    void rejectsImpossibleProbeCounts() {
        assertThrows(DecodeException.class, () -> BloomFilter.decode(new byte[] {0, 0}));
        assertThrows(DecodeException.class, () -> BloomFilter.decode(new byte[] {0, 31}));
        assertThrows(DecodeException.class, () -> BloomFilter.decode(new byte[] {7}));
    }
}
