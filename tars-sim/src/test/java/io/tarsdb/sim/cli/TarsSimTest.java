package io.tarsdb.sim.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** The simulator's command line (design 12.9). */
class TarsSimTest {

    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final TarsSim sim = new TarsSim(new PrintStream(bytes, true, StandardCharsets.UTF_8));

    private String output() {
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void runReportsHowManySeedsPassed() {
        assertEquals(0, sim.execute(new String[] {"run", "--seeds", "1..8", "--threads", "4"}));
        assertTrue(output().startsWith("8 seeds, 0 failed"), output());
    }

    @Test
    void aFailingSeedExitsWithOneAndReplaysWithAReport() {
        assertEquals(1, sim.execute(new String[] {"run", "--seeds", "1..40", "--bug", "B1"}));
        String line = output().lines()
                .filter(l -> l.startsWith("FAILED seed "))
                .findFirst()
                .orElseThrow();
        String seed = line.substring("FAILED seed ".length(), line.indexOf(' ', "FAILED seed ".length()));
        bytes.reset();
        assertEquals(1, sim.execute(new String[] {"replay", "--seed", seed, "--bug", "B1"}));
        assertTrue(output().contains("checker: durability before promise"), output());
        assertTrue(output().contains("plan:\ntarsdb-fault-plan 1"), output());
    }

    @Test
    void replayWithTracePrintsEveryStep() {
        assertEquals(0, sim.execute(new String[] {"replay", "--seed", "3", "--trace"}));
        assertTrue(output().lines().anyMatch(l -> l.startsWith("1 ")), "steps are numbered from 1");
        assertTrue(output().contains("seed 3 passed"), output());
    }

    @Test
    void badArgumentsPrintTheUsage() {
        assertEquals(2, sim.execute(new String[] {"run"}));
        assertTrue(output().contains("usage:"));
        bytes.reset();
        assertEquals(2, sim.execute(new String[] {"replay", "--seed"}));
        assertEquals(2, sim.execute(new String[] {"fly"}));
    }
}
