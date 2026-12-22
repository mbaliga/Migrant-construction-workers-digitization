#!/usr/bin/env bash
# End-to-end smoke test against a running stack (docker compose up, or api jar + postgres + S3 + ml-worker).
#   seeded worker PIN login -> GET /v1/me/schemes
#   seeded tech device login (challenge/signature) -> shift check-in -> signed bundle create -> upload -> complete
#   -> ml-worker processes the mock OCR job -> GET /v1/bundles/{id} shows extracted fields -> check-out
# Needs: curl, jq, python3 with `cryptography` (pip install cryptography), and a seeded database
# (./gradlew :api:seed --args='--workers=10000'), which writes seed-output/demo-credentials.json.
# Env: API_URL (http://localhost:8080)  ML_WORKER_URL (http://localhost:8090)  ML_SERVICE_TOKEN (dev-ml-service-token)  CREDS (seed-output/demo-credentials.json)
set -euo pipefail
cd "$(dirname "$0")/.."
API_URL="${API_URL:-http://localhost:8080}"
ML_WORKER_URL="${ML_WORKER_URL:-http://localhost:8090}"
ML_SERVICE_TOKEN="${ML_SERVICE_TOKEN:-dev-ml-service-token}"
CREDS="${CREDS:-seed-output/demo-credentials.json}"
PY="${PYTHON:-python3}"
SIGN="$PY scripts/smoke_sign.py"
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
step() { printf '\n== %s\n' "$*"; }
ok()   { printf '   ok: %s\n' "$*"; }
die()  { printf '   FAIL: %s\n' "$*" >&2; exit 1; }
# http METHOD URL [curl args...] -> body in $TMP/body, status in $STATUS
http() { local m="$1" u="$2"; shift 2; STATUS=$(curl -sS -o "$TMP/body" -w '%{http_code}' -X "$m" "$u" "$@") || die "curl failed for $m $u"; }

[ -f "$CREDS" ] || die "$CREDS not found: run the seed first (./gradlew :api:seed --args='--workers=10000')"

step "API health"
for i in $(seq 1 60); do curl -sf "$API_URL/actuator/health" >/dev/null && break; sleep 2; [ "$i" = 60 ] && die "API not healthy at $API_URL"; done
ok "$API_URL is up"

step "Worker: PIN login and /v1/me/schemes"
PHONE=$(jq -r '.workers[0].phone' "$CREDS"); PIN=$(jq -r '.workers[0].pin' "$CREDS")
http POST "$API_URL/v1/auth/worker/pin/login" -H 'content-type: application/json' -d "{\"phone\":\"$PHONE\",\"pin\":\"$PIN\"}"
[ "$STATUS" = 200 ] || die "worker login answered $STATUS"
WTOKEN=$(jq -r '.access_token' "$TMP/body")
http GET "$API_URL/v1/me/schemes" -H "authorization: Bearer $WTOKEN"
[ "$STATUS" = 200 ] || die "/v1/me/schemes answered $STATUS"
N=$(jq 'length' "$TMP/body"); [ "$N" -ge 5 ] || die "expected at least 5 schemes, got $N"
ok "$N schemes, states: $(jq -r '[.[].state] | group_by(.) | map("\(.[0])=\(length)") | join(", ")' "$TMP/body")"
WORKER_ID=$(jq -r '.workers[0].worker_id' "$CREDS")

step "Tech: challenge/signature login"
CODE=$(jq -r '.techs[0].employee_code' "$CREDS")
http POST "$API_URL/v1/auth/tech/challenge" -H 'content-type: application/json' -d "{\"employee_code\":\"$CODE\"}"
[ "$STATUS" = 200 ] || die "challenge answered $STATUS"
CID=$(jq -r '.challenge_id' "$TMP/body"); NONCE=$(jq -r '.nonce' "$TMP/body")
SIGJ=$($SIGN login-signature "$CREDS" 0 "$CID" "$NONCE" "$CODE")
http POST "$API_URL/v1/auth/tech/login" -H 'content-type: application/json' \
  -d "{\"employee_code\":\"$CODE\",\"challenge_id\":\"$CID\",\"device_id\":\"$(echo "$SIGJ" | jq -r .device_id)\",\"signature\":\"$(echo "$SIGJ" | jq -r .signature)\"}"
[ "$STATUS" = 200 ] || die "tech login answered $STATUS (is this device enrolled in the seeded database?)"
TTOKEN=$(jq -r '.access_token' "$TMP/body")
ok "tech $CODE logged in with its device key"

step "Tech: shift check-in (signed, geofenced)"
http GET "$API_URL/v1/shifts/current" -H "authorization: Bearer $TTOKEN"
if [ "$STATUS" = 200 ]; then   # an earlier smoke run left a shift open: close it first so this run is repeatable
  $SIGN shift "$CREDS" 0 check_out > "$TMP/co0.json"
  http POST "$API_URL/v1/shifts/check-out" -H "authorization: Bearer $TTOKEN" -H 'content-type: application/json' -d @"$TMP/co0.json"
fi
$SIGN shift "$CREDS" 0 check_in > "$TMP/ci.json"
http POST "$API_URL/v1/shifts/check-in" -H "authorization: Bearer $TTOKEN" -H 'content-type: application/json' -d @"$TMP/ci.json"
[ "$STATUS" = 201 ] || [ "$STATUS" = 200 ] || { cat "$TMP/body"; die "check-in answered $STATUS"; }
ok "check-in $STATUS, in_geofence=$(jq -r '.shift.in_geofence // .in_geofence // "n/a"' "$TMP/body"), flags=$(jq -c '.shift.integrity_flags // .integrity_flags // []' "$TMP/body")"

step "Tech: signed bundle create (idempotent), upload, complete"
"$PY" - "$TMP/scan.png" <<'PYEOF'
import sys, base64
# a valid 1x1 PNG: the mock OCR does not read pixels, but the upload checks size + SHA-256 for real
open(sys.argv[1], "wb").write(base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="))
PYEOF
$SIGN bundle "$CREDS" 0 "-" "$TMP/scan.png" > "$TMP/bundle.json"
BID=$(jq -r .bundle_id "$TMP/bundle.json"); jq -r .body "$TMP/bundle.json" > "$TMP/bundle-body.json"
http POST "$API_URL/v1/bundles" -H "authorization: Bearer $TTOKEN" -H 'content-type: application/json' -d @"$TMP/bundle-body.json"
[ "$STATUS" = 201 ] || { cat "$TMP/body"; die "bundle create answered $STATUS"; }
UPLOAD_URL=$(jq -r '.uploads[0].url' "$TMP/body")
jq -r '.uploads[0].headers | to_entries[] | "\(.key): \(.value)"' "$TMP/body" > "$TMP/upload-headers.txt"
http POST "$API_URL/v1/bundles" -H "authorization: Bearer $TTOKEN" -H 'content-type: application/json' -d @"$TMP/bundle-body.json"
[ "$STATUS" = 200 ] || die "repeat of the same bundle must answer 200 (idempotent), got $STATUS"
ok "bundle $BID created (201) and repeated (200)"
HDRS=(); while IFS= read -r l; do case "$l" in [Cc]ontent-[Ll]ength:*) ;; *) HDRS+=(-H "$l");; esac; done < "$TMP/upload-headers.txt"
CODEUP=$(curl -sS -o "$TMP/up.out" -w '%{http_code}' -X PUT "$UPLOAD_URL" "${HDRS[@]}" --data-binary @"$TMP/scan.png") || die "upload failed"
[ "$CODEUP" = 200 ] || { cat "$TMP/up.out"; die "S3 upload answered $CODEUP"; }
http POST "$API_URL/v1/bundles/$BID/uploads/complete" -H "authorization: Bearer $TTOKEN"
[ "$STATUS" = 200 ] || { cat "$TMP/body"; die "uploads/complete answered $STATUS"; }
ok "upload verified: $(jq -c '[.files[]? | .status] // .' "$TMP/body" 2>/dev/null || cat "$TMP/body")"

step "ml-worker: process the OCR job and read the extracted fields"
curl -sS -m 30 -X POST "$ML_WORKER_URL/v1/process-once" -H "X-Service-Token: $ML_SERVICE_TOKEN" -o "$TMP/pw.out" -w '   process-once: HTTP %{http_code} ' || echo "   (ml-worker not reachable at $ML_WORKER_URL; relying on its poller)"
cat "$TMP/pw.out" 2>/dev/null || true; echo   # no file when the ml-worker is not reachable from here: its poller does the work
for i in $(seq 1 30); do
  http GET "$API_URL/v1/bundles/$BID" -H "authorization: Bearer $TTOKEN"
  OCR=$(jq '[.fields[]? | select(.source == "ocr")] | length' "$TMP/body" 2>/dev/null || echo 0)
  [ "$OCR" -gt 0 ] && break
  sleep 2
done
[ "${OCR:-0}" -gt 0 ] || { jq -c '{status, processing_status, review_status}' "$TMP/body" || true; die "no OCR fields appeared on the bundle (is the ml-worker running with the same ML_SERVICE_TOKEN?)"; }
ok "bundle status=$(jq -r '.processing_status // .status' "$TMP/body"), $OCR OCR fields, e.g. $(jq -r '[.fields[] | select(.source=="ocr") | .field_key] | .[0:4] | join(", ")' "$TMP/body")"

step "Tech: shift check-out"
$SIGN shift "$CREDS" 0 check_out > "$TMP/co.json"
http POST "$API_URL/v1/shifts/check-out" -H "authorization: Bearer $TTOKEN" -H 'content-type: application/json' -d @"$TMP/co.json"
[ "$STATUS" = 200 ] || { cat "$TMP/body"; die "check-out answered $STATUS"; }
ok "checked out"

printf '\nSMOKE OK\n'
