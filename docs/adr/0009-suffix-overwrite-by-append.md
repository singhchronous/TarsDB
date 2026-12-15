# 0009. Conflicting suffixes are overwritten by appending

- **Status:** accepted
- **Date:** 2026-11-14
- **Design section:** 7.4, 18.1 #9

## Context

A follower must sometimes replace entries a failed leader gave it.

## Decision

Append the new entries; on replay, an ENTRY at or below the last loaded index discards everything from that index onward.

## Alternatives rejected

Truncating the log file in place: creates partial-truncate crash states.

## Consequences

The file stays append-only. Replay must implement the newest-record-wins rule exactly.
