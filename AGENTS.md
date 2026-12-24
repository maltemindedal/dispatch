# Dispatch

## Verification

- Use JDK 21 from the root. For engine edits run `./gradlew :dispatch-core:test`.
  Filter with `--tests` using class or method names. Display names do not match.
- Before a PR start Docker and run
  `VERIFY_STRICT=1 .agents/skills/verify-dispatch/scripts/verify.sh all`.
  It clears inherited Spring settings that could redirect database tests.
- Without Docker the verifier runs a subset and the H2 app. H2 handles
  contention differently. Only PostgreSQL tests prove claim and lock behavior.
  A skip leaves the gate incomplete. Report skips and failures separately.
- Linked worktrees need the main Git directory visible to `checkRepo`.
  See [build notes](CONTRIBUTING.md#focused-builds-and-containers) for
  containers, workflow validation and lint development.

## Before changing the engine

Read [reliability](docs/architecture/reliability.md) for claiming, retries,
shutdown or schema changes and [limitations](docs/architecture/limitations.md)
for deliberate gaps. Keep these properties when refactoring.

- Keep rules in `JobStore` and `JobSelection`. Adapters only render selections
  and write rows. End every order in `ID`. Keep `CLAIM_ORDER` and `idx_jobs_claim`
  aligned. The index deliberately omits the final ID.
- Write only from `byId` or `matching` under `JobRows.inExclusiveScope`.
  On PostgreSQL the former waits for locked rows, the latter skips them.
  Roll back on any throw, including `Error`.
- Record outcomes with the claimed snapshot's `Lease`. Fence on lease id,
  worker and attempt. Manual retry resets the attempt, so every lease needs
  a fresh id. Clear the interrupt flag while recording a JDBC outcome.
- Reserve capacity before claiming. Return unused permits immediately and
  owed ones in `finally`. Count only accepted jobs. Wake blocked callers on
  shutdown. Change `WorkerPool.state` with the executor and dispatcher
  under the lifecycle lock. Start the pool before the sweeper.
- Use `BackgroundLoop` for store failures and backoff. Delay the first sweep
  one interval. Closing maintenance does not wait for the sweeper.
- Use the injected clock. Test claim order via `dispatchOnce()` and
  `MutableClock`. Thread start order can differ. Shared behavior belongs
  in `JobStoreContract`, JDBC behavior in paired H2 and PostgreSQL subclasses.
- A claim spends an attempt before execution. Make handler effects idempotent.
  See [writing a handler](docs/guides/writing-a-handler.md) and
  [unknown job types](docs/adr/0001-unknown-job-type-policy.md).

## Changes that travel together

- Keep JDBC behind `JobRows` in `dispatch-postgres` and Spring in `dispatch-api`.
  Export shared core packages in `module-info.java`. Use `JobStore.inMemory()`.
  Replace old APIs and migrate callers together. Justify dependencies by the
  code they replace. No broker, queue or scheduling library.
- A new schema change needs migration tooling. Existing databases ignore
  edits to `CREATE TABLE IF NOT EXISTS`. The startup parser splits even
  quoted semicolons. Keep the PostgreSQL image aligned in compose,
  `PostgresTestSupport` and `PostgresEndToEndTest`.
- Pair lifecycle changes with the diagram and SQL constraint, engine defaults
  with `application.yml` and configuration docs, and REST responses with
  both contract tests and the API reference. Extend `HostileInputPostgresTest`
  for new body types, regex paths or required types unknown to `validValue`.
  Otherwise a neighboring parameter may never be exercised.
- Keep repo skills in `.agents/skills/` with relative links in `.claude/skills/`.
  Use the PR template. Write imperative sentence-case subjects without a type
  prefix. Explain why. Start a bug fix body with `BUG FIX.`, report the test
  count change and confirm the regression failed before the fix. Include the
  test and affected docs in that commit.
