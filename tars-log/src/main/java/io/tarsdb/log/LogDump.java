package io.tarsdb.log;

import io.tarsdb.env.Storage;
import java.io.IOException;
import java.util.OptionalLong;
import java.util.function.Consumer;

/**
 * Prints the records in a log directory: the {@code tars dump-log} tool (design 11.7).
 *
 * <p>The log does not know what its records mean (ADR 0020), so this prints the frame: each record's type
 * and payload size, and the first bytes of the payload in hex. Each record's checksum chain is checked on
 * the way; a torn tail is shown, and damage stops the dump with an error at the damage.
 */
public final class LogDump {

    /** Payload bytes shown per record. */
    public static final int BYTES_SHOWN = 16;

    private LogDump() {}

    /**
     * Dumps every segment in {@code directory} whose name ends with {@code suffix} (such as {@code ".wal"}).
     *
     * @param maxPayloadBytes the largest payload the log's owner writes; a longer length is damage
     */
    public static void dump(Storage storage, String directory, String suffix, int maxPayloadBytes, Consumer<String> out)
            throws IOException {
        int segments = 0;
        for (String name : storage.list(directory)) {
            OptionalLong id = segmentId(name, suffix);
            if (id.isEmpty()) {
                continue;
            }
            segments++;
            String path = directory.isEmpty() ? name : directory + "/" + name;
            if (storage.size(path) < LogFormat.HEADER_BYTES) {
                out.accept(name + ": no header yet (" + storage.size(path) + " bytes)");
                continue;
            }
            RecordFile.Contents contents = RecordFile.read(storage, path, id.getAsLong(), maxPayloadBytes);
            out.accept(name + ": " + contents.records().size() + " records");
            int index = 0;
            for (LogRecord record : contents.records()) {
                StringBuilder hex = new StringBuilder();
                int shown = Math.min(BYTES_SHOWN, record.payload().length());
                for (int i = 0; i < shown; i++) {
                    int b = record.payload().byteAt(i);
                    hex.append(Character.forDigit(b >> 4, 16)).append(Character.forDigit(b & 0xf, 16));
                }
                out.accept("  #" + index++ + " type " + record.type() + ", "
                        + record.payload().length() + " bytes: " + hex
                        + (record.payload().length() > shown ? "..." : ""));
            }
            contents.tornTail().ifPresent(torn -> out.accept("  torn tail: " + torn));
        }
        if (segments == 0) {
            out.accept("no " + suffix + " segments in " + (directory.isEmpty() ? "the data directory" : directory));
        }
    }

    /** The id of a segment named like {@code 000007.wal}. */
    private static OptionalLong segmentId(String name, String suffix) {
        if (!name.endsWith(suffix)) {
            return OptionalLong.empty();
        }
        String digits = name.substring(0, name.length() - suffix.length());
        if (digits.length() < 6 || digits.length() > 18 || !digits.chars().allMatch(c -> c >= '0' && c <= '9')) {
            return OptionalLong.empty();
        }
        return OptionalLong.of(Long.parseLong(digits));
    }
}
