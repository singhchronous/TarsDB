/**
 * The durable append-only log: framed, chain-checksummed records in segment files, written with group commit
 * and recovered with torn-tail handling.
 *
 * <p>Design section 7 and ADR 0020. The storage engine uses it as its write-ahead log in standalone mode
 * (design 6.4); the Raft log store will use it for entries and term/vote records (milestone 5). The log knows
 * nothing about what a record means: each record is a type byte and opaque payload bytes, defined by its
 * owner.
 *
 * <p>Core module: obeys the determinism rules of design section 5.4. All file access goes through
 * {@link io.tarsdb.env.Storage}, all background work through {@link io.tarsdb.env.TaskRunner}.
 */
package io.tarsdb.log;
