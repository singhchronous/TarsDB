package io.tarsdb.bench;

import java.util.SplittableRandom;

/**
 * One benchmark workload (design 15.3): how many operations, by how many concurrent clients, which keys, and
 * what share are writes.
 *
 * @param name the name in the results table
 * @param operations operations to run, warm-up included
 * @param warmup the first operations, run but not measured (design 15.2)
 * @param clients operations in flight at once
 * @param writeFraction share of operations that are writes; the rest are reads
 * @param keys which keys the operations use
 * @param keySpace keys are numbers from 0 to {@code keySpace - 1}
 * @param valueBytes size of each written value
 */
record Workload(
        String name,
        long operations,
        long warmup,
        int clients,
        double writeFraction,
        Keys keys,
        long keySpace,
        int valueBytes) {

    /** How keys are chosen. */
    enum Keys {
        /** 0, 1, 2, ... in order (sequential fill). */
        SEQUENTIAL,
        /** Uniformly at random from the key space. */
        RANDOM,
        /** Keys that were never written, to show the bloom filters at work. */
        MISSING
    }

    /** Fixed-width keys, so they sort in numeric order: {@code user0000000000000042}. */
    static byte[] key(long number) {
        String digits = Long.toString(number);
        return ("user" + "0".repeat(Math.max(0, 16 - digits.length())) + digits)
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }

    /**
     * A key no fill writes, sorting between two that it does: {@code user0000000000000042#} lies after key 42
     * and before key 43. It falls inside the files' key ranges, so only a bloom filter can rule a file out
     * (design 15.3: "read missing ... shows the bloom filters working"). A different prefix would sort outside
     * every file, and the filters would never be asked (ADR 0057).
     */
    static byte[] missingKey(long number) {
        byte[] key = key(number);
        byte[] missing = java.util.Arrays.copyOf(key, key.length + 1);
        missing[key.length] = '#';
        return missing;
    }

    /** The key for operation {@code index}, drawn with {@code random} where the mode needs it. */
    byte[] keyFor(long index, SplittableRandom random) {
        return switch (keys) {
            case SEQUENTIAL -> key(index % keySpace);
            case RANDOM -> key(random.nextLong(keySpace));
            case MISSING -> missingKey(random.nextLong(keySpace));
        };
    }

    /** A value of {@code valueBytes} random bytes (no compression is used, so their content does not matter). */
    byte[] value(SplittableRandom random) {
        byte[] value = new byte[valueBytes];
        for (int i = 0; i < value.length; i++) {
            value[i] = (byte) random.nextInt(256);
        }
        return value;
    }
}
