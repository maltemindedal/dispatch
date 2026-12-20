# Engineering readiness

Assessment of `05b6454`. dispatch is a teaching queue. Use synthetic jobs on loopback.
The [reliability guide](reliability.md) describes today's behaviour. The changes below are
proposals. No production service level, data classification or tenant model has been agreed.

## Keep the current architecture

Keep one application and one PostgreSQL database. The Java 21 engine makes claims, retries
and lease checks visible to a reader. JDBC keeps the transaction boundary explicit. Spring
belongs at the HTTP edge. A broker would take over the behaviour the project teaches.

Use H2 for local HTTP work and PostgreSQL for contention and recovery. Keep the queue rules in
`JobStore` and `JobSelection`. Changes to shared behaviour belong in `JobStoreContract` before
either adapter changes. See the [module diagram](overview.md) and
[store differences](limitations.md#store-differences).

## First fix

**High priority. A failed JDBC scope can leave committed work if rollback itself fails.**
The assessment reproduced this on PostgreSQL 17.12 and H2 2.5.252. The ordinary rollback
control left no visible row. With the injected failure, a second connection saw one row.

1. Extend `JdbcScopeAtomicityTest.failedRollbackKeepsTheOriginalFailure`. Keep a second
   connection open. Insert a job in the scope, throw from the callback and make rollback
   throw before it reaches the driver. Keep the connection otherwise usable.
2. Assert that the reader cannot find the job. The current test checks only the exceptions.
   Restoring auto-commit on an open transaction can
   [commit it](https://docs.oracle.com/en/java/javase/21/docs/api/java.sql/java/sql/Connection.html#setAutoCommit(boolean)).
3. Discard the suspect connection without enabling auto-commit. Preserve the original
   exception and suppressed failures. Test both databases and a subsequent pool checkout.
4. Exercise the same failure through a scheduled `POST /jobs` with test-only fault injection.
   Expect the generic store error, no visible row and a healthy subsequent submission.
   Read back and cancel that second job.

Keep a lost commit response separate. The transaction may already have committed.
A client that repeats a submission can create a second job.

## Next checks for contributors

| Priority | Risk | Proposed acceptance check |
| --- | --- | --- |
| High | Local API exposure | Make loopback the default and test the listening address. Until then use the [quick start](../../README.md#quick-start) flags. |
| High | Outdated packaged dependencies | Review the runtime classpath and packaged jars against upstream advisories. The assessed jar included Tomcat 11.0.29. Check [Apache's affected ranges](https://tomcat.apache.org/security-11.html) and run the HTTP contract tests after patching. |
| Medium | Store disagreement | Pin UUID ordering across the sign boundary. Decide how to round or reject sub-microsecond schedules and test all stores. |
| Medium | HTTP fidelity | Reject unsupported numbers or preserve their values. Replace internal enum names with public errors. Remove the corresponding exceptions in `HostileInputPostgresTest`. |
| Medium | Misleading counters | Cover a last lease expiry in `StatsContractTest`. Decide whether `deadLettered` should include it. |
| Medium | Cached documentation tests | Declare the configuration reference as an API test input, as core does for the lifecycle diagram. A stale default alone should fail a warm build. |

### Exercise the failure windows

Use `MutableClock`, deterministic IDs and `dispatchOnce()` to control a claim. Compare state,
attempt and lease identity after each step. Test both orders of a late outcome and a sweep.
Keep these examples in the shared store tests.

- Claim with no retries, lose the worker before invocation and sweep at expiry. Expect `DEAD`.
- Reclaim an expired attempt with budget left, cancel the pending job and try to record the
  old result. Expect the row to stay absent.
- Sweep a last attempt to `DEAD`, manually retry and claim again with the same worker.
  The attempt number can repeat. The old lease must fail every outcome write.

A bounded model of one job with zero or one retry and one manual retry found a stale
completion when the lease ID check was removed. It assumed atomic row actions. It cannot
establish JDBC atomicity or guarantee progress. Recovery requires successful sweeps, available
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
