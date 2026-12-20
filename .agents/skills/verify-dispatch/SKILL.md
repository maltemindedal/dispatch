---
name: verify-dispatch
description: Drive dispatch (durable Java job queue with a Spring Boot REST edge) the way an operator with curl does and capture proof. It runs the engine tests and the full Gradle build, launches its own app on a free loopback port, submits jobs, and follows them to COMPLETED and DEAD. It also covers retry, scheduling and cancellation. Use before claiming a dispatch change works.
---

# Verify dispatch

Run full verification from the repo root with JDK 21 on `PATH`, Git, Python 3, curl, ps and Docker.

```sh
VERIFY_STRICT=1 .agents/skills/verify-dispatch/scripts/verify.sh all
```

For a quick check without Docker, replace `all` with `core-test`. Strict mode requires
only the checks requested. Without Docker, `build` and `all` run `local-test` and print
the missing PostgreSQL coverage and a rerun command. Only `./gradlew build` with Docker
satisfies the pre-PR and CI gate.

Report failures and skips separately. Read the `RESULT` line and exit status.

| Result | Exit | Meaning |
| --- | --- | --- |
| `PASS` | 0 | All requested checks passed. |
| `PASS with SKIP` | 0 | Checks passed with a skip and `VERIFY_STRICT` unset or `0`. |
| `INCOMPLETE` | 1 | A required check was skipped with `VERIFY_STRICT=1`. |
| `FAIL` | 1 | A check failed, even if another was skipped. |

An unknown step or a `VERIFY_STRICT` value other than `0` or `1` exits 2.

## Launch

`verify.sh launch` runs `./gradlew :dispatch-api:bootJar`. It starts the jar with `--server.port=<free port> --server.address=127.0.0.1` with `--spring.profiles.active=dev`, which uses in-memory H2 and needs no Docker. The app is ready when `app.log` shows `Started JobQueueApplication` and `GET /stats` returns 200. The PID goes in `app.pid` and the port in `app.port`. Every launch has a fresh in-memory database, so runs never share state. Teardown is `verify.sh stop` (SIGTERM, which drives graceful shutdown).

The jar reads only packaged configuration in an isolated environment. Inherited Spring and Hikari datasource settings cannot redirect it. Gradle checks also clear `SPRING_*`, `JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS` and `_JAVA_OPTIONS` for the test run. PostgreSQL contention tests use private Testcontainers databases. The verifier leaves the shared Compose database alone.

## Doctor

`verify.sh doctor` creates the evidence directory. It requires JDK 21 or newer on `PATH`, plus `curl`, `python3` and `ps`. It warns when no Docker daemon answers `docker info`, and reports whether this run's app is up.

## Drive

- `core-test` runs `./gradlew :dispatch-core:test`, the engine tests, which need no Docker.
- `local-test` runs the core and lint tests, `checkRepo`, the H2 and claim index tests, and the Docker-free API tests. It needs no Docker.
- `build` runs the full `./gradlew build` gate with Docker.
- `submit` checks a single job end to end:
  - `POST /jobs` with `resize-image` returns 201, and polling `GET /jobs/{id}` sees `COMPLETED` on attempt 1 with the submitted payload.
  - An unknown type returns 422.
  - A body with no `type` returns 400.
  - `GET /stats` shows `thisInstance.succeeded` increase by one.
- `lifecycle` needs the completed job from `submit` in the same run.
  - A `send-email` job without `to` reaches `DEAD` on attempt 1. Manual retry returns the same ID in `PENDING` with attempt 0 and two retries available. It reaches `DEAD` again on attempt 1. The dead letter count rises by two.
  - Manual retry of the completed job returns 409.
  - Two future jobs appear in `GET /jobs` newest first. The script checks status, type and pagination, then cancels both and checks the individual 404s and empty scheduled list.
- `all` runs doctor, build (which includes core tests), launch, submit, lifecycle and cleanup. It stops after doctor if doctor fails.

Feature recipes are in [`features/README.md`](features/README.md).

## Evidence

Artifacts go to `$DISPATCH_VERIFY_ARTIFACTS`, default `/tmp/dispatch-verify/<run-id>`. For separate invocations, export a unique `DISPATCH_VERIFY_RUN` before launch and keep it through cleanup. Each invocation otherwise picks a new ID. Each request writes `<name>.cmd`, `<name>.stdout` (the HTTP status), `<name>.body` (the JSON), `.stderr` and `.exit`. The app log is `app.log`. Polling keeps the last response for each phase. Gradle task lines show `UP-TO-DATE` or `FROM-CACHE` when test results were reused.

## Cleanup

Before requests and signals the script checks that the live command for `app.pid` matches the random worker ID from `app.token` and the port in `app.port`. Cleanup and stale state detection clear these three files and `submit.id`. Logs, response bodies and Gradle outputs stay available.
