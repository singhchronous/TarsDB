# 0005. An LSM tree as the storage engine

- **Status:** accepted
- **Date:** 2026-11-14
- **Design section:** 4.4, 6, 18.1 #5

## Context

The engine must persist key-value pairs and survive a crash at any instant.

## Decision

A log-structured merge tree: write-ahead log, memtable, immutable SSTables, compaction.

## Alternatives rejected

B-tree: in-place page updates make crash safety harder and writes random.

## Consequences

Sequential writes; immutable files make checkpoints and crash safety simpler; matches RocksDB-style systems. Costs: compaction work and read amplification.
