# 0017. Fixed-width integers are little-endian

- **Status:** accepted
- **Date:** 2026-12-15
- **Design section:** 6.5, 7.2, 11.1

## Context

Every binary format needs one byte order for 4- and 8-byte integers. The design specifies sizes but not order.

## Decision

Little-endian, as LevelDB and RocksDB use. Lengths and counts use unsigned LEB128 varints.

## Alternatives rejected

Big-endian (network byte order): equally valid; little-endian matches the reference implementations we read and the CPUs we run on.

## Consequences

ByteWriter and ByteReader encode it in one place; Crc32c.updateFixed32 feeds the same 4 bytes, so chained checksums match the encoded bytes.
