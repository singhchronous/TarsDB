package io.tarsdb.common.arch.fixtures;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Deliberately broken code, one class per determinism rule, used only by {@code DeterminismRulesSelfTest}.
 *
 * <p>These classes live in test sources, so the real architecture tests (which skip test classes) never see
 * them. Each one breaks exactly one rule.
 */
@SuppressWarnings("unused")
public final class Violations {

    private Violations() {}

    /** Breaks NO_WALL_CLOCK: the classic mistake the milestone-0 exit criterion names. */
    public static final class ReadsNanoTime {
        long now() {
            return System.nanoTime();
        }
    }

    /** Breaks NO_WALL_CLOCK through java.time. */
    public static final class ReadsInstantNow {
        Object now() {
            return java.time.Instant.now();
        }
    }

    /** Breaks NO_THREADS. */
    public static final class SleepsOnAThread {
        void pause() throws InterruptedException {
            Thread.sleep(10);
        }
    }

    /** Breaks NO_THREADS through an executor. */
    public static final class UsesAnExecutor {
        ExecutorService pool() {
            return Executors.newFixedThreadPool(2);
        }
    }

    /** Breaks NO_SYNCHRONIZED_METHODS. */
    public static final class HasSynchronizedMethod {
        private int counter;

        synchronized void increment() {
            counter++;
        }
    }

    /** Breaks NO_UNSEEDED_RANDOMNESS. */
    public static final class UsesUnseededRandom {
        int roll() {
            return new Random().nextInt(6);
        }
    }

    /** Breaks NO_UNSEEDED_RANDOMNESS through Math.random. */
    public static final class UsesMathRandom {
        double roll() {
            return Math.random();
        }
    }

    /** Breaks NO_UNSEEDED_RANDOMNESS through UUID.randomUUID. */
    public static final class UsesRandomUuid {
        Object id() {
            return UUID.randomUUID();
        }
    }

    /** Breaks NO_REAL_IO with a real file. */
    public static final class OpensARealFile {
        boolean exists() {
            return new java.io.File("data").exists();
        }
    }

    /** Breaks NO_REAL_IO with java.nio.file. */
    public static final class UsesNioFiles {
        boolean exists() {
            return java.nio.file.Files.exists(java.nio.file.Path.of("data"));
        }
    }

    /** Breaks NO_REAL_IO by printing. */
    public static final class PrintsToStdout {
        void log() {
            System.out.println("hello");
        }
    }

    /** Breaks NO_REAL_IO by reading the environment. */
    public static final class ReadsEnvironment {
        String home() {
            return System.getenv("HOME");
        }
    }

    /** Breaks NO_HASH_ORDERED_COLLECTIONS. */
    public static final class IteratesAHashMap {
        int sum() {
            Map<String, Integer> m = new HashMap<>();
            m.put("a", 1);
            int total = 0;
            for (int v : m.values()) {
                total += v;
            }
            return total;
        }
    }

    /** Breaks NO_HASH_ORDERED_COLLECTIONS through Set.of, whose order is randomised per JVM. */
    public static final class UsesSetOf {
        Object firstOf() {
            return Set.of("a", "b", "c").iterator().next();
        }
    }

    /** Breaks NO_IDENTITY_HASHES. */
    public static final class UsesIdentityHash {
        int hash(Object o) {
            return System.identityHashCode(o);
        }
    }

    /** Breaks NO_PARALLEL_STREAMS. */
    public static final class UsesParallelStream {
        long count(List<Integer> values) {
            return values.parallelStream().count();
        }
    }

    /** Breaks NO_PARALLEL_STREAMS through Arrays.parallelSort. */
    public static final class UsesParallelSort {
        void sort(int[] values) {
            Arrays.parallelSort(values);
        }
    }

    /** Breaks no rule: the deterministic alternatives the rules point to. */
    public static final class Clean {
        private final TreeMap<String, Integer> sorted = new TreeMap<>();

        int sumInKeyOrder(List<Integer> values) {
            for (int i = 0; i < values.size(); i++) {
                sorted.put("k" + i, values.get(i));
            }
            int total = 0;
            for (int v : sorted.values()) {
                total += v;
            }
            return total + List.of(1, 2).size() + Arrays.hashCode(new int[] {1});
        }
    }
}
