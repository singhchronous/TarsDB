# 0027. XXH64 is the hash behind the bloom filters

- **Status:** accepted
- **Date:** 2026-12-16
- **Design section:** 6.5

## Context

Design 6.5 asks for "a 64-bit hash split into two halves for double hashing", implemented in the project so files are identical across Java versions, but does not name the hash. The hash is part of the file format: a filter written with one hash cannot be read with another.

## Decision

XXH64 with seed 0, written out in `tars-common` (`XxHash64`). The low 32 bits and the high 32 bits are the two halves; probe i uses h1 + i * h2 (Kirsch and Mitzenmacher, 2006).

## Alternatives rejected

FNV-1a: five lines, but poorly mixed output raises the false-positive rate above the designed 0.8%. MurmurHash3: equally good, but its 128-bit form is more code and its 64-bit variants are less standard. `String.hashCode` or `Arrays.hashCode`: 32 bits only, and weakly mixed.

## Consequences

The tests check our copy against the published values for "" and "abc", and against 16 values taken independently from the `zstd` tool, whose frame checksum is the low half of XXH64. Changing the hash later needs a new SSTable format version.
