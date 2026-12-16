package io.tarsdb.common.arch;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaCall;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import java.util.Set;

/**
 * The determinism rules of design section 5.4, as automated architecture tests, made stricter than the
 * design's wording (ADR 0018).
 *
 * <p>Code in the core modules ({@code tars-common}, {@code tars-env}, {@code tars-log}, {@code tars-storage}, {@code tars-raft},
 * {@code tars-node}, {@code tars-client}) must behave identically every time it is given the same inputs.
 * Otherwise the simulator cannot replay a failing seed. Each rule below bans one way that behaviour can
 * depend on something other than the inputs: the real clock, thread scheduling, unseeded randomness, real
 * files and sockets, hash-table iteration order, identity hashes and parallel streams.
 *
 * <p>Each core module runs every rule against its own classes with a one-line test, for example:
 *
 * <pre>{@code
 * @AnalyzeClasses(packages = "io.tarsdb.storage", importOptions = ImportOption.DoNotIncludeTests.class)
 * class StorageDeterminismTest {
 *     @ArchTest static final ArchTests rules = ArchTests.in(DeterminismRules.class);
 * }
 * }</pre>
 *
 * <p><b>What these rules cannot see.</b> They inspect compiled bytecode, so they are deliberately stricter
 * than the design's wording in places, and still not complete:
 *
 * <ul>
 *   <li>The design forbids iterating a hash map "when order affects behaviour". A tool cannot decide that,
 *       so the rules ban the hash-ordered collections outright, including {@code Set.of} and {@code Map.of},
 *       whose iteration order is randomised on every JVM start. Use {@code TreeMap}, {@code LinkedHashMap}
 *       or lists.
 *   <li>A {@code synchronized} <em>block</em> is not visible as a modifier; only {@code synchronized}
 *       methods are caught. Banning {@code Thread} and {@code java.util.concurrent} catches the rest of
 *       the threading toolkit.
 *   <li>A default {@code hashCode()} reached through an interface, and string concatenation of objects with
 *       a default {@code toString()}, cannot be detected.
 * </ul>
 *
 * <p>The run-twice determinism check (design 13.4) is the backstop for everything these rules miss.
 */
public final class DeterminismRules {

    private DeterminismRules() {}

    // ---- 1. Time: use env.clock() -------------------------------------------------------------------

    @ArchTest
    public static final ArchRule NO_WALL_CLOCK = noClasses()
            .should()
            .callCodeUnitWhere(calls(
                    "a real clock (System.currentTimeMillis, System.nanoTime, java.time ...now())",
                    c -> (owner(c, "java.lang.System")
                                    && Set.of("currentTimeMillis", "nanoTime").contains(c.getName()))
                            || (c.getTargetOwner().getPackageName().equals("java.time")
                                    && (c.getName().equals("now") || c.getName().startsWith("system")))))
            .orShould()
            .dependOnClassesThat(named("java.time.Clock", "java.time.InstantSource"))
            .because("time must come from env.clock(), which the simulator controls (design 5.4)");

    // ---- 2. Threads: use the event loop and env.background() ---------------------------------------

    @ArchTest
    public static final ArchRule NO_THREADS = noClasses()
            .should()
            .dependOnClassesThat(DescribedPredicate.describe(
                    "are threads, executors, locks or timers",
                    (JavaClass c) -> Set.of(
                                            "java.lang.Thread",
                                            "java.lang.ThreadGroup",
                                            "java.lang.ThreadLocal",
                                            "java.lang.InheritableThreadLocal",
                                            "java.util.Timer",
                                            "java.util.TimerTask")
                                    .contains(c.getName())
                            || (c.getPackageName().startsWith("java.util.concurrent")
                                    && !c.getName().equals("java.util.concurrent.TimeUnit"))))
            .orShould()
            .callCodeUnitWhere(calls(
                    "Object.wait/notify/notifyAll",
                    c -> owner(c, "java.lang.Object")
                            && Set.of("wait", "notify", "notifyAll").contains(c.getName())))
            .because("core state is touched by one thread, the event loop; heavy work goes through"
                    + " env.background() (design 5.4, 5.5)");

    @ArchTest
    public static final ArchRule NO_SYNCHRONIZED_METHODS = noMethods()
            .should()
            .haveModifier(JavaModifier.SYNCHRONIZED)
            .because("the single-threaded core needs no locks, and locks imply threads (design 5.5)");

    // ---- 3. Randomness: use env.random() -------------------------------------------------------------

    @ArchTest
    public static final ArchRule NO_UNSEEDED_RANDOMNESS = noClasses()
            .should()
            .dependOnClassesThat(DescribedPredicate.describe(
                    "are random number generators",
                    (JavaClass c) ->
                            Set.of("java.util.Random", "java.util.SplittableRandom", "java.security.SecureRandom")
                                            .contains(c.getName())
                                    || c.getPackageName().equals("java.util.random")))
            .orShould()
            .callCodeUnitWhere(calls(
                    "Math.random, StrictMath.random or UUID.randomUUID",
                    c -> (owner(c, "java.lang.Math") || owner(c, "java.lang.StrictMath"))
                                    && c.getName().equals("random")
                            || owner(c, "java.util.UUID") && c.getName().equals("randomUUID")))
            .because("every random choice must come from env.random(), derived from the run's seed (design 5.4)");

    // ---- 4. Files, sockets and the process environment: use env.storage() and env.network() --------

    @ArchTest
    public static final ArchRule NO_REAL_IO = noClasses()
            .should()
            .dependOnClassesThat(DescribedPredicate.describe(
                    "are real file, socket or process classes",
                    (JavaClass c) -> c.getPackageName().startsWith("java.nio.file")
                            || c.getPackageName().startsWith("java.nio.channels")
                            || c.getPackageName().startsWith("java.net")
                            || Set.of(
                                            "java.io.File",
                                            "java.io.FileInputStream",
                                            "java.io.FileOutputStream",
                                            "java.io.FileReader",
                                            "java.io.FileWriter",
                                            "java.io.RandomAccessFile",
                                            "java.io.FileDescriptor",
                                            "java.io.Console",
                                            "java.lang.ProcessBuilder",
                                            "java.lang.Runtime")
                                    .contains(c.getName())))
            .orShould()
            .accessField(System.class, "out")
            .orShould()
            .accessField(System.class, "err")
            .orShould()
            .accessField(System.class, "in")
            .orShould()
            .callCodeUnitWhere(calls(
                    "System.getenv, getProperty, getProperties or exit",
                    c -> owner(c, "java.lang.System")
                            && Set.of("getenv", "getProperty", "getProperties", "exit")
                                    .contains(c.getName())))
            .because("files and messages go through env.storage() and env.network(), so the simulator can"
                    + " crash the disk and drop messages; configuration is passed in, not read from the"
                    + " process environment (design 5.4)");

    // ---- 5. Iteration order: use TreeMap, LinkedHashMap or lists -------------------------------------

    @ArchTest
    public static final ArchRule NO_HASH_ORDERED_COLLECTIONS = noClasses()
            .should()
            .dependOnClassesThat(named(
                    "java.util.HashMap",
                    "java.util.HashSet",
                    "java.util.Hashtable",
                    "java.util.IdentityHashMap",
                    "java.util.WeakHashMap"))
            .orShould()
            .callCodeUnitWhere(calls(
                    "Set.of/copyOf, Map.of/ofEntries/copyOf, or Collectors that build hash maps or sets",
                    c -> (owner(c, "java.util.Set") && Set.of("of", "copyOf").contains(c.getName()))
                            || (owner(c, "java.util.Map")
                                    && Set.of("of", "ofEntries", "copyOf").contains(c.getName()))
                            || (owner(c, "java.util.stream.Collectors")
                                    && Set.of(
                                                    "toSet",
                                                    "toUnmodifiableSet",
                                                    "toMap",
                                                    "toUnmodifiableMap",
                                                    "toConcurrentMap",
                                                    "groupingBy",
                                                    "groupingByConcurrent")
                                            .contains(c.getName()))))
            .because("hash-table iteration order can differ between runs; Set.of and Map.of are randomised on"
                    + " every JVM start (design 5.4)");

    // ---- 6. Identity hashes: hash by value ----------------------------------------------------------

    @ArchTest
    public static final ArchRule NO_IDENTITY_HASHES = noClasses()
            .should()
            .callCodeUnitWhere(calls(
                    "System.identityHashCode or the default Object.hashCode",
                    c -> (owner(c, "java.lang.System") && c.getName().equals("identityHashCode"))
                            || (owner(c, "java.lang.Object") && c.getName().equals("hashCode"))))
            .because("identity hashes depend on memory layout and differ between runs (design 5.4)");

    // ---- 7. Parallel streams: write sequential code -------------------------------------------------

    @ArchTest
    public static final ArchRule NO_PARALLEL_STREAMS = noClasses()
            .should()
            .callCodeUnitWhere(calls(
                    "parallelStream, Stream.parallel or Arrays.parallel*",
                    c -> c.getName().equals("parallelStream")
                            || (c.getTargetOwner().getPackageName().equals("java.util.stream")
                                    && c.getName().equals("parallel"))
                            || (owner(c, "java.util.Arrays") && c.getName().startsWith("parallel"))))
            .because("parallel streams run on a shared thread pool in an unpredictable order (design 5.4)");

    // ---- helpers ------------------------------------------------------------------------------------

    private static boolean owner(JavaCall<?> call, String className) {
        return call.getTargetOwner().getName().equals(className);
    }

    private static DescribedPredicate<JavaCall<?>> calls(
            String description, java.util.function.Predicate<JavaCall<?>> test) {
        return DescribedPredicate.describe(description, test);
    }

    private static DescribedPredicate<JavaClass> named(String... classNames) {
        Set<String> names = Set.of(classNames);
        return DescribedPredicate.describe(
                "are any of " + String.join(", ", classNames), (JavaClass c) -> names.contains(c.getName()));
    }
}
