package io.tarsdb.raft;

/**
 * Raft's timing, in ticks of the node's local clock (design 8.2). A tick is 20 ms.
 *
 * @param heartbeatTicks the leader sends a heartbeat at least this often
 * @param electionTicksMin the shortest election timeout; also how long a leader waits to hear from a
 *     majority (CheckQuorum, design 8.7) and how long after hearing from a leader a node refuses pre-votes
 * @param electionTicksMax the longest election timeout; each timeout is drawn from {@code [min, max]}
 */
public record RaftOptions(int heartbeatTicks, int electionTicksMin, int electionTicksMax) {

    /** Real time per tick, in nanoseconds (design 8.2). */
    public static final long TICK_NANOS = 20_000_000L;

    public RaftOptions {
        if (heartbeatTicks < 1) {
            throw new IllegalArgumentException("heartbeatTicks must be positive: " + heartbeatTicks);
        }
        if (electionTicksMin <= heartbeatTicks) {
            throw new IllegalArgumentException("the election timeout must be longer than the heartbeat interval");
        }
        if (electionTicksMax < electionTicksMin) {
            throw new IllegalArgumentException("electionTicksMax < electionTicksMin");
        }
    }

    /** Design 8.2: heartbeat every 5 ticks (100 ms), election timeout 50 to 100 ticks (1 to 2 s). */
    public static RaftOptions defaults() {
        return new RaftOptions(5, 50, 100);
    }
}
