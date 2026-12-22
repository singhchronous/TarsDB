#!/usr/bin/env bash
# Runs on each benchmark machine (ADR 0058); deploy/azure/bench.sh copies it there and calls it over ssh.
# Machines are node 1..3 at 10.42.0.11..13; node 3 also runs the load generator and drives the suites.
#
#   node.sh install                 Java, etcd, jq; data folder on the machine's local SSD
#   node.sh machine N               processor, memory, disks and a 4 KiB synchronous-write test
#   node.sh tars-start N [key=value ...] [jvm:FLAG ...] | tars-stop | tars-kill | etcd-start N | etcd-stop
#                                   key=value lines go into the node's config, jvm: flags to its JVM
#   node.sh disk                    this machine's local-SSD line of /proc/diskstats
#   node.sh suite tars|failover|etcd|tail|prealloc|groupcommit|readmodes|values|gc|engine
#                                   (all from node 3 but engine, from node 1)
#
# Settings come from ~/tarsdb/bench.env, written by bench.sh: RATES, WARMUP, DURATION, MIXES, TRIALS,
# ENGINE_ARGS, TAIL_RATES, PREALLOC_RATES, PREALLOC_ROUNDS, COMMIT_RATES, VALUE_SIZES, VALUE_RATES, GC_RATES,
# NOTE. Every node and the generator write a GC log with wall-clock times to
# ~/results, for lining pauses up with slow requests (ADR 0059).
set -euo pipefail

home="$HOME/tarsdb"
data="${TARS_DATA:-/mnt/tarsdb}"        # Azure mounts each machine's local SSD at /mnt
results="$HOME/results"
nodes=(10.42.0.11 10.42.0.12 10.42.0.13)
heap=2g                                 # the same heap on every node, whatever the machine's memory
etcd_version=v3.7.5
cluster_id=7a75db0c1d5e2f39
ssh_opts=(-o StrictHostKeyChecking=accept-new -o BatchMode=yes -o ConnectTimeout=5)
[[ -f "$home/bench.env" ]] && source "$home/bench.env"
sudo=""
[[ "$(id -u)" -ne 0 ]] && sudo=sudo

ip() { echo "${nodes[$1 - 1]}"; }
on() { local n=$1; shift; ssh "${ssh_opts[@]}" "$(ip "$n")" "$home/node.sh $*"; }
log() { echo "[$(date +%H:%M:%S) node.sh] $*" >&2; }

install() {
  $sudo apt-get update -qq
  $sudo apt-get install -y -qq curl gpg jq openssh-client ca-certificates > /dev/null
  # Java 25 from Adoptium, the same Temurin build the project is developed on.
  $sudo install -d -m 0755 /etc/apt/keyrings
  curl -fsSL --retry 5 --retry-all-errors https://packages.adoptium.net/artifactory/api/gpg/key/public \
    | $sudo gpg --dearmor --yes -o /etc/apt/keyrings/adoptium.gpg
  echo "deb [signed-by=/etc/apt/keyrings/adoptium.gpg] https://packages.adoptium.net/artifactory/deb $(. /etc/os-release; echo "$VERSION_CODENAME") main" \
    | $sudo tee /etc/apt/sources.list.d/adoptium.list > /dev/null
  $sudo apt-get update -qq
  $sudo apt-get install -y -qq temurin-25-jre > /dev/null
  # etcd, the reference system (design 15.4), from its release page.
  local arch; arch="$(dpkg --print-architecture)"
  # bench.sh's local test copies the archive in (Docker Desktop's network fails on GitHub's download host).
  [[ -f "$home/etcd.tar.gz" ]] || curl -fsSL --retry 5 --retry-all-errors -o "$home/etcd.tar.gz" \
    "https://github.com/etcd-io/etcd/releases/download/$etcd_version/etcd-$etcd_version-linux-$arch.tar.gz"
  tar -xzf "$home/etcd.tar.gz" -C "$home" --strip-components=1 \
    "etcd-$etcd_version-linux-$arch/etcd" "etcd-$etcd_version-linux-$arch/etcdctl"
  rm -f "$home/etcd.tar.gz"
  $sudo mkdir -p "$data"
  $sudo chown "$(id -un)" "$data"
  mkdir -p "$results" "$home/logs"
  java -version 2>&1 | head -1
  "$home/etcd" --version | head -1
}

machine() {
  {
    echo "# node $1"
    grep -m1 "model name" /proc/cpuinfo || true
    echo "processors: $(nproc)"
    free -h | head -2
    echo "data folder: $data"
    findmnt -T "$data" -o SOURCE,FSTYPE,SIZE,TARGET || true
    echo "1000 synchronous 4 KiB writes (dd oflag=dsync), the cost of one fsync on this disk:"
    dd if=/dev/zero of="$data/dd-test" bs=4k count=1000 oflag=dsync 2>&1 | tail -1
    rm -f "$data/dd-test"
  } > "$results/machine-node$1.txt"
  cat "$results/machine-node$1.txt"
}

# ---- TarsDB ----

tars_start() {
  local n=$1 peers="" i arg jvm=()
  shift
  for i in 1 2 3; do peers+="${peers:+,}$i=$(ip "$i"):7001"; done
  mkdir -p "$data/tars" "$home/logs"
  cat > "$home/node.conf" <<CONF
node.id=$n
cluster.id=$cluster_id
cluster.peers=$peers
data.dir=$data/tars
listen.peer=7001
listen.client=7101
listen.metrics=7201
CONF
  # Settings for one experiment, such as raft.preallocateBytes=0 (ADR 0060) or jvm:-XX:+UseZGC (ADR 0061)
  for arg in "$@"; do
    if [[ "$arg" == jvm:* ]]; then jvm+=("${arg#jvm:}"); else echo "$arg" >> "$home/node.conf"; fi
  done
  setsid nohup java "-Xms$heap" "-Xmx$heap" "${jvm[@]}" "-Xlog:gc:file=$results/gc-node$n-%p.log:time,uptime" \
    -jar "$home/tars.jar" server --config "$home/node.conf" \
    >> "$home/logs/tars.log" 2>&1 < /dev/null &
  echo $! > "$home/tars.pid"
}

# Stops the process in FILE. TERM waits for it to exit, up to 30 s, then kills it: a node that is still
# shutting down holds its ports, and its data folder may be about to be deleted. KILL returns at once,
# because the failover clock starts when it returns.
stop_pid() {
  local file=$1 signal=$2 pid
  [[ -f "$file" ]] || return 0
  pid="$(cat "$file")"
  kill "-$signal" "$pid" 2>/dev/null || true
  if [[ $signal == TERM ]]; then
    for _ in $(seq 1 300); do kill -0 "$pid" 2>/dev/null || break; sleep 0.1; done
    if kill -0 "$pid" 2>/dev/null; then
      log "process $pid did not stop within 30 s; killing it"
      kill -KILL "$pid" 2>/dev/null || true
      while kill -0 "$pid" 2>/dev/null; do sleep 0.1; done
    fi
  fi
  rm -f "$file"
}

tars_signal() { stop_pid "$home/tars.pid" "$1"; }

client_conf() {
  local clients="" status="" i
  for i in 1 2 3; do
    clients+="${clients:+,}$i=$(ip "$i"):7101"
    status+="${status:+,}$i=$(ip "$i"):7201"
  done
  printf 'cluster.id=%s\ncluster.clients=%s\ncluster.status=%s\n' "$cluster_id" "$clients" "$status" \
    > "$home/client.conf"
}

tars_leader() {
  local i
  for i in 1 2 3; do
    if grep -q '"role":"LEADER"' <<< "$(curl -sf -m 2 "http://$(ip "$i"):7201/status")"; then
      echo "$i"; return
    fi
  done
  echo 0
}

tars_wait() {
  local i ready
  for _ in $(seq 1 300); do
    ready=0
    for i in 1 2 3; do curl -sf -m 2 "http://$(ip "$i"):7201/readyz" > /dev/null && ready=$((ready + 1)); done
    [[ $ready -eq 3 && "$(tars_leader)" != 0 ]] && return 0
    sleep 0.2
  done
  log "TarsDB did not become ready; see ~/tarsdb/logs/tars.log on each node"; return 1
}

# The generator shares node 3's processors, so node 3 must not lead: a follower's slowness does not delay a
# commit (the leader and the other follower are a majority), a leader's would delay every one (ADR 0058).
tars_leader_off_3() {
  [[ "$(tars_leader)" == 3 ]] || return 0
  log "node 3 leads; restarting it so node 1 or 2 takes over"
  tars_signal KILL
  until [[ "$(tars_leader)" == 1 || "$(tars_leader)" == 2 ]]; do sleep 0.2; done
  tars_start 3
  tars_wait
}

# ---- etcd ----

etcd_endpoints() { local e="" i; for i in 1 2 3; do e+="${e:+,}http://$(ip "$i"):2379"; done; echo "$e"; }

etcd_start() {
  local n=$1 me cluster="" i
  me="$(ip "$n")"
  for i in 1 2 3; do cluster+="${cluster:+,}etcd$i=http://$(ip "$i"):2380"; done
  mkdir -p "$data/etcd" "$home/logs"
  setsid nohup "$home/etcd" --name "etcd$n" --data-dir "$data/etcd" \
    --listen-client-urls "http://$me:2379" --advertise-client-urls "http://$me:2379" \
    --listen-peer-urls "http://$me:2380" --initial-advertise-peer-urls "http://$me:2380" \
    --initial-cluster "$cluster" --initial-cluster-state new --initial-cluster-token tarsdb-bench \
    >> "$home/logs/etcd.log" 2>&1 < /dev/null &
  echo $! > "$home/etcd.pid"
}

etcd_stop() { stop_pid "$home/etcd.pid" TERM; }

etcd_wait() {
  for _ in $(seq 1 300); do
    "$home/etcdctl" --endpoints="$(etcd_endpoints)" endpoint health > /dev/null 2>&1 && return 0
    sleep 0.2
  done
  log "etcd did not become healthy; see ~/tarsdb/logs/etcd.log on each node"; return 1
}

etcd_leader() {
  "$home/etcdctl" --endpoints="$(etcd_endpoints)" endpoint status -w json \
    | jq -r '[.[] | select(.Status.leader == .Status.header.member_id) | .Endpoint][0] // "none"' \
    | sed -E 's#http://10\.42\.0\.1([0-9]):2379#\1#'
}

etcd_leader_off_3() {
  [[ "$(etcd_leader)" == 3 ]] || return 0
  local to
  to="$("$home/etcdctl" --endpoints="http://$(ip 1):2379" member list | awk -F', ' '$3 == "etcd1" {print $1}')"
  log "etcd3 leads; moving leadership to etcd1 ($to)"
  "$home/etcdctl" --endpoints="http://$(ip 3):2379" move-leader "$to" > /dev/null
}

# ---- Suites, run from node 3 (engine: node 1) ----

# A run that hangs (an overloaded generator once did, for an hour) is stopped after an hour, and a failed
# run does not stop the suite: the next measurement goes on and the results so far are kept.
bench() {
  local status=0
  timeout --kill-after=30 3600 java -Xmx2g --enable-native-access=ALL-UNNAMED \
    "-Xlog:gc:file=$results/gc-generator-%p.log:time,uptime" -jar "$home/tars-bench.jar" "$@" || status=$?
  [[ $status -eq 0 ]] || log "tars-bench exited with status $status; going on"
}

# Every half second, the counters that could explain a slow moment, from every node: memtable flushes,
# compactions, write stalls, log fsyncs and GC. One line each: epoch milliseconds, node, metric line.
sample() {
  local i ts
  while true; do
    ts="$(date +%s%3N)"
    for i in 1 2 3; do
      curl -sf -m 1 "http://$(ip "$i"):7201/metrics" \
        | grep -E '^tars_(engine_(flushes_total|compactions_total|write_stall|memtable_bytes)|log_flush_seconds_(sum|count)|log_flushes_total|jvm_gc_seconds_(sum|count))' \
        | sed "s/^/$ts node$i /" || true
    done
    sleep 0.5
  done
}

scrape() { local i; for i in 1 2 3; do curl -sf -m 2 "http://$(ip "$i"):7201/metrics" > "$results/$1-node$i.prom" || true; done; }

# Completed writes and the rest of /proc/diskstats for the device holding the data folder: how many disk
# operations each fsync costs (ADR 0059, 0060).
disk() {
  local dev
  dev="$(basename "$(df --output=source "$data" | tail -1)")"
  awk -v d="$dev" '$3 == d' /proc/diskstats
}
disks() { local i; for i in 1 2 3; do on "$i" disk > "$results/$1-node$i.disk" || true; done; }

# A new cluster from empty data folders, every node started with the same settings (see tars-start).
fresh_cluster() {
  local i
  for i in 1 2 3; do on "$i" "tars-stop; rm -rf $data/tars"; done
  for i in 1 2 3; do on "$i" tars-start "$i" "$@"; done
  tars_wait
}

suite() {
  mkdir -p "$results"
  case "$1" in
    tars)
      client_conf
      for i in 1 2 3; do on "$i" "tars-stop; rm -rf $data/tars"; done
      for i in 1 2 3; do on "$i" tars-start "$i"; done
      tars_wait
      for mix in $MIXES; do
        tars_leader_off_3
        log "TarsDB, $mix, offered $RATES per second"
        bench cluster --target tars --config "$home/client.conf" --mix "$mix" --rates "$RATES" \
          --warmup "$WARMUP" --duration "$DURATION" --note "$NOTE; leader node $(tars_leader)" \
          --out "$results/tars-$mix.md"
      done
      for i in 1 2 3; do on "$i" tars-stop; done
      ;;
    failover)
      client_conf
      for i in 1 2 3; do on "$i" "tars-stop; rm -rf $data/tars"; done
      for i in 1 2 3; do on "$i" tars-start "$i"; done
      tars_wait
      log "TarsDB failover, $TRIALS trials"
      bench cluster --target tars --config "$home/client.conf" --failover "$TRIALS" \
        --kill "ssh ${ssh_opts[*]} 10.42.0.1{node} $home/node.sh tars-kill" \
        --restart "ssh ${ssh_opts[*]} 10.42.0.1{node} $home/node.sh tars-start {node}" \
        --note "$NOTE" --out "$results/tars-failover.md"
      for i in 1 2 3; do on "$i" tars-stop; done
      ;;
    etcd)
      for i in 1 2 3; do on "$i" "etcd-stop; rm -rf $data/etcd"; done
      for i in 1 2 3; do on "$i" etcd-start "$i"; done
      etcd_wait
      for mix in $MIXES; do
        etcd_leader_off_3
        log "etcd, $mix, offered $RATES per second"
        bench cluster --target etcd --etcd "$(etcd_endpoints)" --mix "$mix" --rates "$RATES" \
          --warmup "$WARMUP" --duration "$DURATION" --note "$NOTE; leader etcd$(etcd_leader)" \
          --out "$results/etcd-$mix.md"
      done
      for i in 1 2 3; do on "$i" etcd-stop; done
      ;;
    tail)
      # The write tail, one rate at a time, with everything needed to see what slow writes coincide with.
      client_conf
      for i in 1 2 3; do on "$i" "tars-stop; rm -rf $data/tars"; done
      for i in 1 2 3; do on "$i" tars-start "$i"; done
      tars_wait
      sample > "$results/tail-samples.txt" 2>/dev/null &
      local sampler=$!
      for rate in $TAIL_RATES; do
        tars_leader_off_3
        log "TarsDB write tail at $rate per second"
        scrape "tail-$rate-before"
        bench cluster --target tars --config "$home/client.conf" --mix write --rates "$rate" \
          --warmup "$WARMUP" --duration "$DURATION" --note "$NOTE; leader node $(tars_leader)" \
          --slow-ms 10 --slow-out "$results/tail-$rate-slow.csv" --out "$results/tail-$rate.md"
        scrape "tail-$rate-after"
      done
      kill "$sampler" 2>/dev/null || true
      for i in 1 2 3; do on "$i" tars-stop; done
      ;;
    prealloc)
      # ADR 0060: the same write sweep with the Raft log's zeros ahead off (0) and on (65536), in turn, on a
      # fresh cluster each time, counting each node's fsyncs and disk writes around every rate.
      client_conf
      local round setting
      for round in $(seq 1 "$PREALLOC_ROUNDS"); do
        for setting in 0 65536; do
          for i in 1 2 3; do on "$i" "tars-stop; rm -rf $data/tars"; done
          for i in 1 2 3; do on "$i" tars-start "$i" "raft.preallocateBytes=$setting"; done
          tars_wait
          for rate in $PREALLOC_RATES; do
            tars_leader_off_3
            local name="prealloc-$setting-r$round-$rate"
            log "TarsDB writes at $rate per second, raft.preallocateBytes=$setting, round $round"
            scrape "$name-before"; disks "$name-before"
            bench cluster --target tars --config "$home/client.conf" --mix write --rates "$rate" \
              --warmup "$WARMUP" --duration "$DURATION" \
              --note "$NOTE; raft.preallocateBytes=$setting; round $round; leader node $(tars_leader)" \
              --out "$results/$name.md"
            scrape "$name-after"; disks "$name-after"
          done
          for i in 1 2 3; do on "$i" tars-stop; done
        done
      done
      ;;
    groupcommit)
      # Design 15.4: how much does batching fsyncs help? Writes with group commit on and off (ADR 0061).
      client_conf
      local setting
      for setting in true false; do
        fresh_cluster "raft.groupCommit=$setting"
        for rate in $COMMIT_RATES; do
          tars_leader_off_3
          local name="groupcommit-$setting-$rate"
          log "TarsDB writes at $rate per second, raft.groupCommit=$setting"
          scrape "$name-before"
          bench cluster --target tars --config "$home/client.conf" --mix write --rates "$rate" \
            --warmup "$WARMUP" --duration "$DURATION" \
            --note "$NOTE; raft.groupCommit=$setting; leader node $(tars_leader)" --out "$results/$name.md"
          scrape "$name-after"
        done
        for i in 1 2 3; do on "$i" tars-stop; done
      done
      ;;
    readmodes)
      # Design 15.4: what does a linearizable read cost? ReadIndex against lease reads, on one cluster.
      client_conf
      fresh_cluster
      local mode
      for mode in READ_INDEX LEASE; do
        tars_leader_off_3
        log "TarsDB reads by $mode, offered $RATES per second"
        bench cluster --target tars --config "$home/client.conf" --mix read --read-mode "$mode" --rates "$RATES" \
          --warmup "$WARMUP" --duration "$DURATION" --note "$NOTE; leader node $(tars_leader)" \
          --out "$results/readmode-$mode.md"
      done
      for i in 1 2 3; do on "$i" tars-stop; done
      ;;
    values)
      # Design 15.4: how does payload size shift the bottleneck? Writes of each value size, fresh cluster each.
      client_conf
      local size
      for size in $VALUE_SIZES; do
        fresh_cluster
        tars_leader_off_3
        log "TarsDB writes of $size-byte values, offered $VALUE_RATES per second"
        bench cluster --target tars --config "$home/client.conf" --mix write --value "$size" --rates "$VALUE_RATES" \
          --warmup "$WARMUP" --duration "$DURATION" --note "$NOTE; leader node $(tars_leader)" \
          --out "$results/value-$size.md"
        for i in 1 2 3; do on "$i" tars-stop; done
      done
      ;;
    gc)
      # The remaining write p99.9 (ADR 0061): the same writes with G1, the default, and with ZGC, whose pauses
      # are under a millisecond. If the slowest writes follow the collector, they were GC pauses.
      client_conf
      local collector flag
      for collector in g1 zgc; do
        flag=""
        [[ "$collector" == zgc ]] && flag="jvm:-XX:+UseZGC"
        fresh_cluster ${flag:+"$flag"}
        for rate in $GC_RATES; do
          tars_leader_off_3
          log "TarsDB writes at $rate per second, collector $collector"
          bench cluster --target tars --config "$home/client.conf" --mix write --rates "$rate" \
            --warmup "$WARMUP" --duration "$DURATION" --note "$NOTE; collector $collector; leader node $(tars_leader)" \
            --slow-ms 10 --slow-out "$results/gcmode-$collector-$rate-slow.csv" --out "$results/gcmode-$collector-$rate.md"
        done
        for i in 1 2 3; do on "$i" tars-stop; done
      done
      ;;
    engine)
      rm -rf "$data/engine"
      log "engines, TarsDB against RocksDB, on this machine's local SSD"
      # shellcheck disable=SC2086 # ENGINE_ARGS is a list of flags
      bench engine --dir "$data/engine" $ENGINE_ARGS --out "$results/engine.md"
      rm -rf "$data/engine"
      ;;
    *) echo "suite: tars, failover, etcd, tail, prealloc, groupcommit, readmodes, values, gc or engine" >&2; exit 2 ;;
  esac
}

case "${1:-}" in
  install) install ;;
  machine) machine "$2" ;;
  tars-start) shift; tars_start "$@" ;;
  disk) disk ;;
  tars-stop) tars_signal TERM ;;
  tars-kill) tars_signal KILL ;;
  etcd-start) etcd_start "$2" ;;
  etcd-stop) etcd_stop ;;
  suite) suite "$2" ;;
  *) sed -n '2,11p' "$0" >&2; exit 2 ;;
esac
