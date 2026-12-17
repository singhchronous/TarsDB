package io.tarsdb.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.PlantedBug;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.common.protocol.Result;
import io.tarsdb.raft.Entry;
import io.tarsdb.sim.SimDisk;
import io.tarsdb.sim.SimKernel;
import io.tarsdb.sim.SimTaskRunner;
import io.tarsdb.sim.SplitMix64;
import io.tarsdb.sim.Trace;
import io.tarsdb.storage.CompactionOptions;
import io.tarsdb.storage.LsmEngine;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The state machine on its own: sessions make retried writes exactly-once (design 9.2), every node evicts the
 * same session, and after a crash re-applying the log from the engine's last flushed entry lands in the same
 * state (design 6.4, 11.4).
 */
class StateMachineTest {

    /** An engine without its own log, as under Raft, with a tiny memtable so it flushes often. */
    private static final LsmEngine.Options ENGINE = new LsmEngine.Options(
            "engine", 4096, 2 << 10, 128, 1 << 12, 4, 64 << 10, CompactionOptions.defaults(), false);

    private static final class Machine {
        final SimKernel kernel;
        final LsmEngine engine;
        final StateMachine state;

        Machine(SimDisk disk, int maxSessions, PlantedBugs bugs) throws IOException {
            kernel = new SimKernel(0, new Trace());
            engine = LsmEngine.open(disk, new SimTaskRunner(kernel, new SplitMix64(7), 1_000, 50_000), ENGINE, bugs);
            state = StateMachine.open(engine, maxSessions, bugs);
        }

        Result apply(long index, Command command) throws IOException {
            Result result = state.apply(new Entry(1, index, Command.encode(command)));
            kernel.runUntilIdle(); // let any flush finish
            return result;
        }
    }

    private static SimDisk disk() {
        return new SimDisk(new SplitMix64(1), SimDisk.Faults.none(), new Trace());
    }

    private static Bytes b(String text) {
        return Bytes.ofUtf8(text);
    }

    @Test
    void registeringGivesTheEntryIndexAsClientId() throws IOException {
        Machine m = new Machine(disk(), 10, PlantedBugs.none());
        assertEquals(Result.Ok.EMPTY, m.apply(1, new Command.Noop()));
        assertEquals(new Result.Registered(2), m.apply(2, new Command.Register()));
        assertEquals(new Result.Registered(3), m.apply(3, new Command.Register()));
        assertEquals(3, m.state.appliedIndex());
    }

    @Test
    void aRetriedWriteReturnsTheFirstResultAndChangesNothing() throws IOException {
        Machine m = new Machine(disk(), 10, PlantedBugs.none());
        m.apply(1, new Command.Register());
        assertEquals(Result.Ok.EMPTY, m.apply(2, new Command.Put(1, 1, b("k"), b("a"))));
        // Another client changes the key; then client 1's retry of its first write arrives.
        m.apply(3, new Command.Register());
        m.apply(4, new Command.Put(3, 1, b("k"), b("b")));
        assertEquals(Result.Ok.EMPTY, m.apply(5, new Command.Put(1, 1, b("k"), b("a"))));
        assertEquals(Optional.of(b("b")), m.state.get(b("k")), "the retry must not write again");
    }

    @Test
    void aRetriedCompareAndSetReturnsItsOriginalAnswer() throws IOException {
        Machine m = new Machine(disk(), 10, PlantedBugs.none());
        m.apply(1, new Command.Register());
        m.apply(2, new Command.Put(1, 1, b("k"), b("a")));
        Command cas = new Command.CompareAndSet(1, 2, b("k"), Optional.of(b("a")), b("c"));
        assertEquals(Result.Ok.EMPTY, m.apply(3, cas));
        // Run again, the same compare would now fail; the session answers with the first result instead.
        assertEquals(Result.Ok.EMPTY, m.apply(4, cas));
        assertEquals(Optional.of(b("c")), m.state.get(b("k")));
        assertEquals(
                new Result.CasFailed(Optional.of(b("c"))),
                m.apply(5, new Command.CompareAndSet(1, 3, b("k"), Optional.of(b("a")), b("d"))));
    }

    @Test
    void aStaleDuplicateChangesNothing() throws IOException {
        Machine m = new Machine(disk(), 10, PlantedBugs.none());
        m.apply(1, new Command.Register());
        m.apply(2, new Command.Put(1, 1, b("k"), b("a")));
        m.apply(3, new Command.Put(1, 2, b("k"), b("b")));
        m.apply(4, new Command.Delete(1, 1, b("k"))); // a late copy of an older write, never applied as such
        assertEquals(Optional.of(b("b")), m.state.get(b("k")));
        assertEquals(2, m.state.sessions().get(1L).lastSequence());
    }

    @Test
    void withB9ARetryIsAppliedTwice() throws IOException {
        Machine m = new Machine(disk(), 10, PlantedBugs.of(PlantedBug.B9));
        m.apply(1, new Command.Register());
        m.apply(2, new Command.Register());
        m.apply(3, new Command.Put(1, 1, b("k"), b("a")));
        m.apply(4, new Command.Put(2, 1, b("k"), b("b")));
        m.apply(5, new Command.Put(1, 1, b("k"), b("a"))); // the retry overwrites client 2's later write
        assertEquals(Optional.of(b("a")), m.state.get(b("k")));
    }

    @Test
    void theLeastRecentlyUsedSessionIsEvictedAndThenExpires() throws IOException {
        Machine m = new Machine(disk(), 2, PlantedBugs.none());
        m.apply(1, new Command.Register()); // client 1
        m.apply(2, new Command.Register()); // client 2
        m.apply(3, new Command.Put(1, 1, b("k"), b("a"))); // client 1 used last, so client 2 is the oldest
        m.apply(4, new Command.Register()); // client 4 evicts client 2
        assertEquals(List.of(1L, 4L), List.copyOf(m.state.sessions().keySet()));
        assertInstanceOf(Result.SessionExpired.class, m.apply(5, new Command.Put(2, 1, b("k"), b("x"))));
        assertEquals(Optional.of(b("a")), m.state.get(b("k")));
    }

    @Test
    void afterACrashReapplyingTheLogGivesTheSameState() throws IOException {
        // A log of registrations and writes from three clients, some retried.
        List<Command> log = new ArrayList<>();
        log.add(new Command.Noop());
        for (int c = 0; c < 3; c++) {
            log.add(new Command.Register()); // clients 2, 3, 4
        }
        for (int i = 0; i < 300; i++) {
            long client = 2 + i % 3;
            long sequence = 1 + i / 3;
            Bytes key = b("key" + i % 7);
            Command write = i % 4 == 3
                    ? new Command.CompareAndSet(client, sequence, key, Optional.empty(), b("cas" + i))
                    : new Command.Put(client, sequence, key, b("value-" + i + "-".repeat(i % 40)));
            log.add(write);
            if (i % 10 == 0) {
                log.add(write); // a retry
            }
        }

        Machine reference = new Machine(disk(), 10, PlantedBugs.none());
        List<Result> expected = new ArrayList<>();
        for (int i = 0; i < log.size(); i++) {
            expected.add(reference.apply(i + 1, log.get(i)));
        }

        SimDisk disk = disk();
        Machine first = new Machine(disk, 10, PlantedBugs.none());
        int crashAt = 250;
        for (int i = 0; i < crashAt; i++) {
            first.apply(i + 1, log.get(i));
        }
        disk.crash();

        // Without its own log the engine keeps only what it flushed; the rest comes back from the Raft log.
        Machine second = new Machine(disk, 10, PlantedBugs.none());
        long applied = second.state.appliedIndex();
        assertTrue(applied > 0 && applied < crashAt, "applied after the crash: " + applied);
        for (long index = applied + 1; index <= log.size(); index++) {
            assertEquals(
                    expected.get((int) index - 1), second.apply(index, log.get((int) index - 1)), "entry " + index);
        }
        assertEquals(reference.state.sessions(), second.state.sessions());
        for (int k = 0; k < 7; k++) {
            assertEquals(reference.state.get(b("key" + k)), second.state.get(b("key" + k)));
        }
    }

    @Test
    void anUnreadableCommandStopsTheNode() throws IOException {
        Machine m = new Machine(disk(), 10, PlantedBugs.none());
        assertThrows(CorruptionException.class, () -> m.state.apply(new Entry(1, 1, b("cgarbage"))));
    }

    @Test
    void commandsSurviveTheirEncoding() {
        List<Command> commands = List.of(
                new Command.Noop(),
                new Command.Register(),
                new Command.Put(5, 6, b("k"), b("v")),
                new Command.Delete(5, 7, b("k")),
                new Command.CompareAndSet(5, 8, b("k"), Optional.empty(), b("v")),
                new Command.CompareAndSet(5, 9, b("k"), Optional.of(b("old")), Bytes.EMPTY));
        for (Command command : commands) {
            assertEquals(command, Command.decode(Command.encode(command)));
        }
    }
}
