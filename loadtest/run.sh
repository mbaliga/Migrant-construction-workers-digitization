#!/usr/bin/env bash
# Reproducible load test of the three hottest endpoints against a locally started API jar and the compose postgres, seeded with 10k workers.
#   loadtest/run.sh [label] [api args...]        e.g.  loadtest/run.sh after
#   loadtest/run.sh before --bocw.audit.max-batch=1      (reproduces the pre-optimisation audit behaviour)
# Env: CONCURRENCY (32) DURATION (45) WARMUP (10) PROCS (2) WORKERS (10000, seeded when the database is empty) PYTHON (python3, needs httpx)
# Results: loadtest/data/results-<label>.json and a Markdown table on stdout (copy it into docs/LOADTEST.md).
set -euo pipefail
cd "$(dirname "$0")/.."
LABEL="${1:-run}"; shift || true
CONCURRENCY="${CONCURRENCY:-32}"; DURATION="${DURATION:-45}"; WARMUP="${WARMUP:-10}"; PROCS="${PROCS:-2}"; WORKERS="${WORKERS:-10000}"
PY="${PYTHON:-python3}"
mkdir -p loadtest/data

[ -f loadtest/data/jwt.pem ] || openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out loadtest/data/jwt.pem
export BOCW_JWT_PRIVATE_KEY_PEM="$(cat loadtest/data/jwt.pem)"

docker compose up -d postgres >/dev/null
until docker compose exec -T postgres pg_isready -U bocw -d bocw >/dev/null 2>&1; do sleep 1; done
COUNT=$(docker compose exec -T postgres psql -U bocw -d bocw -Atc "select count(*) from worker" 2>/dev/null || echo 0)
if [ "${COUNT:-0}" -lt 1000 ]; then ./gradlew :api:seed --console=plain -q --args="--workers=$WORKERS --reset"; fi

[ -f api/build/libs/bocw-api.jar ] || ./gradlew :api:bootJar -x test --console=plain -q
pkill -f bocw-api.jar 2>/dev/null || true
java -Xmx1g -jar api/build/libs/bocw-api.jar "$@" > loadtest/data/api-$LABEL.log 2>&1 &
API_PID=$!
trap 'kill $API_PID 2>/dev/null || true' EXIT
until curl -sf localhost:8080/actuator/health >/dev/null; do sleep 2; kill -0 $API_PID 2>/dev/null || { echo "API failed to start, see loadtest/data/api-$LABEL.log"; exit 1; }; done

# bundle bodies are single use (ids are created by the run), so fixtures are regenerated for every run
./gradlew :api:loadFixtures --console=plain -q --args="--workers-sample=1000 --techs=50 --bundles-per-tech=500"
"$PY" loadtest/loadtest.py --label "$LABEL" --concurrency "$CONCURRENCY" --duration "$DURATION" --warmup "$WARMUP" --procs "$PROCS"
