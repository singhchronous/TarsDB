# 0013. Hand-written binary wire protocol

- **Status:** accepted
- **Date:** 2026-11-14
- **Design section:** 11.1, 18.1 #13

## Context

Nodes and clients need a wire format.

## Decision

Length + CRC32C + type + body frames, varint integers, length-prefixed byte strings.

## Alternatives rejected

gRPC and Protocol Buffers: code generation and dependencies in the core.

## Consequences

Core stays dependency-free; the simulator runs every message through the codec. A gRPC client endpoint is a stretch goal.
