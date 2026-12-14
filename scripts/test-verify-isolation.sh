#!/usr/bin/env bash
# Only disposable H2 files and a child of this test stand in for outside resources.
set -euo pipefail
cd "$(dirname "$0")/.."
verify=.agents/skills/verify-dispatch/scripts/verify.sh
tmp=$(mktemp -d)
export DISPATCH_VERIFY_ARTIFACTS="$tmp/run"
other=
cleanup() {
    "$verify" stop
    if [[ -n $other ]]; then
        kill "$other" 2>/dev/null || true
        wait "$other" 2>/dev/null || true
    fi
    rm -rf "$tmp"
}
trap cleanup EXIT

SPRING_DATASOURCE_URL="jdbc:h2:file:$tmp/base" \
SPRING_DATASOURCE_HIKARI_JDBCURL="jdbc:h2:file:$tmp/pool" \
SPRING_DATASOURCE_HIKARI_JDBC_URL="jdbc:h2:file:$tmp/alternate" \
    "$verify" launch
"$verify" submit
grep -q 'jdbc:h2:mem:dispatch' "$tmp/run/app.log"
"$verify" stop
if compgen -G "$tmp/*.db" >/dev/null; then
    echo "The dev app wrote to an inherited database" >&2
    exit 1
fi

# Simulate PID reuse. Never send a request even if the old port now answers.
sleep 120 &
other=$!
stale_state() {
    echo "$other" > "$tmp/run/app.pid"
    echo 8080 > "$tmp/run/app.port"
    echo 0123456789abcdef0123456789abcdef > "$tmp/run/app.token"
}
cat > "$tmp/curl" <<'SH'
#!/bin/sh
touch "$DISPATCH_VERIFY_ARTIFACTS/contacted"
exit 1
SH
chmod +x "$tmp/curl"
for step in submit lifecycle; do
    stale_state
    echo 00000000-0000-0000-0000-000000000000 > "$tmp/run/submit.id"
    if PATH="$tmp:$PATH" "$verify" "$step" > "$tmp/$step.log" 2>&1; then exit 1; fi
    [[ ! -e $tmp/run/contacted && ! -e $tmp/run/app.port && ! -e $tmp/run/app.pid ]]
done
stale_state
"$verify" cleanup
kill -0 "$other"
[[ ! -e $tmp/run/app.pid && ! -e $tmp/run/app.port && ! -e $tmp/run/app.token ]]
echo "PASS inherited database settings and stale process state were ignored"
