package io.tarsdb.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.common.PlantedBug;
import io.tarsdb.common.PlantedBugs;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The plan minimiser (design 12.2, ADR 0047). */
class MinimizerTest {

    private static final FaultPlan PLAN = FaultPlan.parse("""
            tarsdb-fault-plan 1
            nodes 3
            chaos 4.000s
              at 0.500s crash 1 restart-after 0.800s
              at 1.000s pause 2 for 1.600s
            calm
            chaos 6.000s
              at 2.000s isolate-leader for 0.400s
            calm
            """);

    @Test
    void aFaultCanBeDroppedOrShortenedAndAPhaseTrimmed() {
        FaultPlan dropped = Minimizer.mapFault(PLAN, 1, Optional.empty());
        assertEquals(2, Minimizer.countFaults(dropped));
        assertEquals(
                Optional.of(new FaultPlan.Fault.Pause(2, 800_000_000L)),
                Minimizer.halve(new FaultPlan.Fault.Pause(2, 1_600_000_000L)));
        assertEquals(Optional.empty(), Minimizer.halve(new FaultPlan.Fault.Pause(2, 150_000_000L)));
        FaultPlan trimmed = Minimizer.trimPhases(PLAN);
        assertEquals(2_100_000_000L, ((FaultPlan.Phase.Chaos) trimmed.phases().get(2)).durationNanos());
    }

    @Test
    void phasesAreDroppedWithTheirCalmButNeverTheLastChaos() {
        assertEquals(2, Minimizer.dropPhases(PLAN).size());
        FaultPlan one = Minimizer.dropPhases(PLAN).getFirst();
        assertEquals(2, one.phases().size());
        assertEquals(0, Minimizer.dropPhases(one).size());
    }

    @Test
    void aFailingPlanShrinksAndStillFailsTheSameWay() {
        // design 17.1, milestone 6: "the minimiser reduces a failing plan"
        for (long seed = 1; seed <= 100; seed++) {
            PlantedBugs bugs = PlantedBugs.of(PlantedBug.B1);
            ClusterSimulation.Result original = ClusterSimulation.run(seed, bugs);
            if (original.passed()) {
                continue;
            }
            Minimizer.Minimized m = Minimizer.minimize(seed, bugs).orElseThrow();
            System.out.println("B1 seed " + seed + ": " + m.faultsBefore() + " faults reduced to " + m.faultsAfter()
                    + " in " + m.runs() + " runs");
            assertTrue(m.faultsAfter() < m.faultsBefore(), m.plan().format());
            assertEquals(original.checker(), m.result().checker());
            assertEquals(
                    m.result().failure(),
                    ClusterSimulation.run(seed, m.plan(), bugs).failure());
            return;
        }
        throw new AssertionError("B1 was not caught in 100 seeds");
    }
}
