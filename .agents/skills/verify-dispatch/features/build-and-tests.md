# Build and tests

Choose the smallest check that covers the change. Before a PR, run the full build with Docker.

## Sub-features

- `core-test` runs the engine tests.
- `local-test` adds lint, repo rules, H2 store and transaction tests, claim index checks, and API tests including the HTTP contracts.
- `build` runs every module with Docker. Testcontainers creates private PostgreSQL databases. In `ConcurrentInstancesIntegrationTest`, a peer claims the next row while a claim is open. Cancellation waits and then sees `RUNNING`.

## How to get to it (user POV)

- Run `./gradlew :dispatch-core:test` or `./gradlew build` at the repo root.

## Driving it with verify.sh

Run `verify.sh doctor`, then `verify.sh core-test`, `verify.sh local-test` or `verify.sh build`.
Use `VERIFY_STRICT=1` with `build` or `all` to reject a skipped full build. See the
[exit statuses](../SKILL.md#verify-dispatch). Run `scripts/test-verify-coverage.sh` to
check the fallback and failure results without Docker or Gradle.
Keep the selections in `local_test` in sync when adding test classes.

## Gotchas

- `FROM-CACHE` and `UP-TO-DATE` both mean reused results. For a fresh contention check run `./gradlew :dispatch-postgres:test --tests '*ConcurrentInstancesIntegrationTest.claimSkipsWhileCancelWaits' --rerun`.
- The REST and request limit contracts use a test clock between the 2026 and 2027 fixtures. The listing test advances it between submissions so creation times differ.
- In a log, find failures with `> Task .* FAILED`. Test names contain `FAILED` on green runs.
