# Contributing

Everyone taking part in this project is expected to follow the
[code of conduct](CODE_OF_CONDUCT.md).

## Prerequisites

- **JDK 21** on your path for the verifier. The [foojay resolver](settings.gradle.kts) can fetch
  the build toolchain once a JVM starts Gradle.
- **Docker**, for the Testcontainers-based integration tests in `dispatch-postgres` and
  `dispatch-api`. The `dispatch-core` tests need no Docker at all.

## Build and test

For a complete local check, run this from the repository root with JDK 21, Python 3, curl,
ps and Docker available.

```sh
.agents/skills/verify-dispatch/scripts/verify.sh all
```

The [verifier](.agents/skills/verify-dispatch/SKILL.md) runs the build and drives a private
loopback H2 app through the REST API. Read the status and skip lines even on exit 0.
Without Docker it runs a subset and skips the full build. Report that gap in the PR.
The CI gate remains `./gradlew build` with Docker.

For focused work, use the Gradle wrapper directly.

```bash
./gradlew build                   # compile + every test in every module
./gradlew test                    # tests only
./gradlew :dispatch-core:test     # engine tests only, fast, no Docker
./gradlew :dispatch-api:bootRun   # H2, port 8080
```

The suite has a few hundred tests (run `./gradlew test` for the current count). The
timing-heavy tests use a controllable clock instead of sleeps, which keeps the suite fast and
avoids flaky timing.

### Check documentation inputs

The API test task tracks `docs/reference/configuration.md`. The core test task tracks
`docs/architecture/job-lifecycle.md`. When changing this wiring, check the warm build too.
In a disposable checkout, run the following command once, change only the documented
`concurrency` default to a wrong value, then run the same command again.

```sh
./gradlew :dispatch-api:test --tests '*ConfigurationDocTableTest'
```

The second run must fail and name the stale default. Restore the value and check that the
test passes. Using `--rerun-tasks` here would hide a missing input.

### Isolated PostgreSQL runs

For a fresh PostgreSQL instance, run a foreground command with
[`with-postgres.sh`](scripts/with-postgres.sh). This needs Python 3, a local Docker Unix socket
and Compose with `!override` support. Build the jar once, then start the app on a
free loopback port.

```bash
./gradlew :dispatch-api:bootJar
./scripts/with-postgres.sh java -jar dispatch-api/build/libs/dispatch-api-0.1.0-SNAPSHOT.jar \
    --server.address=127.0.0.1 --server.port=0
```

The script waits for PostgreSQL over TCP, selects the `postgres` profile and prints the
`DISPATCH_DB_URL` it gives the command. Each run has its own Compose project, loopback
port and volume. Keep the command in the foreground and leave the profile and datasource
settings to the script. On cancellation the command group has about two seconds
to finish before the script stops it. On exit, even on failure, the script
removes that project and its volume. The usual `docker compose up -d`
database and the Testcontainers tests are separate.

If startup or the command fails, the script tries to save the last 200 lines of
PostgreSQL logs before cleanup. It prints the private temporary file's path to
stderr. Collection stops after five seconds or 2 MiB. The script reports collection
errors and preserves the original exit status. Logs can contain SQL and job data.
Keep them private and delete them when you finish investigating. Successful runs
leave no log.

## Dependency updates

[`.github/dependabot.yml`](.github/dependabot.yml) proposes updates weekly for the GitHub
Actions (which are pinned to commit SHAs), the Gradle wrapper and version catalog, and the
PostgreSQL image in `docker-compose.yml`. Two things it cannot do for you: the PostgreSQL image
name is also written in two test files (`PostgresTestSupport` and `PostgresEndToEndTest`) and has
to move with the compose file, and framework major versions (Spring Boot) are ignored on purpose
because they are migrations.

## Upgrading Gradle

The wrapper pins the checksum of the Gradle distribution (`distributionSha256Sum` in
[`gradle/wrapper/gradle-wrapper.properties`](gradle/wrapper/gradle-wrapper.properties)), so a
download that does not match fails instead of running. That means the pin has to move with the
version. Take the checksum from <https://gradle.org/release-checksums/> and pass it:

```bash
./gradlew wrapper --gradle-version <version> --distribution-type bin \
    --gradle-distribution-sha256-sum <sha256 of gradle-<version>-bin.zip>
```

Only `gradle-wrapper.properties` should change; if the wrapper jar or scripts change too, look at
why before committing.

## Test architecture

These tests cover the main contracts and execution paths:

- **`JobStoreContract`** (`dispatch-core`, test fixtures): one suite of store-behaviour tests,
  run against all three stores: `InMemoryJobStoreTest`, `H2JdbcJobStoreTest`, and
  `PostgresJdbcJobStoreTest` all extend it. Every store must claim exclusively, order by priority
  then age, reject writes from a worker that lost its lease, and reclaim expired leases.
  The same suite checks that a failed scope rolls back inserts, updates and deletes. See the
  [known differences](docs/architecture/limitations.md#store-differences). Any new store adapter
  should run the contract first.
- **`LifecycleModel`** (core test fixtures) generates 30 histories per store through
  `JobStoreContract.lifecycleHistories`. It checks the stored state, attempt, payload and lease
  against a small reference model. When changing the lifecycle, update the expected behaviour
  from the contract. Keep the model independent of production transition and budget helpers.
  Run all three stores with Docker from the repo root.

  ```sh
  ./gradlew :dispatch-core:test --tests '*InMemoryJobStoreTest.lifecycleHistories' \
    :dispatch-postgres:test --tests '*JdbcJobStoreTest.lifecycleHistories'
  ```

- **`ConcurrentInstancesIntegrationTest`** (`dispatch-postgres`): two engine instances with
  separate connection pools against one containerised PostgreSQL, 300 jobs, asserting every job
  executed exactly once, that both instances did work, and that a job orphaned by a "crashed"
  instance is recovered by its peer. Two more tests use the same private container.
  `workerCrash` stops a child JVM inside its handler and opens a fresh pool to recover the job.
  `databaseSessionLost` ends a test database session before commit and checks rollback and
  connection replacement.
- **`PriorityOrderingTest`**, **`DispatchCycleTest`** (`dispatch-core`): never start a
  dispatcher. They call `JobQueue.dispatchOnce()`, which runs one claim-and-dispatch cycle on the
  calling thread and returns what it claimed, then `awaitCompletion` on that batch. Assertions land
  on returned values instead of on how fast a background thread got somewhere; the whole priority
  suite runs in about ten milliseconds with no polling and no timing to tune. Prefer this shape for
  anything about *what* the engine does, and leave a running dispatcher to tests about *how it
  runs*.
- **`RetryAndDeadLetterTest`**, **`VisibilityTimeoutTest`**, **`ScheduledJobTest`**
  (`dispatch-core`): use `MutableClock` (a test fixture), so "wait out the backoff" is an
  assignment rather than a `Thread.sleep`.
- **`GracefulShutdownTest`**: uses real wall-clock time because draining is the one case where
  actual elapsed time is the behaviour under test.
- **`JobSchemaTest`** (`dispatch-postgres`): races twelve threads through schema creation ten
  times over: the regression test for the
  [concurrent-bootstrap race](docs/architecture/reliability.md#schema-creation-is-a-race).
- **`JobApiTest`** / **`PostgresEndToEndTest`** (`dispatch-api`): test the HTTP endpoints against the
  in-memory store, and the full stack against containerised PostgreSQL.
- **`RestContractTest`** / **`StatsContractTest`** (`dispatch-api`): pin the wire contract byte for
  byte over real HTTP: exact JSON, status and content type of every success and error body. Where
  `JobApiTest` checks fields, these catch what an upgrade of Jackson, Spring or Tomcat can change
  without touching a field: key order, number formatting, escaping, omitted nulls. If you change a
  response on purpose, update the expected text here in the same commit; the placeholders (`<id>`,
  `<ts>`) stand for values the server generates.

## CI

[`.github/workflows/ci.yml`](.github/workflows/ci.yml) runs `./gradlew build` on every push
and pull request to `main`: Temurin JDK 21, Gradle wrapper validation, and Testcontainers
starting its own PostgreSQL on the runner's Docker daemon (no `services:` block). Test reports
are uploaded as an artifact on failure. A newer push to the same branch or PR cancels the
running build. The actions are pinned to full commit SHAs (the release is in a comment beside
each), so upgrading one is a deliberate edit.

## Module rules

The dependency arrow points inward only:

- `dispatch-core` depends on the JDK and SLF4J. No Spring, no JDBC, no JSON library. If a change
  to core needs one of those, the change belongs in another module. `module-info.java` in core
  requires only `org.slf4j`, so `javac` refuses `java.sql` there.
- `dispatch-postgres` depends on `dispatch-core` and JDBC. Still no Spring.
- `dispatch-api` is the only module that knows Spring exists.
- `dispatch-lint` depends on the JDK only and on no other module. It is a javac plugin on the
  annotation processor path of the three modules above, so it never reaches a runtime classpath.

Compiler warnings fail the build: it compiles with `-Xlint:all -Werror`, and the tree is at zero
warnings. Fix the cause rather than adding a `@SuppressWarnings`, unless the suppression is
genuinely the right answer for that line and says why.

Some repo rules are compile errors too. The `dispatch-lint` plugin runs inside every compile task
and reports a violation at its line, tagged with the rule, for example
`error: [inline-fqn] java.time.Instant is written inline. Add ...`. The message names the fix.
There is no suppression: a rule's exemptions live in its code, in
`dispatch-lint/src/main/java/dev/dispatch/lint/JavaRules.java`, each with a fixture test.

One rule looks across modules. `./gradlew check` fails on a non-private member of main or
testFixtures code that nothing in any module calls, for example
`error: [unused-surface] JobQueue.config() is public and nothing in any module calls it`. Add a
member in the same change as its first caller. A call from a test counts. `JobContext` is exempt
because handler authors call it, so its public methods and fields must match the table in
`docs/guides/writing-a-handler.md`.

## Focused builds and containers

Reuse the Gradle user home across host worktrees. Skip routine clean builds.
Use `--rerun-tasks` when fresh results matter. `./gradlew classes testClasses`
checks compilation and per-file lint without Docker.

In Docker, reuse a named volume only for sequential runs in the same checkout. Give concurrent
workers separate volumes because containers cannot coordinate Gradle's file locks reliably.
For a focused test, replace `classes testClasses` with a test task and filter such as
`:dispatch-core:test --tests '*PriorityOrderingTest'`.

```sh
cache=$(pwd -P | git hash-object --stdin) &&
docker run --rm -v "$PWD:/work" -w /work \
  -v "dispatch-gradle-$cache:/gradle" -e GRADLE_USER_HOME=/gradle \
  eclipse-temurin:21-jdk ./gradlew classes testClasses
```

- Running the build inside a container with the host's Docker socket mounted (Docker Desktop):
  set `TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal`, or those classes fail with
  `Could not connect to Ryuk`.
- After editing `.github/dependabot.yml` or `.github/workflows/ci.yml`, validate them, since CI
  does not: `uvx check-jsonschema --builtin-schema vendor.dependabot .github/dependabot.yml` and
  `uvx check-jsonschema --builtin-schema vendor.github-workflows .github/workflows/ci.yml`.
- In a CI log, find the failure with `> Task .* FAILED`. A green build also prints `FAILED` inside
  test names, such as `promotes FAILED jobs once their backoff elapses PASSED`.

## Extending dispatch-lint

- `dispatch-lint` holds every rule the build enforces, in one table, the `Rule` enum. Its error
  starts with the rule id in brackets and names the fix.
- A per-file Java rule is one `Rule` constant plus one visit method in `JavaRules`, with a test
  class like `InlineFqnTest`: a bad fixture, a good one, and one for each exemption. A whole-repo
  rule goes in `RepoCheck`, which the `:dispatch-lint:checkRepo` task runs as part of `check`.
  The text rules (a word or character in a tracked text file) live in `TextRules`, with one test
  class per rule. The task's inputs list every text file, so a text-only edit reruns it. The
  `template-residue` rule fails a bracketed NOTE, INSERT or DESCRIBE placeholder, or a TODO
  marked as a placeholder, left in a `.md` or `.yml` file, as the code of conduct once had.
- A rule lands with the fix for every violation it finds. There is no baseline file and no
  suppression comment: an exemption lives in the rule's code, with a test.
- The plugin cannot check `dispatch-lint` itself. Every other module gets it from the root
  `build.gradle.kts`, and each compile task writes an index of the sources the plugin saw. The
  `lint-ran` rule in `checkRepo` fails for a source file that no index names with its current
  content, so wiring that is lost cannot pass as a clean build. The index is
  `dispatch-lint.idx` in the task's generated sources directory, which every compile empties
  first. A compile without the plugin therefore leaves no index, even in a tree that was green.
- The index also lists each member a compile task declares (`D` lines, main and testFixtures only)
  and each member its code resolves to (`R` lines, every source set), keyed
  `owner#name(erased,parameter,types)`. `MemberIndex` writes them and holds the `unused-surface`
  exemptions. `RepoCheck` subtracts the `R` keys of all tasks from the `D` keys.
- `dispatch-lint/replay.sh <checkout>` runs the per-file rules over another checkout, such as the
  parent of a past fix commit, to show a rule catches the mistake it is for. It also runs the
  `checkRepo` rules there, except `lint-ran`. The text rules need a git working tree.
