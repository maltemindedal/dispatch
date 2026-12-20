#!/usr/bin/env bash
# Exercise the verifier's exit status without depending on the host's Docker daemon.
set -euo pipefail
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
git init -q "$tmp"
cp .agents/skills/verify-dispatch/scripts/verify.sh "$tmp/"
cd "$tmp"
export PATH="$tmp:$PATH" DISPATCH_VERIFY_ARTIFACTS="$tmp/run"
printf '#!/bin/sh\nexit 1\n' > docker
printf '#!/bin/sh\necho "BUILD SUCCESSFUL"\n' > gradlew
chmod +x docker gradlew

check() {
    local strict=$1 step=$2 expected=$3 result=$4 status=0
    VERIFY_STRICT="$strict" ./verify.sh "$step" > output || status=$?
    if [[ $status != "$expected" ]] || ! grep -Fq "RESULT: $result ($step)" output; then
        cat output >&2
        echo "Expected $result and exit $expected, got exit $status" >&2
        exit 1
    fi
}

check 1 build 1 INCOMPLETE
grep -Fq 'SKIP full build' output
grep -Fq 'Unverified on PostgreSQL: claim contention' output
grep -Fq 'VERIFY_STRICT=1 .agents/skills/verify-dispatch/scripts/verify.sh build' output
grep -Fq ':dispatch-core:test' run/local-test.cmd

check 0 build 0 'PASS with SKIP'
check 1 local-test 0 PASS
status=0
VERIFY_STRICT=yes ./verify.sh build > output || status=$?
[[ $status == 2 ]]
grep -Fq 'VERIFY_STRICT' output

printf '#!/bin/sh\nexit 1\n' > gradlew
check 0 build 1 FAIL
check 1 build 1 FAIL
grep -Fq 'FAIL local-test Gradle exit' output
echo "PASS verification coverage and exit status"
