package io.tarsdb.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class FaultPlanTest {

    private static final String EXAMPLE = """
            tarsdb-fault-plan 1
            # a comment
            nodes 3
            chaos 9.000s
              at 0.731s partition 1 | 2 3 for 2.140s
              at 1.200s cut 2 -> 1 for 1.500s
              at 2.000s bridge 2 joins 1 | 3 for 2.000s
              at 3.000s isolate-leader for 1.000s
              at 3.500s churn for 2.000s
              at 4.000s slow 1 -> 3 x100 for 2.000s
              at 5.000s loss 0.200 for 3.000s
              at 6.000s crash 3 restart-after 0.800s
              at 6.500s pause 2 for 1.500s
              at 7.000s clock 1 x0.900 for 2.000s
              at 7.200s clock-leader x0.400 for 1.000s
              at 7.500s clock-jump 2 +1.200s
              at 7.600s sync-fail 1 for 1.000s
              at 7.700s crash-install 2 restart-after 0.300s
              at 7.800s flip 3 restart-after 0.500s
            calm
            """;

    @Test
    void theExampleParsesAndFormatsBackToItself() {
        FaultPlan plan = FaultPlan.parse(EXAMPLE);
        assertEquals(3, plan.nodes());
        FaultPlan.Phase.Chaos chaos = (FaultPlan.Phase.Chaos) plan.phases().getFirst();
        assertEquals(15, chaos.faults().size());
        assertEquals(
                new FaultPlan.Fault.Bridge(2, List.of(1), List.of(3), 2_000_000_000L),
                chaos.faults().get(2).fault());
        assertEquals(
                new FaultPlan.Fault.Churn(2_000_000_000L), chaos.faults().get(4).fault());
        assertEquals(
                new FaultPlan.Fault.Pause(2, 1_500_000_000L),
                chaos.faults().get(8).fault());
        assertEquals(
                new FaultPlan.Fault.ClockSkew(1, 0.9, 2_000_000_000L),
                chaos.faults().get(9).fault());
        assertEquals(
                new FaultPlan.Fault.ClockSkewLeader(0.4, 1_000_000_000L),
                chaos.faults().get(10).fault());
        assertEquals(
                new FaultPlan.Fault.ClockJump(2, 1_200_000_000L),
                chaos.faults().get(11).fault());
        assertEquals(
                new FaultPlan.Fault.SyncFail(1, 1_000_000_000L),
                chaos.faults().get(12).fault());
        assertEquals(
                new FaultPlan.Fault.CrashInstall(2, 300_000_000L),
                chaos.faults().get(13).fault());
        assertEquals(
                new FaultPlan.Fault.Flip(3, 500_000_000L),
                chaos.faults().get(14).fault());
        assertEquals(EXAMPLE.replace("# a comment\n", ""), plan.format());
    }

    @Test
    void everyGeneratedPlanSurvivesARoundTrip() {
        for (long seed = 1; seed <= 500; seed++) {
            for (FaultPlan.Clocks clocks : FaultPlan.Clocks.values()) {
                FaultPlan plan = FaultPlan.generate(new SplitMix64(seed), clocks)
                        .withDiskFaults(new SplitMix64(seed).fork("disk"));
                assertEquals(plan, FaultPlan.parse(plan.format()), plan.format());
            }
        }
    }

    @Test
    void wellBehavedClocksStayWithinTheDriftLeasesAllowFor() {
        // ADR 0046: a lease assumes clocks within 10% of true time; only B7 plans break that
        int skews = 0;
        for (long seed = 1; seed <= 500; seed++) {
            FaultPlan plan = FaultPlan.generate(new SplitMix64(seed), FaultPlan.Clocks.WELL_BEHAVED);
            for (FaultPlan.Phase phase : plan.phases()) {
                if (!(phase instanceof FaultPlan.Phase.Chaos chaos)) {
                    continue;
                }
                for (FaultPlan.Timed timed : chaos.faults()) {
                    double rate = switch (timed.fault()) {
                        case FaultPlan.Fault.ClockSkew k -> k.rate();
                        case FaultPlan.Fault.ClockSkewLeader k -> k.rate();
                        case FaultPlan.Fault.ClockJump j -> throw new AssertionError("a jump: " + j);
                        default -> 1.0;
                    };
                    assertTrue(rate >= 0.9 && rate <= 1.1, "rate " + rate);
                    skews += rate == 1.0 ? 0 : 1;
                }
            }
        }
        assertTrue(skews > 100, "skews: " + skews);
    }

    @Test
    void mistakesAreReportedWithTheirLine() {
        assertError("nodes 3\ncalm\n", "line 1");
        assertError(
                "tarsdb-fault-plan 1\nnodes 3\nchaos 2.000s\n  at 0.500s crash 4 restart-after 1.000s\ncalm\n",
                "no node 4");
        assertError("tarsdb-fault-plan 1\nnodes 3\nchaos 2.000s\n  at 0.5s loss 0.100 for 1.000s\ncalm\n", "line 4");
        assertError(
                "tarsdb-fault-plan 1\nnodes 3\nchaos 2.000s\n  at 0.500s explode 1 for 1.000s\ncalm\n",
                "unknown fault");
        assertError(
                "tarsdb-fault-plan 1\nnodes 3\nchaos 2.000s\n  at 3.000s isolate-leader for 1.000s\ncalm\n", "outside");
        assertError("tarsdb-fault-plan 1\nnodes 3\nchaos 2.000s\n", "end with a calm phase");
        assertError(
                "tarsdb-fault-plan 1\nnodes 3\nchaos 2.000s\n  at 0.100s partition 1 2 | 2 3 for 1.000s\ncalm\n",
                "both groups");
        assertError(
                "tarsdb-fault-plan 1\nnodes 3\nchaos 2.000s\n  at 0.100s flip 1 restart-after 1.000s\n"
                        + "  at 0.200s flip 2 restart-after 1.000s\ncalm\n",
                "same node");
    }

    @Test
    void diskFaultsLeaveTheOtherFaultsAsTheyWere() {
        // ADR 0050: disk faults are drawn from their own random source and only added
        int added = 0;
        for (long seed = 1; seed <= 200; seed++) {
            FaultPlan plan = FaultPlan.generate(new SplitMix64(seed), FaultPlan.Clocks.WILD);
            FaultPlan withDisk = plan.withDiskFaults(new SplitMix64(seed).fork("disk"));
            for (int i = 0; i < plan.phases().size(); i++) {
                if (plan.phases().get(i) instanceof FaultPlan.Phase.Chaos chaos) {
                    FaultPlan.Phase.Chaos more =
                            (FaultPlan.Phase.Chaos) withDisk.phases().get(i);
                    List<FaultPlan.Timed> others = more.faults().stream()
                            .filter(t -> !(t.fault() instanceof FaultPlan.Fault.SyncFail
                                    || t.fault() instanceof FaultPlan.Fault.CrashInstall
                                    || t.fault() instanceof FaultPlan.Fault.Flip))
                            .toList();
                    assertEquals(chaos.faults(), others);
                    added += more.faults().size() - others.size();
                }
            }
        }
        assertTrue(added > 200, "disk faults added: " + added);
    }

    private static void assertError(String text, String expected) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> FaultPlan.parse(text));
        assertTrue(e.getMessage().contains(expected), e.getMessage());
    }
}
