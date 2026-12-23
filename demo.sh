#!/usr/bin/env bash
# One command, from a fresh clone (design 17.1, milestone 10): build the simulator, run simulated clusters
# with faults and watch them pass, then switch on a planted bug and watch the simulator catch it (ADR 0062).
#
#   ./demo.sh            300 seeds clean, then 300 with planted bug B6
#   ./demo.sh 1000       more seeds each
#
# Needs JDK 25 and Maven 3.9 or later. About a minute to build, seconds to run.
set -euo pipefail
cd "$(dirname "$0")"
seeds="${1:-300}"
bug=B6 # reads answered by a leader with no leadership check (design 13.5)

java_major() { "$1" -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.specification.version = //p'; }
if [[ -z "${JAVA_HOME:-}" || "$(java_major "$JAVA_HOME/bin/java")" != 25 ]]; then
  if [[ -x /usr/libexec/java_home ]] && JAVA_HOME="$(/usr/libexec/java_home -v 25 2>/dev/null)"; then
    export JAVA_HOME
  elif command -v java >/dev/null && [[ "$(java_major java)" == 25 ]]; then
    JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")"
    export JAVA_HOME
  else
    echo "demo.sh: needs JDK 25; set JAVA_HOME to it" >&2
    exit 1
  fi
fi
command -v mvn >/dev/null || { echo "demo.sh: needs Maven 3.9 or later on the PATH" >&2; exit 1; }
sim() { "$JAVA_HOME/bin/java" -jar tars-sim/target/tars-sim.jar "$@"; }
say() { printf '\n\033[1m== %s\033[0m\n' "$*"; }

say "Building the simulator (tests skipped; 'mvn verify' runs them all)"
mvn -q -B -ntp package -DskipTests -pl tars-sim -am

say "1. $seeds simulated clusters: crashes, partitions, message loss, clock drift, disk faults"
echo "Every operation each client saw must fit one order (linearizability); Raft's invariants are checked"
echo "after every event. Expect: 0 failed."
sim run --seeds "1..$seeds"

say "2. The same $seeds seeds with planted bug $bug: reads answered by a leader that never checks it still leads"
echo "Expect: some seeds failed, each caught by the linearizability checker."
out="$(sim run --seeds "1..$seeds" --bug "$bug" || true)"
echo "$out" | grep -v '^FAILED' || true
# No pipe into a reader that stops early (sed q, head): under pipefail the writer's broken pipe would fail
# the script whenever the text outgrows the pipe's buffer, as seed 22's replay report does on CI.
failed="$(sed -n 's/^FAILED seed \([0-9]*\) .*/\1/p' <<<"$out")"
first="${failed%%$'\n'*}"
if [[ -z "$first" ]]; then
  echo "demo.sh: $bug was not caught in $seeds seeds; try more: ./demo.sh 1000" >&2
  exit 1
fi

say "3. Seed $first, replayed exactly from its number: the operations no order can explain"
report="$(sim replay --seed "$first" --bug "$bug" || true)" # a failing seed's replay exits non-zero
printf '%s\n' "${report%%$'\n'plan:*}" # the report up to its fault plan
echo
echo "A read returned what the key held before a write that had already finished: an old leader, cut off"
echo "from the others, answered from its own state. The full report, with the fault plan and every event:"
echo "  $JAVA_HOME/bin/java -jar tars-sim/target/tars-sim.jar replay --seed $first --bug $bug"
