package io.tarsdb.common;

/**
 * Known bugs planted in the code behind switches that are off by default (design 13.5).
 *
 * <p>A test that never fails proves little. Each constant is a mistake a real system has made; switching
 * it on must make the simulator report a failure. If it does not, the simulator has a gap. The list and its
 * numbering are fixed by the design, so results stay comparable across versions.
 */
public enum PlantedBug {
    B1("Raft", "vote is not flushed before replying"),
    B2("Raft", "leader commits an old-term entry by counting copies"),
    B3("Raft", "follower truncates its log on any shorter request"),
    B4("Raft", "follower replies success before flushing entries"),
    B5("Raft", "candidate with an out-of-date log can win votes"),
    B6("Reads", "reads served locally with no leadership check"),
    B7("Reads", "lease reads enabled, with clock skew in the plan"),
    B8("Reads", "ReadIndex served before the leader commits in its term"),
    B9("Client", "session duplicate check disabled"),
    B10("Engine", "compaction drops a tombstone above the bottom level"),
    B11("Engine", "directory not flushed after creating an SSTable"),
    B12("Engine", "manifest updated before the SSTable is flushed"),
    B13("Log", "mid-file log corruption treated as a torn tail"),
    B14("Snapshot", "snapshot install without the intent record"),
    B15("Log", "fsync error ignored"),
    B16("Raft", "election timeout not randomised");

    private final String layer;
    private final String description;

    PlantedBug(String layer, String description) {
        this.layer = layer;
        this.description = description;
    }

    /** The part of the system the bug lives in. */
    public String layer() {
        return layer;
    }

    /** What the bug does, in a few words. */
    public String description() {
        return description;
    }
}
