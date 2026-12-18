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
        RaftRecords.Replay startsLate = new RaftRecords.Replay();
        startsLate.accept(RaftRecords.entry(entry(1, 2, ""))); // old segments may be gone: wait for a mark
        assertThrows(CorruptionException.class, startsLate::result, "no mark ever said where the log starts");
        assertThrows(CorruptionException.class, () -> new RaftRecords.Replay().accept(new LogRecord(9, Bytes.EMPTY)));
        assertThrows(
                CorruptionException.class,
                () -> new RaftRecords.Replay().accept(new LogRecord(RaftRecords.HARD_STATE, Bytes.ofUtf8("short"))));
        RaftRecords.Replay replay = new RaftRecords.Replay();
        replay.accept(RaftRecords.hardState(new HardState(5, 0, 0)));
        assertThrows(CorruptionException.class, () -> replay.accept(RaftRecords.hardState(new HardState(4, 0, 0))));
    }

    @Test
    void aSnapshotMarkDropsTheEntriesAtOrBelowItAndKeepsTheRest() {
        // design 10.2: local truncation
        RaftRecords.Replay replay = new RaftRecords.Replay();
        for (long i = 1; i <= 5; i++) {
            replay.accept(RaftRecords.entry(entry(1, i, "e" + i)));
        }
        replay.accept(RaftRecords.snapshotMark(3, 1));
        replay.accept(RaftRecords.entry(entry(2, 6, "e6")));
        RaftRecords.Recovered recovered = replay.result();
        assertEquals(3, recovered.snapshotIndex());
        assertEquals(1, recovered.snapshotTerm());
        assertEquals(List.of(entry(1, 4, "e4"), entry(1, 5, "e5"), entry(2, 6, "e6")), recovered.entries());
    }

    @Test
    void aSnapshotOfAnotherHistoryDropsTheWholeLog() {
        // design 10.5, step 3: the entry at the snapshot's index has a different term
        RaftRecords.Replay replay = new RaftRecords.Replay();
        replay.accept(RaftRecords.entry(entry(1, 1, "a")));
        replay.accept(RaftRecords.entry(entry(1, 2, "b")));
        replay.accept(RaftRecords.entry(entry(1, 3, "c")));
        replay.accept(RaftRecords.snapshotMark(2, 4));
        RaftRecords.Recovered recovered = replay.result();
        assertEquals(2, recovered.snapshotIndex());
        assertEquals(List.of(), recovered.entries());
    }

    @Test
    void aSnapshotPastTheEndLeavesAnEmptyLogAfterIt() {
        RaftRecords.Replay replay = new RaftRecords.Replay();
        replay.accept(RaftRecords.entry(entry(1, 1, "a")));
        replay.accept(RaftRecords.snapshotMark(10, 3));
        replay.accept(RaftRecords.entry(entry(3, 11, "k")));
        assertEquals(new RaftRecords.Recovered(HardState.INITIAL, 10, 3, List.of(entry(3, 11, "k"))), replay.result());
        assertThrows(CorruptionException.class, () -> replay.accept(RaftRecords.entry(entry(3, 13, "gap"))));
        assertThrows(CorruptionException.class, () -> replay.accept(RaftRecords.entry(entry(3, 10, "in snapshot"))));
        assertThrows(CorruptionException.class, () -> replay.accept(RaftRecords.snapshotMark(9, 3)));
    }

    @Test
    void segmentsDeletedBeforeAMarkLeaveTheLogStartingLate() {
        // ADR 0049: segments wholly at or below a durable mark were deleted; replay starts mid-log
        RaftRecords.Replay replay = new RaftRecords.Replay();
        replay.accept(RaftRecords.entry(entry(2, 7, "g")));
        replay.accept(RaftRecords.entry(entry(2, 8, "h")));
        replay.accept(RaftRecords.entry(entry(2, 9, "i")));
        replay.accept(RaftRecords.hardState(new HardState(2, 1, 8)));
        replay.accept(RaftRecords.snapshotMark(8, 2));
        RaftRecords.Recovered recovered = replay.result();
        assertEquals(8, recovered.snapshotIndex());
        assertEquals(List.of(entry(2, 9, "i")), recovered.entries());
        assertEquals(new HardState(2, 1, 8), recovered.hardState());
    }

    @Test
    void aLaterMarkCoversTheEntriesMissingAfterTheFirstMark() {
        // ADR 0049: the oldest surviving segment starts with a mark at 3, but entries 4 to 6 were in segments
        // deleted once the mark at 8 was durable
        RaftRecords.Replay replay = new RaftRecords.Replay();
        replay.accept(RaftRecords.snapshotMark(3, 1));
        replay.accept(RaftRecords.entry(entry(2, 7, "g")));
        replay.accept(RaftRecords.entry(entry(2, 8, "h")));
        replay.accept(RaftRecords.entry(entry(2, 9, "i")));
        replay.accept(RaftRecords.snapshotMark(8, 2));
        assertEquals(new RaftRecords.Recovered(HardState.INITIAL, 8, 2, List.of(entry(2, 9, "i"))), replay.result());

        RaftRecords.Replay uncovered = new RaftRecords.Replay();
        uncovered.accept(RaftRecords.snapshotMark(3, 1));
        uncovered.accept(RaftRecords.entry(entry(2, 7, "g")));
        assertThrows(CorruptionException.class, uncovered::result, "entries 4 to 6 are missing for good");
    }
}
