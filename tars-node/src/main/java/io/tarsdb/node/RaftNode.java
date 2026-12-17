package io.tarsdb.node;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.DecodeException;
import io.tarsdb.common.PlantedBug;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.common.protocol.ClientCodec;
import io.tarsdb.common.protocol.ClientRequest;
import io.tarsdb.common.protocol.ReadMode;
import io.tarsdb.common.protocol.Result;
import io.tarsdb.env.Env;
import io.tarsdb.env.Network;
import io.tarsdb.env.Timers;
import io.tarsdb.log.DurableLog;
import io.tarsdb.log.LogOptions;
import io.tarsdb.log.LogRecord;
import io.tarsdb.raft.Entry;
import io.tarsdb.raft.HardState;
import io.tarsdb.raft.Input;
import io.tarsdb.raft.Message;
import io.tarsdb.raft.Outbound;
import io.tarsdb.raft.RaftCore;
import io.tarsdb.raft.RaftOptions;
import io.tarsdb.raft.RaftRecords;
import io.tarsdb.raft.ReadGrant;
import io.tarsdb.raft.Ready;
import io.tarsdb.raft.Role;
import io.tarsdb.storage.LsmEngine;
import io.tarsdb.storage.WriteStall;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * One node: the Raft core, its durable log, the state machine on the storage engine, a timer, and the
 * network (design 5.5, 5.6, 5.8, 5.9).
 *
 * <p>Everything runs on the node's event loop. Each tick, message, client request and log flush is fed to
 * the {@link RaftCore}; then its {@link Ready} is carried out: records go to the log; {@code sendNow}
 * messages leave at once; {@code sendAfterSync} messages wait until everything appended so far is durable
 * (ADR 0037); committed entries are applied and the waiting client is answered; ready reads are served.
 *
 * <p>If the log or the engine fails, the node stops (design 7.7).
 */
public final class RaftNode implements DurableLog.Listener {

    /** The Raft log's directory inside the node's data directory (design 11.3). */
    public static final String LOG_DIRECTORY = "raft";

    /** Suffix of the Raft log's segment files. */
    public static final String LOG_SUFFIX = ".log";

    /**
     * How a node is set up.
     *
     * @param engine the storage engine's options; its own log must be off (design 6.4)
     * @param maxSessions the most client sessions kept (design 9.2)
     */
    public record Options(RaftOptions raft, LsmEngine.Options engine, int maxSessions) {

        public Options {
            if (engine.writeAheadLog()) {
                throw new IllegalArgumentException("under Raft the engine's own log is off (design 6.4)");
            }
        }

        /** The design's defaults. */
        public static Options defaults() {
            return new Options(
                    RaftOptions.defaults(),
                    LsmEngine.Options.defaults().withoutWriteAheadLog(),
                    StateMachine.MAX_SESSIONS);
        }
    }

    /** Sees each entry as the node applies it: for the simulator's state machine safety check (design 13.1). */
    @FunctionalInterface
    public interface Observer {
        void applied(int node, Entry entry);
    }

    private record Waiting(long ticket, Outbound message) {}

    /** A client write in the log, waiting to be applied; {@code term} tells it from an entry replacing it. */
    private record PendingWrite(Network.Endpoint client, long requestId, long term) {}

    private record PendingRead(Network.Endpoint client, long requestId, Bytes key) {}

    private final Env env;
    private final int maxCatchUpTicks; // more ticks than an election timeout change nothing more
    private final PlantedBugs bugs;
    private final RaftCore core;
    private final DurableLog log;
    private final LsmEngine engine;
    private final StateMachine stateMachine;
    private final ArrayDeque<Waiting> waiting = new ArrayDeque<>(); // in ticket order
    private final TreeMap<Long, HardState> unsyncedHardStates = new TreeMap<>(); // by ticket
    private final TreeMap<Long, Long> unsyncedEntries = new TreeMap<>(); // ticket -> log length then on disk
    private final TreeMap<Long, PendingWrite> pendingWrites = new TreeMap<>(); // by log index
    private final TreeMap<Long, PendingRead> pendingReads = new TreeMap<>(); // by read id
    private long nextReadId = 1;
    private HardState durableHardState;
    private Timers.Cancellable tickTimer;
    private long lastTickNanos; // the clock reading the last tick stands for
    private Optional<Exception> failure = Optional.empty();
    private Optional<Observer> observer = Optional.empty();

    private RaftNode(
            Env env,
            RaftCore core,
            DurableLog log,
            LsmEngine engine,
            StateMachine stateMachine,
            HardState durableHardState,
            int maxCatchUpTicks,
            PlantedBugs bugs) {
        this.env = env;
        this.maxCatchUpTicks = maxCatchUpTicks;
        this.bugs = bugs;
        this.lastTickNanos = env.clock().nanoTime();
        this.core = core;
        this.log = log;
        this.engine = engine;
        this.stateMachine = stateMachine;
        this.durableHardState = durableHardState;
    }

    /**
     * Starts the node (design 11.4): opens the engine, then the Raft log, rebuilds the core from both, and
     * starts the timer and network. Committed entries after the engine's flushed state are re-applied as
     * soon as the commit index is known.
     *
     * @param members every member's id, this node included (ADR 0015)
     */
    public static RaftNode start(Env env, int id, List<Integer> members, Options options, PlantedBugs bugs)
            throws IOException {
        LsmEngine engine = LsmEngine.open(env.storage(), env.background(), options.engine(), bugs);
        StateMachine stateMachine = StateMachine.open(engine, options.maxSessions(), bugs);
        RaftRecords.Replay replay = new RaftRecords.Replay();
        DurableLog log = DurableLog.open(
                env.storage(), env.background(), LogOptions.defaults(LOG_DIRECTORY, LOG_SUFFIX), bugs, replay::accept);
        RaftRecords.Recovered recovered = replay.result();
        RaftCore core =
                new RaftCore(id, members, options.raft(), recovered, stateMachine.appliedIndex(), env.random(), bugs);
        RaftNode node = new RaftNode(
                env,
                core,
                log,
                engine,
                stateMachine,
                recovered.hardState(),
                options.raft().electionTicksMax() + 1,
                bugs);
        log.setListener(node);
        engine.setListener(new LsmEngine.Listener() {
            @Override
            public void onDurable(long sequence) {}

            @Override
            public void onFailure(Exception error) {
                node.fail(error);
            }
        });
        env.network().setReceiver(node::onMessage);
        node.scheduleTick();
        node.carryOut(core.takeReady()); // entries committed before the crash and not flushed
        return node;
    }

    /** Who to tell about each applied entry. */
    public void setObserver(Observer observer) {
        this.observer = Optional.of(observer);
    }

    /**
     * design 8.2: one tick per 20 ms of the node's clock. Ticks are counted from the clock, not from timer
     * firings, so a node that was paused, or whose clock jumped, catches up on every tick it missed at once,
     * as a real node reading its clock would (ADR 0046).
     */
    private void scheduleTick() {
        long now = env.clock().nanoTime();
        long due = lastTickNanos + RaftOptions.TICK_NANOS;
        tickTimer = env.timers().schedule(Math.max(1, due - now), () -> {
            long at = env.clock().nanoTime();
            long missed = (at - lastTickNanos) / RaftOptions.TICK_NANOS;
            // More than a maximum election timeout's worth changes nothing more, so the catch-up is capped.
            long ticks = Math.min(missed, maxCatchUpTicks);
            lastTickNanos += missed * RaftOptions.TICK_NANOS;
            for (long i = 0; i < ticks && failure.isEmpty(); i++) {
                step(new Input.Tick(at));
            }
            scheduleTick();
        });
    }

    private void onMessage(Network.Endpoint from, byte[] bytes) {
        if (failure.isPresent()) {
            return;
        }
        try {
            switch (from) {
                case Network.Endpoint.Node peer -> step(new Input.Receive(peer.id(), MessageCodec.decode(bytes)));
                case Network.Endpoint.Client client -> onClientRequest(client, ClientCodec.decodeRequest(bytes));
            }
        } catch (DecodeException e) {
            // a damaged or foreign message: drop it, as the network might have
        }
    }

    // ---- Clients (design 5.8, 5.9, 9) ----

    private void onClientRequest(Network.Endpoint client, ClientRequest request) {
        if (request instanceof ClientRequest.Get get && get.mode() == ReadMode.STALE) {
            // design 9.4: any node answers from its own data; the client accepted that it may be old
            if (get.key().length() > ClientRequest.MAX_KEY_BYTES) {
                reply(client, get.requestId(), new Result.KeyTooLarge());
            } else {
                answerRead(client, get.requestId(), get.key());
            }
            return;
        }
        if (core.role() != Role.LEADER) {
            reply(client, request.requestId(), new Result.NotLeader(core.leaderId()));
            return;
        }
        Optional<Result> refused = check(request);
        if (refused.isPresent()) {
            reply(client, request.requestId(), refused.get());
            return;
        }
        if (request instanceof ClientRequest.Get get) {
            ReadMode mode = get.mode();
            if (mode == ReadMode.UNSAFE_LOCAL || (mode == ReadMode.READ_INDEX && bugs.isOn(PlantedBug.B6))) {
                // design 9.4; B6 serves ReadIndex reads this way too: no check that this node still leads
                answerRead(client, get.requestId(), get.key());
                return;
            }
            long readId = nextReadId++;
            pendingReads.put(readId, new PendingRead(client, get.requestId(), get.key()));
            step(new Input.ReadRequest(readId, mode, env.clock().nanoTime()));
            return;
        }
        // design 5.8, step 3: the entry goes at the end of the leader's log, in its term
        pendingWrites.put(core.lastIndex() + 1, new PendingWrite(client, request.requestId(), core.term()));
        step(new Input.Propose(Command.encode(Command.of(request))));
    }

    /** Limits (design 9.5) and back-pressure (design 6.11, 8.10). */
    private Optional<Result> check(ClientRequest request) {
        Bytes key = switch (request) {
            case ClientRequest.Register _ -> Bytes.EMPTY;
            case ClientRequest.Get get -> get.key();
            case ClientRequest.Write write -> write.key();
        };
        if (key.length() > ClientRequest.MAX_KEY_BYTES) {
            return Optional.of(new Result.KeyTooLarge());
        }
        boolean valueTooLarge = switch (request) {
            case ClientRequest.Put put -> put.value().length() > ClientRequest.MAX_VALUE_BYTES;
            case ClientRequest.CompareAndSet cas ->
                cas.value().length() > ClientRequest.MAX_VALUE_BYTES
                        || cas.expected().map(Bytes::length).orElse(0) > ClientRequest.MAX_VALUE_BYTES;
            default -> false;
        };
        if (valueTooLarge) {
            return Optional.of(new Result.ValueTooLarge());
        }
        boolean write = !(request instanceof ClientRequest.Get);
        if (write
                && (core.uncommittedBytes() > RaftCore.MAX_UNCOMMITTED_BYTES
                        || engine.writeStall() == WriteStall.STOP)) {
            return Optional.of(new Result.Busy());
        }
        return Optional.empty();
    }

    private void reply(Network.Endpoint client, long requestId, Result result) {
        env.network().send(client, ClientCodec.encode(new ClientRequest.Reply(requestId, result)));
    }

    /** A node that is no longer leader cannot answer what waits on its leadership: send clients elsewhere. */
    private void releaseClientsIfNotLeader() {
        if (core.role() == Role.LEADER || (pendingWrites.isEmpty() && pendingReads.isEmpty())) {
            return;
        }
        Result notLeader = new Result.NotLeader(core.leaderId());
        // A write may still commit later; the client's retry, with the same sequence number, then returns the
        // stored result instead of applying it twice (design 9.2).
        for (PendingWrite write : pendingWrites.values()) {
            reply(write.client(), write.requestId(), notLeader);
        }
        for (PendingRead read : pendingReads.values()) {
            reply(read.client(), read.requestId(), notLeader);
        }
        pendingWrites.clear();
        pendingReads.clear();
    }

    // ---- The event loop ----

    private void step(Input input) {
        if (failure.isPresent()) {
            return;
        }
        core.step(input);
        carryOut(core.takeReady());
        releaseClientsIfNotLeader();
    }

    private void carryOut(Ready ready) {
        if (failure.isPresent()) {
            return;
        }
        for (LogRecord record : ready.toPersist()) {
            long ticket = log.append(record);
            if (record.type() == RaftRecords.HARD_STATE) {
                // The core writes its whole current hard state each time, so the last one is the latest.
                unsyncedHardStates.put(ticket, core.hardState());
            } else if (record.type() == RaftRecords.ENTRY) {
                // An entry at index i replaces everything from i on, on disk as at replay (ADR 0009). So once
                // this record is durable the disk's log ends at i, and earlier records still unsynced can no
                // longer vouch for anything past i - 1.
                long index = RaftRecords.entryIndex(record);
                unsyncedEntries.replaceAll((t, end) -> Math.min(end, index - 1));
                unsyncedEntries.put(ticket, index);
            }
        }
        for (Outbound out : ready.sendNow()) {
            send(out);
        }
        long needed = log.lastAppended();
        for (Outbound out : ready.sendAfterSync()) {
            if (log.lastDurable() >= needed) {
                send(out);
            } else {
                waiting.add(new Waiting(needed, out));
            }
        }
        try {
            for (Entry entry : ready.committed()) {
                Result result = stateMachine.apply(entry);
                observer.ifPresent(o -> o.applied(core.id(), entry));
                PendingWrite write = pendingWrites.remove(entry.index());
                if (write != null) {
                    // A different term means another leader's entry replaced this client's: not applied here.
                    reply(
                            write.client(),
                            write.requestId(),
                            write.term() == entry.term() ? result : new Result.NotLeader(core.leaderId()));
                }
            }
            for (ReadGrant grant : ready.readsReady()) {
                PendingRead read = pendingReads.remove(grant.readId());
                if (read != null) {
                    // design 9.3, step 6: everything up to the read index is applied; read now
                    answerRead(read.client(), read.requestId(), read.key());
                }
            }
        } catch (IOException | RuntimeException e) {
            fail(e);
        }
    }

    private void answerRead(Network.Endpoint client, long requestId, Bytes key) {
        try {
            Optional<Bytes> value = stateMachine.get(key);
            reply(client, requestId, value.isPresent() ? new Result.Ok(value) : new Result.NotFound());
        } catch (IOException e) {
            fail(e);
        }
    }

    private void send(Outbound out) {
        env.network().send(new Network.Endpoint.Node(out.to()), MessageCodec.encode(out.message()));
    }

    @Override
    public void onDurable(long ticket) {
        Map.Entry<Long, HardState> latest = unsyncedHardStates.floorEntry(ticket);
        if (latest != null) {
            durableHardState = latest.getValue();
            unsyncedHardStates.headMap(ticket, true).clear();
        }
        Map.Entry<Long, Long> entries = unsyncedEntries.floorEntry(ticket);
        if (entries != null) {
            unsyncedEntries.headMap(ticket, true).clear();
            step(new Input.LogSynced(entries.getValue()));
        }
        while (!waiting.isEmpty() && waiting.peek().ticket() <= ticket) {
            Outbound out = waiting.poll().message();
            if (stillTrue(out.message())) {
                send(out);
            }
        }
    }

    /**
     * A promise held back until the disk caught up may have gone stale meanwhile: the node moved to a later
     * term, or a newer leader replaced the entries it acknowledged. Sending it then would vouch for what this
     * node no longer holds, so it is dropped; Raft tolerates a lost message (ADR 0040).
     */
    private boolean stillTrue(Message message) {
        return switch (message) {
            case Message.RequestVoteReply reply -> !reply.granted() || reply.preVote() || reply.term() == core.term();
            case Message.AppendEntriesReply reply ->
                !reply.success() || (reply.term() == core.term() && reply.matchIndex() <= core.durableIndex());
            default -> true;
        };
    }

    @Override
    public void onFailure(Exception error) {
        fail(error);
    }

    /** design 7.7: after a failed write nothing on disk can be trusted to match memory; stop. */
    private void fail(Exception error) {
        if (failure.isPresent()) {
            return;
        }
        failure = Optional.of(error);
        tickTimer.cancel();
        waiting.clear();
        pendingWrites.clear();
        pendingReads.clear();
    }

    // ---- What tests and the simulator's checkers can see ----

    public int id() {
        return core.id();
    }

    public Role role() {
        return core.role();
    }

    public long term() {
        return core.term();
    }

    public Optional<Integer> leaderId() {
        return core.leaderId();
    }

    public long commitIndex() {
        return core.commitIndex();
    }

    /** The last entry applied to the state machine. */
    public long appliedIndex() {
        return core.appliedIndex();
    }

    /** The Raft log is on disk up to here. */
    public long durableIndex() {
        return core.durableIndex();
    }

    public long lastIndex() {
        return core.lastIndex();
    }

    public long termAt(long index) {
        return core.termAt(index);
    }

    /** See {@link RaftCore#prefixHash}. */
    public long prefixHash(long index) {
        return core.prefixHash(index);
    }

    public List<Entry> log() {
        return core.log();
    }

    /** The hard state as it is in memory. */
    public HardState hardState() {
        return core.hardState();
    }

    /** The hard state as the disk holds it now: what survives a crash. */
    public HardState durableHardState() {
        return durableHardState;
    }

    /** The storage engine's counters. */
    public LsmEngine.Stats engineStats() {
        return engine.stats();
    }

    /** Why the node stopped, if it has. */
    public Optional<Exception> failure() {
        return failure;
    }
}
