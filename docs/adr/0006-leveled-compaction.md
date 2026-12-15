# 0006. Leveled compaction

- **Status:** accepted
- **Date:** 2026-11-14
- **Design section:** 6.7, 18.1 #6

## Context

Compaction strategy decides the balance of write, read and space amplification.

## Decision

Leveled compaction: level 0 overlaps, deeper levels do not and grow 10x each.

## Alternatives rejected

Size-tiered compaction: lower write amplification but less predictable reads and space use. May be added later for comparison.

## Consequences

A read touches at most one file per level beyond level 0; predictable space use.
