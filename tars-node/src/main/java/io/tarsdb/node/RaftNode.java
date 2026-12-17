package io.tarsdb.node;

import io.tarsdb.common.DecodeException;
import io.tarsdb.common.PlantedBugs;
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
import io.tarsdb.raft.Ready;
import io.tarsdb.raft.Role;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * One node's Raft side: the core, its durable log, its timer and its network (design 5.5, 5.6).
 *
 * <p>Everything runs on the node's event loop: a tick every 20 ms of local time, and each message as it
 * arrives, are fed to the {@link RaftCore}; then its {@link Ready} is carried out. Records go to the log;
 * {@code sendNow} messages leave at once; {@code sendAfterSync} messages wait until everything appended so
 * far is durable (design 5.6, ADR 0037). If the log fails, the node stops (design 7.7).
 *
 * <p>Milestone 4: elections only. The state machine, client requests and replication join in milestone 5.
 */
public final class RaftNode implements DurableLog.Listener {

    /** The Raft log's directory inside the node's data directory. */
    public static final String LOG_DIRECTORY = "raft";

    /** Suffix of the Raft log's segment files. */
    public static final String LOG_SUFFIX = ".log";

    private record Waiting(long ticket, Outbound message) {}

    private final Env env;
    private final RaftCore core;
    private final DurableLog log;
    private final ArrayDeque<Waiting> waiting = new ArrayDeque<>(); // in ticket order
    private final TreeMap<Long, HardState> unsyncedHardStates = new TreeMap<>(); // by ticket
    private HardState durableHardState;
    private Timers.Cancellable tickTimer;
    private Optional<Exception> failure = Optional.empty();

    private RaftNode(Env env, RaftCore core, DurableLog log, HardState durableHardState) {
        this.env = env;
        this.core = core;
        this.log = log;
        this.durableHardState = durableHardState;
    }

    /**
     * Opens the node's Raft log, rebuilds its state from it, and starts its timer and network.
     *
     * @param members every member's id, this node included (ADR 0015)
     */
    public static RaftNode start(Env env, int id, List<Integer> members, RaftOptions options, PlantedBugs bugs)
            throws IOException {
        RaftRecords.Replay replay = new RaftRecords.Replay();
        DurableLog log = DurableLog.open(
                env.storage(), env.background(), LogOptions.defaults(LOG_DIRECTORY, LOG_SUFFIX), bugs, replay::accept);
        RaftRecords.Recovered recovered = replay.result();
        RaftCore core = new RaftCore(id, members, options, recovered, env.random(), bugs);
        RaftNode node = new RaftNode(env, core, log, recovered.hardState());
        log.setListener(node);
        env.network().setReceiver(node::onMessage);
        node.scheduleTick();
        return node;
    }

    private void scheduleTick() {
        tickTimer = env.timers().schedule(RaftOptions.TICK_NANOS, () -> {
            scheduleTick();
            step(new Input.Tick());
        });
    }

    private void onMessage(Network.Endpoint from, byte[] bytes) {
        if (!(from instanceof Network.Endpoint.Node peer)) {
            return; // client connections arrive in milestone 5
        }
        Message message;
        try {
            message = MessageCodec.decode(bytes);
        } catch (DecodeException e) {
            return; // a damaged or foreign message: drop it, as the network might have
        }
        step(new Input.Receive(peer.id(), message));
    }

    private void step(Input input) {
        if (failure.isPresent()) {
            return;
        }
        core.step(input);
        carryOut(core.takeReady());
    }

    private void carryOut(Ready ready) {
        for (LogRecord record : ready.toPersist()) {
            long ticket = log.append(record);
            if (record.type() == RaftRecords.HARD_STATE) {
                // The core writes its whole current hard state each time, so the last one is the latest.
                unsyncedHardStates.put(ticket, core.hardState());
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
        while (!waiting.isEmpty() && waiting.peek().ticket() <= ticket) {
            send(waiting.poll().message());
        }
    }

    @Override
    public void onFailure(Exception error) {
        // design 7.7: after a failed fsync nothing on disk can be trusted to match memory; stop.
        failure = Optional.of(error);
        tickTimer.cancel();
        waiting.clear();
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

    /** Why the node stopped, if it has. */
    public Optional<Exception> failure() {
        return failure;
    }
}
