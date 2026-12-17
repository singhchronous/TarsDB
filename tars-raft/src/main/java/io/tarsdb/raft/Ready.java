package io.tarsdb.raft;

import io.tarsdb.log.LogRecord;
import java.util.List;

/**
 * What the node must do after the core has taken some inputs (design 5.6).
 *
 * <p>The split between {@code sendAfterSync} and {@code sendNow} is Raft's most important durability rule:
 * a node must not tell anyone it voted, or that it stored entries, until that fact is on its disk. The node
 * sends {@code sendAfterSync} only once everything it has appended to its log so far is durable, not just
 * this batch's records: a repeated vote grant adds no record but still depends on the earlier one (ADR 0037).
 *
 * @param toPersist records to append to the node's log, in order
 * @param sendAfterSync messages that must wait until every record appended so far is durable
 * @param sendNow messages safe to send at once
 * @param committed entries to apply to the state machine, in index order
 * @param readsReady reads now safe to answer, once {@code committed} is applied
 */
public record Ready(
        List<LogRecord> toPersist,
        List<Outbound> sendAfterSync,
        List<Outbound> sendNow,
        List<Entry> committed,
        List<ReadGrant> readsReady) {

    public Ready {
        toPersist = List.copyOf(toPersist);
        sendAfterSync = List.copyOf(sendAfterSync);
        sendNow = List.copyOf(sendNow);
        committed = List.copyOf(committed);
        readsReady = List.copyOf(readsReady);
    }

    /** True if there is nothing to do. */
    public boolean isEmpty() {
        return toPersist.isEmpty()
                && sendAfterSync.isEmpty()
                && sendNow.isEmpty()
                && committed.isEmpty()
                && readsReady.isEmpty();
    }
}
