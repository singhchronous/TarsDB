package io.tarsdb.raft;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.PlantedBug;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.common.protocol.ReadMode;
import io.tarsdb.env.RandomSource;
import io.tarsdb.log.LogRecord;
import io.tarsdb.raft.Message.AppendEntries;
import io.tarsdb.raft.Message.AppendEntriesReply;
import io.tarsdb.raft.Message.InstallSnapshot;
import io.tarsdb.raft.Message.InstallSnapshotReply;
import io.tarsdb.raft.Message.RequestVote;
import io.tarsdb.raft.Message.RequestVoteReply;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The Raft core as a pure state machine (design 5.6, ADR 0003): it takes one input at a time and says what
 * the node must do, but performs no I/O itself. The same code runs in the simulator and in a real node.
 *
 * <p>It covers elections with PreVote (design 8.4), log replication (8.5), the commit rule (8.6),
 * CheckQuorum (8.7), ReadIndex (9.3), lease reads (9.4), log truncation and snapshots (10).
 *
 * <p><b>The log after a snapshot</b> (design 10.1, 10.2). The log holds only the entries after its
 * <em>snapshot point</em>: an index whose entries, and all before it, the storage engine already holds. The
 * point's term is kept, because the prevLogTerm check of the next entry needs it. Entries at or below the
 * point are committed, so they are the same on every node and never needed again here; a follower that
 * lacks them gets the engine's files instead (design 10.4).
 *
 * <p>Usage: call {@link #step} for each input; then {@link #takeReady} and do what it says, in order:
 * append {@code toPersist}, send {@code sendNow}, send {@code sendAfterSync} once everything appended so
 * far is durable, apply {@code committed}, then answer {@code readsReady}. Report durability back with
 * {@link Input.LogSynced}.
 */
public final class RaftCore {

    /** design 8.10: past this many uncommitted command bytes, the leader refuses new proposals (BUSY). */
    public static final long MAX_UNCOMMITTED_BYTES = 64L << 20;

    /** A read waiting for its heartbeat round (design 9.3, steps 2 to 4). */
    private record PendingRead(long readId, long readIndex, long context) {}

    private final int id;
    private final List<Integer> peers; // every other member, ascending
    private final int quorum; // a majority of all members, this node included
    private final RaftOptions options;
    private final RandomSource random;
    private final PlantedBugs bugs;

    // Durable (design 8.1): changes are written as records before anyone is told.
    private long term;
    private int votedFor; // 0: no one
    private long snapshotIndex; // the log holds the entries after this one (design 10.2)
    private long snapshotTerm; // the term of the entry at snapshotIndex; 0 if snapshotIndex is 0
    private final List<Entry> log; // entries snapshotIndex + 1, snapshotIndex + 2, ...
    private final List<Long> hashes; // hashes[i]: the sum of entry hashes from the first kept to log[i]

    // Volatile, every node.
    private long commitIndex; // highest entry known committed; never moves backward (design 8.5, step 7)
    private long durableIndex; // the log up to here is on this node's disk
    private long appliedIndex; // highest entry handed out in Ready.committed
    private Role role = Role.FOLLOWER;
    private int leaderId; // 0: unknown
    private int electionElapsed; // ticks since the election timer was last reset
    private int electionTimeout; // this timer's random timeout
    private int leaderContactElapsed; // ticks since this node last heard from a valid leader
    private final TreeSet<Integer> votes = new TreeSet<>(); // granted (pre-)votes, self included

    // Volatile, leader (design 8.5, 8.7, 9.3).
    private final TreeMap<Integer, Long> nextIndex = new TreeMap<>();
    private final TreeMap<Integer, Long> matchIndex = new TreeMap<>();

    /**
     * While leader: for each follower, the highest index known to be in its log (design 16.2: per-follower
     * match index and lag). Empty otherwise.
     */
    public java.util.SortedMap<Integer, Long> matchIndexes() {
        return role == Role.LEADER
                ? java.util.Collections.unmodifiableSortedMap(new TreeMap<>(matchIndex))
                : new TreeMap<>();
    }

    private final TreeSet<Integer> snapshotPeers = new TreeSet<>(); // being sent a snapshot (design 10.6)
    private int heartbeatElapsed; // ticks since the last heartbeat
    private int quorumElapsed; // ticks since the last CheckQuorum
    private final TreeSet<Integer> heardFrom = new TreeSet<>(); // peers that replied since then
    private long readContext; // the newest heartbeat round sent; never reset, so old echoes stay old
    private final TreeMap<Integer, Long> echoedContext = new TreeMap<>(); // newest round each peer echoed
    private final List<Long> readsWaitingForTerm = new ArrayList<>(); // design 9.3, step 1
    private final List<PendingRead> pendingReads = new ArrayList<>(); // in arrival order
    private final TreeMap<Long, Long> roundSentAt = new TreeMap<>(); // round -> clock when first sent, this term
    private boolean hasLease; // a majority has confirmed a round of this term
    private long leaseStart; // the clock when the newest confirmed round was sent
    private long now; // the node's clock, as of the latest input that carried it (ADR 0046)

    // The next Ready.
    private boolean hardStateChanged; // one HARD_STATE record per Ready carries the latest values
    private final List<LogRecord> toPersist = new ArrayList<>();
    private final List<Outbound> sendAfterSync = new ArrayList<>();
    private final List<Outbound> sendNow = new ArrayList<>();
    private final List<ReadGrant> readsReady = new ArrayList<>();
    private final List<Integer> snapshotsNeeded = new ArrayList<>();
    private final List<Ready.SnapshotChunk> snapshotChunks = new ArrayList<>();

    /**
     * @param id this node's id
     * @param members every member's id, this node included (fixed membership, ADR 0015)
     * @param recovered what this node's log said at startup; all of it is durable
     * @param appliedIndex the last entry the state machine holds (the engine's sequence, design 11.4)
     * @param random this node's own random stream, for election timeouts
     */
    public RaftCore(
            int id,
            List<Integer> members,
            RaftOptions options,
            RaftRecords.Recovered recovered,
            long appliedIndex,
            RandomSource random,
            PlantedBugs bugs) {
        if (!members.contains(id)) {
            throw new IllegalArgumentException("node " + id + " is not a member of " + members);
        }
        if (new TreeSet<>(members).size() != members.size()) {
            throw new IllegalArgumentException("duplicate member ids: " + members);
        }
        this.id = id;
        this.peers = members.stream().filter(m -> m != id).sorted().toList();
        this.quorum = members.size() / 2 + 1;
        this.options = options;
        this.random = random;
        this.bugs = bugs;
        this.term = recovered.hardState().term();
        this.votedFor = recovered.hardState().votedFor();
        this.snapshotIndex = recovered.snapshotIndex();
        this.snapshotTerm = recovered.snapshotTerm();
        this.log = new ArrayList<>();
        this.hashes = new ArrayList<>();
        for (Entry entry : recovered.entries()) {
            append(entry);
        }
        this.durableIndex = lastIndex();
        if (appliedIndex > lastIndex()) {
            // Only entries durable in this log are applied, and committed entries are never removed.
            throw new IllegalStateException(
                    "the state machine is at index " + appliedIndex + ", but the Raft log ends at " + lastIndex());
        }
        if (appliedIndex < snapshotIndex) {
            // The entries between them are gone from the log, so the state machine can never catch up. A
            // half-installed snapshot looks like this (planted bug B14, design 10.5).
            throw new IllegalStateException("the state machine is at index " + appliedIndex
                    + ", but the Raft log starts after the snapshot at " + snapshotIndex);
        }
        this.appliedIndex = appliedIndex;
        // Anything applied was committed; the recorded commit index may lag (ADR 0040).
        this.commitIndex = Math.min(Math.max(recovered.hardState().commitIndex(), appliedIndex), lastIndex());
        // A node that has just started may have confirmed a leader's lease just before it crashed, so it waits
        // a full minimum election timeout before granting pre-votes, as if it had just heard from a leader
        // (ADR 0046). Before milestone 6 it granted them at once.
        this.leaderContactElapsed = 0;
        resetElectionTimer();
    }

    // ---- Inputs ----

    /** Takes one input (design 5.6). */
    public void step(Input input) {
        switch (input) {
            case Input.Tick tick -> {
                advanceClock(tick.nowNanos());
                tick();
            }
            case Input.Receive receive -> receive(receive.from(), receive.message());
            case Input.Propose propose -> propose(propose.command());
            case Input.LogSynced synced -> logSynced(synced.index());
            case Input.ReadRequest read -> {
                advanceClock(read.nowNanos());
                readRequest(read.readId(), read.mode());
            }
            case Input.Compact compact -> compact(compact.index());
            case Input.SnapshotInstalled installed -> snapshotInstalled(installed.index(), installed.term());
        }
    }

    /** What the node must now do; clears it. */
    public Ready takeReady() {
        if (hardStateChanged) {
            // Written after this step's entries and marks. The log becomes durable in order, so a durable hard
            // state then vouches only for entries already on disk: its commit index never points at entries a
            // crash or a failed fsync lost, which a restart would replace with older ones (docs/bugs/0005).
            // It lands in the segment a mark opens; the node deletes older segments only once it is durable
            // too (ADR 0049, docs/bugs/0006).
            toPersist.addLast(RaftRecords.hardState(hardState()));
            hardStateChanged = false;
        }
        // Apply only what is committed and on this node's own disk, so the state machine never runs ahead
        // of a log that a crash could shorten (ADR 0040).
        List<Entry> committed = new ArrayList<>();
        long applyTo = Math.min(commitIndex, durableIndex);
        while (appliedIndex < applyTo) {
            appliedIndex++;
            committed.add(entryAt(appliedIndex));
        }
        releaseReads();
        Ready ready =
                new Ready(toPersist, sendAfterSync, sendNow, committed, readsReady, snapshotsNeeded, snapshotChunks);
        toPersist.clear();
        sendAfterSync.clear();
        sendNow.clear();
        readsReady.clear();
        snapshotsNeeded.clear();
        snapshotChunks.clear();
        return ready;
    }

    private void advanceClock(long nanos) {
        now = Math.max(now, nanos);
    }

    private void tick() {
        if (role == Role.LEADER) {
            heartbeatElapsed++;
            if (heartbeatElapsed >= options.heartbeatTicks()) {
                broadcastAppend();
            }
            quorumElapsed++;
            if (quorumElapsed >= options.electionTicksMin()) {
                checkQuorum();
            }
            return;
        }
        electionElapsed++;
        leaderContactElapsed++;
        if (electionElapsed >= electionTimeout) {
            startPreVote();
        }
    }

    private void receive(int from, Message message) {
        if (!peers.contains(from)) {
            return; // not a member: ignore (fixed membership, ADR 0015)
        }
        // A pre-vote request carries a term the sender has not adopted, and a granted pre-vote reply echoes
        // it, so neither raises anyone's term: that is the point of PreVote (design 8.4, ADR 0036).
        boolean preVoteTerm = (message instanceof RequestVote request && request.preVote())
                || (message instanceof RequestVoteReply reply && reply.preVote() && reply.granted());
        if (!preVoteTerm && message.term() > term) {
            // design 8.3, rule 1: adopt the higher term, clear the vote, become a follower
            becomeFollower(message.term(), message instanceof AppendEntries ae ? ae.leaderId() : 0);
        }
        switch (message) {
            case RequestVote request -> onRequestVote(from, request);
            case RequestVoteReply reply -> onRequestVoteReply(from, reply);
            case AppendEntries append -> onAppendEntries(from, append);
            case AppendEntriesReply reply -> onAppendEntriesReply(from, reply);
            case InstallSnapshot install -> onInstallSnapshot(from, install);
            case InstallSnapshotReply reply -> onInstallSnapshotReply(from, reply);
        }
    }

    /** design 5.8, steps 3 and 4: the leader appends a command and sends it to every follower. */
    private void propose(Bytes command) {
        if (role != Role.LEADER) {
            throw new IllegalStateException("only a leader takes proposals; node " + id + " is " + role);
        }
        appendAndPersist(new Entry(term, lastIndex() + 1, command));
        for (int peer : peers) {
            sendAppend(peer);
        }
        advanceCommit(); // a single-member cluster commits on its own durability
    }

    private void logSynced(long index) {
        // The node never reports past the log as it now stands, but a truncation may have happened since.
        durableIndex = Math.max(durableIndex, Math.min(index, lastIndex()));
        advanceCommit(); // design 5.8, step 6: the leader counts itself once its own copy is durable
    }

    // ---- Elections (design 8.4) ----

    /** Step 1: ask whether peers would vote, without raising the term. */
    private void startPreVote() {
        role = Role.PRE_CANDIDATE;
        leaderId = 0;
        votes.clear();
        votes.add(id);
        resetElectionTimer();
        for (int peer : peers) {
            sendNow.add(new Outbound(peer, new RequestVote(term + 1, id, lastIndex(), lastTerm(), true)));
        }
        if (votes.size() >= quorum) {
            startElection(); // a single-member cluster
        }
    }

    /** Step 2: raise the term, vote for itself, and ask for votes once both are on disk. */
    private void startElection() {
        role = Role.CANDIDATE;
        leaderId = 0;
        term++;
        votedFor = id;
        persistHardState();
        votes.clear();
        votes.add(id);
        resetElectionTimer();
        for (int peer : peers) {
            // The request says "I voted for myself in this term": it waits for that to be durable.
            sendAfterSync.add(new Outbound(peer, new RequestVote(term, id, lastIndex(), lastTerm(), false)));
        }
        if (votes.size() >= quorum) {
            becomeLeader();
        }
    }

    private void onRequestVote(int from, RequestVote request) {
        boolean logOk = isUpToDate(request.lastLogIndex(), request.lastLogTerm());
        if (request.preVote()) {
            // A pre-vote is granted only if this node would vote in that term and has not heard from a
            // valid leader recently; nothing changes, so the answer can go at once.
            boolean granted = request.term() > term
                    && logOk
                    && role != Role.LEADER
                    && leaderContactElapsed >= options.electionTicksMin();
            sendNow.add(new Outbound(from, new RequestVoteReply(granted ? request.term() : term, granted, true)));
            return;
        }
        boolean granted = request.term() == term && (votedFor == 0 || votedFor == request.candidateId()) && logOk;
        if (!granted) {
            sendNow.add(new Outbound(from, new RequestVoteReply(term, false, false)));
            return;
        }
        if (votedFor != request.candidateId()) {
            votedFor = request.candidateId();
            persistHardState();
        }
        resetElectionTimer();
        Outbound reply = new Outbound(from, new RequestVoteReply(term, true, false));
        if (bugs.isOn(PlantedBug.B1)) {
            sendNow.add(reply); // B1 (ADR 0039): the grant leaves before the vote is on disk
        } else {
            sendAfterSync.add(reply); // design 5.6: no one hears of the vote until it is durable
        }
    }

    private void onRequestVoteReply(int from, RequestVoteReply reply) {
        if (reply.preVote()) {
            if (role == Role.PRE_CANDIDATE && reply.granted() && reply.term() == term + 1) {
                votes.add(from);
                if (votes.size() >= quorum) {
                    startElection();
                }
            }
            return;
        }
        if (role == Role.CANDIDATE && reply.term() == term && reply.granted()) {
            votes.add(from);
            if (votes.size() >= quorum) {
                becomeLeader();
            }
        }
    }

    /**
     * "At least as up to date" (design 8.4): the log whose last entry has the higher term wins; with equal
     * terms, the longer log wins. This is what guarantees a new leader holds every committed entry.
     */
    private boolean isUpToDate(long candidateLastIndex, long candidateLastTerm) {
        if (bugs.isOn(PlantedBug.B5)) {
            return true; // B5: any log will do, so a candidate missing committed entries can win
        }
        if (candidateLastTerm != lastTerm()) {
            return candidateLastTerm > lastTerm();
        }
        return candidateLastIndex >= lastIndex();
    }

    /** Step 3: on winning, append a no-op in the new term and send it at once. */
    private void becomeLeader() {
        role = Role.LEADER;
        leaderId = id;
        heardFrom.clear();
        quorumElapsed = 0;
        nextIndex.clear();
        matchIndex.clear();
        snapshotPeers.clear();
        echoedContext.clear();
        roundSentAt.clear();
        hasLease = false;
        leaseStart = Long.MIN_VALUE;
        for (int peer : peers) {
            nextIndex.put(peer, lastIndex() + 1);
            matchIndex.put(peer, 0L);
        }
        // design 8.4, 8.6: a leader may commit only entries of its own term, so it starts with one
        appendAndPersist(new Entry(term, lastIndex() + 1, Bytes.EMPTY));
        broadcastAppend();
        advanceCommit();
    }

    private void becomeFollower(long newTerm, int leader) {
        if (newTerm > term) {
            term = newTerm;
            votedFor = 0;
            persistHardState();
        }
        role = Role.FOLLOWER;
        leaderId = leader;
        snapshotPeers.clear();
        // Reads waiting on this node's leadership can no longer be answered here; the node tells clients.
        readsWaitingForTerm.clear();
        pendingReads.clear();
        hasLease = false;
        resetElectionTimer();
    }

    private void resetElectionTimer() {
        electionElapsed = 0;
        if (bugs.isOn(PlantedBug.B16)) {
            electionTimeout = options.electionTicksMin(); // B16 (ADR 0039): every node waits the same time
        } else {
            // design 8.2: drawn afresh at every reset, so two nodes rarely time out together
            electionTimeout = (int) random.nextLongBetween(options.electionTicksMin(), options.electionTicksMax());
        }
    }

    // ---- Replication: the leader's side (design 8.5, 8.6) ----

    /** A heartbeat to every follower; to a follower that is behind, it carries entries (design 8.9). */
    private void broadcastAppend() {
        heartbeatElapsed = 0;
        // Every heartbeat is a new round, so echoes keep the lease fresh (design 9.3, 9.4). The time noted is
        // the latest the core knows, never later than the real send, so a lease never starts too late.
        readContext++;
        roundSentAt.put(readContext, now);
        for (int peer : peers) {
            sendAppend(peer);
        }
    }

    /**
     * Sends {@code peer} the entries from its next index, up to {@link RaftOptions#maxBatchBytes}, with the index and
     * term of the entry before them, and then moves the next index past them (pipelining, ADR 0057).
     *
     * <p>Why move it before the follower answers: without that, every proposal and every reply re-sent all the
     * entries not yet acknowledged, and each re-send drew a reply that re-sent them again. At 1,500 requests a
     * second that was 249 frames and 332 KB sent per request. The next index is only the leader's guess of
     * where to send from; safety rests on the follower's log-matching check (design 8.5), so a wrong guess
     * costs a rejection, never a wrong commit.
     *
     * <p>A lost message is repaired by the next one: it arrives with a previous index the follower does not
     * have, the follower rejects it, and the rejection moves the next index back (ADR 0040). A heartbeat with
     * no new entries does the same when nothing else is sent.
     */
    private static final int ENTRY_HEADER_BYTES = 16; // term and index, 8 bytes each

    private void sendAppend(int peer) {
        if (snapshotPeers.contains(peer)) {
            return; // design 10.6: no entries while a snapshot is on its way; its chunks keep the peer in touch
        }
        long next = nextIndex.get(peer);
        if (next <= snapshotIndex) {
            // design 10.4: the entries this follower needs next are deleted; it needs the engine's files
            snapshotPeers.add(peer);
            snapshotsNeeded.add(peer);
            return;
        }
        long prev = next - 1;
        List<Entry> entries = new ArrayList<>();
        long bytes = 0;
        for (long i = next; i <= lastIndex(); i++) {
            Entry entry = entryAt(i);
            // Each entry costs its term and index too, so empty no-ops still fill a batch (ADR 0040).
            long size = ENTRY_HEADER_BYTES + entry.command().length();
            if (!entries.isEmpty() && bytes + size > options.maxBatchBytes()) {
                break;
            }
            entries.add(entry);
            bytes += size;
        }
        sendNow.add(
                new Outbound(peer, new AppendEntries(term, id, prev, termAt(prev), entries, commitIndex, readContext)));
        if (!entries.isEmpty()) {
            nextIndex.put(peer, entries.getLast().index() + 1);
        }
    }

    private void onAppendEntriesReply(int from, AppendEntriesReply reply) {
        if (role != Role.LEADER || reply.term() != term) {
            return; // a reply to an earlier term; a higher term was handled in receive()
        }
        heardFrom.add(from);
        // design 9.3, step 4: any answer in this term shows the follower still knows this node as leader
        echoedContext.merge(from, reply.readContext(), Math::max);
        renewLease();
        if (snapshotPeers.contains(from)) {
            // A late answer to an earlier request: the snapshot decides where this follower goes next.
            if (reply.success()) {
                matchIndex.put(from, Math.max(matchIndex.get(from), reply.matchIndex()));
                advanceCommit();
            }
            return;
        }
        if (reply.success()) {
            // Replies can arrive out of order: keep the larger match (design 8.5).
            long match = Math.max(matchIndex.get(from), reply.matchIndex());
            matchIndex.put(from, match);
            // Entries sent after the ones this reply covers may still be on their way: never move back here.
            nextIndex.put(from, Math.max(nextIndex.get(from), match + 1));
            advanceCommit();
        } else {
            long next = reply.conflictIndex();
            if (reply.conflictTerm() > 0) {
                long lastOfTerm = lastIndexOfTerm(reply.conflictTerm());
                if (lastOfTerm > 0) {
                    next = lastOfTerm + 1; // skip a whole term per round trip (design 8.5)
                }
            }
            // A late rejection must not move the leader back past what the follower is known to hold.
            next = Math.max(next, matchIndex.get(from) + 1);
            nextIndex.put(from, Math.max(1, Math.min(next, lastIndex() + 1)));
        }
        if (!reply.success() || nextIndex.get(from) <= lastIndex()) {
            sendAppend(from);
        }
    }

    /**
     * design 8.6: commit index N once a majority holds it durably and the entry at N is of this leader's
     * term. Earlier entries are then committed too, by log matching.
     */
    private void advanceCommit() {
        if (role != Role.LEADER) {
            return;
        }
        for (long n = lastIndex(); n > commitIndex; n--) {
            if (termAt(n) != term && !bugs.isOn(PlantedBug.B2)) {
                // B2 skips this: an old-term entry on a majority can still be overwritten (Figure 8).
                break; // terms only fall going back, so no earlier entry is of this term either
            }
            int copies = durableIndex >= n ? 1 : 0;
            for (long match : matchIndex.values()) {
                if (match >= n) {
                    copies++;
                }
            }
            if (copies >= quorum) {
                commitIndex = n;
                startReadsWaitingForTerm();
                return;
            }
        }
    }

    // ---- Replication: the follower's side (design 8.5) ----

    private void onAppendEntries(int from, AppendEntries append) {
        if (append.term() < term) {
            // design 8.5, step 1, and 8.3, rule 2: tell the old leader it is out of date
            sendNow.add(new Outbound(from, new AppendEntriesReply(term, false, 0, 0, 0, append.readContext())));
            return;
        }
        if (role == Role.LEADER) {
            // Two leaders in one term: election safety is broken. The simulator's checker reports it; the
            // core does not try to repair it.
            return;
        }
        if (role != Role.FOLLOWER || leaderId != append.leaderId()) {
            becomeFollower(term, append.leaderId());
        }
        // Step 2: this is a valid leader.
        resetElectionTimer();
        leaderContactElapsed = 0;

        long prev = append.prevLogIndex();
        long prevTerm = append.prevLogTerm();
        long lastNew = prev + append.entries().size();
        List<Entry> entries = append.entries();
        if (prev < snapshotIndex) {
            // design 10.6: entries up to the snapshot point are committed, so they match the leader's; skip them
            int skip = (int) Math.min(entries.size(), snapshotIndex - prev);
            if (skip > 0) {
                prevTerm = entries.get(skip - 1).term();
            }
            entries = entries.subList(skip, entries.size());
            prev += skip;
            if (prev < snapshotIndex) {
                // Everything this request carries is already in the engine, durably.
                accept(from, append, lastNew);
                return;
            }
        }
        if (prev > lastIndex()) {
            // Step 3: no entry there; ask for what comes after this log's end.
            reject(from, append, lastIndex() + 1, 0);
            return;
        }
        if (termAt(prev) != prevTerm) {
            // Step 4: a different entry there; report its term and where that term starts.
            long conflictTerm = termAt(prev);
            long first = prev;
            while (first > snapshotIndex + 1 && termAt(first - 1) == conflictTerm) {
                first--;
            }
            reject(from, append, first, conflictTerm);
            return;
        }
        // Step 5: delete only at a real conflict, then append what is missing. A late, shorter request
        // must not cut off newer entries that are already correct.
        for (Entry entry : entries) {
            if (entry.index() <= lastIndex()) {
                if (termAt(entry.index()) == entry.term()) {
                    continue;
                }
                truncateFrom(entry.index());
            }
            appendAndPersist(entry);
        }
        if (bugs.isOn(PlantedBug.B3) && lastIndex() > lastNew) {
            truncateFrom(lastNew + 1); // B3: trusts the request's length, so an old one deletes newer entries
        }
        accept(from, append, lastNew);
    }

    /** Steps 6 and 7 of a successful AppendEntries: everything up to {@code lastNew} matches the leader's log. */
    private void accept(int from, AppendEntries append, long lastNew) {
        // Step 6: success, sent only once everything appended so far is durable.
        Outbound reply = new Outbound(from, new AppendEntriesReply(term, true, lastNew, 0, 0, append.readContext()));
        if (bugs.isOn(PlantedBug.B4)) {
            sendNow.add(reply); // B4: claims entries the disk may not hold yet
        } else {
            sendAfterSync.add(reply); // design 5.6
        }
        // Step 7: commit up to what the leader has committed, as far as this request vouches for.
        if (append.leaderCommit() > commitIndex) {
            commitIndex = Math.max(commitIndex, Math.min(append.leaderCommit(), lastNew));
        }
    }

    // ---- Snapshots (design 10) ----

    /**
     * design 10.4, follower: a chunk of a snapshot. The node stores it and answers; the core only checks that
     * it comes from the current leader, and treats it like a heartbeat.
     */
    private void onInstallSnapshot(int from, InstallSnapshot install) {
        if (install.term() < term) {
            sendNow.add(new Outbound(from, new InstallSnapshotReply(term, install.lastIncludedIndex(), 0, false)));
            return;
        }
        if (role == Role.LEADER) {
            return; // two leaders in one term: the checker reports it
        }
        if (role != Role.FOLLOWER || leaderId != install.leaderId()) {
            becomeFollower(term, install.leaderId());
        }
        resetElectionTimer();
        leaderContactElapsed = 0;
        if (install.lastIncludedIndex() <= commitIndex) {
            // design 10.6: this node already has everything in it; the leader may send entries after it
            sendNow.add(new Outbound(from, new InstallSnapshotReply(term, install.lastIncludedIndex(), 0, true)));
            return;
        }
        snapshotChunks.add(new Ready.SnapshotChunk(from, install));
    }

    /** design 10.4, leader: the transfer is over once the follower says it is done. */
    private void onInstallSnapshotReply(int from, InstallSnapshotReply reply) {
        if (role != Role.LEADER || reply.term() != term) {
            return;
        }
        heardFrom.add(from); // the follower is alive and follows this leader (design 8.7)
        if (reply.done() && snapshotPeers.remove(from)) {
            // Its engine holds everything up to the snapshot: send what comes after. The match is left alone,
            // because a follower that already had the data may not have it on disk yet; its next AppendEntries
            // success says what it holds.
            nextIndex.put(from, Math.max(nextIndex.get(from), reply.lastIncludedIndex() + 1));
            sendAppend(from);
        }
    }

    /**
     * design 10.2: the engine holds every entry up to {@code index} durably, they are committed, and the node
     * judges them old enough, so the log forgets them. A SNAPSHOT_MARK records the new start, and the hard state
     * is written again beside it, so the segments before it can be deleted whole (ADR 0049).
     */
    private void compact(long index) {
        if (index <= snapshotIndex) {
            return;
        }
        if (index > appliedIndex || index > commitIndex) {
            throw new IllegalArgumentException(
                    "cannot compact to " + index + ": applied " + appliedIndex + ", committed " + commitIndex);
        }
        long newTerm = termAt(index);
        dropThrough(index);
        snapshotTerm = newTerm;
        toPersist.add(RaftRecords.snapshotMark(index, newTerm));
        persistHardState();
    }

    /**
     * design 10.5, step 3: the engine now holds a snapshot as of {@code index}. If this log has the entry at
     * {@code index} with the same term, the entries after it are kept, as the Raft paper specifies; otherwise
     * the whole log was a different history and is dropped.
     */
    private void snapshotInstalled(long index, long installedTerm) {
        if (index <= snapshotIndex) {
            return;
        }
        if (index <= lastIndex() && termAt(index) == installedTerm) {
            dropThrough(index);
            durableIndex = Math.max(durableIndex, index);
        } else {
            log.clear();
            hashes.clear();
            snapshotIndex = index;
            durableIndex = index; // the engine holds it durably; nothing after it does
        }
        snapshotTerm = installedTerm;
        commitIndex = Math.max(commitIndex, index);
        appliedIndex = Math.max(appliedIndex, index);
        toPersist.add(RaftRecords.snapshotMark(index, installedTerm));
        persistHardState();
    }

    /** Forgets the entries up to {@code index}, which this log holds, and makes it the snapshot point. */
    private void dropThrough(long index) {
        int dropped = (int) (index - snapshotIndex);
        long droppedHash = hashes.get(dropped - 1);
        log.subList(0, dropped).clear();
        hashes.subList(0, dropped).clear();
        hashes.replaceAll(h -> h - droppedHash);
        snapshotIndex = index;
    }

    private void reject(int to, AppendEntries append, long conflictIndex, long conflictTerm) {
        sendNow.add(new Outbound(
                to, new AppendEntriesReply(term, false, 0, conflictIndex, conflictTerm, append.readContext())));
    }

    // ---- CheckQuorum (design 8.7) ----

    /** A leader that has not heard from a majority in an election timeout steps down. */
    private void checkQuorum() {
        quorumElapsed = 0;
        if (heardFrom.size() + 1 < quorum) {
            becomeFollower(term, 0);
        }
        heardFrom.clear();
    }

    // ---- ReadIndex (design 9.3; built in milestone 5, ADR 0045) and leases (9.4, ADR 0046) ----

    private void readRequest(long readId, ReadMode mode) {
        if (role != Role.LEADER) {
            throw new IllegalStateException("only a leader serves reads; node " + id + " is " + role);
        }
        if (!committedInThisTerm() && !bugs.isOn(PlantedBug.B8)) {
            readsWaitingForTerm.add(readId); // step 1: the no-op is not committed yet
            return; // B8 skips this wait, so the read index may miss entries earlier leaders committed
        }
        if (mode == ReadMode.LEASE && leaseValid()) {
            // No round needed: a majority confirmed this leader recently enough that no other can exist yet.
            pendingReads.add(new PendingRead(readId, commitIndex, 0));
            return;
        }
        startRead(readId); // ReadIndex; also a lease read whose lease has run out
    }

    private boolean leaseValid() {
        return hasLease && now - leaseStart < options.leaseNanos();
    }

    /** The newest round a majority has echoed starts the lease from when that round was sent. */
    private void renewLease() {
        var sent = roundSentAt.floorEntry(confirmedContext());
        if (sent != null) {
            hasLease = true;
            leaseStart = Math.max(leaseStart, sent.getValue());
            roundSentAt.headMap(sent.getKey(), false).clear(); // older rounds can no longer start a newer lease
        }
    }

    /** Step 1: until it has committed an entry of its own term, a leader's commit index may lag reality. */
    private boolean committedInThisTerm() {
        return commitIndex > 0 && termAt(commitIndex) == term;
    }

    private void startReadsWaitingForTerm() {
        if (!readsWaitingForTerm.isEmpty() && committedInThisTerm()) {
            List<Long> waiting = List.copyOf(readsWaitingForTerm);
            readsWaitingForTerm.clear();
            for (long readId : waiting) {
                startRead(readId);
            }
        }
    }

    /**
     * Steps 2 and 3: note the commit index as the read index, and join the next heartbeat round. One round
     * is in flight at a time; reads arriving meanwhile share the round after it.
     */
    private void startRead(long readId) {
        boolean roundInFlight = pendingReads.stream().anyMatch(r -> r.context() == readContext);
        pendingReads.add(new PendingRead(readId, commitIndex, readContext + 1));
        if (!roundInFlight) {
            startReadRound();
        }
    }

    private void startReadRound() {
        broadcastAppend(); // a new round
    }

    /**
     * Steps 4 and 5: a read is ready once a majority (this node included) has echoed its round, and its read
     * index is applied. Called as the Ready is taken, after this Ready's entries are handed out for applying.
     */
    private void releaseReads() {
        if (role != Role.LEADER || pendingReads.isEmpty()) {
            return;
        }
        long confirmed = confirmedContext();
        List<PendingRead> still = new ArrayList<>();
        for (PendingRead read : pendingReads) {
            if (read.context() <= confirmed && read.readIndex() <= appliedIndex) {
                readsReady.add(new ReadGrant(read.readId()));
            } else {
                still.add(read);
            }
        }
        pendingReads.clear();
        pendingReads.addAll(still);
        // Reads that joined after the confirmed round need a round of their own.
        if (confirmed >= readContext && pendingReads.stream().anyMatch(r -> r.context() > readContext)) {
            startReadRound();
        }
    }

    /** The newest round a majority has echoed, counting this node, which is always current. */
    private long confirmedContext() {
        int othersNeeded = quorum - 1;
        if (othersNeeded == 0) {
            return readContext;
        }
        List<Long> echoes = new ArrayList<>();
        for (int peer : peers) {
            echoes.add(echoedContext.getOrDefault(peer, 0L));
        }
        echoes.sort((a, b) -> Long.compare(b, a)); // newest first
        return echoes.get(othersNeeded - 1);
    }

    // ---- The log ----

    private void appendAndPersist(Entry entry) {
        append(entry);
        toPersist.add(RaftRecords.entry(entry));
    }

    private void append(Entry entry) {
        if (entry.index() != lastIndex() + 1) {
            throw new IllegalStateException("entry " + entry.index() + " after " + lastIndex());
        }
        long previous = hashes.isEmpty() ? 0 : hashes.getLast();
        log.add(entry);
        hashes.add(previous + entryHash(entry.index(), entry.term()));
    }

    /**
     * Removes the entry at {@code index} and everything after it (design 8.5, step 5). On disk, the next
     * entry record written at this index does the same at replay (ADR 0009).
     */
    private void truncateFrom(long index) {
        if (index <= snapshotIndex) {
            throw new IllegalStateException("entry " + index + " is committed, in the snapshot at " + snapshotIndex);
        }
        int position = (int) (index - snapshotIndex - 1);
        log.subList(position, log.size()).clear();
        hashes.subList(position, hashes.size()).clear();
        durableIndex = Math.min(durableIndex, index - 1);
    }

    private long lastIndexOfTerm(long wanted) {
        for (long i = lastIndex(); i >= Math.max(1, snapshotIndex); i--) {
            long here = termAt(i);
            if (here == wanted) {
                return i;
            }
            if (here < wanted) {
                return 0;
            }
        }
        return 0;
    }

    /**
     * A well-mixed hash of one entry's index and term. Summed over a range of the log, it fingerprints that
     * range, and a sum can be split: the range (a, b] is hash(b) minus hash(a). So a checker can compare logs
     * that start at different snapshot points (ADR 0049).
     */
    public static long entryHash(long index, long entryTerm) {
        long h = index * 0x9E3779B97F4A7C15L + entryTerm;
        h = (h ^ (h >>> 31)) * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 27)) * 0x94D049BB133111EBL;
        return h ^ (h >>> 31);
    }

    private void persistHardState() {
        hardStateChanged = true;
    }

    // ---- What the node, tests and the simulator's checkers can see ----

    public int id() {
        return id;
    }

    public Role role() {
        return role;
    }

    public long term() {
        return term;
    }

    /** The term, vote and commit index as this node holds them in memory; maybe not yet durable. */
    public HardState hardState() {
        return new HardState(term, votedFor, commitIndex);
    }

    /** Who this node voted for in the current term; 0 for no one. */
    public int votedFor() {
        return votedFor;
    }

    /** Who this node believes is leader, if anyone. */
    public Optional<Integer> leaderId() {
        return leaderId == 0 ? Optional.empty() : Optional.of(leaderId);
    }

    public long commitIndex() {
        return commitIndex;
    }

    /** The highest entry handed out for applying. */
    public long appliedIndex() {
        return appliedIndex;
    }

    /** The log is on this node's disk up to here. */
    public long durableIndex() {
        return durableIndex;
    }

    /** Command bytes not yet committed; a leader refuses proposals past {@link #MAX_UNCOMMITTED_BYTES}. */
    public long uncommittedBytes() {
        long bytes = 0;
        for (long i = commitIndex + 1; i <= lastIndex(); i++) {
            bytes += entryAt(i).command().length();
        }
        return bytes;
    }

    /** The log after the snapshot point, as this node holds it in memory. */
    public List<Entry> log() {
        return List.copyOf(log);
    }

    /** Every entry up to here is in the storage engine and gone from the log; 0 if none is (design 10.2). */
    public long snapshotIndex() {
        return snapshotIndex;
    }

    /** The term of the entry at {@link #snapshotIndex()}; 0 if that is 0. */
    public long snapshotTerm() {
        return snapshotTerm;
    }

    /** True while this leader sends {@code peer} a snapshot rather than entries (design 10.6). */
    public boolean sendingSnapshotTo(int peer) {
        return snapshotPeers.contains(peer);
    }

    /** The entry at {@code index}, after the snapshot point and up to {@link #lastIndex()}. */
    public Entry entryAt(long index) {
        if (index <= snapshotIndex) {
            throw new IllegalArgumentException("entry " + index + " is in the snapshot at " + snapshotIndex);
        }
        return log.get((int) (index - snapshotIndex - 1));
    }

    /**
     * The term of the entry at {@code index}, from the snapshot point to {@link #lastIndex()}; 0 for index 0,
     * before the first entry.
     */
    public long termAt(long index) {
        if (index == snapshotIndex) {
            return snapshotTerm;
        }
        return entryAt(index).term();
    }

    /**
     * The sum of {@link #entryHash} over the entries after the snapshot point, up to {@code index}; 0 at the
     * snapshot point. Two logs whose sums agree over a range almost surely hold the same entries there, which
     * lets a checker compare logs in constant time (ADR 0043, ADR 0049).
     */
    public long hashAfterSnapshot(long index) {
        if (index == snapshotIndex) {
            return 0;
        }
        if (index < snapshotIndex || index > lastIndex()) {
            throw new IllegalArgumentException(
                    "index " + index + " is outside the log (" + snapshotIndex + ", " + lastIndex() + "]");
        }
        return hashes.get((int) (index - snapshotIndex - 1));
    }

    public long lastIndex() {
        return snapshotIndex + log.size();
    }

    public long lastTerm() {
        return termAt(lastIndex());
    }
}
