# 0053. The server process: configuration, identity, status, shutdown and client commands

- **Status:** accepted
- **Date:** 2026-12-21
- **Design section:** 11.3, 11.4, 11.5, 11.6, 11.7, 16.1, 16.3, 5.3

## Context

Design 11.4 lists the startup steps, 11.5 the polite shutdown, 11.6 the settings with defaults, 11.7 the
commands, 16.1 JSON logs and 16.3 `/healthz`, `/readyz` and `tars status`. It leaves open the format of the
configuration and `node.id` files, how a command-line client finds the cluster, where `tars status` gets its
answer, what a node does with requests in flight when it stops, and how the client commands reach the
client library, which tars-server did not depend on.

## Decision

- **Configuration** is a Java properties file with the names of design 11.6. Required: `node.id`,
  `cluster.id` (up to 16 hex digits), `cluster.peers` (`1=host:port,2=host:port,...`, this node included),
  `data.dir`. Ports default to 7001, 7101 and 7201; `raft.electionTicks` is a range, `50-100`. An unknown
  setting is an error at startup, so a misspelt name is not silently ignored. `engine.bloomBitsPerKey` is not
  offered: the engine's bloom filters are fixed at 10 bits per key (ADR 0022).
- **`node.id`** holds magic `TARSNODE`, version 1, the node id, the cluster id and a CRC32C. The first start
  writes it as `node.id.tmp`, flushes, renames and flushes the directory (docs/bugs/0003); later starts
  check it. A mismatch refuses to start, naming the owner; damage is a corruption.
- **Order of startup.** Take the `LOCK`, check `node.id`, recover the node (engine, log, applied index,
  design 11.4 steps 2 to 4) on its event loop, and only then open the ports, so no message reaches a node
  that is still recovering.
- **Shutdown** (`SIGTERM`, design 11.5): stop the tick; answer every waiting write and read with "not the
  leader, leader unknown", which the client library retries elsewhere; flush the memtable; wait until the
  log has no flush in flight and the engine no background work; close both; then the network, the status
  endpoint and the lock. The leader does not hand over leadership first: a stopped leader is found out by an
  election, as after a crash, and `kill -9`, which skips all of this, is the path the tests rely on.
- **Status** is served over HTTP on the metrics port: `/healthz` (the event loop answers within a second),
  `/readyz` (a leader is known, everything committed is applied, no failure) and `/status`, a JSON object
  with role, term, leader, commit, applied, last and snapshot index. `tars status` reads `/status` from each
  node; the client protocol is unchanged.
- **Client configuration** is a separate file, `tars.conf` by default: `cluster.id`, `cluster.clients`
  (`id=host:port` per node), `cluster.status`, and `read.mode`. Nodes are listed explicitly because from
  outside Docker they are reached on other ports than they use among themselves.
- **Commands** `put`, `get`, `delete` and `cas` run the client library (design 9.6) on its own event loop
  over TCP. Exit status 0 success, 1 error, 2 usage, 3 the outcome of a write is unknown, 4 a compare-and-set
  found another value. Arguments stay hand-parsed (decided with the design's owner).
- **Layering** (**changes** design 5.3): tars-server depends on tars-client, for the commands and the
  real-process tests.
- **Logs** are SLF4J with Logback's JSON encoder, one object per line on standard output, with the node id,
  term and role as MDC fields (design 16.1). The node logs its role, term and leader whenever they change.

## Alternatives rejected

- **A status request in the client protocol.** It would add a call and a result to the codec, the client
  library and the simulator's workload for an operator command; HTTP is already needed for health checks.
- **Leader step-down on shutdown.** Saves one election timeout on a planned restart; it needs a transfer
  protocol the design does not specify, and a rolling restart is already tested to stay available.

## Consequences

Tests start three servers in one JVM on free ports: writes and reads through the client library, a stopped
leader replaced, a node restarted from its own data, a refused data directory, and the status endpoints.
