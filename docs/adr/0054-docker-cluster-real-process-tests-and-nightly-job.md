# 0054. The Docker cluster, the real-process fault tests, and the nightly job

- **Status:** accepted
- **Date:** 2026-12-21
- **Design section:** 11.8, 14.3, 14.4, 13.2

## Context

Design 11.8 asks for a three-node cluster in Docker Compose with Toxiproxy for network faults. Design 14.3
lists five real-process tests (leader kill, rolling restart, full-cluster crash, partition, slow network)
whose clients record histories for the same linearizability checker, and 14.4 a nightly job with a large
simulation run, a cross-check against Porcupine and the real-process tests. ADR 0042 put the Porcupine
cross-check off until that job existed. None of these say where Toxiproxy sits, how tests drive the
cluster, how they are kept out of the normal build, or when the nightly job may skip a night.

## Decision

- **Toxiproxy between every ordered pair of nodes.** `deploy/toxiproxy.json` defines six proxies,
  `nodeA-to-nodeB`, and each node's `cluster.peers` names the proxies for its peers, so one direction of one
  link can be cut or slowed. Clients reach nodes directly on ports 7101 to 7103 (status 7201 to 7203), so a
  client can still reach a partitioned leader, which is the case where a stale read would show.
- **The image** is `eclipse-temurin:25-jre` with the shaded `tars.jar` copied in; it is built from the
  jar on the machine, not inside Docker, so the build needs no second Maven setup. Each node has a named
  volume for its data directory.
- **The tests** live in tars-server, tagged `real-process`, and are excluded from `mvn verify`; the
  `real-process` profile runs them, and `deploy/fault-tests.sh` builds the jar first. Each test starts a
  fresh cluster (`docker compose down --volumes`, then `up --build`), drives it with `docker compose kill -s
  KILL`, `restart` and `start` and with Toxiproxy's HTTP API, while five client threads run puts, deletes,
  compare-and-sets and reads on five keys through the client library. Times come from `System.nanoTime()`
  in the test process, one clock for all clients. After the faults, one read of every key joins the history
  (as design 12.6 does in simulation), and the checker of tars-check must find it linearizable.
- **What each test also asserts**: progress under leader kills and a full crash; no operation without a
  definite answer during a rolling restart; a new leader, and the old one stepping down, when the leader is
  cut off; and after a slow, lossy network (50 ms latency with 50 ms jitter, a fifth of connections reset)
  is healed, at least half the throughput measured before it.
- **The Porcupine cross-check.** `tars-sim export` writes each seed's history with our verdict as JSON
  (`HistoryJson`, keys and values in hex); `tools/porcupine-check`, a Go program, checks each with
  Porcupine using the same register model, key by key, and fails on any disagreement. It runs on 300 seeds
  as they are and 300 with B6 switched on, so both verdicts are compared, not only "linearizable". A write
  with an unknown outcome is given an end time of infinity, which lets Porcupine place it after everything,
  where it changes nothing seen: the same meaning our checker gives it.
- **The nightly job** (`.github/workflows/nightly.yml`, decided with the design's owner) runs at 02:00 UTC
  if main has a commit the job has not passed on, and on demand. It runs 10,000 seeds, starting from a
  different seed each night, the cross-check, and the real-process tests, keeping the containers' logs when
  they fail. A failing seed becomes a regression test with its write-up, by hand (design 14.4).

## Alternatives rejected

- **Testcontainers.** A Java library to drive Docker; `docker compose` commands are what an operator would
  type and what the scripts already use.
- **Real-process tests in every push.** They take minutes, need Docker, and are not reproducible: a cross-
  check on the simulator, not a gate for every change.
- **Toxiproxy in front of client ports.** Would only test the client library's retries, which the simulator
  covers, and would hide the partitioned-leader case.

## Consequences

The first run on a MacBook passed all five tests in two minutes. These tests are not deterministic: a
failure is reproduced in the simulator, not by re-running the test.
