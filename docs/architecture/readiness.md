# Engineering readiness

Assessment of `05b6454`. dispatch is a teaching queue. Use synthetic jobs on loopback.
The [reliability guide](reliability.md) describes today's behaviour. The sections below
distinguish completed fixes from proposed checks. No production service level, data
classification or tenant model has been agreed.

## Keep the current architecture

Keep one application and one PostgreSQL database. The Java 21 engine makes claims, retries
and lease checks visible to a reader. JDBC keeps the transaction boundary explicit. Spring
belongs at the HTTP edge. A broker would take over the behaviour the project teaches.

Use H2 for local HTTP work and PostgreSQL for contention and recovery. Keep the queue rules in
`JobStore` and `JobSelection`. Changes to shared behaviour belong in `JobStoreContract` before
either adapter changes. See the [module diagram](overview.md) and
[store differences](limitations.md#store-differences).

## JDBC rollback safety

At the assessed revision, a failed rollback followed by restoring auto-commit could
[commit the open transaction](https://docs.oracle.com/en/java/javase/21/docs/api/java.sql/java/sql/Connection.html#setAutoCommit(boolean)).
A second connection saw the failed insert on PostgreSQL 17.12 and H2 2.5.252.

`JdbcJobRows` now restores auto-commit only after commit or rollback succeeds. When rollback
fails, it requests a JDBC abort and closes the handle. The original failure retains
distinct cleanup errors. If rollback repeats the original exception instance, the adapter
still requests abort. Driver support for abort varies. The H2 driver used here ignores it, so
Hikari's rollback on close matters. Test this path before changing drivers or pools.

`JdbcScopeAtomicityTest.failedRollbackDoesNotCommit` checks from a second connection that
the failed insert is absent, then inserts the same job successfully. Keep a lost commit
response separate. A transaction may already have committed when its response is lost.
A client that repeats a submission can create a second job.

## HTTP access

The HTTP server now defaults to loopback in both profiles. `H2ConsoleOptInTest` checks the
running connector even with the console enabled. See [configuration](../reference/configuration.md#application-level-settings)
before changing the listening address.

The assessed jar included Tomcat 11.0.29. The updated Spring Boot platform supplies
[Tomcat 11.0.30](https://tomcat.apache.org/security-11.html) without separate constraints.
Check the runtime classpath and packaged jars against advisories on each upgrade.

The API rejects floating-point overflow in payloads and names the public parameter on
conversion errors. `HostileInputPostgresTest` checks these cases without exceptions.
See [payload limits](../reference/api.md#post-jobs).

## Time precision

All three stores use whole microseconds. The shared contract checks schedule, lease and retry
boundaries, including a sweep one nanosecond early. See [timing](reliability.md#time-precision).

## Dead-letter accounting

`StatsContractTest` checks that the instance reclaiming a final lease counts both the
reclaim and the dead letter once. A late worker result cannot add a second dead letter.
See [stats](../reference/api.md#get-stats).

## Failure windows

`JobStoreContract` exercises both orders of a late outcome and a sweep on all three stores.
The tests use a controlled clock and the lease from the claim.

- Completion after the deadline succeeds if it wins the race with the sweep.
- A sweep that wins on the last attempt moves the job to `DEAD`. Late completion fails.
- With budget left, reclaim returns the job to `PENDING`. After cancellation no outcome
  from the old worker can recreate it.
- After a manual retry, the same worker can claim attempt 1 again. The old lease fails
  every outcome write.

`ConcurrentInstancesIntegrationTest` also stops a separate worker JVM inside a handler.
After opening a new pool it checks that the committed claim survives, a sweep waits for
expiry and the old lease cannot complete the next attempt. A separate test disconnects
a PostgreSQL session after an insert and before commit. The pool must recover and the
row must be absent. Neither test simulates losing the database or restoring a backup.

The shared contract runs `LifecycleModel` against each store. Its 30 histories combine zero
or one retry, three first outcomes and five choices for the next attempt, including cancellation.
Each starts with a delayed submission. The model checks stored state and lease ownership after
each transition. In an isolated copy, removing the lease ID check let an old worker complete
a manually retried job. The model detected that change.

These are sequential model-based tests. They do not prove atomicity or guarantee progress.
Recovery requires successful sweeps, available
workers and advancing clocks. Higher priorities can delay other work indefinitely.

For parallel changes, isolate checkouts and databases. Agree on one editor for shared
contracts. Review changes to CI, lint exemptions, expected responses and test exclusions
separately from implementation details. Use the [verification entry point](../../CONTRIBUTING.md#build-and-test).
Run fresh contention and recovery tests when changing claims or leases.

## Before shared or consequential use

These are proposed release conditions. A passing build alone cannot establish them.

- **Access.** Identify who can submit each type, read payloads, retry, cancel and inspect
  stats. Authenticate callers and test denials. The current table has no owner field.
  Use separate databases for separate trust domains until every operation can enforce scope.
- **External effects.** Give retried submissions a durable producer-scoped key. Test a lost
  response and concurrent duplicates. Pass a stable operation ID to the receiver and test
  a crash between its action and the outcome write. Reconcile uncertain effects before replay.
- **Capacity.** Set budgets for traffic, retries, handler duration and queue age. Exercise
  [large payloads](limitations.md#payload-size-and-memory), a promotion burst and a slow
  database. Watch pool waits, oldest due jobs, lost leases and failed outcome writes.
- **Data.** Decide which data may enter jobs, errors, logs and backups. Establish jurisdictions,
  retention, access reviews and incident ownership. Protect secrets and transport. Keep a
  separate audit record of operator actions if they must survive cancellation.
- **Recovery.** Set acceptable data loss and downtime. Restore into an isolated database with
  workers stopped. Reconcile downstream effects and deletions before starting the application.
  It begins claiming on `ApplicationReadyEvent`.
- **Schema and release.** At the next schema change, replace the startup script with versioned
  migrations. Test upgrades from existing tables, mixed versions and recovery. Separate migration
  privileges from runtime access. Check the actual release artifact, dependencies and notices.

Defer lease renewal until handler durations justify it. It cannot prevent duplicate external
effects. Add a separate worker process only if resource limits or privileges need to differ.
