#!/usr/bin/env bash
# The real-process fault tests (design 14.3): builds the jar, then runs three real nodes in Docker through
# kill -9 of the leader, a rolling restart, a full-cluster crash, a partitioned leader and a slow network,
# checking every client history for linearizability. Takes about 10 minutes. Needs Docker running and JDK 25.
set -euo pipefail
cd "$(dirname "$0")/.."
mvn -q -B install -DskipTests
mvn -B -pl tars-server test -Preal-process -Dtest='RealProcessFaultTest' -Dsurefire.failIfNoSpecifiedTests=false
