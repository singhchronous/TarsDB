package io.tarsdb.raft;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.log.LogRecord;
import java.util.List;
import org.junit.jupiter.api.Test;

class RaftRecordsTest {

    private static Entry entry(long term, long index, String command) {
        return new Entry(term, index, Bytes.ofUtf8(command));
    }

    @Test
    void replayKeepsTheLastHardStateAndEveryEntry() {
        RaftRecords.Replay replay = new RaftRecords.Replay();
        replay.accept(RaftRecords.hardState(new HardState(1, 2, 0)));
        replay.accept(RaftRecords.entry(entry(1, 1, "")));
        replay.accept(RaftRecords.hardState(new HardState(3, 0, 0)));
        replay.accept(RaftRecords.entry(entry(3, 2, "x")));
        assertEquals(
                new RaftRecords.Recovered(new HardState(3, 0, 0), List.of(entry(1, 1, ""), entry(3, 2, "x"))),
                replay.result());
    }

    @Test
    void anEntryAtOrBelowTheLastIndexReplacesTheSuffix() {
        // design 7.4, ADR 0009
        RaftRecords.Replay replay = new RaftRecords.Replay();
        replay.accept(RaftRecords.entry(entry(1, 1, "a")));
        replay.accept(RaftRecords.entry(entry(1, 2, "b")));
        replay.accept(RaftRecords.entry(entry(1, 3, "c")));
        replay.accept(RaftRecords.entry(entry(2, 2, "B")));
        assertEquals(
                List.of(entry(1, 1, "a"), entry(2, 2, "B")), replay.result().entries());
    }

    @Test
    void damageIsCorruption() {
        assertThrows(
                CorruptionException.class, () -> new RaftRecords.Replay().accept(RaftRecords.entry(entry(1, 2, ""))));
        assertThrows(CorruptionException.class, () -> new RaftRecords.Replay().accept(new LogRecord(9, Bytes.EMPTY)));
        assertThrows(
                CorruptionException.class,
                () -> new RaftRecords.Replay().accept(new LogRecord(RaftRecords.HARD_STATE, Bytes.ofUtf8("short"))));
        RaftRecords.Replay replay = new RaftRecords.Replay();
        replay.accept(RaftRecords.hardState(new HardState(5, 0, 0)));
        assertThrows(CorruptionException.class, () -> replay.accept(RaftRecords.hardState(new HardState(4, 0, 0))));
    }
}
