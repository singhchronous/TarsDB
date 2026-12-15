package io.tarsdb.common;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.junit.ArchTests;
import io.tarsdb.common.arch.DeterminismRules;

/** tars-common is a core module: its production classes must obey the determinism rules (design 5.4). */
@AnalyzeClasses(packages = "io.tarsdb.common", importOptions = ImportOption.DoNotIncludeTests.class)
class CommonDeterminismTest {

    @ArchTest
    static final ArchTests DETERMINISM = ArchTests.in(DeterminismRules.class);
}
