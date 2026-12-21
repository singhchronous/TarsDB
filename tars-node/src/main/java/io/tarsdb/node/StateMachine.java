package io.tarsdb.node;

import io.tarsdb.common.ByteReader;
import io.tarsdb.common.ByteWriter;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.DecodeException;
import io.tarsdb.common.PlantedBug;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.common.XxHash64;
import io.tarsdb.common.protocol.ClientCodec;
import io.tarsdb.common.protocol.Result;
import io.tarsdb.raft.Entry;
import io.tarsdb.storage.KvEngine;
import io.tarsdb.storage.KvIterator;
import io.tarsdb.storage.WriteBatch;
import java.io.IOException;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Applies committed log entries to the storage engine (design 5.8, step 8), with client sessions for
 * exactly-once writes (design 9.2).
 *
 * <p><b>Keys in the engine.</b> Every user key gets a namespace byte in front, so the node's own keys cannot
 * collide with a client's (ADR 0041):
 *
 * <pre>
 *   0x00 'a'                  the last applied index (design 11.4)
 *   0x00 's' client (8 bytes) a session: last sequence, last used index, stored result
 *   0x01 key                  a client's key
 * </pre>
 *
 * <p>Each entry is one atomic batch at sequence = its log index: the key change, the session update and the
 * applied index together (ADR 0010). After a crash the engine holds exactly the batches it had flushed, so
 * the node re-applies entries after {@link #appliedIndex()} and lands in the same state.
 *
 * <p><b>Sessions.</b> A write whose sequence number equals the session's last one is a retry: it returns the
 * stored result and changes nothing. At most {@code maxSessions} are kept; registering one more removes the
 * session least recently used, measured by log index, so every node removes the same one.
 */
public final class StateMachine {

    /** design 9.2: at most this many sessions are kept. */
    public static final int MAX_SESSIONS = 10_000;

    private static final int SYSTEM = 0x00;
    private static final int USER = 0x01;
    private static final Bytes APPLIED_KEY = Bytes.copyOf(new byte[] {SYSTEM, 'a'});
    private static final Bytes SESSION_PREFIX = Bytes.copyOf(new byte[] {SYSTEM, 's'});

    /** One client's session (design 9.2, step 3). */
    record Session(long lastSequence, long lastUsed, Result result) {}

    private final KvEngine engine;
    private final int maxSessions;
    private final PlantedBugs bugs;
    private final TreeMap<Long, Session> sessions = new TreeMap<>(); // by client id
    private long duplicates; // since open, on this node
    private final TreeMap<Long, Long> leastRecentlyUsed = new TreeMap<>(); // last used index -> client id

    private StateMachine(KvEngine engine, int maxSessions, PlantedBugs bugs) {
        this.engine = engine;
        this.maxSessions = maxSessions;
        this.bugs = bugs;
    }

    /** Loads the sessions the engine holds. */
    public static StateMachine open(KvEngine engine, int maxSessions, PlantedBugs bugs) throws IOException {
        if (maxSessions < 1) {
            throw new IllegalArgumentException("maxSessions must be positive: " + maxSessions);
        }
        StateMachine machine = new StateMachine(engine, maxSessions, bugs);
        try (KvIterator it = engine.iterator()) {
            for (it.seek(SESSION_PREFIX); it.isValid() && it.key().startsWith(SESSION_PREFIX); it.next()) {
                long client = clientIdOf(it.key());
                Session session = decodeSession(it.value());
                machine.sessions.put(client, session);
                machine.leastRecentlyUsed.put(session.lastUsed(), client);
            }
        }
        return machine;
    }

    /** The last entry applied: the engine's last sequence (design 11.4). */
    public long appliedIndex() {
        return engine.lastSequence();
    }

    /**
     * A hash of everything the engine holds: every key and value, the node's own included. Two nodes that
     * applied the same entries, or installed a snapshot of them, hold the same state, so their digests at one
     * applied index must be equal: the simulator's convergence check (ADR 0050).
     */
    public long digest() throws IOException {
        long hash = 0;
        try (KvIterator it = engine.iterator()) {
            for (it.seekToFirst(); it.isValid(); it.next()) {
                long keyHash = XxHash64.hash(it.key());
                hash = hash * 0x9E3779B97F4A7C15L + (keyHash ^ Long.rotateLeft(XxHash64.hash(it.value()), 17));
            }
        }
        return hash;
    }

    /** Writes recognised as repeats of one already applied, and not applied again (design 9.2, 16.2). */
    public long duplicatesSuppressed() {
        return duplicates;
    }

    /** Client sessions held. */
    public int activeSessions() {
        return sessions.size();
    }

    /** A client's key's current value. */
    public Optional<Bytes> get(Bytes key) throws IOException {
        return engine.get(userKey(key));
    }

    /** Applies one committed entry and returns its result for the client, if one waits. */
    public Result apply(Entry entry) throws IOException {
        long index = entry.index();
        WriteBatch.Builder batch = WriteBatch.builder();
        batch.put(APPLIED_KEY, new ByteWriter(8).writeFixed64(index).toBytes());
        Result result = switch (Command.decode(entry.command())) {
            case Command.Noop _ -> Result.Ok.EMPTY;
            case Command.Register _ -> register(index, batch);
            case Command.Write write -> write(index, write, batch);
        };
        engine.write(batch.build(), index);
        return result;
    }

    private Result register(long index, WriteBatch.Builder batch) {
        if (sessions.size() >= maxSessions) {
            // design 9.2: remove the least recently used, by log position, the same on every node
            long oldest = leastRecentlyUsed.pollFirstEntry().getValue();
            sessions.remove(oldest);
            batch.delete(sessionKey(oldest));
        }
        Result result = new Result.Registered(index);
        store(index, new Session(0, index, result), batch);
        return result;
    }

    private Result write(long index, Command.Write write, WriteBatch.Builder batch) throws IOException {
        Session session = sessions.get(write.clientId());
        if (session == null) {
            return new Result.SessionExpired();
        }
        if (!bugs.isOn(PlantedBug.B9)) { // B9: no duplicate check, so a retry is applied again
            if (write.sequence() == session.lastSequence()) {
                // design 9.2, step 4: a retry; return what the first copy produced
                duplicates++;
                store(write.clientId(), new Session(session.lastSequence(), index, session.result()), batch);
                return session.result();
            }
            if (write.sequence() < session.lastSequence()) {
                // A stale duplicate: its client has moved on and waits for no answer to it (ADR 0042).
                duplicates++;
                return session.result();
            }
        }
        Bytes key = userKey(write.key());
        Result result = switch (write) {
            case Command.Put put -> {
                batch.put(key, put.value());
                yield Result.Ok.EMPTY;
            }
            case Command.Delete _ -> {
                batch.delete(key);
                yield Result.Ok.EMPTY;
            }
            case Command.CompareAndSet cas -> {
                Optional<Bytes> current = engine.get(key);
                if (current.equals(cas.expected())) {
                    batch.put(key, cas.value());
                    yield Result.Ok.EMPTY;
                }
                yield new Result.CasFailed(current);
            }
        };
        store(write.clientId(), new Session(write.sequence(), index, result), batch);
        return result;
    }

    private void store(long client, Session session, WriteBatch.Builder batch) {
        Session old = sessions.put(client, session);
        if (old != null) {
            leastRecentlyUsed.remove(old.lastUsed());
        }
        leastRecentlyUsed.put(session.lastUsed(), client);
        ByteWriter out = new ByteWriter(16);
        out.writeVarLong(session.lastSequence()).writeVarLong(session.lastUsed());
        out.writeBytes(ClientCodec.encode(session.result()));
        batch.put(sessionKey(client), out.toBytes());
    }

    /** The sessions as they stand, by client id: for tests and checkers. */
    TreeMap<Long, Session> sessions() {
        return new TreeMap<>(sessions);
    }

    private static Session decodeSession(Bytes bytes) {
        try {
            ByteReader in = new ByteReader(bytes.toByteArray());
            long sequence = in.readVarLong();
            long lastUsed = in.readVarLong();
            Result result = ClientCodec.decodeResult(Bytes.ofOwned(in.readBytes(in.remaining())));
            return new Session(sequence, lastUsed, result);
        } catch (DecodeException | IllegalArgumentException e) {
            throw new CorruptionException("unreadable session record: " + e.getMessage(), e);
        }
    }

    static Bytes userKey(Bytes key) {
        byte[] out = new byte[key.length() + 1];
        out[0] = USER;
        key.copyTo(out, 1);
        return Bytes.ofOwned(out);
    }

    private static Bytes sessionKey(long client) {
        byte[] out = new byte[10];
        out[0] = SYSTEM;
        out[1] = 's';
        for (int i = 0; i < 8; i++) {
            out[2 + i] = (byte) (client >>> (56 - 8 * i)); // big-endian, so sessions scan in id order
        }
        return Bytes.ofOwned(out);
    }

    private static long clientIdOf(Bytes key) {
        if (key.length() != 10) {
            throw new CorruptionException("bad session key " + key);
        }
        long id = 0;
        for (int i = 0; i < 8; i++) {
            id = (id << 8) | key.byteAt(2 + i);
        }
        return id;
    }
}
