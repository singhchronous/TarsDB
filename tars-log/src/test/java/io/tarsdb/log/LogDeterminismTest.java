package io.tarsdb.log;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.junit.ArchTests;
import io.tarsdb.common.arch.DeterminismRules;

/** tars-log is a core module: its production classes must obey the determinism rules (design 5.4). */
@AnalyzeClasses(packages = "io.tarsdb.log", importOptions = ImportOption.DoNotIncludeTests.class)
class LogDeterminismTest {

    @ArchTest
    static final ArchTests DETERMINISM = ArchTests.in(DeterminismRules.class);
}
