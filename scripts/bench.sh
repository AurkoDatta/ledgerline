#!/usr/bin/env bash
# Benchmarks the compose stack with k6, with the relay and consumer running and observability off.
#   scripts/bench.sh             the recorded run: five minutes a step, written to results/bench/<time>/
#   scripts/bench.sh --dry-run   a short run to check the script; written to a temporary folder
# STEPS overrides the rates (transfers per second). STEP_SECONDS shortens the steps of a dry run only.
# Nothing is kept unless the load ran to its end and all five services stayed up.
set -euo pipefail
cd "$(dirname "$0")/.."

K6_IMAGE="grafana/k6:2.4.0"
PROJECT="ledgerline-bench"
API_KEY="${LEDGERLINE_API_KEY:-dev-only-api-key}"
K6_CONTAINER="$PROJECT-k6"
SERVICES="postgres api kafka relay consumer"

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
    dest="$(mktemp -d)/$run_id"
else
    if [[ -n "${STEP_SECONDS:-}" ]]; then
        echo "a recorded run uses five minute steps; unset STEP_SECONDS" >&2
        exit 1
    fi
    # A recorded figure must name the exact code that produced it.
    if [[ -n "$(git status --porcelain -- . ':!results')" ]]; then
        echo "commit or discard local changes before a recorded run" >&2
        exit 1
    fi
    steps="${STEPS:-1000 2000 2500 3000 3500 4000}"
    step_seconds=300
    dest="results/bench/$run_id"
fi
# Output is staged here and moved to $dest after every check, so a stopped run keeps nothing.
staging="$(mktemp -d)"

compose() {
    docker compose -p "$PROJECT" "$@"
}

# One line per service. A crash and restart changes the count and the start time even once healthy again.
service_state() {
    local service
    for service in $SERVICES; do
        echo "$service $(docker inspect -f '{{.State.Running}} {{.State.Health.Status}} {{.RestartCount}} {{.State.StartedAt}}' \
            "$(compose ps -a -q "$service")" 2>&1)"
    done
}

cleanup() {
    docker rm -f "$K6_CONTAINER" >/dev/null 2>&1 || true
    compose down -v >/dev/null 2>&1 || true
    rm -rf "$staging"
}
trap cleanup EXIT
# k6 can exit normally after an interrupt, so the script must stop here itself.
trap 'exit 130' INT
trap 'exit 143' TERM

# Start from empty volumes so earlier data cannot change the figure.
compose down -v >/dev/null 2>&1 || true
compose up -d --build --wait

api_pool="$(curl -fsS http://127.0.0.1:8080/actuator/prometheus \
    | awk '/^hikaricp_connections_max\{/ { print int($NF); exit }')"
if [[ -z "$api_pool" ]]; then
    echo "could not read the API connection pool size" >&2
    exit 1
fi

hardware="$(sysctl -n machdep.cpu.brand_string), $(($(sysctl -n hw.memsize) / 1073741824)) GB"
read -r docker_cpus docker_memory <<<"$(docker info --format '{{.NCPU}} {{.MemTotal}}')"

before="$(service_state)"

docker run --rm --name "$K6_CONTAINER" --network "${PROJECT}_default" \
    -v "$PWD/bench/k6:/bench:ro" -v "$staging:/out" \
    -e BASE_URL=http://api:8080 -e API_KEY="$API_KEY" \
    -e STEPS="$steps" -e STEP_SECONDS="$step_seconds" -e RUN_ID="$run_id" \
    -e RUN_TIMESTAMP="$timestamp" -e GIT_COMMIT="$commit" -e HARDWARE="$hardware" \
    -e DOCKER_CPUS="$docker_cpus" -e DOCKER_MEMORY_BYTES="$docker_memory" \
    -e API_POOL="$api_pool" -e K6_IMAGE="$K6_IMAGE" \
    "$K6_IMAGE" run /bench/transfers.js

after="$(service_state)"
if [[ "$after" != "$before" ]] || grep -vqE '^[a-z]+ true healthy ' <<<"$after"; then
    printf 'a service stopped, restarted or turned unhealthy under load; nothing is kept\nbefore:\n%s\nafter:\n%s\n' \
        "$before" "$after" >&2
    exit 1
fi

# The README table needs a sustained figure, so a run without one is not kept.
if grep -q '"sustainedTps": null' "$staging/settings.json"; then
    echo "no step was sustained; nothing is kept. Run again with lower STEPS" >&2
    exit 1
fi

mkdir -p "$(dirname "$dest")"
chmod 755 "$staging"
mv "$staging" "$dest"
echo "results in $dest"
