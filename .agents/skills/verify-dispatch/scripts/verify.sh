#!/usr/bin/env bash
# Drive dispatch's REST API the way an operator with curl does and keep the evidence.
# Usage: verify.sh <doctor|core-test|local-test|build|launch|submit|lifecycle|stop|cleanup|all>
set -uo pipefail

usage() {
  sed -n '2,3p' "$0"
  echo "VERIFY_STRICT must be 0 (default) or 1."
  exit 2
}

VERIFY_STRICT="${VERIFY_STRICT-0}"
case "$VERIFY_STRICT" in
  0|1) ;;
  *) usage ;;
esac

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(git -C "$HERE" rev-parse --show-toplevel)"
RUN_ID="${DISPATCH_VERIFY_RUN:-$(date +%Y%m%d-%H%M%S)-$$}"
ART="${DISPATCH_VERIFY_ARTIFACTS:-/tmp/dispatch-verify/$RUN_ID}"
mkdir -p "$ART" || exit 1
cd "$ROOT" || exit 1

FAILED=0
SKIPPED=0
STARTED=0

run() {
  local name="$1"; shift
  printf '%q ' "$@" > "$ART/$name.cmd"; echo >> "$ART/$name.cmd"
  "$@" > "$ART/$name.stdout" 2> "$ART/$name.stderr"
  local rc=$?
  echo "$rc" > "$ART/$name.exit"
  echo "[$name] exit=$rc  ($ART/$name.*)"
  return "$rc"
}

expect() {
  local desc="$1" file="$2" pattern="$3"
  if grep -qE -- "$pattern" "$file"; then echo "  PASS $desc"; else echo "  FAIL $desc (no /$pattern/ in $file)"; FAILED=1; fi
}

# A port can be rebound and a PID reused. Match this launch's random worker ID
# and port in the live JVM command before sending a request or a signal.
forget_app() {
  rm -f "$ART/app.pid" "$ART/app.port" "$ART/app.token" "$ART/submit.id"
}

owns_app() {
  local command
  [[ $APP_PID =~ ^[1-9][0-9]*$ && $APP_PORT =~ ^[1-9][0-9]*$ && $APP_TOKEN =~ ^[0-9a-f]{32}$ ]] || return 1
  command="$(ps -ww -p "$APP_PID" -o command= 2>/dev/null)" || return 1
  [[ "$command " == *" --dispatch.worker-id=verify-$APP_TOKEN --server.port=$APP_PORT "* ]]
}

load_app() {
  if [[ -s $ART/app.pid && -s $ART/app.port && -s $ART/app.token ]] &&
      read -r APP_PID < "$ART/app.pid" && read -r APP_PORT < "$ART/app.port" &&
      read -r APP_TOKEN < "$ART/app.token" && owns_app; then
    return 0
  fi
  forget_app
  return 1
}

base() { echo "http://127.0.0.1:$APP_PORT"; }

# http <name> <method> <path> <expected status> [json-body]
http() {
  local name="$1" method="$2" path="$3" status="$4" body="${5:-}"
  owns_app || { echo "  FAIL this run's app stopped" >&2; forget_app; return 1; }
  local args=(-q --noproxy '*' -sS --max-time 10 -X "$method" -o "$ART/$name.body" -w '%{http_code}\n')
  if [ -n "$body" ]; then args+=(-H 'Content-Type: application/json' -d "$body"); fi
  if ! run "$name" curl "${args[@]}" "$(base)$path" || [ "$(cat "$ART/$name.stdout")" != "$status" ]; then
    echo "  FAIL $method $path expected $status (see $ART/$name.*)" >&2
    return 1
  fi
  echo "  PASS $method $path returned $status"
}

# Expressions are literals in this script. Pass response values separately in args.
json() {
  python3 -c 'import json,sys
d = json.load(open(sys.argv[1]))
args = sys.argv[3:]
print(eval(sys.argv[2]))' "$ART/$1.body" "${@:2}"
}

check_json() {
  local desc="$1"; shift
  if [ "$(json "$@")" != True ]; then
    echo "  FAIL $desc (see $ART/$1.body)" >&2
    return 1
  fi
  echo "  PASS $desc"
}

docker_ok() { command -v docker >/dev/null && docker info >/dev/null 2>&1; }

doctor() {
  echo "artifacts: $ART"
  echo "repo: $ROOT @ $(git rev-parse --short HEAD) ($(git rev-parse --abbrev-ref HEAD))"
  command -v java >/dev/null || { echo "  FAIL java not on PATH (JDK 21 needed; set JAVA_HOME and PATH)"; return 1; }
  local v; v="$(java -version 2>&1 | head -1)"; echo "java: $v"
  [[ "$v" =~ \"(2[1-9]|[3-9][0-9])[.\"] ]] && echo "  PASS JDK 21 or newer" || { echo "  FAIL JDK older than 21"; return 1; }
  for t in curl python3 ps; do command -v $t >/dev/null && echo "  PASS $t present" || { echo "  FAIL $t missing"; return 1; }; done
  docker_ok && echo "  PASS Docker daemon reachable (Testcontainers can run)" || echo "  WARN no Docker daemon: build will run local-test and skip PostgreSQL"
  if load_app; then echo "  PASS app from this run is up: pid $APP_PID at $(base)"; else echo "  INFO no app from this run is running"; fi
}

gradle_check() {
  local name="$1" setting; shift
  # Spring tests also inherit the shell environment. In particular a Hikari
  # JDBC URL can override even the datasource supplied by Testcontainers.
  for setting in "${!SPRING_@}"; do unset "$setting"; done
  unset JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS _JAVA_OPTIONS
  run "$name" ./gradlew --console=plain "$@" || FAILED=1
  expect "$name Gradle exit" "$ART/$name.exit" "^0$"
  expect "Gradle reported success for $name" "$ART/$name.stdout" "^BUILD SUCCESSFUL"
  # Plain task lines distinguish executed tests from UP-TO-DATE and FROM-CACHE.
  awk '/^> Task :dispatch-[^:]+:(test|checkRepo)( |$)/ && !seen[$0]++' "$ART/$name.stdout"
}

local_test() {
  gradle_check local-test :dispatch-core:test :dispatch-lint:check \
    :dispatch-postgres:test --tests '*H2*Test' --tests '*ClaimIndexMatchesClaimOrderTest' \
    :dispatch-api:test --tests '*ContractTest' --tests '*JobApiTest' --tests '*H2ConsoleOptInTest' \
    --tests 'dev.dispatch.api.config.*' --tests 'dev.dispatch.api.web.*'
}

build() {
  if docker_ok; then
    gradle_check build build
  else
    echo "  SKIP full build: PostgreSQL Testcontainers tests require Docker. Running local-test."
    echo "  Unverified on PostgreSQL: claim contention, recovery, store, schema and API tests."
    SKIPPED=1
    local_test
  fi
}

launch() {
  if load_app; then echo "  FAIL an app from this run is already up; run stop first"; FAILED=1; return 1; fi
  run bootjar ./gradlew -q :dispatch-api:bootJar || { echo "  FAIL bootJar failed"; FAILED=1; return 1; }
  local ver jar
  ver="$(sed -n 's/^ *version = "\(.*\)"/\1/p' build.gradle.kts | head -1)"
  jar="dispatch-api/build/libs/dispatch-api-$ver.jar"
  [ -f "$jar" ] || { echo "  FAIL bootJar output $jar not found (version '$ver' from build.gradle.kts)"; FAILED=1; return 1; }
  echo "$jar" > "$ART/app.jar"
  APP_PORT="$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1])')" || { FAILED=1; return 1; }
  APP_TOKEN="$(python3 -c 'import secrets; print(secrets.token_hex(16))')" || { FAILED=1; return 1; }
  echo "$APP_PORT" > "$ART/app.port"
  echo "$APP_TOKEN" > "$ART/app.token"
  # Only the packaged dev settings may select the datasource. Drop inherited
  # Spring, Hikari and JVM overrides and ignore external application files.
  env -i PATH="$PATH" HOME="$HOME" JAVA_HOME="${JAVA_HOME:-}" java -jar "$jar" \
    --dispatch.worker-id="verify-$APP_TOKEN" --server.port="$APP_PORT" --server.address=127.0.0.1 \
    --spring.config.location=classpath:/ --spring.profiles.active=dev > "$ART/app.log" 2>&1 &
  APP_PID=$!
  echo "$APP_PID" > "$ART/app.pid"
  STARTED=1
  local i
  for i in $(seq 1 120); do
    grep -q "Started JobQueueApplication" "$ART/app.log" 2>/dev/null && break
    kill -0 "$APP_PID" 2>/dev/null || break
    sleep 0.5
  done
  if grep -q "Started JobQueueApplication" "$ART/app.log" && http ready GET /stats 200 &&
      check_json "the responding worker belongs to this run" ready 'd["workerId"] == args[0]' "verify-$APP_TOKEN"; then
    echo "  PASS app ready at $(base) (pid $APP_PID, dev profile with H2, GET /stats 200)"
  else
    echo "  FAIL app not ready (see $ART/app.log)"; FAILED=1; stop; return 1
  fi
}

wait_for_job() {
  local name="$1" id="$2" state="$3" i current
  for i in $(seq 1 40); do
    http "$name" GET "/jobs/$id" 200 >/dev/null || return 1
    current="$(json "$name" 'd["state"]')" || return 1
    if [ "$current" = "$state" ]; then
      check_json "GET returned the same job on attempt 1" "$name" \
        'd["id"] == args[0] and d["attempt"] == 1' "$id" || return 1
      echo "  PASS job $id reached $state on attempt 1"
      return 0
    fi
    sleep 0.25
  done
  echo "  FAIL job $id ended in $current, expected $state (see $ART/$name.body)" >&2
  return 1
}

# AttemptRunner updates the counter after committing the outcome visible to GET.
wait_for_counter() {
  local name="$1" counter="$2" before="$3" increase="$4" i reached
  for i in $(seq 1 40); do
    http "$name" GET /stats 200 >/dev/null || return 1
    reached="$(json "$name" 'd["thisInstance"][args[0]] == int(args[1]) + int(args[2])' \
      "$counter" "$before" "$increase")" || return 1
    if [ "$reached" = True ]; then
      echo "  PASS $counter rose by $increase"
      return 0
    fi
    sleep 0.25
  done
  echo "  FAIL $counter expected $before + $increase (see $ART/$name.body)" >&2
  return 1
}

submit() {
  local id before
  http stats-before GET /stats 200 || return 1
  before="$(json stats-before 'd["thisInstance"]["succeeded"]')" || return 1
  http submit POST /jobs 201 '{"type":"resize-image","payload":{"url":"s3://bucket/cat.png","width":800}}' || return 1
  id="$(json submit 'd["id"]')" || return 1
  echo "$id" > "$ART/submit.id"
  wait_for_job submit-get "$id" COMPLETED || return 1
  echo COMPLETED > "$ART/submit.final-state"
  check_json "the submitted payload survived execution" submit-get \
    'd["payload"] == {"url":"s3://bucket/cat.png","width":800}' || return 1
  http unknown POST /jobs 422 '{"type":"no-such-type"}' || return 1
  http invalid POST /jobs 400 '{"payload":{}}' || return 1
  wait_for_counter stats succeeded "$before" 1
}

lifecycle() {
  [ -s "$ART/submit.id" ] || { echo "  FAIL run launch and submit first"; return 1; }
  local id before
  http dead-before GET /stats 200 || return 1
  before="$(json dead-before 'd["thisInstance"]["deadLettered"]')" || return 1
  http dead-submit POST /jobs 201 '{"type":"send-email","maxRetries":2,"payload":{"subject":"no recipient"}}' || return 1
  id="$(json dead-submit 'd["id"]')" || return 1
  wait_for_job dead-get "$id" DEAD || return 1
  check_json "the handler reported permanent failure" dead-get \
    'd["lastError"].startswith("PermanentJobFailureException:")' || return 1

  # Only the response snapshot is guaranteed to show PENDING before the next claim.
  http retry POST "/jobs/$id/retry" 200 || return 1
  check_json "the same job returned to PENDING on attempt 0" retry \
    'd["id"] == args[0] and d["state"] == "PENDING" and d["attempt"] == 0' "$id" || return 1
  check_json "the job has its full retry budget" retry \
    'd["maxRetries"] == d["retriesRemaining"] == 2' || return 1
  wait_for_job retry-get "$id" DEAD || return 1
  http retry-again POST "/jobs/$(cat "$ART/submit.id")/retry" 409 || return 1
  wait_for_counter retry-stats deadLettered "$before" 2 || return 1
  schedule_cancel
}

schedule_cancel() {
  local image email
  http sched POST /jobs 201 '{"type":"resize-image","scheduledAt":"2099-01-01T00:00:00Z"}' || return 1
  check_json "resize-image is SCHEDULED" sched 'd["state"] == "SCHEDULED"' || return 1
  image="$(json sched 'd["id"]')" || return 1
  http sched-email POST /jobs 201 '{"type":"send-email","scheduledAt":"2099-01-01T00:00:00Z"}' || return 1
  check_json "send-email is SCHEDULED" sched-email 'd["state"] == "SCHEDULED"' || return 1
  email="$(json sched-email 'd["id"]')" || return 1

  http scheduled GET '/jobs?status=SCHEDULED' 200 || return 1
  check_json "the scheduled list contains both jobs, newest first" scheduled \
    '[job["id"] for job in d] == args' "$email" "$image" || return 1
  http selected GET '/jobs?status=SCHEDULED&type=resize-image' 200 || return 1
  check_json "the type selection returns only the scheduled image" selected \
    '[job["id"] for job in d] == args' "$image" || return 1
  http page-one GET '/jobs?status=SCHEDULED&limit=1' 200 || return 1
  check_json "the first page contains only the newer job" page-one \
    '[job["id"] for job in d] == args' "$email" || return 1
  http page-two GET '/jobs?status=SCHEDULED&limit=1&offset=1' 200 || return 1
  check_json "the second page contains only the older job" page-two \
    '[job["id"] for job in d] == args' "$image" || return 1

  http cancel DELETE "/jobs/$image" 204 || return 1
  http cancel-get GET "/jobs/$image" 404 || return 1
  http cancel-email DELETE "/jobs/$email" 204 || return 1
  http cancel-email-get GET "/jobs/$email" 404 || return 1
  http remaining GET '/jobs?status=SCHEDULED' 200 || return 1
  check_json "the scheduled list is empty after cancellation" remaining 'd == []'
}

stop() {
  load_app || return 0
  kill "$APP_PID" 2>/dev/null
  local i; for i in $(seq 1 100); do owns_app || break; sleep 0.1; done
  if owns_app; then kill -9 "$APP_PID" 2>/dev/null; fi
  forget_app
  echo "  stopped pid $APP_PID"
}

cleanup() {
  stop
  echo "cleanup done; evidence kept in $ART"
}

STEP="${1:-}"
case "$STEP" in
  doctor) doctor || FAILED=1 ;;
  core-test) gradle_check core-test :dispatch-core:test ;;
  local-test) local_test ;;
  build) build ;;
  launch) launch ;;
  submit|lifecycle)
    if load_app; then "$STEP" || FAILED=1
    else echo "  FAIL no app owned by this run; run launch first"; FAILED=1; fi ;;
  stop) stop ;;
  cleanup) cleanup ;;
  all)
    trap 'if [ "$STARTED" = 1 ]; then cleanup; fi' EXIT
    if doctor; then
      build
      if launch; then
        if ! submit || ! lifecycle; then FAILED=1; fi
      fi
    else
      FAILED=1
      echo "  doctor failed: not driving this checkout"
    fi
    trap - EXIT
    if [ "$STARTED" = 1 ]; then cleanup; fi ;;
  *) usage ;;
esac
if [ "$SKIPPED" != 0 ]; then
  echo "  Rerun with Docker: VERIFY_STRICT=1 .agents/skills/verify-dispatch/scripts/verify.sh $STEP"
fi
if [ "$FAILED" != 0 ]; then
  echo "RESULT: FAIL ($STEP)"
  exit 1
elif [ "$SKIPPED" = 0 ]; then
  echo "RESULT: PASS ($STEP)"
elif [ "$VERIFY_STRICT" = 1 ]; then
  echo "RESULT: INCOMPLETE ($STEP): VERIFY_STRICT=1 requires PostgreSQL checks"
  exit 1
else
  echo "RESULT: PASS with SKIP ($STEP): skipped steps are unverified"
fi
