package io.tarsdb.node;

import static io.tarsdb.common.metrics.PrometheusText.Type.COUNTER;
import static io.tarsdb.common.metrics.PrometheusText.Type.GAUGE;
import static io.tarsdb.common.metrics.PrometheusText.Type.HISTOGRAM;

import io.tarsdb.common.ByteReader;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.DecodeException;
import io.tarsdb.common.PlantedBug;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.common.metrics.PrometheusText;
import io.tarsdb.common.protocol.ClientCodec;
import io.tarsdb.common.protocol.ClientRequest;
import io.tarsdb.common.protocol.ReadMode;
import io.tarsdb.common.protocol.Result;
import io.tarsdb.env.Env;
import io.tarsdb.env.Network;
import io.tarsdb.env.Storage;
import io.tarsdb.env.TaskRunner.Outcome;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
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
 * <p><b>Snapshots</b> (design 10). The node truncates its own log once the engine holds old entries (design
 * 10.2), deleting whole segments behind a durable SNAPSHOT_MARK (ADR 0049). As leader, it takes checkpoints
 * and streams them to followers whose next entries it has deleted ({@link SnapshotSender}); as follower, it
 * receives them ({@link SnapshotReceiver}) and installs them atomically ({@link SnapshotInstall}).
 *
 * <p>If the log or the engine fails, the node stops (design 7.7).
 */
public final class RaftNode implements DurableLog.Listener {

    /** The Raft log's directory inside the node's data directory (design 11.3). */
    public static final String LOG_DIRECTORY = "raft";

    /** Suffix of the Raft log's segment files. */
    public static final String LOG_SUFFIX = ".log";

    /** design 11.3: checkpoints for snapshot transfer. */
    public static final String CHECKPOINT_DIRECTORY = "checkpoints";

    /** How often a shutdown checks whether the log and the engine have finished their work. */
    private static final long SHUTDOWN_POLL_NANOS = 10_000_000L;

    /**
     * How a node is set up.
     *
     * @param engine the storage engine's options; its own log must be off (design 6.4)
     * @param maxSessions the most client sessions kept (design 9.2)
     * @param logRetention the newest entries always kept in the log, so briefly lagging followers can catch up
     *     from it (design 10.2: {@code raft.logRetention})
     * @param logSegmentBytes size at which the Raft log starts a new segment (design 11.6: {@code
     *     raft.segmentBytes})
     * @param snapshotChunkBytes most bytes of snapshot data per InstallSnapshot (design 10.4)
     * @param logPreallocateBytes how far ahead of its records the Raft log fills its segment with zeros, so a
     *     flush need not make a new file length durable; 0 for never (ADR 0060: {@code raft.preallocateBytes})
     * @param logGroupCommit false makes every log flush carry one record, only to measure what group commit is
     *     worth (ADR 0061: {@code raft.groupCommit})
     */
    public record Options(
            RaftOptions raft,
            LsmEngine.Options engine,
            int maxSessions,
            long logRetention,
            long logSegmentBytes,
            int snapshotChunkBytes,
            int logPreallocateBytes,
            boolean logGroupCommit) {

        public Options {
            if (engine.writeAheadLog()) {
                throw new IllegalArgumentException("under Raft the engine's own log is off (design 6.4)");
            }
            if (logRetention < 0 || snapshotChunkBytes < 1 || logPreallocateBytes < 0) {
                throw new IllegalArgumentException("impossible snapshot options");
            }
        }

        /** The design's defaults (design 10.2, 10.4, 11.6), with 64 KiB of zeros ahead in the log (ADR 0060). */
        public static Options defaults() {
            return new Options(
                    RaftOptions.defaults(),
                    LsmEngine.Options.defaults().withoutWriteAheadLog(),
                    StateMachine.MAX_SESSIONS,
                    100_000,
                    64L << 20,
                    1 << 20,
                    64 << 10,
                    true);
        }

        /** The same options with another Raft timing. */
        public Options withRaft(RaftOptions other) {
            return new Options(
                    other,
                    engine,
                    maxSessions,
                    logRetention,
                    logSegmentBytes,
                    snapshotChunkBytes,
                    logPreallocateBytes,
                    logGroupCommit);
        }

        /** The same options with another log retention. */
        public Options withLogRetention(long entries) {
            return new Options(
                    raft,
                    engine,
                    maxSessions,
                    entries,
                    logSegmentBytes,
                    snapshotChunkBytes,
                    logPreallocateBytes,
                    logGroupCommit);
        }
    }

    /** Sees what the node does, for the simulator's checks (design 13.1). */
    @FunctionalInterface
    public interface Observer {

        /** {@code node} applies {@code entry}: for the state machine safety check. */
        void applied(int node, Entry entry);

        /** {@code node} is about to install a snapshot: the simulator may crash it part-way (design 10.5). */
        default void installing(int node) {}
    }

    /**
     * How often rare paths ran, for the simulator's coverage counters (design 14.5).
     *
     * @param logTruncations times the log forgot old entries (design 10.2)
     * @param segmentDrops times old log segments were deleted
     * @param checkpoints checkpoints taken (design 10.3)
     * @param snapshotsSent snapshot transfers a follower confirmed
     * @param chunksResent chunks sent again after a heartbeat interval with no answer
     * @param transfersRestarted transfers a follower answered with 0 bytes stored after having stored some
     * @param installs snapshots installed (design 10.5)
     * @param installRecoveries interrupted installs finished at startup
     */
    public record Counters(
            long logTruncations,
            long segmentDrops,
            long checkpoints,
            long snapshotsSent,
            long chunksResent,
            long transfersRestarted,
            long installs,
            long installRecoveries) {

        public static final Counters ZERO = new Counters(0, 0, 0, 0, 0, 0, 0, 0);

        public Counters plus(Counters o) {
            return new Counters(
                    logTruncations + o.logTruncations,
                    segmentDrops + o.segmentDrops,
                    checkpoints + o.checkpoints,
                    snapshotsSent + o.snapshotsSent,
                    chunksResent + o.chunksResent,
                    transfersRestarted + o.transfersRestarted,
                    installs + o.installs,
                    installRecoveries + o.installRecoveries);
        }
    }

    private record Waiting(long ticket, Outbound message) {}

    /** A client write in the log, waiting to be applied; {@code term} tells it from an entry replacing it. */
    private record PendingWrite(Network.Endpoint client, long requestId, long term) {}

    private record PendingRead(Network.Endpoint client, long requestId, Bytes key, ReadMode mode, long since) {}

    /** A client request not yet answered, for its latency (design 16.2). */
    private record Asked(Network.Endpoint client, long requestId) {}

    private record Started(String op, long atNanos) {}

    /** Requests timed but not yet answered; at most this many, the oldest forgotten first. */
    private static final int MAX_TIMED = 100_000;

    /** A received, verified snapshot waiting for the engine to finish its background work (design 10.5). */
    private record PendingInstall(int leader, long index, long term, long bytes) {}

    private final Env env;
    private final Options options;
    private final int id;
    private final int maxCatchUpTicks; // more ticks than an election timeout change nothing more
    private final PlantedBugs bugs;
    private final RaftCore core;
    private final DurableLog log;
    private LsmEngine engine; // replaced when a snapshot is installed
    private StateMachine stateMachine;
    private final ArrayDeque<Waiting> waiting = new ArrayDeque<>(); // in ticket order
    private final TreeMap<Long, HardState> unsyncedHardStates = new TreeMap<>(); // by ticket
    private final TreeMap<Long, Long> unsyncedEntries = new TreeMap<>(); // ticket -> log length then on disk
    private final TreeMap<Long, PendingWrite> pendingWrites = new TreeMap<>(); // by log index
    private final NodeMetrics metrics = new NodeMetrics();
    private final LinkedHashMap<Asked, Started> started = new LinkedHashMap<>(); // oldest first
    private final TreeMap<Long, PendingRead> pendingReads = new TreeMap<>(); // by read id
    private long nextReadId = 1;
    private HardState durableHardState;
    private Timers.Cancellable tickTimer;
    private long lastTickNanos; // the clock reading the last tick stands for
    private Optional<Exception> failure = Optional.empty();
    private Optional<Observer> observer = Optional.empty();
    private boolean stopping; // a polite shutdown has begun (design 11.5)

    // Log truncation (design 10.2, ADR 0049).
    private final TreeMap<Long, Long> segmentLimits = new TreeMap<>(); // segment -> highest entry before it
    private final TreeMap<Long, Long> unsyncedMarks = new TreeMap<>(); // ticket -> snapshot index
    private long highestEntryAppended; // in any segment still on disk
    private long installCleanupTicket; // once this record is durable, an install's leftovers go; 0 if none

    // Snapshots as leader (design 10.3, 10.4).
    private final TreeMap<Integer, SnapshotSender> senders = new TreeMap<>();
    private final List<Integer> waitingForCheckpoint = new ArrayList<>();
    private Optional<SnapshotSender.Checkpoint> checkpoint = Optional.empty(); // the newest ready one
    private long checkpointFlushTarget = -1; // waiting for the engine to flush up to here; -1 if not
    private boolean checkpointInProgress;
    private long checkpointNumber;

    // Snapshots as follower (design 10.4, 10.5).
    private final SnapshotReceiver receiver;
    private Optional<PendingInstall> pendingInstall = Optional.empty();
    private final List<Entry> heldBack = new ArrayList<>(); // committed while an install waits

    // Coverage counters (design 14.5).
    private long logTruncations;
    private long segmentDrops;
    private long checkpoints;
    private long snapshotsSent;
    private long chunksResent;
    private long transfersRestarted;
    private long installs;
    private long installRecoveries;

    private RaftNode(
            Env env,
            Options options,
            RaftCore core,
            DurableLog log,
            LsmEngine engine,
            StateMachine stateMachine,
            HardState durableHardState,
            PlantedBugs bugs) {
        this.env = env;
        this.options = options;
        this.id = core.id();
        this.maxCatchUpTicks = options.raft().electionTicksMax() + 1;
        this.bugs = bugs;
        this.lastTickNanos = env.clock().nanoTime();
        this.core = core;
        this.log = log;
        this.engine = engine;
        this.stateMachine = stateMachine;
        this.durableHardState = durableHardState;
        this.receiver = new SnapshotReceiver(env.storage());
    }

    /**
     * Starts the node (design 11.4): finishes any interrupted snapshot install, opens the engine, then the
     * Raft log, rebuilds the core from both, and starts the timer and network. Committed entries after the
     * engine's flushed state are re-applied as soon as the commit index is known.
     *
     * @param members every member's id, this node included (ADR 0015)
     */
    public static RaftNode start(Env env, int id, List<Integer> members, Options options, PlantedBugs bugs)
            throws IOException {
        Storage storage = env.storage();
        // design 11.4, step 2: complete an interrupted install before anything opens the engine
        Optional<SnapshotInstall.Intent> intent =
                SnapshotInstall.recover(storage, options.engine().directory());
        SnapshotInstall.deleteTree(storage, CHECKPOINT_DIRECTORY); // checkpoints serve only a running leader
        storage.createDirectory(CHECKPOINT_DIRECTORY);
        storage.syncDirectory("");

        LsmEngine engine = LsmEngine.open(storage, env.background(), options.engine(), bugs);
        StateMachine stateMachine = StateMachine.open(engine, options.maxSessions(), bugs);
        RaftRecords.Replay replay = new RaftRecords.Replay();
        LogOptions logOptions = new LogOptions(
                LOG_DIRECTORY,
                LOG_SUFFIX,
                options.logSegmentBytes(),
                4 << 20,
                options.logPreallocateBytes(),
                options.logGroupCommit());
        DurableLog log = DurableLog.open(
                storage, env.background(), logOptions, bugs, oldestSegment(storage, logOptions), replay::accept);
        RaftRecords.Recovered recovered = replay.result();
        long highestEntry = recovered.lastIndex();
        if (intent.isPresent()) {
            // design 10.5, step 4: the engine is the snapshot's; the log must start after it too
            recovered =
                    recovered.afterInstall(intent.get().index(), intent.get().term());
        }
        RaftCore core =
                new RaftCore(id, members, options.raft(), recovered, stateMachine.appliedIndex(), env.random(), bugs);
        RaftNode node = new RaftNode(env, options, core, log, engine, stateMachine, recovered.hardState(), bugs);
        log.measureFlushesWith(env.clock());
        node.highestEntryAppended = highestEntry;
        log.setListener(node);
        node.listenToEngine();
        if (intent.isPresent()) {
            long ticket = log.append(
                    RaftRecords.snapshotMark(intent.get().index(), intent.get().term()));
            node.unsyncedMarks.put(ticket, intent.get().index());
            node.installCleanupTicket = ticket;
            node.installRecoveries++;
        }
        env.network().setReceiver(node::onMessage);
        node.scheduleTick();
        node.carryOut(core.takeReady()); // entries committed before the crash and not flushed
        return node;
    }

    /**
     * ADR 0049: segments are deleted oldest first, and only behind a durable SNAPSHOT_MARK, so the log starts at
     * its oldest segment on disk. A log that starts late with no mark is still refused, by the replay.
     */
    private static long oldestSegment(Storage storage, LogOptions options) throws IOException {
        long oldest = Long.MAX_VALUE;
        if (storage.exists(options.directory())) {
            for (String name : storage.list(options.directory())) {
                oldest = Math.min(oldest, options.parseSegmentId(name).orElse(Long.MAX_VALUE));
            }
        }
        return oldest == Long.MAX_VALUE ? 1 : oldest;
    }

    private void listenToEngine() {
        engine.setListener(new LsmEngine.Listener() {
            @Override
            public void onDurable(long sequence) {
                // A checkpoint or an install may be waiting for this flush. Not now, inside the engine's own
                // call: an install would close the engine under it (docs/bugs/0004). Next, as an event.
                env.timers().schedule(1, RaftNode.this::afterEvent);
            }

            @Override
            public void onFailure(Exception error) {
                fail(error);
            }
        });
    }

    /** Who to tell about each applied entry and each install. */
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
                tickSenders();
            }
            truncateLog();
            scheduleTick();
        });
    }

    private void onMessage(Network.Endpoint from, byte[] bytes) {
        if (failure.isPresent() || stopping) {
            return;
        }
        try {
            switch (from) {
                case Network.Endpoint.Node peer -> {
                    Message message = MessageCodec.decode(bytes);
                    if (message instanceof Message.InstallSnapshotReply reply) {
                        snapshotReply(peer.id(), reply);
                    }
                    step(new Input.Receive(peer.id(), message));
                }
                case Network.Endpoint.Client client -> onClientRequest(client, ClientCodec.decodeRequest(bytes));
            }
        } catch (DecodeException e) {
            // a damaged or foreign message: drop it, as the network might have
        }
    }

    // ---- Clients (design 5.8, 5.9, 9) ----

    private void onClientRequest(Network.Endpoint client, ClientRequest request) {
        started.put(
                new Asked(client, request.requestId()),
                new Started(opName(request), env.clock().nanoTime()));
        if (started.size() > MAX_TIMED) {
            started.pollFirstEntry(); // a client that went away leaves its request unanswered
        }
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
            pendingReads.put(
                    readId,
                    new PendingRead(
                            client,
                            get.requestId(),
                            get.key(),
                            mode,
                            env.clock().nanoTime()));
            step(new Input.ReadRequest(readId, mode, env.clock().nanoTime()));
            return;
        }
        // design 5.8, step 3: the entry goes at the end of the leader's log, in its term
        pendingWrites.put(core.lastIndex() + 1, new PendingWrite(client, request.requestId(), core.term()));
        step(new Input.Propose(Command.encode(Command.of(request))));
    }

    private static String opName(ClientRequest request) {
        return switch (request) {
            case ClientRequest.Register _ -> "register";
            case ClientRequest.Get _ -> "get";
            case ClientRequest.Put _ -> "put";
            case ClientRequest.Delete _ -> "delete";
            case ClientRequest.CompareAndSet _ -> "cas";
        };
    }

    /** {@code NotLeader} becomes {@code not_leader}: the result's name as a metric label. */
    private static String resultName(Result result) {
        String name = result.getClass().getSimpleName();
        StringBuilder snake = new StringBuilder(name.length() + 4);
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isUpperCase(c) && i > 0) {
                snake.append('_');
            }
            snake.append(Character.toLowerCase(c));
        }
        return snake.toString();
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
        Started asked = started.remove(new Asked(client, requestId));
        if (asked != null) {
            metrics.answered(asked.op(), resultName(result), env.clock().nanoTime() - asked.atNanos());
        }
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
        Role roleBefore = core.role();
        Optional<Integer> leaderBefore = core.leaderId();
        core.step(input);
        if (core.role() == Role.CANDIDATE && roleBefore != Role.CANDIDATE) {
            metrics.electionsStarted++;
        }
        if (core.leaderId().isPresent() && !core.leaderId().equals(leaderBefore)) {
            metrics.leaderChanges++;
        }
        carryOut(core.takeReady());
        releaseClientsIfNotLeader();
        afterEvent();
    }

    private void carryOut(Ready ready) {
        if (failure.isPresent()) {
            return;
        }
        persist(ready.toPersist());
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
            if (pendingInstall.isPresent()) {
                heldBack.addAll(ready.committed()); // the engine is about to be replaced: apply after
            } else {
                apply(ready.committed());
            }
            for (ReadGrant grant : ready.readsReady()) {
                PendingRead read = pendingReads.remove(grant.readId());
                if (read != null) {
                    metrics.readWaited(
                            read.mode().name().toLowerCase(Locale.ROOT),
                            env.clock().nanoTime() - read.since());
                    // design 9.3, step 6: everything up to the read index is applied; read now
                    answerRead(read.client(), read.requestId(), read.key());
                }
            }
            for (int peer : ready.snapshotsNeeded()) {
                snapshotNeeded(peer);
            }
            for (Ready.SnapshotChunk chunk : ready.snapshotChunks()) {
                snapshotChunk(chunk.from(), chunk.message());
            }
        } catch (IOException | RuntimeException e) {
            fail(e);
        }
    }

    private void persist(List<LogRecord> records) {
        boolean marks = records.stream().anyMatch(r -> r.type() == RaftRecords.SNAPSHOT_MARK);
        if (marks) {
            // ADR 0049: the mark, and the hard state beside it, start a new segment; every older segment then
            // holds entries no newer than highestEntryAppended, and can go once a durable mark covers that.
            long segment = log.startNewSegment();
            segmentLimits.put(segment, highestEntryAppended);
        }
        long markIndex = -1;
        long lastTicket = 0;
        for (LogRecord record : records) {
            long ticket = log.append(record);
            lastTicket = ticket;
            switch (record.type()) {
                case RaftRecords.HARD_STATE ->
                    // The core writes its whole current hard state each time, so the last one is the latest.
                    unsyncedHardStates.put(ticket, core.hardState());
                case RaftRecords.ENTRY -> {
                    // An entry at index i replaces everything from i on, on disk as at replay (ADR 0009). So
                    // once this record is durable the disk's log ends at i, and earlier records still unsynced
                    // can no longer vouch for anything past i - 1.
                    long index = RaftRecords.entryIndex(record);
                    unsyncedEntries.replaceAll((t, end) -> Math.min(end, index - 1));
                    unsyncedEntries.put(ticket, index);
                    highestEntryAppended = Math.max(highestEntryAppended, index);
                }
                case RaftRecords.SNAPSHOT_MARK -> {
                    markIndex = new ByteReader(record.payload().toByteArray()).readFixed64();
                    // An install of another history drops every entry after the mark, on disk as in memory.
                    long end = core.lastIndex();
                    unsyncedEntries.replaceAll((t, last) -> Math.min(last, end));
                }
                default -> throw new IllegalStateException("unknown record type " + record.type());
            }
        }
        if (markIndex >= 0) {
            // Older segments go only once the whole batch is durable, not just the mark: the hard state written
            // with it is then the only copy of the term and vote, and group commit may flush the two apart
            // (ADR 0049, docs/bugs/0006).
            unsyncedMarks.put(lastTicket, markIndex);
        }
    }

    private void apply(List<Entry> entries) throws IOException {
        for (Entry entry : entries) {
            Result result = stateMachine.apply(entry);
            observer.ifPresent(o -> o.applied(id, entry));
            PendingWrite write = pendingWrites.remove(entry.index());
            if (write != null) {
                // A different term means another leader's entry replaced this client's: not applied here.
                reply(
                        write.client(),
                        write.requestId(),
                        write.term() == entry.term() ? result : new Result.NotLeader(core.leaderId()));
            }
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
        send(out.to(), out.message());
    }

    private void send(int to, Message message) {
        env.network().send(new Network.Endpoint.Node(to), MessageCodec.encode(message));
    }

    @Override
    public void onDurable(long ticket) {
        Map.Entry<Long, HardState> latest = unsyncedHardStates.floorEntry(ticket);
        if (latest != null) {
            durableHardState = latest.getValue();
            unsyncedHardStates.headMap(ticket, true).clear();
        }
        Map.Entry<Long, Long> entries = unsyncedEntries.floorEntry(ticket);
        Map.Entry<Long, Long> mark = unsyncedMarks.floorEntry(ticket);
        if (mark != null) {
            unsyncedMarks.headMap(ticket, true).clear();
            dropSegmentsUpTo(mark.getValue());
        }
        if (installCleanupTicket > 0 && ticket >= installCleanupTicket) {
            installCleanupTicket = 0;
            try {
                SnapshotInstall.finish(env.storage()); // design 10.5, step 4
            } catch (IOException e) {
                fail(e);
                return;
            }
        }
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
        afterEvent();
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

    /**
     * A polite stop (design 11.5): the node stops ticking and answering, sends waiting clients elsewhere, lets
     * the log finish what is queued and the engine flush its memtable, then closes both and runs {@code done}
     * on the event loop. A restart then replays less. Nothing here is needed for correctness: {@code kill -9}
     * skips all of it, and recovery must still be right, which is what the tests do most (ADR 0053).
     *
     * <p>A leader does not hand over its leadership first (design 11.5 asks for a step-down): the others elect
     * a new leader within an election timeout, as after a crash.
     */
    public void shutdown(Runnable done) {
        if (stopping) {
            return;
        }
        stopping = true;
        if (tickTimer != null) {
            tickTimer.cancel();
        }
        Result elsewhere = new Result.NotLeader(Optional.empty());
        pendingWrites.values().forEach(w -> reply(w.client(), w.requestId(), elsewhere));
        pendingReads.values().forEach(r -> reply(r.client(), r.requestId(), elsewhere));
        pendingWrites.clear();
        pendingReads.clear();
        if (failure.isEmpty()) {
            engine.flush();
        }
        finishShutdownWhenQuiet(done);
    }

    private void finishShutdownWhenQuiet(Runnable done) {
        boolean quiet = failure.isPresent()
                || (!log.flushInFlight() && log.lastDurable() >= log.lastAppended() && !engine.backgroundBusy());
        if (!quiet) {
            env.timers().schedule(SHUTDOWN_POLL_NANOS, () -> finishShutdownWhenQuiet(done));
            return;
        }
        if (failure.isEmpty()) {
            try {
                log.close();
                engine.close();
            } catch (IOException e) {
                failure = Optional.of(e); // reported by failure(); a restart recovers as after a crash
            }
        }
        done.run();
    }

    /** design 7.7: after a failed write nothing on disk can be trusted to match memory; stop. */
    private void fail(Exception error) {
        if (failure.isPresent()) {
            return;
        }
        started.clear();
        failure = Optional.of(error);
        tickTimer.cancel();
        waiting.clear();
        pendingWrites.clear();
        pendingReads.clear();
        senders.clear();
    }

    /** Work that waits on the state of things rather than on one input: run after every event. */
    private void afterEvent() {
        if (failure.isPresent() || stopping) {
            return;
        }
        try {
            dropStaleSenders();
            maybeTakeCheckpoint();
            maybeInstall();
        } catch (IOException | RuntimeException e) {
            fail(e);
        }
    }

    // ---- Log truncation (design 10.2) ----

    /**
     * design 10.2: forget entries that are flushed into the engine, committed, and older than the retention
     * window. Done in steps of a quarter of the window, so a mark is not written for every new entry.
     */
    private void truncateLog() {
        if (failure.isPresent() || pendingInstall.isPresent()) {
            return;
        }
        long target = Math.min(
                Math.min(engine.flushedSequence(), core.commitIndex()), core.lastIndex() - options.logRetention());
        if (target - core.snapshotIndex() >= Math.max(1, options.logRetention() / 4)) {
            step(new Input.Compact(target));
            logTruncations++;
        }
    }

    /** A mark at {@code snapshotIndex} is durable: delete every segment that holds nothing after it (ADR 0049). */
    private void dropSegmentsUpTo(long snapshotIndex) {
        long dropBefore = 0;
        for (Map.Entry<Long, Long> limit : segmentLimits.entrySet()) {
            if (limit.getValue() <= snapshotIndex) {
                dropBefore = limit.getKey();
            }
        }
        if (dropBefore > 0) {
            log.dropSegmentsBefore(dropBefore);
            segmentLimits.headMap(dropBefore, true).clear();
            segmentDrops++;
        }
    }

    // ---- Snapshots as leader (design 10.3, 10.4) ----

    /** The core says {@code peer} needs a snapshot: send the newest checkpoint, or take one first. */
    private void snapshotNeeded(int peer) throws IOException {
        if (senders.containsKey(peer)) {
            return;
        }
        // A checkpoint can be reused while the log still holds every entry after it (design 10.4, step 1).
        if (checkpoint.isPresent() && checkpoint.get().description().index() >= core.snapshotIndex()) {
            startSender(peer, checkpoint.get());
            return;
        }
        if (!waitingForCheckpoint.contains(peer)) {
            waitingForCheckpoint.add(peer);
        }
        if (!checkpointInProgress && checkpointFlushTarget < 0) {
            // design 10.3, step 1: flush the memtable, so the checkpoint holds everything applied
            checkpointFlushTarget = engine.lastSequence();
            engine.flush();
        }
    }

    /** design 10.3, steps 2 to 4, once the flush asked for has finished; the index is ADR 0051's. */
    private void maybeTakeCheckpoint() {
        if (checkpointFlushTarget < 0 || pendingInstall.isPresent()) {
            return;
        }
        if (engine.flushedSequence() < checkpointFlushTarget) {
            return;
        }
        checkpointFlushTarget = -1;
        checkpointInProgress = true;
        long index = engine.flushedSequence();
        long term = core.termAt(index); // the log still holds it: truncation never passes the flushed index
        String directory = CHECKPOINT_DIRECTORY + "/" + (++checkpointNumber);
        Storage storage = env.storage();
        engine.checkpoint(directory, linked -> {
            switch (linked) {
                case Outcome.Failure<LsmEngine.Checkpoint> f -> fail(f.error());
                case Outcome.Success<LsmEngine.Checkpoint> s ->
                    env.background()
                            .submit(
                                    "describe " + directory,
                                    () -> {
                                        CheckpointDescription description = CheckpointDescription.describe(
                                                storage,
                                                directory,
                                                index,
                                                term,
                                                s.value().files());
                                        description.write(storage, directory);
                                        return description;
                                    },
                                    described -> {
                                        switch (described) {
                                            case Outcome.Failure<CheckpointDescription> f -> fail(f.error());
                                            case Outcome.Success<CheckpointDescription> d ->
                                                checkpointReady(directory, d.value());
                                        }
                                    });
            }
        });
    }

    private void checkpointReady(String directory, CheckpointDescription description) {
        if (failure.isPresent()) {
            return;
        }
        checkpointInProgress = false;
        Optional<SnapshotSender.Checkpoint> previous = checkpoint;
        checkpoint = Optional.of(new SnapshotSender.Checkpoint(directory, description, description.encode()));
        checkpoints++;
        try {
            previous.ifPresent(this::deleteIfUnused);
            List<Integer> peers = List.copyOf(waitingForCheckpoint);
            waitingForCheckpoint.clear();
            for (int peer : peers) {
                if (core.role() == Role.LEADER && core.sendingSnapshotTo(peer)) {
                    snapshotNeeded(peer); // takes another if the log moved past this one meanwhile
                }
            }
        } catch (IOException | RuntimeException e) {
            fail(e);
        }
        afterEvent();
    }

    private void startSender(int peer, SnapshotSender.Checkpoint from) throws IOException {
        SnapshotSender sender = new SnapshotSender(peer, core.term(), from);
        senders.put(peer, sender);
        send(peer, sender.nextChunk(env.storage(), id, options.snapshotChunkBytes()));
    }

    /** A follower's answer: send the next chunk from where it stopped, or end the transfer. */
    private void snapshotReply(int from, Message.InstallSnapshotReply reply) {
        SnapshotSender sender = senders.get(from);
        if (sender == null || reply.term() != sender.term || reply.lastIncludedIndex() != sender.index()) {
            return;
        }
        if (reply.done()) {
            senders.remove(from);
            snapshotsSent++;
            deleteIfUnused(sender.checkpoint);
            return;
        }
        long before = sender.acked();
        if (!sender.acknowledged(reply.bytesStored())) {
            return;
        }
        if (reply.bytesStored() == 0 && before > 0) {
            transfersRestarted++;
        }
        try {
            send(from, sender.nextChunk(env.storage(), id, options.snapshotChunkBytes()));
        } catch (IOException e) {
            fail(e);
        }
    }

    /** Each tick: a chunk with no answer for a heartbeat interval is sent again. */
    private void tickSenders() {
        if (failure.isPresent()) {
            return;
        }
        try {
            for (SnapshotSender sender : List.copyOf(senders.values())) {
                if (sender.tickIsOverdue(options.raft().heartbeatTicks())) {
                    send(sender.peer, sender.nextChunk(env.storage(), id, options.snapshotChunkBytes()));
                    chunksResent++;
                }
            }
        } catch (IOException e) {
            fail(e);
        }
    }

    /** A transfer ends when this node stops leading, or leads a new term, or the core no longer wants it. */
    private void dropStaleSenders() throws IOException {
        for (SnapshotSender sender : List.copyOf(senders.values())) {
            if (core.role() != Role.LEADER || core.term() != sender.term || !core.sendingSnapshotTo(sender.peer)) {
                senders.remove(sender.peer);
                deleteIfUnused(sender.checkpoint);
            }
        }
        if (core.role() != Role.LEADER) {
            waitingForCheckpoint.clear();
        }
    }

    private void deleteIfUnused(SnapshotSender.Checkpoint old) {
        boolean newest = checkpoint.isPresent() && checkpoint.get().directory().equals(old.directory());
        boolean inUse =
                senders.values().stream().anyMatch(s -> s.checkpoint.directory().equals(old.directory()));
        if (newest || inUse) {
            return;
        }
        try {
            SnapshotInstall.deleteTree(env.storage(), old.directory());
        } catch (IOException e) {
            fail(e);
        }
    }

    // ---- Snapshots as follower (design 10.4, 10.5) ----

    private void snapshotChunk(int from, Message.InstallSnapshot chunk) throws IOException {
        if (installCleanupTicket > 0) {
            // The last install's leftovers are not yet deleted. Until then the receiving directory must not
            // exist, or recovery after a crash could take it for the snapshot being installed; the leader
            // sends the chunk again.
            return;
        }
        if (pendingInstall.isPresent()) {
            PendingInstall waiting = pendingInstall.get();
            if (waiting.leader() == from && waiting.index() == chunk.lastIncludedIndex()) {
                return; // a repeat of the last chunk; the answer comes once it is installed
            }
            cancelInstall(); // another snapshot replaces the one waiting
        }
        SnapshotReceiver.Progress progress = receiver.accept(from, chunk);
        if (progress.complete().isPresent()) {
            pendingInstall = Optional.of(
                    new PendingInstall(from, chunk.lastIncludedIndex(), chunk.lastIncludedTerm(), progress.stored()));
            return; // maybeInstall() runs right after this event
        }
        send(from, new Message.InstallSnapshotReply(core.term(), chunk.lastIncludedIndex(), progress.stored(), false));
    }

    private void cancelInstall() throws IOException {
        pendingInstall = Optional.empty();
        List<Entry> held = List.copyOf(heldBack);
        heldBack.clear();
        apply(held);
    }

    /**
     * design 10.5, ADR 0051: install a received snapshot once the engine is idle (it must be closed). The steps are in
     * {@link SnapshotInstall}; the Raft core resets the log; then the held-back entries after the snapshot are
     * applied to the new engine, and the leader hears that the follower is done.
     */
    private void maybeInstall() throws IOException {
        if (pendingInstall.isEmpty()) {
            return;
        }
        PendingInstall install = pendingInstall.get();
        if (install.index() <= core.commitIndex()) {
            // design 10.6: entries from another leader reached this far meanwhile; the snapshot adds nothing
            receiver.reset();
            cancelInstall();
            send(
                    install.leader(),
                    new Message.InstallSnapshotReply(core.term(), install.index(), install.bytes(), true));
            return;
        }
        if (engine.backgroundBusy()) {
            return; // a flush or compaction would write into the directory about to be swapped
        }
        observer.ifPresent(o -> o.installing(id));
        Storage storage = env.storage();
        String engineDirectory = options.engine().directory();
        if (!bugs.isOn(PlantedBug.B14)) {
            SnapshotInstall.writeIntent(storage, new SnapshotInstall.Intent(install.index(), install.term()));
        }
        // B14 (design 13.5): without the intent record, a crash between here and the durable mark leaves the
        // node with half an install, and nothing at startup knows to finish it.
        engine.close();
        SnapshotInstall.swap(storage, engineDirectory);
        engine = LsmEngine.open(storage, env.background(), options.engine(), bugs);
        listenToEngine();
        stateMachine = StateMachine.open(engine, options.maxSessions(), bugs);
        receiver.installed();
        pendingInstall = Optional.empty();
        installs++;
        step(new Input.SnapshotInstalled(install.index(), install.term()));
        if (failure.isPresent()) {
            return;
        }
        if (!bugs.isOn(PlantedBug.B14)) {
            installCleanupTicket = log.lastAppended(); // the SNAPSHOT_MARK just written
        } else {
            SnapshotInstall.deleteTree(storage, SnapshotInstall.OLD); // B14: no reason to wait for anything
        }
        List<Entry> after =
                heldBack.stream().filter(e -> e.index() > install.index()).toList();
        heldBack.clear();
        apply(after);
        send(install.leader(), new Message.InstallSnapshotReply(core.term(), install.index(), install.bytes(), true));
    }

    // ---- What tests and the simulator's checkers can see ----

    public int id() {
        return id;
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

    /** See {@link RaftCore#snapshotIndex}. */
    public long snapshotIndex() {
        return core.snapshotIndex();
    }

    public long termAt(long index) {
        return core.termAt(index);
    }

    /** See {@link RaftCore#hashAfterSnapshot}. */
    public long hashAfterSnapshot(long index) {
        return core.hashAfterSnapshot(index);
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

    /**
     * Writes this node's metrics: Raft, log, engine and requests (design 16.2, ADR 0055). Call on the event
     * loop, where everything it reads is changed, so the page is one consistent moment.
     */
    public void writeMetrics(PrometheusText out) {
        // Raft
        out.single("tars_raft_term", GAUGE, "The current Raft term.", core.term());
        out.family("tars_raft_role", GAUGE, "1 for the role this node has now, 0 for the others.");
        for (Role r : Role.values()) {
            out.sample(
                    "tars_raft_role", r == core.role() ? 1 : 0, "role", r.name().toLowerCase(Locale.ROOT));
        }
        out.single("tars_raft_commit_index", GAUGE, "Highest log index known committed.", core.commitIndex());
        out.single("tars_raft_applied_index", GAUGE, "Highest log index applied to the engine.", appliedIndex());
        out.single("tars_raft_last_index", GAUGE, "Last index in this node's log.", core.lastIndex());
        out.single("tars_raft_snapshot_index", GAUGE, "Index of the latest snapshot mark.", snapshotIndex());
        out.single(
                "tars_raft_elections_started_total",
                COUNTER,
                "Times this node became a candidate.",
                metrics.electionsStarted);
        out.single(
                "tars_raft_leader_changes_total",
                COUNTER,
                "Times this node learned of a new leader.",
                metrics.leaderChanges);
        SortedMap<Integer, Long> matched = core.matchIndexes();
        if (!matched.isEmpty()) {
            out.family("tars_raft_follower_match_index", GAUGE, "While leader: each follower's match index.");
            matched.forEach((peer, match) -> out.sample("tars_raft_follower_match_index", match, "peer", "" + peer));
            out.family("tars_raft_follower_lag", GAUGE, "While leader: entries each follower is behind.");
            matched.forEach((peer, match) ->
                    out.sample("tars_raft_follower_lag", Math.max(0, core.lastIndex() - match), "peer", "" + peer));
        }
        Counters c = counters();
        out.single("tars_snapshot_installs_total", COUNTER, "Snapshots installed.", c.installs());
        out.single("tars_snapshot_sent_total", COUNTER, "Snapshot transfers a follower confirmed.", c.snapshotsSent());
        out.single("tars_snapshot_checkpoints_total", COUNTER, "Checkpoints taken.", c.checkpoints());
        // Log (design 7)
        out.single("tars_log_records_total", COUNTER, "Records appended to the Raft log.", log.recordsAppended());
        out.single("tars_log_bytes_total", COUNTER, "Bytes appended to the Raft log.", log.bytesAppended());
        out.single("tars_log_flushes_total", COUNTER, "Group-commit flushes finished.", log.flushes());
        out.family("tars_log_flush_seconds", HISTOGRAM, "Time of one flush: write, fsync and hand-offs.");
        out.histogram("tars_log_flush_seconds", log.flushNanos(), 9);
        out.family("tars_log_records_per_flush", HISTOGRAM, "Records one flush made durable (group commit).");
        out.histogram("tars_log_records_per_flush", log.recordsPerFlush(), 0);
        out.single("tars_log_segments", GAUGE, "Raft log segment files on disk.", log.segments());
        // Engine (design 6)
        LsmEngine.Stats e = engine.stats();
        out.single(
                "tars_engine_memtable_bytes",
                GAUGE,
                "Bytes in the active and frozen memtables.",
                engine.memtableBytes());
        List<Integer> files = engine.filesPerLevel();
        List<Long> bytes = engine.bytesPerLevel();
        out.family("tars_engine_level_files", GAUGE, "SSTables in each level.");
        for (int level = 0; level < files.size(); level++) {
            out.sample("tars_engine_level_files", files.get(level), "level", "" + level);
        }
        out.family("tars_engine_level_bytes", GAUGE, "Bytes of SSTables in each level.");
        for (int level = 0; level < bytes.size(); level++) {
            out.sample("tars_engine_level_bytes", bytes.get(level), "level", "" + level);
        }
        out.single("tars_engine_flushes_total", COUNTER, "Memtables flushed to SSTables.", e.flushes());
        out.single("tars_engine_compactions_total", COUNTER, "Compactions finished.", e.compactions());
        out.single(
                "tars_engine_user_bytes_total",
                COUNTER,
                "Bytes of keys and values written by users.",
                e.userBytesWritten());
        out.single("tars_engine_flush_bytes_total", COUNTER, "Bytes written by flushes.", e.flushBytesWritten());
        out.single(
                "tars_engine_compaction_read_bytes_total",
                COUNTER,
                "Bytes read by compaction.",
                e.compactionBytesRead());
        out.single(
                "tars_engine_compaction_written_bytes_total",
                COUNTER,
                "Bytes written by compaction.",
                e.compactionBytesWritten());
        out.family("tars_engine_write_stall", GAUGE, "1 for the engine's write-stall state now (design 6.11).");
        for (WriteStall w : WriteStall.values()) {
            out.sample(
                    "tars_engine_write_stall",
                    w == engine.writeStall() ? 1 : 0,
                    "state",
                    w.name().toLowerCase(Locale.ROOT));
        }
        out.single("tars_engine_point_reads_total", COUNTER, "Point reads served.", e.pointReads());
        out.single("tars_engine_files_checked_total", COUNTER, "SSTables consulted by point reads.", e.filesChecked());
        out.single(
                "tars_engine_filter_negatives_total",
                COUNTER,
                "SSTables a bloom filter ruled out without a block read.",
                e.filterNegatives());
        out.single(
                "tars_engine_block_cache_hits_total", COUNTER, "Data blocks found in the cache.", e.blockCacheHits());
        out.single(
                "tars_engine_block_cache_misses_total", COUNTER, "Data blocks read from disk.", e.blockCacheMisses());
        // Requests (design 9)
        out.family("tars_requests_total", COUNTER, "Client requests answered, by operation and result.");
        metrics.answers.forEach((op, results) ->
                results.forEach((result, n) -> out.sample("tars_requests_total", n, "op", op, "result", result)));
        out.family("tars_request_seconds", HISTOGRAM, "Time from a request's arrival to its answer.");
        metrics.requestNanos.forEach((op, h) -> out.histogram("tars_request_seconds", h, 9, "op", op));
        out.family("tars_read_wait_seconds", HISTOGRAM, "Time a read waited for the leader's check, by mode.");
        metrics.readWaitNanos.forEach((mode, h) -> out.histogram("tars_read_wait_seconds", h, 9, "mode", mode));
        out.single(
                "tars_duplicates_suppressed_total",
                COUNTER,
                "Retried writes answered without applying again.",
                stateMachine.duplicatesSuppressed());
        out.single("tars_sessions", GAUGE, "Client sessions held.", stateMachine.activeSessions());
    }

    /** How often rare snapshot paths ran (design 14.5). */
    public Counters counters() {
        return new Counters(
                logTruncations,
                segmentDrops,
                checkpoints,
                snapshotsSent,
                chunksResent,
                transfersRestarted,
                installs,
                installRecoveries);
    }

    /**
     * A hash of the state machine's contents, or empty while the held-back entries of a waiting install have
     * not been applied: then the engine lags the applied index (ADR 0050).
     */
    public Optional<Long> stateDigest() throws IOException {
        if (pendingInstall.isPresent() || !heldBack.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(stateMachine.digest());
    }

    /** Why the node stopped, if it has. */
    public Optional<Exception> failure() {
        return failure;
    }
}
