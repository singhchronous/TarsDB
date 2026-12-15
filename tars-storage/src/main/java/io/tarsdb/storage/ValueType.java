package io.tarsdb.storage;

/** What an internal key records about its user key (design 6.2). The codes are part of the file formats. */
public enum ValueType {
    /** The key was deleted. The entry, called a tombstone, hides every older version of the key. */
    DELETE(0),
    /** The key was set to a value. */
    PUT(1);

    private final int code;

    ValueType(int code) {
        this.code = code;
    }

    /** The byte stored on disk. */
    public int code() {
        return code;
    }

    /** The type stored as {@code code}. */
    public static ValueType fromCode(int code) {
        return switch (code) {
            case 0 -> DELETE;
            case 1 -> PUT;
            default -> throw new IllegalArgumentException("unknown value type " + code);
        };
    }
}
