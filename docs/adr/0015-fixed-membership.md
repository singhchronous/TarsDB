# 0015. Fixed cluster membership in version 1

- **Status:** accepted
- **Date:** 2026-11-14
- **Design section:** 3.2, 18.1 #15

## Context

Changing membership while running has its own safety proof and bug surface.

## Decision

Membership is fixed by a configuration file identical on all nodes.

## Alternatives rejected

Dynamic membership from the start.

## Consequences

A smaller first safety argument. One-server-at-a-time membership change is the first stretch goal.
