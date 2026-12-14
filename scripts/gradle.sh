#!/usr/bin/env bash
# Gradle decides the worker count before it reads settings.gradle.kts.
set -euo pipefail
cd "$(dirname "$0")/.."

workers=${AGENT_TEST_WORKERS:-}
if [[ ${CI:-} == true || ! $workers =~ ^[1-9][0-9]*$ ]]; then
    exec ./gradlew "$@"
fi

# Leave explicit worker and JVM limits to Gradle.
home=${GRADLE_USER_HOME:-$HOME/.gradle}
previous=
for arg in "$@" "${GRADLE_OPTS:-}" "${JAVA_OPTS:-}" "${JAVA_TOOL_OPTIONS:-}" \
        "${JDK_JAVA_OPTIONS:-}" "${_JAVA_OPTIONS:-}"; do
    case "$previous" in
        -g|--gradle-user-home) home=$arg ;;
    esac
    case "$arg" in
        --max-workers|--max-workers=*|*org.gradle.workers.max=*|*ActiveProcessorCount=*|*gradle.user.home=*)
            exec ./gradlew "$@" ;;
        -g=*|--gradle-user-home=*) home=${arg#*=} ;;
        -g?*) home=${arg#-g} ;;
    esac
    previous=$arg
done
for file in gradle.properties "$home/gradle.properties"; do
    if [[ -f $file ]] && grep -Eq '^[[:space:]]*org\.gradle\.(workers\.max[[:space:]=:]|jvmargs.*ActiveProcessorCount=)' "$file"; then
        exec ./gradlew "$@"
    fi
done

# Prefer nproc where available. In a container getconf can count the whole host.
cpus=$(nproc 2>/dev/null || getconf _NPROCESSORS_ONLN || true)
if [ "$workers" -lt "$cpus" ] 2>/dev/null; then
    set -- "--max-workers=$workers" "$@"
fi
exec ./gradlew "$@"
