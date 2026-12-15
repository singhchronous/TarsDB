package io.tarsdb.storage;

import io.tarsdb.common.Bytes;

/**
 * What one layer of the engine (a memtable, later an SSTable) knows about a key.
 *
 * <p>Three answers, not two: a {@link Tombstone} means "deleted here, so stop looking", while {@link Missing}
 * means "this layer has never seen the key, so ask the next, older one". Treating them alike would make a
 * deleted key reappear from an older layer (design 6.6).
 */
public sealed interface Lookup {

    /** The newest version here is a value. */
    record Value(Bytes value) implements Lookup {}

    /** The newest version here is a delete. */
    record Tombstone() implements Lookup {}

    /** No version of the key here. */
    record Missing() implements Lookup {}
}
