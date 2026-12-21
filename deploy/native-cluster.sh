#!/usr/bin/env bash
# A three-node cluster as plain processes on this machine, for profiling and tuning runs (design 15.5, 15.6;
# ADR 0057). The Docker cluster is for faults; this one pays the machine's real fsync and has no VM between
# the node and the disk. It uses the same ports as the Docker cluster, so stop that first.
#
#   deploy/native-cluster.sh start [JVM flags...]   e.g. deploy/native-cluster.sh start -XX:+UseZGC
#   deploy/native-cluster.sh stop
#
# Data, logs and pid files go to $TARS_NATIVE_DIR (default: a folder under the system temp directory), wiped
# on every start. Clients use deploy/tars.conf as usual.
set -euo pipefail
cd "$(dirname "$0")/.."
dir="${TARS_NATIVE_DIR:-${TMPDIR:-/tmp}/tarsdb-native}"
java="${JAVA_HOME:+$JAVA_HOME/bin/}java"

stop() {
  for i in 1 2 3; do
    if [[ -f "$dir/node$i.pid" ]]; then
      kill "$(cat "$dir/node$i.pid")" 2>/dev/null || true
      rm -f "$dir/node$i.pid"
    fi
  done
  sleep 1
}

case "${1:-}" in
  start)
    shift
    stop
    rm -rf "$dir"
    mkdir -p "$dir"
    for i in 1 2 3; do
      cat > "$dir/node$i.conf" <<CONF
node.id=$i
cluster.id=7a75db0c1d5e2f39
cluster.peers=1=localhost:7001,2=localhost:7002,3=localhost:7003
data.dir=$dir/data$i
listen.peer=700$i
listen.client=710$i
listen.metrics=720$i
CONF
      nohup "$java" -XX:+EnableDynamicAgentLoading "$@" -jar tars-server/target/tars.jar server \
        --config "$dir/node$i.conf" > "$dir/node$i.log" 2>&1 &
      echo $! > "$dir/node$i.pid"
    done
    for _ in $(seq 1 50); do
      if curl -sf localhost:7201/readyz >/dev/null && curl -sf localhost:7202/readyz >/dev/null \
          && curl -sf localhost:7203/readyz >/dev/null; then
        echo "native cluster ready; data in $dir"
        exit 0
      fi
      sleep 0.2
    done
    echo "native cluster did not become ready; see $dir/node*.log" >&2
    exit 1
    ;;
  stop)
    stop
    ;;
  *)
    echo "usage: $0 start [JVM flags...] | stop" >&2
    exit 2
    ;;
esac
