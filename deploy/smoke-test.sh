#!/usr/bin/env bash
# Brings the local cluster up and checks that it elects a leader, takes a write and reads it back (design 11.8).
# Needs Docker running and JDK 25 (JAVA_HOME, or java on the PATH).
set -euo pipefail
cd "$(dirname "$0")/.."

java="${JAVA_HOME:+$JAVA_HOME/bin/}java"
tars() { "$java" -jar tars-server/target/tars.jar --config deploy/tars.conf "$@"; }

[ -f tars-server/target/tars.jar ] || mvn -q -B package -DskipTests
docker compose -f deploy/compose.yaml up -d --build

for _ in $(seq 1 60); do
  if tars status 2>/dev/null | grep -q LEADER; then break; fi
  sleep 1
done
tars status
tars put smoke-test "hello from the smoke test"
value="$(tars get smoke-test)"
case "$value" in
  "hello from "*) echo "smoke test passed: read back \"$value\"" ;;
  *) echo "smoke test FAILED: read back \"$value\"" >&2; exit 1 ;;
esac
