# 0028. The manifest is a record file, rewritten at every open; one background job at a time

- **Status:** accepted
- **Date:** 2026-12-16
- **Design section:** 6.8, 6.9, 6.10, 6.12

## Context

Design 6.8 lists what a version edit holds and how CURRENT switches manifests, but not the byte format of the manifest, when a new manifest is started, or who may write it while flushes and compactions run in the background.

## Decision

A manifest is a `RecordFile` in tars-log: the log's 24-byte header naming the file's number, then one record per edit with the log's length check and chained checksum. A torn final record is ignored (design 6.10); damage anywhere else is corruption. An edit is a list of tagged fields (1 log number, 2 next file number, 3 flushed sequence, 4 deleted file, 5 added file); an unknown tag is an error. CURRENT holds the manifest's name and a newline. The engine writes a fresh manifest, whose first edit describes the whole version, at every open and whenever the active one passes a size limit (4 MiB by default); it is never appended to after a restart. Only one background job runs at a time in milestone 2, and only that job touches the manifest.

## Alternatives rejected

Using `DurableLog` itself for the manifest: it numbers several segments and replays them all, while CURRENT must name exactly one file. Appending to the old manifest after a restart: its end may be torn, so the next edit would follow garbage. A dedicated manifest writer serving several jobs: not needed until compaction runs beside flushes (milestone 3).

## Consequences

The manifest gets the log's torn-versus-corrupt rules for free, and its tests. Each open costs one small file write and two directory flushes. Milestone 3 must decide how a compaction and a flush share the manifest, since the design allows two background workers.
