package io.tarsdb.check;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.check.RaftInvariants.EntryId;
import io.tarsdb.check.RaftInvariants.NodeView;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Each invariant must catch a deliberate violation; a checker that cannot fail proves nothing. */
class RaftInvariantsTest {

    private static NodeView node(int id, boolean leader, long term, long durableTerm, EntryId... log) {
        return new NodeView(id, leader, term, durableTerm, List.of(log));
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
}
