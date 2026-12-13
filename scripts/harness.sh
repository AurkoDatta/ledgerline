#!/usr/bin/env bash
# Runs the fault-injection harness against a fresh topology per run.
#   scripts/harness.sh --runs 5 --seed 42 --duration 120s
#   scripts/harness.sh --replay results/runs/<id>
# Results go to results/runs/<utc-time>-<seed>/. Needs Docker and JDK 21.
set -euo pipefail
cd "$(dirname "$0")/.."

docker build -t ledgerline:harness .
# exec:java runs one module, so the modules it depends on must be in the local Maven repository.
./mvnw -q -B -pl ledgerline-harness -am install -DskipTests -DskipITs
# Do not keep large temporary socket buffers per thread: one bad message size would otherwise pile them up.
MAVEN_OPTS="${MAVEN_OPTS:-} -Djdk.nio.maxCachedBufferSize=262144" \
    ./mvnw -q -B -pl ledgerline-harness exec:java -Dexec.args="$*"
