package io.tarsdb.sim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A machine's clock under skew and jumps, and a process's pauses (design 12.5, ADR 0046). */
class SimClockTest {

    private static final long MS = 1_000_000L;

    private final SimKernel kernel = new SimKernel(0, new Trace());
    private final SimClock clock = new SimClock(kernel);

    @Test
    void aSlowClockFallsBehindTrueTimeAndKeepsWhatItGainedWhenTheRateChanges() {
        clock.setRate(0.5);
        kernel.schedule(100 * MS, () -> {});
        kernel.runUntilIdle();
        assertEquals(50 * MS, clock.nanoTime());
        clock.setRate(2.0);
        kernel.schedule(100 * MS, () -> {});
        kernel.runUntilIdle();
        assertEquals(250 * MS, clock.nanoTime()); // 50 + 200: no step when the rate changed
    }

    @Test
    void aJumpMovesOnlyForward() {
        clock.jump(5 * MS);
        assertEquals(5 * MS, clock.nanoTime());
        assertThrows(IllegalArgumentException.class, () -> clock.jump(-1));
    }

    @Test
    void aTimerWaitsInLocalTimeSoASlowClockFiresItLate() {
        SimProcess process = new SimProcess(kernel, "n1", clock);
        clock.setRate(0.5);
        List<Long> firedAt = new ArrayList<>();
        process.schedule(100 * MS, () -> firedAt.add(kernel.nanoTime()));
        kernel.runUntilIdle();
        assertEquals(List.of(200 * MS), firedAt); // 100 ms of its own time took 200 ms of true time
    }

    @Test
    void aPausedProcessHoldsItsWorkAndDoesItInOrderWhenResumed() {
        SimProcess process = new SimProcess(kernel, "n1", clock);
        List<String> done = new ArrayList<>();
        process.pause();
        assertTrue(process.isPaused());
        process.run(() -> done.add("a"));
        process.schedule(10 * MS, () -> done.add("b"));
        kernel.runUntilIdle();
        assertEquals(List.of(), done);
        process.resume();
        assertEquals(List.of("a", "b"), done);
        assertFalse(process.isPaused());
    }

    @Test
    void aKilledProcessDropsWhatItHeld() {
        SimProcess process = new SimProcess(kernel, "n1", clock);
        List<String> done = new ArrayList<>();
        process.pause();
        process.run(() -> done.add("a"));
        process.kill();
        process.resume();
        process.run(() -> done.add("b"));
        kernel.runUntilIdle();
        assertEquals(List.of(), done);
    }
}
