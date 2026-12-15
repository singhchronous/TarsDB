# 0019. Test and build tooling versions

- **Status:** accepted
- **Date:** 2026-12-15
- **Design section:** 14.1, 17.5

## Context

The design names JUnit 5, jqwik, ArchUnit and 'an automatic formatter' without versions.

## Decision

JUnit 5.14 (the line jqwik 1.10 is built on), jqwik 1.10, ArchUnit 1.5, Spotless with Palantir Java Format (4-space indent, 120 columns), maven-enforcer requiring JDK 25 and dependency convergence.

## Alternatives rejected

JUnit 6: jqwik 1.10 depends on the JUnit Platform 1.x line, and mixing platform versions breaks test discovery. google-java-format: 2-space indent and 100 columns make long Raft and storage names wrap more.

## Consequences

Revisit JUnit 6 when jqwik supports it. Formatting is enforced in `mvn verify`; run `mvn spotless:apply` before committing.
