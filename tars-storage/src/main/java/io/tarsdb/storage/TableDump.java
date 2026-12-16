package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import io.tarsdb.env.Storage;
import java.io.IOException;
import java.util.OptionalLong;
import java.util.function.Consumer;

/**
 * Prints an SSTable's properties and entries: the {@code tars dump-sst} tool (design 11.7).
 *
 * <p>Each entry is one line: the user key, its sequence number and type, and the value. Bytes that are not
 * printable ASCII are shown as {@code \xNN}; long values are cut short. Every block's checksum is checked on
 * the way, so a damaged file stops the dump with an error at the damage.
 */
public final class TableDump {

    /** Values longer than this are cut short in the output. */
    public static final int MAX_VALUE_SHOWN = 64;

    private TableDump() {}

    /**
     * Dumps the SSTable at {@code path} (such as {@code "engine/000012.sst"}) to {@code out}, one line at a
     * time.
     */
    public static void dump(Storage storage, String path, Consumer<String> out) throws IOException {
        int slash = path.lastIndexOf('/');
        String directory = slash < 0 ? "" : path.substring(0, slash);
        String name = path.substring(slash + 1);
        OptionalLong number = FileNames.parseTable(name);
        if (number.isEmpty()) {
            throw new IOException(name + " is not named like an SSTable (000012.sst)");
        }
        FileMeta meta;
        TableProperties properties;
        try (Table table = Table.inspect(storage, path, number.getAsLong(), new BlockCache(0))) {
            meta = table.meta();
            properties = table.properties();
        }
        out.accept("file " + path + ", " + meta.size() + " bytes");
        out.accept("entries " + properties.entries() + ", tombstones " + properties.tombstones());
        out.accept("keys " + show(properties.smallest().userKey()) + " to "
                + show(properties.largest().userKey()));
        out.accept("sequences " + properties.smallestSequence() + " to " + properties.largestSequence());
        out.accept("raw key bytes " + properties.rawKeyBytes() + ", raw value bytes " + properties.rawValueBytes());
        try (TableCache cache = new TableCache(storage, directory, new BlockCache(0), 1)) {
            TableIterator it = new TableIterator(cache, meta);
            for (it.seekToFirst(); it.isValid(); it.next()) {
                InternalKey key = it.key();
                String line = show(key.userKey()) + " @" + key.sequence() + " " + key.type();
                if (key.type() == ValueType.PUT) {
                    Bytes value = it.value();
                    line += " = " + show(value.length() > MAX_VALUE_SHOWN ? value.slice(0, MAX_VALUE_SHOWN) : value)
                            + (value.length() > MAX_VALUE_SHOWN ? "... (" + value.length() + " bytes)" : "");
                }
                out.accept(line);
            }
        }
    }

    /** Printable ASCII as is, backslash and other bytes escaped. */
    static String show(Bytes bytes) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < bytes.length(); i++) {
            int b = bytes.byteAt(i);
            if (b == '\\') {
                text.append("\\\\");
            } else if (b >= 0x20 && b < 0x7f) {
                text.append((char) b);
            } else {
                text.append("\\x").append(Character.forDigit(b >> 4, 16)).append(Character.forDigit(b & 0xf, 16));
            }
        }
        return text.toString();
    }
}
