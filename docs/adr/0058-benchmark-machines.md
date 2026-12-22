# 0058. The benchmark machines: three small cloud machines, one local SSD each

- **Status:** accepted
- **Date:** 2026-12-22
- **Design section:** 15.1, 15.4, 15.7, open questions ("Test hardware")

## Context

The design leaves the test hardware open and suggests "a small cloud instance with a local SSD for a few
hours". ADR 0056 put the published results in 9b, on native Linux, and found that three nodes sharing one disk
measure the disk's contention, not the system: each node needs a disk of its own.

The machines come from an Azure subscription with $100 of credit and fixed limits, read from the account on
2026-12-22:

- six vCPUs in a region, and at most four in any one family of machine sizes;
- every family whose machines carry local NVMe (Ddsv5, Dadsv5, Lsv3, Lasv3 and newer) has a limit of zero;
- the allowed regions are japaneast, eastasia, koreacentral, indiasouthcentral and indonesiacentral, and
  some sizes listed there are still refused to this subscription.

## Decision

- **Machines:** in indiasouthcentral, nodes 1 and 2 are `Standard_D2as_v4` (2 vCPUs, 8 GB) and node 3 is
  `Standard_E2as_v4` (2 vCPUs, 16 GB), from two families to stay within four vCPUs per family. Both run on
  the same AMD EPYC servers; the E size only adds memory, and every node gets the same 2 GB heap, so the
  three nodes are alike. Each has a local SSD of its own (16 and 32 GB) mounted at `/mnt`, which holds the
  data. Ubuntu 24.04, Temurin 25 from Adoptium, etcd v3.7.5 from its release page.
- **The generator runs on node 3**, since the six vCPUs leave none for a fourth machine. Node 3 is kept a
  follower: before each sweep, if it leads, TarsDB's node 3 is restarted and etcd's leadership is moved to
  etcd1. A commit needs the leader and one follower, and nodes 1 and 2 are that majority, so a slow node 3
  delays no write. Reads by ReadIndex need the same majority. Every report names the leader and says where
  the generator runs (`--note`).
- **Failover is measured from when the kill command returns.** On cloud machines the kill is an ssh to the
  leader's machine, about 0.15 s; counting it would add that to every trial. The node is dead once the
  command returns, so starting there errs by at most the command's last moments. Each trial shows the
  command's own time beside it. A SIGKILL returns at once; it does not wait for the process to be reaped.
- **One script, two transports.** `deploy/azure/bench.sh` creates the machines, installs everything, runs
  the suites (machine description and a synchronous-write test, TarsDB sweeps, failover, etcd sweeps,
  engines), fetches the reports to `docs/results/<date>-azure/` and deletes everything. `deploy/azure/node.sh`
  runs on the machines. With `TARS_AZURE_FAKE=docker` the same steps run on three local containers at the
  same addresses, which is how the scripts are tested without spending credit.
- **Safety:** ssh is allowed only from the address that ran `up`. Where the region offers it, the machines
  switch themselves off four hours after `up`; indiasouthcentral does not, so there `down` is the only
  stop, run as soon as the results are fetched. About $0.35 an hour for all three.
- **Stopping waits.** A node asked to stop is given 30 s and then killed, and the script never moves on while
  the old process lives: in the first run a node still shutting down after heavy load held its ports, and
  its replacement could not start.

## Consequences

- The numbers are for 2-vCPU machines: a lower ceiling than a production deployment, and the same for etcd,
  which runs on the same machines with the same generator.
- A local SSD in Azure is a virtualized disk on the host, not a raw NVMe device; the synchronous-write test
  in each machine's description shows what an fsync costs on it.
- Node 3 shares its processors with the generator. A run in which node 3 leads is not used.
- If the subscription's limits are raised, the sizes are environment variables (`TARS_SIZE_1..3`) and a
  fourth machine for the generator is the first change to make.
