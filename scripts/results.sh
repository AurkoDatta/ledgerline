#!/usr/bin/env bash
# Rewrites the README results block and docs/data/results.json from the committed result files.
set -euo pipefail
cd "$(dirname "$0")/.."

commit="$(git log -1 --format=%h -- results)"
args=()
if [[ -n "$commit" ]]; then
    args+=("-Dexec.args=--commit $commit")
fi

./mvnw -q -pl ledgerline-harness -am -Dmaven.test.skip=true install
./mvnw -q -pl ledgerline-harness exec:java -Dexec.mainClass=ledgerline.harness.report.ResultsMain ${args[@]+"${args[@]}"}
