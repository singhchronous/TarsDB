# 0041. The client protocol lives in tars-common; keys carry a namespace byte

- **Status:** accepted
- **Date:** 2026-12-17
- **Design section:** 5.3, 9.1, 9.2, 11.1

## Context

The client library (tars-client) and the node (tars-node) must agree on requests, replies and results. Design 5.3 lets tars-client depend only on common and env. The state machine stores client keys, sessions and the applied index in one engine (design 9.2, 11.4), and the design does not say how they are kept apart. It also caps keys at 1 KiB and values at 1 MiB, without saying whether the cap is before or after any prefix.

## Decision

- The client messages and their byte encoding live in `io.tarsdb.common.protocol`. Results form a sealed set. Some are definite (Ok, NotFound, CasFailed, Registered, KeyTooLarge, ValueTooLarge). Some are not (NotLeader, Busy, SessionExpired): with those the client does not know whether its write happened.
- Inside the engine every client key gets a byte in front: `0x01` for client keys, `0x00` for the node's own (the applied index and sessions). A client key may therefore be at most 1,023 bytes, so the stored key stays within the engine's 1 KiB.
- A value may be at most 1 MiB − 1 KiB. A session stores its last result, which can hold a value; the margin keeps that record inside the engine's limit too.

## Alternatives rejected

A separate module for the protocol: one more module for three small files. Keeping sessions in a second engine: two engines would need to flush in step, or a crash could leave them out of step.

## Consequences

Limits are checked at the node before anything is logged. The client sees `KeyTooLarge` or `ValueTooLarge` and nothing is written.
