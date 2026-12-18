# 0051. Checkpoints, the description file, and the atomic install

- **Status:** accepted
- **Date:** 2026-12-18
- **Design section:** 10.3, 10.5, 11.3, 11.4

## Context

Design 10.3 and 10.5 give the steps of a checkpoint and of an install, but leave open the file formats and
names, what the checkpoint's index is when applies continue during the flush, what the follower does with
entries committed while an install waits, and when the old engine may be deleted given that the log's mark is
flushed by the group commit, not on the spot.

## Decision

- **Checkpoint index.** The leader calls `LsmEngine.flush()` and waits until the flushed sequence reaches its
  last applied index at that moment. The checkpoint is the engine's current version at link time; its index
  is that version's flushed sequence, and its term is the log's term there (truncation never passes the
  flushed index, so the log still holds it).
- **The engine's part** (`LsmEngine.checkpoint`): on the event loop, create the directory and hard-link every
  SSTable of the version; in the background, write a manifest of exactly that version and `CURRENT`, and flush
  them and the directory. The result is a directory any engine can open.
- **The description** `CHECKPOINT`: magic `TARSCKPT`, version 1, index, term, then each file's name, size and
  CRC32C, then a CRC32C of all that. Written and flushed last; a directory without it is not a checkpoint.
  The follower verifies every size and checksum, and that no other file is present, before installing.
- **Names** in the data directory (design 11.3): `checkpoints/<n>` for the leader's checkpoints, deleted at
  startup and when no transfer uses them; `incoming` for the snapshot being received; `engine.old` for the
  engine being replaced; `INSTALL` for the intent record, a one-record file holding the index and term.
- **Writing the intent.** It is written as `INSTALL.tmp`, flushed, and renamed to `INSTALL`, so `INSTALL` never
  exists half-written (docs/bugs/0003).
- **Install.** The follower waits until its engine has no background work, and holds back applying entries
  committed meanwhile. Then: write the intent; close the engine; rename `engine` to `engine.old` and
  `incoming` to `engine`; flush the data directory; the core resets its log and appends the mark; open the new
  engine; apply the held-back entries after the snapshot; reply done. **Changes** design 10.5, step 4: only
  once the mark is durable are `engine.old` and then `INSTALL` deleted, since until then a crash would replay
  the old log beside the new engine. No new snapshot is received until then.
- **Startup** (design 11.4, step 2), before the engine opens: delete `INSTALL.tmp`. With no `INSTALL`, delete
  `incoming` and `engine.old`. With one, finish the renames according to which directories exist (the
  received files were complete before the intent was written), apply the same keep-or-clear rule to the
  recovered log, append the mark, and clean up once it is durable.
- **Re-entrancy.** The node reacts to the engine's flush notices in a separate event, never inside the
  engine's call, and a closed engine starts nothing more (docs/bugs/0004).

## Alternatives rejected

- **Copying files instead of linking.** Design 10.3 chose links; copies cost a full write per snapshot.
- **Rolling back an interrupted install.** Forward is always possible once the intent exists, because the
  new engine was complete and verified first; going back would need the old log's entries, which the leader
  may have deleted.

## Consequences

Unit tests crash the install before every disk operation and check that the node ends with the old engine or
the new one, never neither; without the intent record (B14) some crash leaves neither. `tars verify` checks
every checkpoint against its description and as an engine.
