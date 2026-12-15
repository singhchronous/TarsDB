# 0014. Our own linearizability checker, cross-checked with Porcupine

- **Status:** accepted
- **Date:** 2026-11-14
- **Design section:** 13.2, 18.1 #14

## Context

Every simulated history must be checked, in-process, thousands of times per minute.

## Decision

A Java Wing-Gong checker with Lowe's memoisation, per key; histories exportable as JSON and cross-checked nightly against Porcupine.

## Alternatives rejected

Calling Porcupine or Knossos for every run.

## Consequences

Fast and in-process; its correctness is guarded by its own tests and the cross-check.
