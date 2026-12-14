#!/usr/bin/env bash
# Run one command with a disposable database for the postgres profile.
set -euo pipefail
if (( $# == 0 )); then
    echo "Usage: $0 COMMAND [ARG...]" >&2
    exit 2
fi

# JVM properties take precedence over the profile's database URL.
for options in "${JAVA_TOOL_OPTIONS:-}" "${JDK_JAVA_OPTIONS:-}" "${_JAVA_OPTIONS:-}"; do
    case "$options" in
        *-Dspring.datasource.*|*-Dspring.application.json=*|*-Dspring.profiles.active=*|*-DDISPATCH_DB_*)
            echo "Remove conflicting Spring JVM options before using scratch PostgreSQL." >&2
            exit 2 ;;
    esac
done

# A remote daemon publishes its loopback port on a different machine.
endpoint=$(docker context inspect --format '{{.Endpoints.docker.Host}}')
if [[ $endpoint != unix:///* ]]; then
    echo "Scratch PostgreSQL requires a local Docker Unix socket." >&2
    exit 2
fi

root=$(cd "$(dirname "$0")/.." && pwd -P)
id=$(printf '%s\n' "$root" "$$" "$RANDOM" "$RANDOM" | git hash-object --stdin)
db=(docker --host "$endpoint" compose -p "dispatch-scratch-$id"
    -f "$root/docker-compose.yml" -f "$root/compose.scratch.yml")
child=

cleanup() {
    trap '' INT TERM
    if [[ -n $child ]]; then
        # Before setsid runs, only the child exists.
        kill -TERM -- "-$child" 2>/dev/null || kill -TERM "$child" 2>/dev/null || true
        # A shell can exit while its children still need the database to finish.
        # Give the whole group about two seconds before forcing it to stop.
        for i in {1..40}; do
            kill -0 -- "-$child" 2>/dev/null || break
            sleep 0.05
        done
        kill -KILL -- "-$child" 2>/dev/null || true
        wait "$child" 2>/dev/null || true
    fi
    "${db[@]}" down --volumes
}

trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
"${db[@]}" up -d --wait postgres
address=$("${db[@]}" port postgres 5432)
if [[ ! $address =~ ^127\.0\.0\.1:[1-9][0-9]*$ ]]; then
    echo "Unexpected scratch database address: $address" >&2
    exit 1
fi

# Clear inherited Spring overrides so the profile reads the scratch credentials.
unset SPRING_APPLICATION_JSON
for var in "${!SPRING_DATASOURCE_@}"; do
    unset "$var"
done
export SPRING_PROFILES_ACTIVE=postgres DISPATCH_STORE=jdbc
export DISPATCH_DB_URL="jdbc:postgresql://$address/dispatch"
export DISPATCH_DB_USER=dispatch DISPATCH_DB_PASSWORD=dispatch
# A local application.yml can replace the profile's DISPATCH_DB_URL placeholder.
export SPRING_DATASOURCE_URL=$DISPATCH_DB_URL SPRING_DATASOURCE_HIKARI_JDBCURL=$DISPATCH_DB_URL
export SPRING_DATASOURCE_USERNAME=$DISPATCH_DB_USER SPRING_DATASOURCE_PASSWORD=$DISPATCH_DB_PASSWORD
echo "DISPATCH_DB_URL=$DISPATCH_DB_URL" >&2

# Give the command and its descendants a group separate from the caller.
# Python provides setsid on macOS too. Keep stdin open for the command.
python3 -c '
import os, signal, sys
os.setsid()
signal.signal(signal.SIGPIPE, signal.SIG_DFL)
try:
    os.execvp(sys.argv[1], sys.argv[1:])
except OSError as error:
    print(error, file=sys.stderr)
    sys.exit(127 if isinstance(error, FileNotFoundError) else 126)
' "$@" <&0 &
child=$!
status=0
wait "$child" || status=$?
child=
exit "$status"
