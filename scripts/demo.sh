#!/usr/bin/env bash
# TradeEngine demo (SIMULATION ONLY: synthetic accounts and instruments, no real orders, no network
# calls beyond localhost). Runs the engine-only demo, starts the exchange service on a fresh data
# directory, runs the walkthrough, restarts the service, checks that everything came back unchanged,
# imports the sample journal and runs the evidence and recovery drills, then leaves the service
# running for the browser terminal.
# Build first: ./mvnw -B package -DskipTests
# Usage: scripts/demo.sh            (Ctrl+C stops the service)
#        scripts/demo.sh --no-wait  (stop after the checks)
set -euo pipefail
cd "$(dirname "$0")/.."

CORE_JAR=engine-core/target/tradeengine-core.jar
SERVICE_JAR=exchange-service/target/tradeengine-exchange.jar
WALK_JAR=walkthrough/target/tradeengine-walkthrough.jar
for jar in "$CORE_JAR" "$SERVICE_JAR" "$WALK_JAR"; do
  if [ ! -f "$jar" ]; then
    echo "Missing $jar. Run: ./mvnw -B package -DskipTests" >&2
    exit 1
  fi
done

PORT=8074
BASE="http://127.0.0.1:$PORT"
DATA=target/demo-data
rm -rf "$DATA" && mkdir -p "$DATA" target/demo-logs
# A throwaway operator token for this demo only; it lives in this shell and dies with it.
TRADEENGINE_ADMIN_TOKEN="demo-$(od -An -N24 -tx1 /dev/urandom | tr -d ' \n')"
export TRADEENGINE_ADMIN_TOKEN

pid=""
cleanup() { if [ -n "$pid" ]; then kill "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; fi; }
trap cleanup EXIT INT TERM

start() {
  java -jar "$SERVICE_JAR" --tradeengine.data-dir="$DATA" >> target/demo-logs/exchange.log 2>&1 &
  pid=$!
  for _ in $(seq 1 60); do
    if curl -s --noproxy '*' "$BASE/api/v1/health" | grep -q '"UP"'; then return 0; fi
    sleep 1
  done
  echo "The exchange service did not start; see target/demo-logs/exchange.log" >&2
  exit 1
}

echo "== 1. Engine only: the plan's worked example, then an independent audit"
java -jar "$CORE_JAR" demo

echo
echo "== 2. Exchange service on $BASE (file database in $DATA)"
start
java -jar "$WALK_JAR" run --base "$BASE" --state "$DATA/walkthrough-state.json" --lab 2000

echo
echo "== 3. Restart the service and check that every run came back from the journal"
cleanup; pid=""
start
grep "recovered run" target/demo-logs/exchange.log | tail -3 | sed 's/.*: /    /'
java -jar "$WALK_JAR" verify --base "$BASE" --state "$DATA/walkthrough-state.json"

echo
echo "== 4. Sample data: import an offline journal, run the evidence and recovery drills"
auth=(-H "Authorization: Bearer $TRADEENGINE_ADMIN_TOKEN")
curl -sf --noproxy '*' "${auth[@]}" -H 'Content-Type: application/x-ndjson' \
  --data-binary @samples/lab-mixed-seed42.ndjson "$BASE/api/v1/runs/import" -o "$DATA/import.json"
echo "    imported samples/lab-mixed-seed42.ndjson as run lab-42 (hashes re-verified on import)"
snap=$(curl -sf --noproxy '*' "${auth[@]}" -X POST "$BASE/api/v1/runs/lab-42/snapshots")
echo "    snapshot taken at $(echo "$snap" | grep -o '"seq":"[0-9]*"' | tr -d '"')"
rec=$(curl -sf --noproxy '*' "${auth[@]}" -X POST "$BASE/api/v1/runs/lab-42/recover")
echo "    recovery drill: $(echo "$rec" | grep -o '"fromSeq":"[0-9]*"\|"replayed":"[0-9]*"' | tr -d '"' | paste -sd' ' -)"
curl -sf --noproxy '*' "${auth[@]}" "$BASE/api/v1/runs/lab-42/evidence" -o "$DATA/lab-42-evidence.zip"
java -jar "$CORE_JAR" verify-bundle "$DATA/lab-42-evidence.zip" | sed 's/^/    /'

echo
echo "== 5. Try it in the browser"
java -jar "$WALK_JAR" try --base "$BASE"

if [ "${1:-}" = "--no-wait" ]; then
  exit 0
fi
echo
echo "The service is running at $BASE/ . Operator token for this session: $TRADEENGINE_ADMIN_TOKEN"
echo "Press Ctrl+C to stop it."
wait "$pid"
