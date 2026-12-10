#!/usr/bin/env bash
# Benchmarks the compose stack with k6, with the relay and consumer running and observability off.
#   scripts/bench.sh             the recorded run: five minutes a step, written to results/bench/<time>/
#   scripts/bench.sh --dry-run   a short run to check the script; written to a temporary folder
# STEPS and STEP_SECONDS override the rates (transfers per second) and the length of each step.
set -euo pipefail
cd "$(dirname "$0")/.."

K6_IMAGE="grafana/k6:2.4.0"
PROJECT="ledgerline-bench"
API_KEY="${LEDGERLINE_API_KEY:-dev-only-api-key}"

case "${1:-}" in
    "") dry_run=false ;;
    --dry-run) dry_run=true ;;
    *) echo "usage: scripts/bench.sh [--dry-run]" >&2; exit 2 ;;
esac

timestamp="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
run_id="$(date -u +%Y%m%dT%H%M%SZ)"
commit="$(git rev-parse --short HEAD)"

if $dry_run; then
    steps="${STEPS:-50 100}"
    step_seconds="${STEP_SECONDS:-20}"
    out="$(mktemp -d)"
else
    # A recorded figure must name the exact code that produced it.
    if [[ -n "$(git status --porcelain -- . ':!results')" ]]; then
        echo "commit or discard local changes before a recorded run" >&2
        exit 1
    fi
    steps="${STEPS:-250 500 750 1000 1250 1500}"
    step_seconds="${STEP_SECONDS:-300}"
    out="results/bench/$run_id"
    mkdir -p "$out"
fi
out="$(cd "$out" && pwd)"

compose() {
    docker compose -p "$PROJECT" "$@"
}

cleanup() {
    compose down -v >/dev/null 2>&1 || true
    # A run that stopped early leaves no half-written result folder behind.
    if ! $dry_run && [[ ! -f "$out/settings.json" ]]; then
        rm -rf "$out"
    fi
}
trap cleanup EXIT

# Start from empty volumes so earlier data cannot change the figure.
compose down -v >/dev/null 2>&1 || true
compose up -d --build --wait

api_pool="$(curl -fsS http://127.0.0.1:8080/actuator/prometheus \
    | awk '/^hikaricp_connections_max\{/ { print int($NF); exit }')"
if [[ -z "$api_pool" ]]; then
    echo "could not read the API connection pool size" >&2
    exit 1
fi

hardware="${HARDWARE:-$(sysctl -n machdep.cpu.brand_string), $(($(sysctl -n hw.memsize) / 1073741824)) GB}"
read -r docker_cpus docker_memory <<<"$(docker info --format '{{.NCPU}} {{.MemTotal}}')"

docker run --rm --network "${PROJECT}_default" \
    -v "$PWD/bench/k6:/bench:ro" -v "$out:/out" \
    -e BASE_URL=http://api:8080 -e API_KEY="$API_KEY" \
    -e STEPS="$steps" -e STEP_SECONDS="$step_seconds" -e RUN_ID="$run_id" \
    -e RUN_TIMESTAMP="$timestamp" -e GIT_COMMIT="$commit" -e HARDWARE="$hardware" \
    -e DOCKER_CPUS="$docker_cpus" -e DOCKER_MEMORY_BYTES="$docker_memory" \
    -e API_POOL="$api_pool" -e K6_IMAGE="$K6_IMAGE" \
    "$K6_IMAGE" run /bench/transfers.js

# The README table needs a sustained figure, so a run without one is not recorded.
if ! $dry_run && grep -q '"sustainedTps": null' "$out/settings.json"; then
    kept="$(mktemp -d)"
    mv "$out"/* "$kept"/
    echo "no step was sustained; run again with lower STEPS. Raw output: $kept" >&2
    exit 1
fi

echo "results in $out"
