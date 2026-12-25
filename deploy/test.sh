#!/usr/bin/env bash
# Checks a freshly started beta stack from the outside, the way a phone sees it. Used by .github/workflows/beta-server.yml.
# Expects `ankita up` to have run with API_DOMAIN mapped to 127.0.0.1, TLS_LINE="tls internal", ANKITA_STATE and SEED_OUT_DIR set.
set -euo pipefail
cd "$(dirname "$0")/.."
A=deploy/ankita
ENV_FILE="${ANKITA_STATE:?}/beta.env"
get() { sed -n "s/^$1=//p" "$ENV_FILE"; }
dc() { docker compose --env-file "$ENV_FILE" -f deploy/compose.yml "$@"; }
URL="https://$(get API_DOMAIN)"
APP="https://$(get APP_DOMAIN)"
T="$(mktemp -d)"
dc cp caddy:/data/caddy/pki/authorities/local/root.crt "$T/ca.crt"
export CURL_CA_BUNDLE="$T/ca.crt"

expect() { # WANT DESCRIPTION curl-args...
  local want="$1" what="$2" got; shift 2
  got="$(curl -s -o "$T/body" -w '%{http_code}' "$@")" || true
  [[ "$got" =~ ^($want)$ ]] || { echo "FAIL: $what: wanted $want, got $got"; head -c 600 "$T/body"; exit 1; }
  echo "ok   $what ($got)"
}
json=(-H 'content-type: application/json')
wait_up() { for _ in $(seq 1 60); do curl -sf "$URL/actuator/health" >/dev/null && return; sleep 2; done; echo "FAIL: not back up"; exit 1; }

echo "== private things are private"
expect 404 "ml-worker endpoint, even with the right token" -X POST "$URL/internal/v1/jobs/claim" -H "X-Service-Token: $(get ML_SERVICE_TOKEN)" "${json[@]}" -d '{}'
for p in / /internal /docs /swagger-ui/index.html /v3/api-docs /actuator /actuator/env /bocw-capture /bocw-capture/x /health "/v1/../internal/v1/jobs/claim" "/v1/%2e%2e/internal/v1/jobs/claim"; do
  expect '400|401|403|404' "GET $p" --path-as-is "$URL$p"
done
expect '400|403' "made-up signature on the file store" -X PUT "$URL/bocw-capture/x?X-Amz-Signature=00" -d x
published="$(docker ps --format '{{.Names}} {{.Ports}}' | grep -- '->' | awk '{print $1}' | sort -u)"
[ "$published" = ankita-caddy-1 ] || { echo "FAIL: ports published by: $published"; exit 1; }; echo "ok   only the front door publishes ports"
if dc exec -T ml-worker python -c "import urllib.request as u; u.urlopen('https://example.com', timeout=5)" 2>/dev/null; then echo "FAIL: ml-worker reaches the internet"; exit 1; fi
echo "ok   ml-worker cannot reach the internet"

echo "== the web pages"
for p in / /te/ /ur/worker /en/office /favicon.svg; do expect 200 "GET $p on the web" "$APP$p"; done
for p in /internal/v1/jobs/claim /docs /v3/api-docs /actuator/env /actuator/health /bocw-capture/x /xx/worker /.env; do expect 404 "GET $p on the web" "$APP$p"; done
curl -sI "$APP/te/worker" | tr -d '\r' > "$T/head"
grep -qi "^content-security-policy: default-src 'none'; connect-src 'self'; script-src 'self'" "$T/head" || { echo "FAIL: no content security policy"; cat "$T/head"; exit 1; }
grep -qi '^cache-control: no-cache' "$T/head" || { echo "FAIL: pages may be cached"; exit 1; }
curl -sI "$APP$(curl -s "$APP/te/" | grep -o '/assets/app-[a-z0-9]*\.js')" | grep -qi 'immutable' || { echo "FAIL: assets are not cached"; exit 1; }
curl -sI -H 'Origin: https://elsewhere.example' "$APP/v1/auth/me" | grep -qi '^access-control-allow' && { echo "FAIL: another website may call the API"; exit 1; }
echo "ok   headers"

echo "== sign-ins"
expect 200 "health" "$URL/actuator/health"
expect 401 "published dev admin password" -X POST "$URL/v1/auth/admin/login" "${json[@]}" -d '{"username":"super@demo.bocw.example","password":"dev-super-1234"}'
expect 200 "office staff with this server's password" -X POST "$URL/v1/auth/admin/login" "${json[@]}" -d "{\"username\":\"hyd@demo.bocw.example\",\"password\":\"$(get BETA_ADMIN_HYD_PASSWORD)\"}"
ADMIN="$(jq -r .access_token "$T/body")"
expect 200 "office staff sees the field team" "$URL/v1/admin/techs?limit=5" -H "authorization: Bearer $ADMIN"
expect 401 "published worker PIN" -X POST "$URL/v1/auth/worker/pin/login" "${json[@]}" -d '{"phone":"6000000001","pin":"4321"}'
expect 202 "worker asks for a code" -X POST "$URL/v1/auth/worker/otp/request" "${json[@]}" -d '{"phone":"6000000001"}'
expect 401 "wrong code" -X POST "$URL/v1/auth/worker/otp/verify" "${json[@]}" -d '{"phone":"6000000001","code":"000000"}'
expect 200 "tester code" -X POST "$URL/v1/auth/worker/otp/verify" "${json[@]}" -d "{\"phone\":\"6000000001\",\"code\":\"$(get BETA_TESTER_OTP)\"}"
WORKER="$(jq -r .access_token "$T/body")"; WORKER_REFRESH="$(jq -r .refresh_token "$T/body")"
expect 200 "worker sees their schemes" "$URL/v1/me/schemes" -H "authorization: Bearer $WORKER"
expect 403 "worker is kept out of admin" "$URL/v1/admin/techs" -H "authorization: Bearer $WORKER"
echo "== staff: the same sign-in, and only what an admin has granted"
staff_ticket() { # NUMBER APP -> the ticket after the right code, or fails like the server says
  curl -s -o /dev/null -X POST "$URL/v1/auth/worker/otp/request" "${json[@]}" -d "{\"phone\":\"$1\"}"
  expect "${3:-200}" "$1 at the $2 door" -X POST "$URL/v1/auth/staff/verify" "${json[@]}" -d "{\"phone\":\"$1\",\"code\":\"$(get BETA_TESTER_OTP)\",\"app\":\"$2\"}"
}
staff_ticket 6000000003 field 403
staff_ticket 6000009111 office 403
expect 401 "the published staff PIN" -X POST "$URL/v1/auth/staff/login" "${json[@]}" -d "$(staff_ticket 6000009101 office > /dev/null; jq -c '{ticket, pin: "482159"}' "$T/body")"
expect 200 "an admin with this server's PIN" -X POST "$URL/v1/auth/staff/login" "${json[@]}" -d "$(staff_ticket 6000009101 office > /dev/null; jq -c --arg pin "$(get BETA_STAFF_PIN)" '{ticket, $pin}' "$T/body")"
SUPER="$(jq -r .access_token "$T/body")"
expect 200 "the admin sees who has access" "$URL/v1/admin/access/people" -H "authorization: Bearer $SUPER"
expect 403 "nobody else in the office does" "$URL/v1/admin/access/people" -H "authorization: Bearer $ADMIN"
$A admin "Second Admin" 6000009190 > "$T/admin" 2>&1 || { echo "FAIL: ankita admin"; tail -5 "$T/admin"; exit 1; }
staff_ticket 6000009190 office; [ "$(jq -r .pin "$T/body")" = create ] || { echo "FAIL: the new admin cannot make a PIN"; exit 1; }
echo "== the camp records"
expect 200 "the made-up workbook is loaded" "$URL/v1/records?registration_no=ALOSMP/2025/01205" -H "authorization: Bearer $ADMIN"
[ "$(jq '.items | length' "$T/body")" = 1 ] || { echo "FAIL: the made-up records are missing"; exit 1; }
RECORD="$(jq -r '.items[0].worker_id' "$T/body")"
expect 200 "office staff sees a shortened record" "$URL/v1/workers/$RECORD/record" -H "authorization: Bearer $ADMIN"
grep -q Balaiah "$T/body" && { echo "FAIL: a name without a reason"; exit 1; }
expect 200 "a worker sees their own record" "$URL/v1/me/record" -H "authorization: Bearer $WORKER"
expect 403 "a worker cannot open another one" "$URL/v1/workers/$RECORD/record" -H "authorization: Bearer $WORKER"
expect 409 "an admin alone cannot delete a record for good" -X POST "$URL/v1/admin/workers/$RECORD/erase" "${json[@]}" -H "authorization: Bearer $SUPER" -d '{"reason":"test"}'
expect 409 "a shared number asks whose card it is" -X POST "$URL/v1/auth/worker/otp/verify" "${json[@]}" -d "$(curl -s -X POST "$URL/v1/auth/worker/otp/request" "${json[@]}" -d '{"phone":"6000009001"}' > /dev/null; echo "{\"phone\":\"6000009001\",\"code\":\"$(get BETA_TESTER_OTP)\"}")"
printf 'not a workbook' > "$T/real.xlsx"
if $A import "$T/real.xlsx" --privacy-approved-by "Nobody" > "$T/import" 2>&1; then echo "FAIL: a test server took a real workbook"; exit 1; fi
grep -q "Real records may not be loaded here" "$T/import" || { echo "FAIL: the importer stopped for another reason"; tail -5 "$T/import"; exit 1; }; echo "ok   a test server refuses a real workbook"

if dc logs 2>&1 | grep -qF -e "$(get BETA_TESTER_OTP)" -e "$(get BETA_ADMIN_HYD_PASSWORD)" -e "$(get BETA_STAFF_PIN)" -e "$(get BOCW_MASTER_KEY)"; then echo "FAIL: a secret is in the logs"; exit 1; fi
echo "ok   no sign-in secret in the logs"

echo "== forms from the field"
CREDS="${SEED_OUT_DIR:?}/demo-credentials.json"
CODE="$(jq -r '.techs[0].employee_code' "$CREDS")"
expect 200 "a field tech asks to sign in" -X POST "$URL/v1/auth/tech/challenge" "${json[@]}" -d "{\"employee_code\":\"$CODE\"}"
CID="$(jq -r .challenge_id "$T/body")"
python3 scripts/smoke_sign.py login-signature "$CREDS" 0 "$CID" "$(jq -r .nonce "$T/body")" "$CODE" | jq -c --arg code "$CODE" --arg cid "$CID" '. + {employee_code: $code, challenge_id: $cid}' > "$T/login"
expect 200 "and signs in with the phone's key" -X POST "$URL/v1/auth/tech/login" "${json[@]}" -d @"$T/login"
TECH="$(jq -r .access_token "$T/body")"
form() { # NAME PHONE: a typed form, the way the Field app sends it
  python3 scripts/smoke_sign.py form "$CREDS" 0 "worker.full_name=$1" "worker.phone=$2" worker.age_declared=34 enrollment.membership_term=1y worker.preferred_language=te \
    consent.enrollment=given consent.benefit_tracking=given consent.notice_version=test-1 consent.language=te consent.method=app_tap > "$T/form.json"
}
form "Sample Mason" 6000009301
expect 201 "a form arrives" -X POST "$URL/v1/bundles" "${json[@]}" -H "authorization: Bearer $TECH" -d @"$T/form.json"
[ "$(jq -r '.bundle.worker_id // "none"' "$T/body")" != none ] || { echo "FAIL: the form did not become a record: $(jq -r .bundle.record_problem "$T/body")"; exit 1; }
expect 202 "that worker asks for a code" -X POST "$URL/v1/auth/worker/otp/request" "${json[@]}" -d '{"phone":"6000009301"}'
expect 200 "and is in" -X POST "$URL/v1/auth/worker/otp/verify" "${json[@]}" -d "{\"phone\":\"6000009301\",\"code\":\"$(get BETA_TESTER_OTP)\"}"
form "Sample Painter" 6000009301
expect 201 "a second form with the same mobile" -X POST "$URL/v1/bundles" "${json[@]}" -H "authorization: Bearer $TECH" -d @"$T/form.json"
[ "$(jq -r .bundle.record_problem "$T/body")" = duplicate_phone ] || { echo "FAIL: the second form does not say what is wrong"; cat "$T/body"; exit 1; }

form "Sample Srinu" 6000009304
expect 201 "a form of somebody whose name is on the NGO's list" -X POST "$URL/v1/bundles" "${json[@]}" -H "authorization: Bearer $TECH" -d @"$T/form.json"
[ "$(jq -r .bundle.record_problem "$T/body")" = maybe_listed ] || { echo "FAIL: a second record beside the one on the list"; cat "$T/body"; exit 1; }

echo "== in a real browser"
BASE="$APP" OTP="$(get BETA_TESTER_OTP)" PIN="$(get SEED_DEMO_PIN)" STAFF_PIN="$(get BETA_STAFF_PIN)" node web/test/browser.mjs

echo "== full field flow: signed shift, scan upload, form reading (mock)"
API_URL="$URL" ML_WORKER_URL=http://127.0.0.1:9 CREDS="${SEED_OUT_DIR:?}/demo-credentials.json" scripts/smoke.sh

echo "== backup and restore"
objects() { docker run --rm -v ankita_s3data:/data:ro --entrypoint sh postgis/postgis:16-3.4 -c 'find /data -type f | sort | xargs -r sha256sum'; }
bundles() { dc exec -T postgres psql -U bocw -d bocw -tAc 'SELECT count(*) FROM capture_bundle'; }
old="$ANKITA_STATE/backups/ankita-20200101T000000Z.tar"; mkdir -p "$ANKITA_STATE/backups"; : > "$old"; touch -d '20 days ago' "$old"
"$A" backup
[ ! -e "$old" ] || { echo "FAIL: an old backup stays"; exit 1; }
objects > "$T/before"; b="$(bundles)"
[ -s "$T/before" ] || { echo "FAIL: no stored file to test with"; exit 1; }
dc exec -T postgres psql -q -U bocw -d bocw -c 'CREATE TABLE restore_probe (x int)'
docker run --rm -v ankita_s3data:/data --entrypoint sh postgis/postgis:16-3.4 -c 'find /data -type f -delete'
# as if a record had been deleted for good after the backup, and then the database broke
sql() { dc exec -T postgres psql -U bocw -d bocw -tAc "$1"; }
gone="$(sql "SELECT id FROM worker WHERE deleted_at IS NULL AND id IN (SELECT owner_id FROM data_key WHERE owner_type = 'worker' AND destroyed_at IS NULL) ORDER BY created_at DESC, id LIMIT 1")"
echo "$gone" >> "$ANKITA_STATE/deleted-records.txt"
good="$(find "$ANKITA_STATE/backups" -name 'ankita-*.tar' | sort | tail -1)"
# a damaged backup changes nothing: once the database in it is cut short, once the stored files
mkdir "$T/part"; tar -C "$T/part" -xf "$good"; objects > "$T/now"
refused() { # WHAT
  tar -C "$T/part" -cf "$T/damaged.tar" db.dump s3.tar
  if "$A" restore "$T/damaged.tar" > "$T/refused" 2>&1; then echo "FAIL: a backup with $1 cut short is taken"; exit 1; fi
  grep -q 'Nothing was changed' "$T/refused" || { echo "FAIL: nobody hears that nothing was changed"; cat "$T/refused"; exit 1; }
  [ -n "$(sql "SELECT to_regclass('public.restore_probe')")" ] || { echo "FAIL: the database was replaced by a damaged one"; exit 1; }
  objects | cmp - "$T/now"; wait_up; echo "ok   a backup with $1 cut short changes nothing"
}
cp "$T/part/db.dump" "$T/db.whole"; truncate -s "$(($(stat -c %s "$T/db.whole") * 2 / 3))" "$T/part/db.dump"; refused "the database"
cp "$T/db.whole" "$T/part/db.dump"; cp "$T/part/s3.tar" "$T/s3.whole"; truncate -s "$(($(stat -c %s "$T/s3.whole") / 2 + 100))" "$T/part/s3.tar"; refused "the stored files"
dc exec -T postgres psql -q -U bocw -d postgres -c 'ALTER DATABASE bocw WITH ALLOW_CONNECTIONS false' -c "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = 'bocw'" > /dev/null
if "$A" backup > /dev/null 2>&1; then echo "FAIL: a backup without a database"; exit 1; fi
"$A" status > "$T/status" 2>&1; grep -q 'last backup' "$T/status" || { echo "FAIL: nobody hears of the failed backup"; exit 1; }
"$A" restore "$good" | tee "$T/restore"
if ! grep -q 'could not be read before' "$T/restore" || ! grep -q '^1 records had been deleted for good' "$T/restore"; then echo "FAIL: the restore does not say what came back"; exit 1; fi
[ "$(sql "SELECT count(*) FROM worker WHERE id = '$gone' AND deleted_at IS NULL")" = 0 ] || { echo "FAIL: a deleted record is back in sight"; exit 1; }
for _ in $(seq 1 50); do left="$(sql "SELECT count(*) FROM data_key WHERE owner_id = '$gone' AND destroyed_at IS NULL")"; [ "$left" = 0 ] && break; sleep 3; done
[ "$left" = 0 ] || { echo "FAIL: the record was not deleted again"; exit 1; }; echo "ok   a record deleted after the backup is deleted again"
"$A" backup; "$A" status > "$T/status" 2>&1; if grep -q 'last backup' "$T/status"; then echo "FAIL: the warning stays"; exit 1; fi
wait_up
objects > "$T/after"; cmp "$T/before" "$T/after"
[ "$(bundles)" = "$b" ] || { echo "FAIL: bundle count changed"; exit 1; }
[ -z "$(dc exec -T postgres psql -U bocw -d bocw -tAc "SELECT to_regclass('public.restore_probe')")" ] || { echo "FAIL: the database was not replaced"; exit 1; }
grep -q 'kept as bocw_before' "$T/restore" || { echo "FAIL: the old database is not kept, although no copy of it could be made"; exit 1; }
grep -q 'People and roles' "$T/restore" || { echo "FAIL: the restore does not say what to check"; exit 1; }
expect 401 "a sign-in from before the restore has ended" -X POST "$URL/v1/auth/refresh" "${json[@]}" -d "{\"refresh_token\":\"$WORKER_REFRESH\"}"
expect 202 "the worker asks for a new code" -X POST "$URL/v1/auth/worker/otp/request" "${json[@]}" -d '{"phone":"6000000001"}'
expect 200 "and is in again" -X POST "$URL/v1/auth/worker/otp/verify" "${json[@]}" -d "{\"phone\":\"6000000001\",\"code\":\"$(get BETA_TESTER_OTP)\"}"
WORKER="$(jq -r .access_token "$T/body")"
expect 200 "with their schemes" "$URL/v1/me/schemes" -H "authorization: Bearer $WORKER"

echo "== a second 'up' keeps the data"
"$A" up | tee "$T/up"; grep -q 'already loaded' "$T/up"

echo "== the same backup on another server, set up after it was made"
dc exec -T postgres psql -q -U bocw -d bocw -c 'UPDATE flyway_schema_history SET installed_on = now()'
"$A" restore "$good" | tee "$T/restore"
if ! grep -q 'comes from another server' "$T/restore" || ! grep -q 'What was here before is in' "$T/restore" || grep -q 'could not be read before' "$T/restore"; then echo "FAIL: nobody hears that deleted records may be back"; exit 1; fi
wait_up; [ "$(bundles)" = "$b" ] || { echo "FAIL: bundle count changed"; exit 1; }; echo "ok   a backup from another server says so"
echo; echo "BETA STACK OK"
