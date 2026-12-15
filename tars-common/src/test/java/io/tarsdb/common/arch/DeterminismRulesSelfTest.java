package io.tarsdb.common.arch;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import io.tarsdb.common.arch.fixtures.Violations;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Tests the tests: every determinism rule must catch the violation it exists for.
 *
 * <p>A rule that never fails proves nothing; the same idea as the planted-bug suite (design 13.5), applied
 * to the architecture tests. This is also the permanent form of milestone 0's exit criterion: "an
 * architecture test fails when a core module calls {@code System.nanoTime()}".
 */
class DeterminismRulesSelfTest {

    static Stream<Arguments> violations() {
        return Stream.of(
                Arguments.of("NO_WALL_CLOCK", DeterminismRules.NO_WALL_CLOCK, Violations.ReadsNanoTime.class),
                Arguments.of("NO_WALL_CLOCK", DeterminismRules.NO_WALL_CLOCK, Violations.ReadsInstantNow.class),
                Arguments.of("NO_THREADS", DeterminismRules.NO_THREADS, Violations.SleepsOnAThread.class),
                Arguments.of("NO_THREADS", DeterminismRules.NO_THREADS, Violations.UsesAnExecutor.class),
                Arguments.of(
                        "NO_SYNCHRONIZED_METHODS",
                        DeterminismRules.NO_SYNCHRONIZED_METHODS,
                        Violations.HasSynchronizedMethod.class),
                Arguments.of(
                        "NO_UNSEEDED_RANDOMNESS",
                        DeterminismRules.NO_UNSEEDED_RANDOMNESS,
                        Violations.UsesUnseededRandom.class),
                Arguments.of(
                        "NO_UNSEEDED_RANDOMNESS",
                        DeterminismRules.NO_UNSEEDED_RANDOMNESS,
                        Violations.UsesMathRandom.class),
                Arguments.of(
                        "NO_UNSEEDED_RANDOMNESS",
                        DeterminismRules.NO_UNSEEDED_RANDOMNESS,
                        Violations.UsesRandomUuid.class),
                Arguments.of("NO_REAL_IO", DeterminismRules.NO_REAL_IO, Violations.OpensARealFile.class),
                Arguments.of("NO_REAL_IO", DeterminismRules.NO_REAL_IO, Violations.UsesNioFiles.class),
                Arguments.of("NO_REAL_IO", DeterminismRules.NO_REAL_IO, Violations.PrintsToStdout.class),
                Arguments.of("NO_REAL_IO", DeterminismRules.NO_REAL_IO, Violations.ReadsEnvironment.class),
                Arguments.of(
                        "NO_HASH_ORDERED_COLLECTIONS",
                        DeterminismRules.NO_HASH_ORDERED_COLLECTIONS,
                        Violations.IteratesAHashMap.class),
                Arguments.of(
                        "NO_HASH_ORDERED_COLLECTIONS",
                        DeterminismRules.NO_HASH_ORDERED_COLLECTIONS,
                        Violations.UsesSetOf.class),
                Arguments.of(
                        "NO_IDENTITY_HASHES", DeterminismRules.NO_IDENTITY_HASHES, Violations.UsesIdentityHash.class),
                Arguments.of(
                        "NO_PARALLEL_STREAMS",
                        DeterminismRules.NO_PARALLEL_STREAMS,
                        Violations.UsesParallelStream.class),
                Arguments.of(
                        "NO_PARALLEL_STREAMS",
                        DeterminismRules.NO_PARALLEL_STREAMS,
                        Violations.UsesParallelSort.class));
    }

    @ParameterizedTest(name = "{0} catches {2}")
    @MethodSource("violations")
    void ruleCatchesItsViolation(String ruleName, ArchRule rule, Class<?> offender) {
        JavaClasses classes = new ClassFileImporter().importClasses(offender);
        assertTrue(rule.evaluate(classes).hasViolation(), ruleName + " should reject " + offender.getSimpleName());
    }

    @Test
    void cleanCodePassesEveryRule() {
        JavaClasses classes = new ClassFileImporter().importClasses(Violations.Clean.class);
        for (ArchRule rule : allRules()) {
            assertFalse(
                    rule.evaluate(classes).hasViolation(),
                    () -> "clean code was rejected by: "
                            + rule.evaluate(classes).getFailureReport());
        }
    }

    private static List<ArchRule> allRules() {
        return List.of(
                DeterminismRules.NO_WALL_CLOCK,
                DeterminismRules.NO_THREADS,
                DeterminismRules.NO_SYNCHRONIZED_METHODS,
                DeterminismRules.NO_UNSEEDED_RANDOMNESS,
                DeterminismRules.NO_REAL_IO,
                DeterminismRules.NO_HASH_ORDERED_COLLECTIONS,
                DeterminismRules.NO_IDENTITY_HASHES,
                DeterminismRules.NO_PARALLEL_STREAMS);
    }
}
