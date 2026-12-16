# 0030. SSTable byte layout details

- **Status:** accepted
- **Date:** 2026-12-16
- **Design section:** 6.2, 6.5

## Context

Design 6.5 names the parts of an SSTable and the data block's entry format, but leaves some byte-level choices open: how internal keys are stored, what the block checksum covers, the footer's field order, the index block's form, and the properties block's encoding.

## Decision

- Internal key on disk: the user key, then 8 little-endian bytes holding sequence << 8 | type. Sequence and type both sort descending, so one unsigned comparison orders them.
- Block trailer: type byte 0, then CRC32C over the block and the type byte.
- Index block: the same block format with a restart point at every entry, so a lookup is a pure binary search. Each entry is a data block's last internal key, then its offset and size as varints.
- Filter block: the bit array, then one byte holding the probe count (7).
- Properties block: varints and length-prefixed keys, in the order listed in design 6.5. On open, its smallest and largest keys must equal the manifest's record of the file.
- Footer, 64 bytes: filter, properties and index handles (8-byte offset and 4-byte size each), format version 1, 12 reserved zero bytes, CRC32C of the first 52 bytes, magic "TARSSST1". The three blocks must lie end to end and end exactly where the footer starts.
- File names are zero-padded by hand, never with String.format, whose digits depend on the locale.

## Alternatives rejected

LevelDB's shortened index separators: smaller indexes, more code, and the design says "last key". Varint footer handles with padding: harder to check than fixed fields.

## Consequences

Every byte of a table is covered by a checksum. A test flips each bit of a small table in turn, and every flip is caught.
