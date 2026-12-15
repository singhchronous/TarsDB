package io.tarsdb.sim;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.junit.ArchTests;
import io.tarsdb.common.arch.DeterminismRules;

/** The simulator must replay a seed exactly, so it obeys the same determinism rules as the core (design 5.4). */
@AnalyzeClasses(packages = "io.tarsdb.sim", importOptions = ImportOption.DoNotIncludeTests.class)
class SimDeterminismTest {

    @ArchTest
    static final ArchTests DETERMINISM = ArchTests.in(DeterminismRules.class);
}
