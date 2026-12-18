package io.tarsdb.check;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.check.RaftInvariants.EntryId;
import io.tarsdb.check.RaftInvariants.NodeView;
import io.tarsdb.common.Bytes;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Each invariant must catch a deliberate violation; a checker that cannot fail proves nothing. */
class RaftInvariantsTest {

    private static NodeView node(int id, boolean leader, long term, long durableTerm, EntryId... log) {
        return new NodeView(id, leader, term, durableTerm, 0, 0, RaftInvariants.LogView.of(List.of(log)));
    }

    private static NodeView committedNode(
            int id, boolean leader, long term, long commit, long applied, EntryId... log) {
        return new NodeView(id, leader, term, term, commit, applied, RaftInvariants.LogView.of(List.of(log)));
    }

    private static void assertViolation(String expected, Runnable action) {
        InvariantViolation v = assertThrows(InvariantViolation.class, action::run);
        assertTrue(v.getMessage().startsWith(expected), v.getMessage());
    }

    @Test
    void twoLeadersInOneTerm() {
        RaftInvariants checker = new RaftInvariants();
        checker.check(List.of(node(1, true, 3, 3)));
        checker.check(List.of(node(1, false, 3, 3))); // stepping down is fine
        assertViolation("election safety", () -> checker.check(List.of(node(2, true, 3, 3))));
    }

    @Test
    void aLeaderLogThatShrinksOrChanges() {
        RaftInvariants checker = new RaftInvariants();
        checker.check(List.of(node(1, true, 2, 2, new EntryId(1, 1), new EntryId(2, 2))));
        checker.check(List.of(node(1, true, 2, 2, new EntryId(1, 1), new EntryId(2, 2), new EntryId(3, 2))));
        assertViolation("leader append-only", () -> checker.check(List.of(node(1, true, 2, 2, new EntryId(1, 1)))));
    }

    @Test
    void logsThatShareAnEntryButDifferBeforeIt() {
        RaftInvariants checker = new RaftInvariants();
        assertViolation(
                "log matching",
                () -> checker.check(List.of(
                        node(1, false, 3, 3, new EntryId(1, 1), new EntryId(2, 3)),
                        node(2, false, 3, 3, new EntryId(1, 2), new EntryId(2, 3)))));
    }

    @Test
    void termsThatGoBackwards() {
        RaftInvariants memory = new RaftInvariants();
        memory.check(List.of(node(1, false, 5, 5)));
        assertViolation("monotonic term", () -> memory.check(List.of(node(1, false, 4, 4))));

        RaftInvariants disk = new RaftInvariants();
        disk.check(List.of(node(1, false, 5, 5)));
        disk.crashed(1);
        assertViolation("monotonic term", () -> disk.check(List.of(node(1, false, 4, 4))));

        RaftInvariants ahead = new RaftInvariants();
        assertViolation("monotonic term", () -> ahead.check(List.of(node(1, false, 3, 4))));
    }

    @Test
    void aCommitIndexThatGoesBackOrPassesTheLogOrIsOvertakenByApplying() {
        RaftInvariants checker = new RaftInvariants();
        EntryId one = new EntryId(1, 1);
        EntryId two = new EntryId(2, 1);
        checker.check(List.of(committedNode(1, false, 1, 2, 2, one, two)));
        assertViolation("monotonic commit", () -> checker.check(List.of(committedNode(1, false, 1, 1, 1, one, two))));
        assertViolation(
                "monotonic commit",
                () -> new RaftInvariants().check(List.of(committedNode(1, false, 1, 3, 0, one, two))));
        assertViolation(
                "applied is committed",
                () -> new RaftInvariants().check(List.of(committedNode(1, false, 1, 1, 2, one, two))));
    }

    @Test
    void aLeaderWithoutACommittedEntry() {
        RaftInvariants checker = new RaftInvariants();
        EntryId one = new EntryId(1, 1);
        EntryId two = new EntryId(2, 1);
        checker.check(List.of(committedNode(1, false, 1, 2, 2, one, two))); // entry 2 committed in term 1
        assertViolation("leader completeness", () -> checker.check(List.of(committedNode(2, true, 2, 0, 0, one))));
    }

    @Test
    void twoNodesCommittingDifferentEntries() {
        RaftInvariants checker = new RaftInvariants();
        checker.check(List.of(committedNode(1, false, 2, 1, 0, new EntryId(1, 1))));
        assertViolation(
                "state machine safety",
                () -> checker.check(List.of(committedNode(2, false, 2, 1, 0, new EntryId(1, 2)))));
    }

    @Test
    void twoNodesApplyingDifferentEntriesAtOneIndex() {
        RaftInvariants checker = new RaftInvariants();
        checker.applied(1, 5, 2, Bytes.ofUtf8("put a"));
        checker.applied(2, 5, 2, Bytes.ofUtf8("put a"));
        assertViolation("state machine safety", () -> checker.applied(3, 5, 3, Bytes.ofUtf8("put b")));
    }

    @Test
    void aSuccessBeforeTheEntriesAreOnDisk() {
        RaftInvariants checker = new RaftInvariants();
        checker.appendAcknowledged(2, 7, 7);
        assertViolation("durability before promise", () -> checker.appendAcknowledged(2, 8, 7));
    }

    @Test
    void aGrantBeforeTheVoteIsOnDisk() {
        RaftInvariants checker = new RaftInvariants();
        assertViolation("durability before promise", () -> checker.voteGranted(2, 4, 1, 3, 0));
    }

    @Test
    void twoGrantsInOneTerm() {
        RaftInvariants checker = new RaftInvariants();
        checker.voteGranted(2, 4, 1, 4, 1);
        checker.voteGranted(2, 4, 1, 4, 1); // the same vote again is fine
        assertViolation("one vote per term", () -> checker.voteGranted(2, 4, 3, 4, 3));
    }

    private static NodeView snapshotNode(int id, long commit, long snapshotIndex, long snapshotTerm, EntryId... log) {
        return new NodeView(
                id, false, 3, 3, commit, commit, RaftInvariants.LogView.of(snapshotIndex, snapshotTerm, List.of(log)));
    }

    @Test
    void logsAfterDifferentSnapshotPointsAreComparedWhereBothHoldEntries() {
        // ADR 0049: node 2's log starts after index 2; the committed log up to 2 stands in for its first entries
        RaftInvariants checker = new RaftInvariants();
        EntryId[] four = {new EntryId(1, 1), new EntryId(2, 1), new EntryId(3, 2), new EntryId(4, 2)};
        checker.check(List.of(committedNode(1, false, 3, 3, 3, four)));
        checker.check(List.of(
                committedNode(1, false, 3, 3, 3, four),
                snapshotNode(2, 3, 2, 1, new EntryId(3, 2), new EntryId(4, 2))));
        assertViolation(
                "log matching",
                () -> checker.check(List.of(
                        committedNode(1, false, 3, 3, 3, four),
                        snapshotNode(3, 2, 2, 1, new EntryId(3, 3), new EntryId(4, 2)))));
    }

    @Test
    void aSnapshotPastAnythingEverCommitted() {
        RaftInvariants checker = new RaftInvariants();
        checker.check(List.of(committedNode(1, false, 3, 1, 1, new EntryId(1, 1), new EntryId(2, 1))));
        assertViolation("state machine safety", () -> checker.check(List.of(snapshotNode(2, 2, 2, 1))));
    }
}
