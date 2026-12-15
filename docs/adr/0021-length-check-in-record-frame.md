# 0021. A checksum on the record length

- **Status:** accepted
- **Date:** 2026-12-15
- **Design section:** 7.2, 7.8

## Context

Design 7.2's frame is [length 4][checksum 4][type 1][payload], and the checksum does not cover the length. Design 7.8 treats "a record extending past the end of the last segment" as a torn write and truncates there. If one bit flips in the length of a record in the middle of the last segment, so that it seems to run past the end of the file, replay would call it torn and silently delete that record and every acknowledged record after it. The node would start with acknowledged writes missing instead of refusing to start.

## Decision

The frame becomes [length 4][length CRC 4][checksum 4][type 1][payload]. The length CRC is CRC32C of the 4 length bytes and is checked before the length is trusted. A length that fails its check is a torn write only if everything after the frame's first 8 bytes is zero; otherwise it is corruption. A record running past the end now really is a write cut off by a crash.

## Alternatives rejected

Let the existing checksum also cover the length: catches a bad length while the record still fits in the file, but not one pointing past the end, which is exactly the dangerous case. Keep the design's frame and document the hole: the planted bug B13 (corruption treated as a torn tail) would then exist in the correct code too.

## Consequences

4 more bytes per record (12 instead of 8 in front of each body). A test flips the length of a middle record so it points past the end and checks that replay reports corruption.
