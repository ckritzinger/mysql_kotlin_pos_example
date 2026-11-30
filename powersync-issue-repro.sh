#!/usr/bin/env bash
# Headless repro: does a write checkpoint reach an already-open sync stream on an idle MySQL source?
# Usage: ./powersync-issue-repro.sh [powersync-service tag] [idle seconds]   (output: $OUT_DIR, default /tmp/powersync-wcp-repro)
# Tag defaults to LATEST_TAG below (latest release when this was written). Idle defaults to 45 s.
set -uo pipefail
LATEST_TAG=1.29.1
TAG=${1:-$LATEST_TAG}; IDLE=${2:-45}
REPO=$(cd "$(dirname "$0")" && pwd)   # the example repo root
HERE=${OUT_DIR:-/tmp/powersync-wcp-repro}; mkdir -p "$HERE"
OUT=$HERE/out-$TAG; rm -rf "$OUT"; mkdir -p "$OUT"
P=poswcp
cat > "$OUT/override.yml" <<EOF
services:
  powersync:
    image: journeyapps/powersync-service:$TAG
  server:
    image: mysql-kotlin-pos-server:latest
    pull_policy: never
EOF
DC="docker compose -p $P -f $REPO/docker-compose.yml -f $OUT/override.yml"
log() { echo "[$(date +%T)] $*" | tee -a "$OUT/steps.log"; }
sql() { $DC exec -T mysql mysql -uroot -ppos -N pos -e "$1" 2>/dev/null; }

$DC down -v >/dev/null 2>&1
log "up $TAG"
$DC up -d --wait >/dev/null 2>&1 || { log "up failed"; $DC ps; exit 1; }
sql "ALTER EVENT powersync_heartbeat DISABLE;"
log "heartbeat event: $(sql "SELECT status FROM information_schema.events WHERE event_name='powersync_heartbeat';")"
log "service version: $($DC exec -T powersync node -e "console.log(require('/app/service/package.json').version)" 2>/dev/null || echo '?')"
sleep 5

TOKEN=$(curl -s -X POST localhost:8081/api/auth/token -H 'content-type: application/json' -d '{"terminal_id":"harness-1"}' | sed -E 's/.*"token":"([^"]+)".*/\1/')
[ -n "$TOKEN" ] || { log "no token"; exit 1; }

curl -sN -X POST localhost:8090/sync/stream -H "authorization: Bearer $TOKEN" -H 'content-type: application/json' \
  -d '{"client_id":"harness-1","raw_data":true,"include_checksum":true,"streams":{"include_defaults":true,"subscriptions":[]}}' \
  > "$OUT/stream.ndjson" 2>&1 &
CURL=$!
for i in $(seq 1 60); do grep -q checkpoint_complete "$OUT/stream.ndjson" && break; sleep 1; done
grep -q checkpoint_complete "$OUT/stream.ndjson" || { log "stream never completed initial sync"; head -c 2000 "$OUT/stream.ndjson"; kill $CURL; exit 1; }
log "stream open, initial sync done"

# 1. a write in MySQL (stands in for the upload), then let the Service replicate it
sql "UPDATE products SET price = price + 0.01 WHERE id = (SELECT id FROM (SELECT MIN(id) id FROM products) t);"
log "write 1 committed, gtid head: $(sql 'SELECT @@GLOBAL.gtid_executed;')"
sleep 5
# 2. request a write checkpoint (same call the SDK makes after uploadData)
WCP=$(curl -s "localhost:8090/write-checkpoint2.json?client_id=harness-1" -H "authorization: Bearer $TOKEN")
log "write checkpoint response: $WCP"
W=$(echo "$WCP" | sed -E 's/.*"write_checkpoint":"([0-9]+)".*/\1/')
# 3. idle
log "idle ${IDLE}s"; sleep "$IDLE"
# 4. a later change the client should see
sql "UPDATE products SET price = price + 1 WHERE id = (SELECT id FROM (SELECT MAX(id) id FROM products) t);"
log "write 2 committed, gtid head: $(sql 'SELECT @@GLOBAL.gtid_executed;')"
sleep 10
kill $CURL 2>/dev/null

$DC exec -T mongo mongosh --quiet powersync --eval 'printjson(db.write_checkpoints.find({}, {_id:0}).toArray())' > "$OUT/write_checkpoints.txt" 2>&1
$DC logs powersync > "$OUT/powersync.log" 2>&1

SEEN=$(grep -oE '"write_checkpoint":"?[0-9]+' "$OUT/stream.ndjson" | grep -oE '[0-9]+$' | sort -n | uniq | tr '\n' ' ')
log "write_checkpoint values announced on stream: [$SEEN]  requested: $W"
log "write_checkpoints doc: $(tr -s ' \n' ' ' < "$OUT/write_checkpoints.txt")"
if echo " $SEEN " | grep -q " $W "; then log "RESULT $TAG: OK (write checkpoint $W announced)"; else log "RESULT $TAG: FROZE (write checkpoint $W never announced)"; fi
$DC down -v >/dev/null 2>&1
