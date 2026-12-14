#!/usr/bin/env bash
# Simulate Compose failures without starting a database.
set -euo pipefail
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
export TMPDIR="$tmp" PATH="$tmp:$PATH"
cat > "$tmp/docker" <<'SH'
#!/bin/sh
case "$*" in
    "context inspect "*) echo unix:///test.sock ;;
    *"up -d --wait postgres")
        if [ "${progress:-}" = yes ]; then echo starting >&2; read -r answer; fi
        exit "${up_status:-0}" ;;
    *"port postgres 5432") echo 127.0.0.1:12345 ;;
    *" logs "*" postgres")
        echo logs >> "$TMPDIR/events"
        echo "private diagnostic"
        if [ "${hang:-}" = yes ]; then sleep 30; fi
        exit "${logs_status:-0}" ;;
    *"down --volumes")
        echo down >> "$TMPDIR/events"
        exit "${down_status:-0}" ;;
esac
SH
chmod +x "$tmp/docker"

run() {
    local status=0
    : > "$tmp/events"
    "$(dirname "$0")/with-postgres.sh" sh -c "${3:-:}; exit $1" > "$tmp/output" 2>&1 || status=$?
    [[ $status == "$2" ]]
}

run 0 0
diff -u <(echo down) "$tmp/events"
[[ -z $(find "$tmp" -name 'dispatch-postgres-*.log') ]]

# The suite's redirected output may already exceed the database log limit.
run 42 42 'printf "%3000000s\n" x'
diff -u <(printf 'logs\ndown\n') "$tmp/events"
log=$(sed -n 's/^PostgreSQL log: //p' "$tmp/output")
grep -q 'private diagnostic' "$log"
if grep -q 'private diagnostic' "$tmp/output"; then exit 1; fi
python3 -c 'import os, sys; assert os.stat(sys.argv[1]).st_mode & 0o077 == 0' "$log"

up_status=31 logs_status=32 down_status=33 run 0 31
diff -u <(printf 'logs\ndown\n') "$tmp/events"
grep -q 'Failed to collect PostgreSQL logs' "$tmp/output"

# Close the output pipe during startup or just before the command exits.
: > "$tmp/events"
logs_status=32 python3 - "$(dirname "$0")/with-postgres.sh" <<'PY'
import os, subprocess, sys
for progress, first in [("no", b"DISPATCH_DB_URL="), ("yes", b"starting")]:
    with subprocess.Popen([sys.argv[1], "sh", "-c", "read answer; exit 42"],
                          env=dict(os.environ, progress=progress), stdin=subprocess.PIPE,
                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as p:
        assert p.stdout.readline().startswith(first)
        p.stdout.close()
        p.stdin.close()
        status = p.wait(timeout=10)
        assert status == 42, (progress, status)
PY
diff -u <(printf 'logs\ndown\nlogs\ndown\n') "$tmp/events"

hang=yes run 42 42
diff -u <(printf 'logs\ndown\n') "$tmp/events"
grep -q 'timed out' "$tmp/output"
