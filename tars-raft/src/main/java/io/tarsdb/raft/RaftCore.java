package io.tarsdb.raft;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.PlantedBug;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.env.RandomSource;
import io.tarsdb.log.LogRecord;
import io.tarsdb.raft.Message.AppendEntries;
import io.tarsdb.raft.Message.AppendEntriesReply;
import io.tarsdb.raft.Message.RequestVote;
import io.tarsdb.raft.Message.RequestVoteReply;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;

/**
 * The Raft core as a pure state machine (design 5.6, ADR 0003): it takes one input at a time and says what
 * the node must do, but performs no I/O itself. The same code runs in the simulator and in a real node.
 *
 * <p>Milestone 4 covers elections: PreVote, voting, CheckQuorum, and heartbeats. A new leader appends its
 * no-op entry to its own log, but entries are replicated only from milestone 5 (ADR 0036).
 *
 * <p>Usage: call {@link #step} for each tick and each message; then {@link #takeReady} and do what it says.
 */
public final class RaftCore {

    private final int id;
    private final List<Integer> peers; // every other member, ascending
    private final int quorum; // a majority of all members, this node included
    private final RaftOptions options;
    private final RandomSource random;
    private final PlantedBugs bugs;

    // Durable (design 8.1): changes are written as records before anyone is told.
    private long term;
    private int votedFor; // 0: no one
    private long commitIndex;
    private final List<Entry> log;

    // Volatile.
    private Role role = Role.FOLLOWER;
    private int leaderId; // 0: unknown
    private int electionElapsed; // ticks since the election timer was last reset
    private int electionTimeout; // this timer's random timeout
    private int leaderContactElapsed; // ticks since this node last heard from a valid leader
    private final TreeSet<Integer> votes = new TreeSet<>(); // granted (pre-)votes, self included
    private int heartbeatElapsed; // leader: ticks since the last heartbeat
    private int quorumElapsed; // leader: ticks since the last CheckQuorum
    private final TreeSet<Integer> heardFrom = new TreeSet<>(); // leader: peers that replied since then

    // The next Ready.
    private boolean hardStateChanged; // one HARD_STATE record per Ready carries the latest values
    private final List<LogRecord> toPersist = new ArrayList<>();
    private final List<Outbound> sendAfterSync = new ArrayList<>();
    private final List<Outbound> sendNow = new ArrayList<>();

    /**
     * @param id this node's id
     * @param members every member's id, this node included (fixed membership, ADR 0015)
     * @param recovered what this node's log said at startup
     * @param random this node's own random stream, for election timeouts
     */
    public RaftCore(
            int id,
            List<Integer> members,
            RaftOptions options,
            RaftRecords.Recovered recovered,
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
        this.commitIndex = recovered.hardState().commitIndex();
        this.log = new ArrayList<>(recovered.entries());
        // A node that has just started has heard from no leader: it may grant pre-votes at once.
        this.leaderContactElapsed = options.electionTicksMin();
        resetElectionTimer();
    }

    // ---- Inputs ----

    /** Takes one input (design 5.6). */
    public void step(Input input) {
        switch (input) {
            case Input.Tick _ -> tick();
            case Input.Receive receive -> receive(receive.from(), receive.message());
        }
    }

    /** What the node must now do; clears it. */
    public Ready takeReady() {
        if (hardStateChanged) {
            // Written before the entries; replay treats the two kinds independently, so order is free.
            toPersist.addFirst(RaftRecords.hardState(hardState()));
            hardStateChanged = false;
        }
        Ready ready = new Ready(toPersist, sendAfterSync, sendNow);
        toPersist.clear();
        sendAfterSync.clear();
        sendNow.clear();
        return ready;
    }

    private void tick() {
        if (role == Role.LEADER) {
            heartbeatElapsed++;
            if (heartbeatElapsed >= options.heartbeatTicks()) {
                broadcastHeartbeat();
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
        }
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
        if (candidateLastTerm != lastTerm()) {
            return candidateLastTerm > lastTerm();
        }
        return candidateLastIndex >= lastIndex();
    }

    /** Step 3: on winning, append a no-op in the new term and assert leadership at once. */
    private void becomeLeader() {
        role = Role.LEADER;
        leaderId = id;
        heardFrom.clear();
        quorumElapsed = 0;
        // design 8.4: a leader may commit only entries of its own term, so it starts with one
        Entry noop = new Entry(term, lastIndex() + 1, Bytes.EMPTY);
        log.add(noop);
        toPersist.add(RaftRecords.entry(noop));
        broadcastHeartbeat();
    }

    private void becomeFollower(long newTerm, int leader) {
        if (newTerm > term) {
            term = newTerm;
            votedFor = 0;
            persistHardState();
        }
        role = Role.FOLLOWER;
        leaderId = leader;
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

    // ---- Heartbeats and CheckQuorum (design 8.5, 8.7) ----

    /**
     * Until replication (milestone 5) a heartbeat claims nothing about the log: it points before the first
     * entry, which every log matches (ADR 0036).
     */
    private void broadcastHeartbeat() {
        heartbeatElapsed = 0;
        for (int peer : peers) {
            sendNow.add(new Outbound(peer, new AppendEntries(term, id, 0, 0, List.of(), 0, 0)));
        }
    }

    private void onAppendEntries(int from, AppendEntries append) {
        if (append.term() < term) {
            // design 8.3, rule 2: tell the old leader it is out of date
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
        resetElectionTimer();
        leaderContactElapsed = 0;
        if (!append.entries().isEmpty() || append.prevLogIndex() != 0) {
            throw new IllegalStateException("log replication arrives in milestone 5 (ADR 0036)");
        }
        sendNow.add(new Outbound(from, new AppendEntriesReply(term, true, 0, 0, 0, append.readContext())));
    }

    private void onAppendEntriesReply(int from, AppendEntriesReply reply) {
        if (role == Role.LEADER && reply.term() == term) {
            heardFrom.add(from);
        }
    }

    /** design 8.7: a leader that has not heard from a majority in an election timeout steps down. */
    private void checkQuorum() {
        quorumElapsed = 0;
        if (heardFrom.size() + 1 < quorum) {
            becomeFollower(term, 0);
        }
        heardFrom.clear();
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

    /** The log, as this node holds it in memory. */
    public List<Entry> log() {
        return List.copyOf(log);
    }

    public long lastIndex() {
        return log.size();
    }

    public long lastTerm() {
        return log.isEmpty() ? 0 : log.getLast().term();
    }
}
