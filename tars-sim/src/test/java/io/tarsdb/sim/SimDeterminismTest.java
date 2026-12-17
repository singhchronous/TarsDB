package io.tarsdb.sim;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.core.importer.Location;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.junit.ArchTests;
import io.tarsdb.common.arch.DeterminismRules;

/**
 * The simulator must replay a seed exactly, so it obeys the same determinism rules as the core (design 5.4).
 * The command line in {@code io.tarsdb.sim.cli} is left out: it prints, reads plan files and runs seeds on
 * threads, and nothing inside a simulation calls it (ADR 0047).
 */
@AnalyzeClasses(
        packages = "io.tarsdb.sim",
        importOptions = {ImportOption.DoNotIncludeTests.class, SimDeterminismTest.NotTheCommandLine.class})
class SimDeterminismTest {

    /** Leaves out the command-line package. */
    static final class NotTheCommandLine implements ImportOption {
        @Override
        public boolean includes(Location location) {
            return !location.contains("/io/tarsdb/sim/cli/");
        }
    }

    @ArchTest
    static final ArchTests DETERMINISM = ArchTests.in(DeterminismRules.class);
}
