# 0018. Determinism rules stricter than the design's wording

- **Status:** accepted
- **Date:** 2026-12-15
- **Design section:** 5.4

## Context

The design forbids iterating a HashMap 'when order affects behaviour'. A static check cannot decide when order affects behaviour.

## Decision

Core modules may not use HashMap, HashSet, Hashtable, IdentityHashMap, WeakHashMap, Set.of, Map.of or collectors that build hash collections at all; java.util.concurrent is banned except TimeUnit; System.out and System.getenv are banned.

## Alternatives rejected

Ban only iteration calls on HashMap/HashSet: misses iteration through a Map-typed variable, and misses Set.of/Map.of, whose iteration order is randomised at every JVM start.

## Consequences

Some fast lookups must use TreeMap (O(log n)) or LinkedHashMap. A self-test proves every rule catches its violation. Gaps the rules cannot see are listed in DeterminismRules and covered by the run-twice check (design 13.4).
