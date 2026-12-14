#!/usr/bin/env bash
# Only the wrapper gets TERM. Its shell and the first command must both stop.
set -euo pipefail
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

# The command uses no database. Stand in for Compose so this runs without Docker.
cat > "$tmp/docker" <<'SH'
#!/bin/sh
case "$*" in
    "context inspect "*) echo unix:///test.sock ;;
    *"port postgres 5432") echo 127.0.0.1:12345 ;;
    *" logs "*" postgres") echo logs >> "$events"; echo "cancelled" ;;
    *"down --volumes") echo down >> "$events" ;;
esac
SH
chmod +x "$tmp/docker"
export events="$tmp/events"
cat > "$tmp/first" <<'PY'
import os, signal, sys, time

def flush(*args):
    time.sleep(0.4)
    with open(os.environ["events"], "a") as log:
        print("flushed", file=log)
    sys.exit(1)

signal.signal(signal.SIGTERM, flush)
with open(sys.argv[1], "w") as pid:
    print(os.getpid(), file=pid)
time.sleep(15)
PY
TMPDIR="$tmp" PATH="$tmp:$PATH" "$(dirname "$0")/with-postgres.sh" \
    sh -c 'python3 "$1/first" "$1/pid" && touch "$1/second"' test "$tmp" &
wrapper=$!
for i in {1..100}; do
    [[ -s $tmp/pid ]] && break
    sleep 0.05
done
first=$(cat "$tmp/pid")
kill -TERM "$wrapper"
status=0
wait "$wrapper" || status=$?
[[ $status == 143 && ! -e $tmp/second ]]
for i in {1..50}; do
    if ! kill -0 "$first" 2>/dev/null; then
        diff -u <(printf 'flushed\nlogs\ndown\n') "$events"
        exit 0
    fi
    sleep 0.02
done
echo "First command survived cancellation" >&2
kill "$first"
exit 1
