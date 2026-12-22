#!/usr/bin/env bash
# The published benchmarks (design 15.3, 15.4; ADR 0058) on three cloud machines, driven from this one.
#
#   deploy/azure/bench.sh cost             what the machines cost an hour, from Azure's public price list
#   deploy/azure/bench.sh up               create the machines and install everything (needs `az login`)
#   deploy/azure/bench.sh run [SUITE...]   machine, tars, failover, etcd, engine (default: all, in that order);
#                                          tail: the write tail with GC logs, counters and slow writes
#                                          prealloc: writes with the log's zeros ahead off and on (ADR 0060)
#                                          groupcommit, readmodes, values, gc: the rest of design 15.4 (ADR 0061)
#   deploy/azure/bench.sh fetch            copy the results here, to docs/results/<date>-azure/
#   deploy/azure/bench.sh ssh N            a shell on node N
#   deploy/azure/bench.sh down             delete everything; nothing is billed afterwards
#
# The machines bill by the hour until `down`, and switch themselves off at TARS_SHUTDOWN (UTC, default four
# hours after `up`) in case it is forgotten, in regions that offer that (indiasouthcentral does not). Build first: mvn -B -o package -DskipTests.
#
# Three nodes, each with its own local SSD, at 10.42.0.11..13 in one private network; ssh in only from this
# machine's address. Node 3 also runs the load generator; the suites keep it a follower (see node.sh).
#
# TARS_AZURE_FAKE=docker runs the same steps on three local Linux containers instead (no Azure, no cost),
# to test this script: small sweeps, numbers meaningless.
set -euo pipefail
cd "$(dirname "$0")/../.."

group="${TARS_GROUP:-tarsdb-bench}"
region="${TARS_REGION:-indiasouthcentral}"
sizes=("${TARS_SIZE_1:-Standard_D2as_v4}" "${TARS_SIZE_2:-Standard_D2as_v4}" "${TARS_SIZE_3:-Standard_E2as_v4}")
image="Canonical:ubuntu-24_04-lts:server:latest"
state="$HOME/.tarsdb-azure"             # ssh key, machine addresses; outside the repository
fake="${TARS_AZURE_FAKE:-}"
ssh_opts=(-i "$state/id_ed25519" -o UserKnownHostsFile="$state/known_hosts" -o StrictHostKeyChecking=accept-new
          -o ConnectTimeout=10 -o ServerAliveInterval=30)

if [[ -n "$fake" ]]; then
  RATES="${RATES:-100,200}" WARMUP="${WARMUP:-2}" DURATION="${DURATION:-3}" MIXES="${MIXES:-write ycsb-a}"
  TRIALS="${TRIALS:-2}" ENGINE_ARGS="${ENGINE_ARGS:---keys 20000 --clients 4}" TAIL_RATES="${TAIL_RATES:-100 200}"
  PREALLOC_RATES="${PREALLOC_RATES:-100 200}" PREALLOC_ROUNDS="${PREALLOC_ROUNDS:-1}"
  COMMIT_RATES="${COMMIT_RATES:-100}" VALUE_SIZES="${VALUE_SIZES:-100 1024}" VALUE_RATES="${VALUE_RATES:-100}"
  GC_RATES="${GC_RATES:-100}"
else
  RATES="${RATES:-500,1000,2000,4000,8000,16000}" WARMUP="${WARMUP:-5}" DURATION="${DURATION:-20}"
  MIXES="${MIXES:-write read ycsb-a ycsb-b}" TRIALS="${TRIALS:-50}" ENGINE_ARGS="${ENGINE_ARGS:-}"
  TAIL_RATES="${TAIL_RATES:-1000 2000 4000}"
  PREALLOC_RATES="${PREALLOC_RATES:-1000 2000 3000 4000 6000 8000}" PREALLOC_ROUNDS="${PREALLOC_ROUNDS:-2}"
  COMMIT_RATES="${COMMIT_RATES:-500 1000 2000 4000 8000}" VALUE_SIZES="${VALUE_SIZES:-100 1024 16384}"
  VALUE_RATES="${VALUE_RATES:-500,1000,2000,4000,8000}" GC_RATES="${GC_RATES:-2000 4000}"
fi

log() { echo "[$(date +%H:%M:%S)] $*" >&2; }
die() { echo "error: $*" >&2; exit 1; }

# ---- Reaching the machines: ssh to Azure, or docker exec into the test containers ----

address() { sed -n "${1}p" "$state/addresses"; }

remote() {            # remote N COMMAND: run COMMAND as the user on node N
  local n=$1; shift
  if [[ -n "$fake" ]]; then
    docker exec -i -u tars -w /home/tars "tars-fake-node$n" bash -c "$*"
  else
    ssh "${ssh_opts[@]}" "tars@$(address "$n")" "$*"
  fi
}

copy_to() {           # copy_to N FILE...: into ~/tarsdb on node N
  local n=$1; shift
  if [[ -n "$fake" ]]; then
    local f
    for f in "$@"; do docker cp "$f" "tars-fake-node$n:/home/tars/tarsdb/"; done
    docker exec "tars-fake-node$n" chown -R tars:tars /home/tars/tarsdb
  else
    scp -q "${ssh_opts[@]}" "$@" "tars@$(address "$n"):tarsdb/"
  fi
}

copy_from() {         # copy_from N DIR: node N's ~/results into DIR
  if [[ -n "$fake" ]]; then
    docker cp "tars-fake-node$1:/home/tars/results/." "$2/"
  else
    scp -q -r "${ssh_opts[@]}" "tars@$(address "$1"):results/." "$2/"
  fi
}

# ---- cost ----

cost() {
  local total=0 size price
  for size in "${sizes[@]}"; do
    price="$(curl -fsS -G https://prices.azure.com/api/retail/prices --data-urlencode \
      "\$filter=serviceName eq 'Virtual Machines' and armRegionName eq '$region' and armSkuName eq '$size' and priceType eq 'Consumption'" \
      | python3 -c "import json,sys; print(min(i['retailPrice'] for i in json.load(sys.stdin)['Items']
          if not any(w in i['skuName'] or w in i['productName'] for w in ('Spot', 'Low Priority', 'Windows'))))")"
    printf '%-20s %s USD an hour\n' "$size" "$price"
    total="$(python3 -c "print(round($total + $price, 4))")"
  done
  echo "machines together: $total USD an hour, in $region; disks and addresses add a few cents"
}

# ---- up ----

up_azure() {
  command -v az > /dev/null || die "the Azure command line is missing: brew install azure-cli"
  az account show > /dev/null 2>&1 || die "not signed in: az login"
  for jar in tars-server/target/tars.jar tars-bench/target/tars-bench.jar; do
    [[ -f "$jar" ]] || die "$jar is missing; build first: mvn -B -o package -DskipTests"
  done
  mkdir -p "$state"
  [[ -f "$state/id_ed25519" ]] || ssh-keygen -q -t ed25519 -N "" -C tarsdb-bench -f "$state/id_ed25519"
  local here shutdown i
  here="$(curl -fsS https://api.ipify.org)"
  shutdown="${TARS_SHUTDOWN:-$(date -u -v+4H +%H%M 2>/dev/null || date -u -d '+4 hours' +%H%M)}"
  if az vm show -g "$group" -n tars-node3 -o none 2> /dev/null; then
    log "the machines exist already; continuing the setup"
  else
    create_machines "$here"
  fi
  for i in 1 2 3; do
    az vm auto-shutdown -g "$group" -n "tars-node$i" --time "$shutdown" -o none 2> /dev/null \
      || { log "WARNING: $region cannot switch machines off on a schedule; run 'down' when done"; break; }
  done
  log "unless that warning shows, the machines switch themselves off at $shutdown UTC"
  : > "$state/addresses"
  for i in 1 2 3; do
    az vm show -d -g "$group" -n "tars-node$i" --query publicIps -o tsv >> "$state/addresses"
  done
  for i in 1 2 3; do
    for _ in $(seq 1 30); do remote "$i" true 2> /dev/null && break; sleep 5; done
    remote "$i" "mkdir -p tarsdb"
  done
}

create_machines() {
  local here=$1 i
  log "creating group $group in $region; ssh allowed only from $here"
  az group create -n "$group" -l "$region" -o none
  az network vnet create -g "$group" -n tars-net --address-prefix 10.42.0.0/24 \
    --subnet-name nodes --subnet-prefix 10.42.0.0/24 -o none
  az network nsg create -g "$group" -n tars-nsg -o none
  az network nsg rule create -g "$group" --nsg-name tars-nsg -n ssh-from-here --priority 100 \
    --source-address-prefixes "$here/32" --destination-port-ranges 22 --protocol Tcp --access Allow -o none
  az network vnet subnet update -g "$group" --vnet-name tars-net -n nodes --network-security-group tars-nsg -o none
  for i in 1 2 3; do
    log "creating node $i: ${sizes[$i - 1]} at 10.42.0.1$i"
    az vm create -g "$group" -n "tars-node$i" --size "${sizes[$i - 1]}" --image "$image" \
      --admin-username tars --ssh-key-values "$state/id_ed25519.pub" \
      --vnet-name tars-net --subnet nodes --private-ip-address "10.42.0.1$i" --nsg "" \
      --public-ip-sku Standard --storage-sku StandardSSD_LRS --no-wait -o none
  done
  for i in 1 2 3; do az vm wait -g "$group" -n "tars-node$i" --created; done
}

up_fake() {
  log "creating three local test containers at 10.42.0.11..13"
  docker network inspect tars-fake > /dev/null 2>&1 \
    || docker network create --subnet 10.42.0.0/24 tars-fake > /dev/null
  local i
  for i in 1 2 3; do
    docker rm -f "tars-fake-node$i" > /dev/null 2>&1 || true
    docker run -d --init --name "tars-fake-node$i" --hostname "node$i" --network tars-fake --ip "10.42.0.1$i" \
      --cpus 2 --memory 4g ubuntu:24.04 sleep infinity > /dev/null
    # What an Azure image already has: a user with sudo, and an ssh server.
    docker exec "tars-fake-node$i" bash -c "apt-get update -qq && apt-get install -y -qq sudo openssh-server \
      > /dev/null && useradd -m -s /bin/bash tars && echo 'tars ALL=(ALL) NOPASSWD:ALL' > /etc/sudoers.d/tars \
      && mkdir -p /run/sshd && /usr/sbin/sshd && mkdir -p /home/tars/tarsdb && chown -R tars:tars /home/tars"
  done
  # Docker Desktop's network fails on GitHub's download host, so etcd comes from this machine instead.
  local arch archive
  arch="$(docker exec tars-fake-node1 dpkg --print-architecture)"
  archive="$state/etcd-v3.7.5-linux-$arch.tar.gz"
  mkdir -p "$state"
  [[ -f "$archive" ]] || curl -fsSL -o "$archive" \
    "https://github.com/etcd-io/etcd/releases/download/v3.7.5/etcd-v3.7.5-linux-$arch.tar.gz"
  for i in 1 2 3; do
    docker cp "$archive" "tars-fake-node$i:/home/tars/tarsdb/etcd.tar.gz"
  done
}

up() {
  if [[ -n "$fake" ]]; then up_fake; else up_azure; fi
  local i key
  for i in 1 2 3; do
    copy_to "$i" deploy/azure/node.sh tars-server/target/tars.jar
    # 120 MB with every platform's RocksDB and gRPC; only the machines that run benchmarks need it.
    [[ $i == 2 ]] || copy_to "$i" tars-bench/target/tars-bench.jar
    log "installing on node $i"
    remote "$i" "chmod +x tarsdb/node.sh && tarsdb/node.sh install"
  done
  # Node 3 drives the others (start, stop, kill for failover) over the private network with its own key.
  remote 3 "mkdir -p .ssh && chmod 700 .ssh && test -f .ssh/id_ed25519 || ssh-keygen -q -t ed25519 -N '' -f .ssh/id_ed25519"
  key="$(remote 3 "cat .ssh/id_ed25519.pub")"
  for i in 1 2 3; do
    remote "$i" "mkdir -p .ssh && chmod 700 .ssh && grep -qxF '$key' .ssh/authorized_keys 2> /dev/null \
      || echo '$key' >> .ssh/authorized_keys; chmod 600 .ssh/authorized_keys"
  done
  for i in 1 2 3; do remote 3 "ssh -o StrictHostKeyChecking=accept-new -o BatchMode=yes 10.42.0.1$i true"; done
  log "ready. next: deploy/azure/bench.sh run"
  [[ -n "$fake" ]] || cost
}

# ---- run ----

run() {
  local suites=("$@") note i
  [[ ${#suites[@]} -gt 0 ]] || suites=(machine tars failover etcd engine)
  if [[ -n "$fake" ]]; then
    note="local test containers, not a benchmark"
  else
    note="Azure $region: nodes 1 and 2 ${sizes[0]}, node 3 ${sizes[2]}, 2 vCPUs each, each with its own"
    note+=" local SSD; generator on node 3, a follower, sharing its 2 vCPUs"
  fi
  for i in 1 2 3; do
    copy_to "$i" deploy/azure/node.sh       # the machines always run this checkout's version
    remote "$i" "cat > tarsdb/bench.env" <<ENV
RATES='$RATES'
WARMUP='$WARMUP'
DURATION='$DURATION'
MIXES='$MIXES'
TRIALS='$TRIALS'
ENGINE_ARGS='$ENGINE_ARGS'
TAIL_RATES='$TAIL_RATES'
PREALLOC_RATES='$PREALLOC_RATES'
PREALLOC_ROUNDS='$PREALLOC_ROUNDS'
COMMIT_RATES='$COMMIT_RATES'
VALUE_SIZES='$VALUE_SIZES'
VALUE_RATES='$VALUE_RATES'
GC_RATES='$GC_RATES'
NOTE='$note'
ENV
  done
  for suite in "${suites[@]}"; do
    case "$suite" in
      machine | tars | failover | etcd | tail | prealloc | groupcommit | readmodes | values | gc | engine) ;;
      *) die "suite: machine, tars, failover, etcd, tail, prealloc, groupcommit, readmodes, values, gc or engine" ;;
    esac
  done
  # A failed suite is reported and the rest still run; the results are always fetched before returning, since
  # `down` after this deletes the machines and everything on them.
  local failed=()
  for suite in "${suites[@]}"; do
    log "suite $suite"
    case "$suite" in
      machine) for i in 1 2 3; do remote "$i" "tarsdb/node.sh machine $i" || failed+=("machine$i"); done ;;
      engine) remote 1 "tarsdb/node.sh suite engine" || failed+=(engine) ;;
      *) remote 3 "tarsdb/node.sh suite $suite" || failed+=("$suite") ;;
    esac
  done
  fetch
  [[ ${#failed[@]} -eq 0 ]] || die "suites that failed: ${failed[*]} (results so far are fetched)"
}

fetch() {
  local to i
  to="docs/results/$(date +%Y-%m-%d)-${fake:+fake-}azure"
  mkdir -p "$to"
  for i in 1 2 3; do copy_from "$i" "$to" 2> /dev/null || true; done
  log "results in $to"
  ls "$to"
}

# ---- down ----

down() {
  if [[ -n "$fake" ]]; then
    docker rm -f tars-fake-node1 tars-fake-node2 tars-fake-node3 > /dev/null 2>&1 || true
    docker network rm tars-fake > /dev/null 2>&1 || true
    log "test containers removed"
    return
  fi
  if [[ "${1:-}" != "--yes" ]]; then
    read -r -p "delete resource group $group and everything in it? [y/N] " answer
    [[ "$answer" == y || "$answer" == Y ]] || exit 1
  fi
  log "deleting $group (a few minutes)"
  az group delete -n "$group" --yes
  rm -f "$state/addresses" "$state/known_hosts"
  log "deleted; nothing is billed for these machines any more"
}

case "${1:-}" in
  cost) cost ;;
  up) up ;;
  run) shift; run "$@" ;;
  fetch) fetch ;;
  ssh) shift; if [[ -n "$fake" ]]; then docker exec -it -u tars "tars-fake-node$1" bash; \
       else ssh "${ssh_opts[@]}" "tars@$(address "$1")"; fi ;;
  down) shift; down "$@" ;;
  *) sed -n '2,19p' "$0" >&2; exit 2 ;;
esac
