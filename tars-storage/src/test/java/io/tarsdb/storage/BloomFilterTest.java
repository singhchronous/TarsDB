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

    /**
     * design 15.5's bloom experiment: at 6, 10 and 14 bits per key the measured false-positive rate matches
     * design 4.5's formula {@code (1 - e^(-kn/m))^k} within a quarter of its value (ADR 0057). 100,000 keys and
     * 1,000,000 absent probes per setting, so even the 14-bit rate (about 0.12%) is over a thousand events.
     */
    @Test
    void theMeasuredRateMatchesTheFormulaAtEachSetting() {
        int keys = 100_000;
        List<Long> hashes = new ArrayList<>();
        for (int i = 0; i < keys; i++) {
            hashes.add(BloomFilter.hash(Bytes.ofUtf8("present-" + i)));
        }
        for (int bits : new int[] {6, 10, 14}) {
            int k = BloomFilter.probesFor(bits);
            BloomFilter filter = BloomFilter.decode(BloomFilter.build(hashes, bits));
            int probes = 1_000_000;
            int falsePositives = 0;
            for (int i = 0; i < probes; i++) {
                if (filter.mayContain(Bytes.ofUtf8("absent-" + i))) {
                    falsePositives++;
                }
            }
            double measured = falsePositives / (double) probes;
            double formula = Math.pow(1 - Math.exp(-(double) k / bits), k);
            System.out.printf(
                    "bloom %2d bits/key, %2d probes: measured %.4f%%, formula %.4f%%%n",
                    bits, k, 100 * measured, 100 * formula);
            assertTrue(Math.abs(measured - formula) < formula / 4, bits + " bits: " + measured + " vs " + formula);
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
