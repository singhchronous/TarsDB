# 0016. Java package root io.tarsdb

- **Status:** accepted
- **Date:** 2026-12-15
- **Design section:** 5.3, 17.4

## Context

The design names modules (tars-*) but not a Java package or Maven group.

## Decision

Group id io.tarsdb; each module's root package is io.tarsdb.<module> (io.tarsdb.envreal for tars-env-real).

## Alternatives rejected

com.<personal-name>.tarsdb: ties the code to a person; dev.tarsdb: equally arbitrary.

## Consequences

Short imports; ArchUnit tests select a module by package. The domain is not owned, which is normal for a project not published to Maven Central.
