# AGENTS.md

dispatch is a teaching build of a durable job queue: a plain-Java engine (`dispatch-core`), a JDBC
adapter that claims with `SELECT ... FOR UPDATE SKIP LOCKED` (`dispatch-postgres`), and a Spring
Boot HTTP edge (`dispatch-api`). A change usually has to protect exclusive claiming and lease
fencing under concurrency, the single home of every storage rule, the byte-exact REST contract,
and the inward-only module arrow.

## Verification

Run from the repo root with JDK 21 on `PATH`, Git, Python 3, curl and ps. For a quick check
without Docker, run `./gradlew :dispatch-core:test`. Full verification needs a running
Docker daemon for the PostgreSQL Testcontainers tests.

```sh
VERIFY_STRICT=1 .agents/skills/verify-dispatch/scripts/verify.sh all
```

This runs the **mandatory pre-PR and CI gate** (`./gradlew build` with Docker), then drives
the REST API against a private H2 app. Without Docker, the verifier still runs `local-test`
and the H2 app. PostgreSQL remains unverified. Strict mode exits nonzero with `INCOMPLETE`
for that skip. The default allows `PASS with SKIP`. Neither satisfies the gate.

Report failures and skips separately in the PR. Evidence goes to `/tmp/dispatch-verify/<run>/`.
See [verify-dispatch](.agents/skills/verify-dispatch/SKILL.md) for individual steps.

## Focused checks

While editing, choose the smallest check that covers the change. Reuse the Gradle user home
(`GRADLE_USER_HOME`, normally `~/.gradle`) across worktrees so the wrapper, dependencies and
build cache stay warm. Skip `clean` on routine runs.

- `./gradlew classes testClasses` compiles all source sets with the per-file lint rules. No Docker.
- One class: `./gradlew :dispatch-core:test --tests 'dev.dispatch.core.engine.PriorityOrderingTest'`
- One method: `./gradlew :dispatch-core:test --tests 'dev.dispatch.core.engine.RetryAndDeadLetterTest.retriesUntilSuccess'`
- `--tests` matches class and method names, and globs such as `'*RestContractTest'`, never the
  `@DisplayName` text the report prints: that gives "No tests found".
- `./gradlew :dispatch-core:test` runs all engine tests without Docker. The build cache can reuse
  unchanged test results. Reserve `--rerun-tasks` for checks that need a fresh run, such as a flake.

In Docker, reuse a named volume only for sequential runs in the same checkout. Give concurrent
workers separate volumes because containers cannot coordinate Gradle's file locks reliably.
For a focused test, replace `classes testClasses` with the test task and `--tests` selection above.

```sh
cache=$(pwd -P | git hash-object --stdin) &&
docker run --rm -v "$PWD:/work" -w /work \
  -v "dispatch-gradle-$cache:/gradle" -e GRADLE_USER_HOME=/gradle \
  eclipse-temurin:21-jdk ./gradlew classes testClasses
```

## Build requirements

The full build compiles with `-Xlint:all -Werror`, checks repo rules and runs every test in
every module.

- `checkRepo` needs Git and access to the checkout's Git metadata, including the main repo's
  Git directory for a linked worktree.
- The Testcontainers classes in `dispatch-postgres` and `dispatch-api` fail rather than skip
  without Docker. If you cannot run them, say so in the PR body.
- Running the build inside a container with the host's Docker socket mounted (Docker Desktop):
  set `TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal`, or those classes fail with
  `Could not connect to Ryuk`.
- After editing `.github/dependabot.yml` or `.github/workflows/ci.yml`, validate them, since CI
  does not: `uvx check-jsonschema --builtin-schema vendor.dependabot .github/dependabot.yml` and
  `uvx check-jsonschema --builtin-schema vendor.github-workflows .github/workflows/ci.yml`.
- In a CI log, find the failure with `> Task .* FAILED`. A green build also prints `FAILED` inside
  test names, such as `promotes FAILED jobs once their backoff elapses PASSED`.

## Conventions

### Module boundary and dependencies

- `dispatch-core` uses only the JDK and SLF4J, `dispatch-postgres` adds JDBC but no Spring, and
  only `dispatch-api` knows Spring. The classpath keeps Spring and Jackson out of core, and
  `dispatch-core/src/main/java/module-info.java` requires only `org.slf4j`, so `javac` refuses
  `java.sql` (and any other JDK module) in core main code with `package java.sql is not visible`.
  Keep JDBC in `dispatch-postgres`, behind the `JobRows` seam. A new package in core that another
  module uses needs an `exports` line in the descriptor. `InMemoryJobRows` is not exported: reach
  it through `JobStore.inMemory()`.
- With the descriptor, `-Xlint:all -Werror` flags `missing-explicit-ctor` on any public class in an
  exported package. Give it an explicit constructor with a one-line Javadoc, as `QueueMetrics` has.
- `dispatch-lint` uses only the JDK and no other module. It is build-time only: a javac plugin on
  the annotation processor path of the other three.
- A new dependency needs its case in the PR body: it has to replace hand-rolled code (PR #7 turned
  down Error Prone on this bar). No broker, queue or scheduling library in any module, and no
  Flyway before the next schema change (see the `jobs-schema.sql` gotcha).
- `.github/dependabot.yml` has no `cooldown` blocks on purpose, so Dependabot's default delay
  applies. PR #15 removed a self-invented 7-day rule. The `dependabot-cooldown` rule in `checkRepo`
  fails the build on a `cooldown` key there.

### Engine code

- Storage rules live once, in `JobStore` and `JobSelection`. `InMemoryJobRows` and `JdbcJobRows`
  only render a selection and write rows back. A new predicate or sort key goes in `JobSelection`
  (every order ends in the `ID` tiebreak), with its test in `JobStoreContract` so all three stores
  run it. Per-adapter copies had drifted apart before PR #6.
- Engine code reads time only from the injected `Clock`; `JobStore` methods take `now`. The
  `wall-clock` rule in `dispatch-lint` fails `Instant.now()`, `System.currentTimeMillis()` and
  `Clock.systemUTC()` in `dispatch-core` main. A constructor may default a `Clock` with
  `Clock.systemUTC()`, as `JobQueue` does.
- Guard shared state with `ReentrantLock` or `Semaphore`. Handlers run on virtual threads, and on
  this Java 21 toolchain `synchronized` pins them (JDK 24 fixed it). The `no-synchronized` rule in
  `dispatch-lint` makes a `synchronized` method or block in main code a compile error.
- Return refusals as values: `JobActionResult` (`Done`, `NotFound`, `WrongState`) for operator
  actions, `Optional.empty()` for a lost lease. Storage failures surface as `JobStoreException`.
- Add API, a state transition or a config key in the same change as the code path that uses it.
  Review has removed unused surface (`85fe8e0`) and speculative transitions (PR #11). The
  `unused-surface` rule in `checkRepo` fails a non-private method, constructor, field or enum
  constant in main or testFixtures code that no code in any module names. A use from a test
  counts, a call of an override counts for the declaration it overrides, and a `@MethodSource`
  counts for the factory it names. Exempt, since something other than a caller reaches them: an
  override, `main(String[])`, a member with a Spring, Jakarta, Jackson or JUnit annotation, a
  constructor of a Spring-annotated class, a record's canonical constructor and accessors, and
  every member of a `web.dto` record.
  Code that reads every constant of an enum uses each one: `values()`, `valueOf`, and
  `EnumSet.allOf`, `noneOf`, `range` or `complementOf`. So does a field or record component of the
  enum's type in a `@ConfigurationProperties` type or a `web.dto` type, where Spring or Jackson
  binds the constant by name.
- `JobContext` and `PermanentJobFailureException` are the handler API. Their callers are the
  handlers users write, so `unused-surface` exempts both types. In return the `handler-api` rule
  in `checkRepo` fails when the public methods and fields of `JobContext` and the table in
  `docs/guides/writing-a-handler.md` differ.
- Nothing publishes this code, so migrate the callers and delete the old API in the same change.
  The `no-deprecated` rule in `dispatch-lint` makes `@Deprecated` in main code a compile error.
  (`0f09dac` deprecated three unfenced overloads, and `80457fc` deleted them.)
- Reuse the existing helper (`registry.require`, `JobState.isCancellable`) instead of writing its
  body again: a repeat review finding.
- Import types instead of writing them fully qualified inline. The `inline-fqn` rule in
  `dispatch-lint` makes one a compile error that names the import, in `package-info.java` and
  `module-info.java` too. A qualified name stays legal only where the simple name already means
  another type. The rule asks javac what the simple name resolves to at that position.
- Spring Boot 4, Jackson 3 and Testcontainers 2 may postdate your training. Jackson lives in
  `tools.jackson.*` (`StringNode` replaced `TextNode`), Boot's test support is split into modules
  such as `spring-boot-resttestclient`, and the container class is
  `org.testcontainers.postgresql.PostgreSQLContainer`. Copy imports from an existing class in the
  module rather than from memory; versions are in `gradle/libs.versions.toml`.

### Repo rules in the build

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

### Tests

- Every test class and method carries a `@DisplayName` sentence. The `display-name` rule in
  `dispatch-lint` fails a `@Test`, `@ParameterizedTest` or `@RepeatedTest` method, and a concrete
  class that declares or inherits one, without it. A `name =` on `@ParameterizedTest` is extra, not
  a replacement. Abstract bases and classes without tests are exempt.
- Assert with AssertJ. The `junit-assert` rule in `dispatch-lint` makes a call to
  `org.junit.jupiter.api.Assertions` a compile error that names `assertThat` and
  `assertThatThrownBy`.
- Behaviour every store shares goes in `JobStoreContract` (`dispatch-core/src/testFixtures`).
  JDBC-only behaviour gets an abstract base with `H2*` and `Postgres*` subclasses, as
  `JdbcScopeAtomicityTest` does.
- `HostileInputPostgresTest` sends hostile values into every `SubmitJobRequest` component and every
  `@RequestParam` and `@PathVariable` of every `JobController` handler, found by reflection through
  Spring's merged mapping under the name Spring binds each by. It needs Docker. While one parameter
  gets a hostile value, every other required parameter gets a valid one, but only for the types
  `validValue` knows: a UUID path variable, a number, a boolean, an enum and a `String`. A new
  field, parameter or handler of those types is covered with no edit. A required parameter of any
  other type (an `Instant`, say) or a regex path template (`/{key:[a-z]+}`) makes every request a
  400 or 404, so the parameter beside it is never reached: teach `validValue` the type, or the
  test the template, in the same change. A new `@RequestBody` type fails the test until it is
  taught. Each request must not 5xx or name an internal class, and each 201 must read back with
  the payload it was sent. `RestContractTest` pins the response for numeric overflow in a payload
  and for parameter conversion errors. It also checks that `priority` and `maxRetries` reject
  strings and floating-point numbers.
- Test what the engine does through `JobQueue.dispatchOnce()` and the claim it returns, and pass
  time by advancing `MutableClock`. Virtual-thread start order says nothing about claim order:
  reading it that way caused both CI flakes so far. The `order-from-timing` rule in
  `dispatch-lint` fails a test method that calls `JobQueue.start()` and then makes an ordered
  AssertJ assertion (`containsExactly`, `startsWith` and the like) on a value that did not come from
  `dispatchOnce()`. It cannot see an order raced through a helper, so that stays a review point.
  Keep a running dispatcher and Awaitility for tests about how the engine runs.

### Prose, commits and PRs

- In code, docs, and commit messages, use claim, lease, sweep, dead letter, manual retry, and
  selection. The `vocabulary` rule in `checkRepo` holds the list of words to avoid for those
  names, and fails the build on one in any tracked text file, identifiers included. Its error says
  what to write instead. Using "lock" or "filter" for them stays a review point, since
  `ReentrantLock`, `JobFilter` and `locked_until` are real names.
- Write docs, Javadoc and comments in plain, short sentences with no em dashes: the owner removed
  all 216 in `ffca785`. The `em-dash` rule in `checkRepo` fails the build on U+2014 in any tracked or
  untracked-but-not-ignored `.md`, `.java`, `.yml`, `.yaml`, `.kts`, `.sql`, `.sh`, `.toml` or
  `.properties` file. A text file that is not UTF-8 fails the `not-utf8` rule.
- Commit subjects are imperative and sentence case, with no Conventional Commits prefix. The body
  explains why. A bug fix opens its body with `BUG FIX.`, lands with its regression test in the
  same commit, says the test was red before the fix, and gives the test count change
  (`325 -> 337 tests`). Docs the change touches go in the same commit.
- PR bodies follow `.github/pull_request_template.md` and say what was not verified locally and
  why.

## Gotchas

- Files that change together. Only some pairs have a test, so check the rest by hand:
  - Engine defaults: `QueueConfig.Builder` or `ExponentialBackoffRetryPolicy`,
    `dispatch-api/src/main/resources/application.yml` (its bound values override the engine's
    under Spring; `ApplicationYmlDefaultsTest` pins the two), and `docs/reference/configuration.md`
    (`ConfigurationDocTableTest` checks its key and default table against the bound
    `application.yml` keys).
  - Lifecycle: the `Transition` enum, the mermaid diagram in
    `docs/architecture/job-lifecycle.md`, and the `CHECK` list in
    `dispatch-postgres/src/main/resources/db/jobs-schema.sql`. The diagram is tested against the
    enum by `LifecycleDocTest`, which prints the block to paste, and the `CHECK` list by
    `JobSchemaTest`, which needs Docker.
  - REST responses: the expected text in `RestContractTest` and `StatsContractTest`, and
    `docs/reference/api.md`.
  - Claim order: `JobSelection.CLAIM_ORDER` and the `idx_jobs_claim` index in `jobs-schema.sql`.
    `ClaimIndexMatchesClaimOrderTest` checks them with no Docker. The index leaves out the trailing
    `ID` on purpose (`docs/architecture/limitations.md`).
  - Handler API: the public methods and fields of `JobContext` and the table in
    `docs/guides/writing-a-handler.md`. The `handler-api` rule in `checkRepo` checks the pair.
  - PostgreSQL image: `docker-compose.yml`, `PostgresTestSupport.java` and
    `PostgresEndToEndTest.java`. Dependabot bumps only the compose file.
- `jobs-schema.sql` is applied idempotently at startup with no migration tool, so
  `CREATE TABLE IF NOT EXISTS` never alters an existing table. The script now carries one
  additive, idempotent change for tables created before it,
  `ALTER TABLE jobs ADD COLUMN IF NOT EXISTS lease_id UUID`, kept out of the `CREATE TABLE` so
  every table gets the column from that one statement. `JobSchema` runs it only when the catalog
  says the column is missing, since `ADD COLUMN` takes an ACCESS EXCLUSIVE lock before it checks
  `IF NOT EXISTS`. The next schema change is the point to bring in a migration tool, not a second
  `ALTER`. `JobSchema.readStatements` drops
  whole-line `--` comments and splits on `;`, so a `;` inside a string literal or a trailing
  comment cuts a statement in two.
- H2 runs the same SQL with coarser locking: a contending reader gets an empty claim, not the next
  unlocked rows. A change to claiming, locking or the scope transaction is proven only by the
  PostgreSQL tests (`ConcurrentInstancesIntegrationTest`, `PostgresJdbcJobStoreTest`,
  `PostgresJdbcScopeAtomicityTest`).
- Comments beside version pins in the build files lag behind Dependabot bumps. Check what resolves
  with `./gradlew :dispatch-api:dependencies --configuration runtimeClasspath` instead.
- Concurrency invariants the design rests on. Run the guarding tests after touching one:

  | Invariant | Guarded by |
  | --- | --- |
  | `JobRows.inExclusiveScope` holds rows taken by `byId` and `matching` for update. Never base a write on `read`, `list` or `countsByState`. JDBC rolls back on any throw from the work, including `Error` | `JdbcScopeAtomicityTest` subclasses |
  | Outcome writes are fenced by the lease id, worker and attempt: `complete`, `fail` and `deadLetter` take the `Lease` on the claimed snapshot (`job.lease()`), so there is no unfenced form. Every lease gets a fresh id, since a manual retry resets the attempt | `StaleAttemptOutcomeTest`, `ManualRetryStaleOutcomeTest` |
  | Claim permits are conserved: reserve before claiming, return unused ones at once and owed ones in `finally`; claim only what there is room to run, since peers cannot claim a RUNNING job. Shutdown wakes manual callers waiting for capacity. Only jobs the executor accepted appear in `dispatched()` | `ClaimCapacityTest`, `WorkerPoolShutdownTest` |
  | The interrupt flag is cleared while an outcome is recorded, since JDBC on an interrupted thread fails | `InterruptedOutcomeTest` |
  | The dispatcher and sweeper survive any `Throwable` from the store and back off one interval of their own. `BackgroundLoop` is the one home of that catch, the backoff and the stop, so a new background thread runs on it instead of its own loop or a `ScheduledExecutorService`, which drops a task that throws. The first sweep waits one maintenance interval and `QueueMaintenance.close()` does not wait for the sweeper | `BackgroundLoopTest`, `BackgroundErrorResilienceTest`, `QueueMaintenanceTest`, `SweeperTimingTest` |
  | `WorkerPool` has one lifecycle fact, `state`. It moves only under the pool's `lifecycle` lock, in the same step as the executor and dispatcher it implies, so a `shutdown()` that lands inside `start()` or the first `dispatchOnce()` stops what they built. Ask `state` instead of adding a flag beside it | `WorkerPoolLifecycleRaceTest` |
  | `JobQueue` starts the pool before the sweeper; Spring starts the queue on `ApplicationReadyEvent` | `JobQueueLifecycleRaceTest`, `QueueStartupTest` |
  | On PostgreSQL, `Scope.matching` skips locked rows and `Scope.byId` waits for them, so an operator action answers about the real state | `ConcurrentInstancesIntegrationTest.claimSkipsWhileCancelWaits` |

## Agent skills

`.agents/skills/` holds only skills written for this repo. Claude Code reads skills only from
`.claude/skills/`, so each skill there is a relative symlink to its directory in `.agents/skills/`
(`.claude/skills/verify-dispatch` -> `../../.agents/skills/verify-dispatch`). A new skill needs
both: its directory in `.agents/skills/` and its link in `.claude/skills/`.

## Docs

When a doc and the code disagree, the code wins and the doc has the bug (`docs/README.md`).

- Before adding a test or a store adapter, or upgrading Gradle: `CONTRIBUTING.md`.
- Before changing claiming, leases, retry backoff, graceful shutdown or schema bootstrap:
  `docs/architecture/reliability.md`.
- Before "fixing" a gap such as the missing lease heartbeat or migration tool:
  `docs/architecture/limitations.md`, which lists the deliberate limitations in fix order.
- Before reconciling submit refusing an unknown job type with execution retrying one:
  `docs/adr/0001-unknown-job-type-policy.md`. Write a new ADR in `docs/adr/` only for a choice a
  reviewer would find surprising.
- Before adding a job type: `docs/guides/writing-a-handler.md`. A claim spends an attempt before
  execution. A handler can run zero or more times, so make external effects idempotent.
- Before treating missing auth or a duplicate run as a bug: the Scope section of `SECURITY.md`.
- To reproduce multi-instance claiming or crash recovery by hand:
  `docs/guides/running-multiple-instances.md`.
