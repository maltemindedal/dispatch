# Reliability mechanics

This section explains what the queue guarantees, what it does not, and
the mechanisms behind both.

## Claiming, across several instances

The whole multi-instance story is one SQL statement, which `JdbcJobRows` renders from the
`JobSelection.CLAIMABLE` spec that `dispatch-core` owns:

```sql
SELECT ... FROM jobs
 WHERE state IN ('PENDING') AND scheduled_at <= ?
 ORDER BY priority DESC, scheduled_at, created_at, id
 LIMIT ?
 FOR UPDATE SKIP LOCKED
```

`FOR UPDATE` locks the returned rows until the transaction commits. On its own that would make
instances queue up behind each other. Instance B would *block* on the rows instance A holds.
`SKIP LOCKED` changes that to "pretend those rows aren't there", so B walks past A's rows and
takes the next ones down the ordering.

The selection and the update to `RUNNING` share a transaction. The database holds the row locks
until that transaction ends. The handler runs outside it. A later claim can take the same job
after a retry or reclaim.

The in-memory adapter holds a `ReentrantLock` across the scope. It keeps the original
snapshot of each ID it changes. If the scope throws, it restores those rows and removes
new ones before unlocking. Clearing the store touches every row.

Updates only change existing rows. The type, payload, priority, retry budget and creation
time stay as submitted, even when a sweep reads a snapshot without the payload.

Both adapters render the same `JobSelection`. They differ in rollback and contention. See
[store differences](limitations.md#store-differences).

## Time precision

All stores use whole microseconds. The engine rounds clock readings down for timestamps and
selection. It rounds requested schedules, lease deadlines and positive retry deadlines up.
If rounding would push an already due submission into the future, the engine uses the
current whole microsecond instead. A zero delay therefore needs no sweep.
Future deadlines never round down. A deadline can move later by up to
999 nanoseconds. The engine adds durations before rounding. Immediate submissions, manual
retries, reclaims and zero backoffs stay due at the current clock reading.

## Delivery and attempts

A successful submission creates a job. If the generated ID already exists, all stores
reject the insert and leave the existing job and any lease intact.

Each claim spends one attempt. A handler can run zero,
one or several times. Two failure windows explain why.

| When the worker stops | What the next sweep can do after expiry |
| --- | --- |
| After claim, before the handler starts | With `maxRetries=0`, send the job to `DEAD` without any handler call. |
| After sending an email, before recording success | With budget left, return the job to `PENDING`. A second attempt can send the same email. |

**Handlers must be idempotent.** A lease protects the job row. It cannot undo an external
action or prevent a stalled handler from continuing after another worker has claimed the job.

`JobStore` accepts an outcome only if the job is still `RUNNING` and the supplied `Lease`
matches the row's job ID, lease ID, worker and attempt. Every claim creates a fresh lease ID.

The deadline makes a lease eligible for reclaim. The outcome and the sweep both need the row
lock. If completion wins, it can succeed even after the deadline. If the sweep reclaims first,
the old outcome is refused and the worker counts a lost lease (`leasesLost` in `/stats`).
This also holds when the same worker claims the job again.

The attempt number alone would not be enough. A manual retry resets it, so after a stalled last
attempt is dead-lettered and an operator retries the job, the next claim can be the same worker's
attempt 1 again. Only the lease id tells the two leases apart, and it is what stops the stalled
attempt from completing the job, or dead-lettering it again, under the new claim. The worker and
attempt checks stay as well, for rolling deploys: an instance that predates lease ids claims
without writing `lease_id`, so a row it holds can still carry an earlier lease's id. For the same
reason, while such an instance still runs, two instances that share a worker id can still record
over each other's leases after a manual retry.

## Visibility timeout

Claiming sets `locked_until` to `now + visibilityTimeout`, [rounded up](#time-precision).
The timeout must be positive. Direct calls to `JobStore.claim` reject a zero or negative
timeout before spending an attempt.

If a worker is killed mid-job, the row stays in `RUNNING`. The maintenance sweeper on any
instance can reclaim it once the deadline passes.

The reclaimed attempt still counts against the retry budget. That is deliberate: a job that
reliably kills its worker would otherwise retry forever. So when the attempt that was lost was the
last one the budget allowed (`maxRetries + 1` attempts in all), the sweeper dead-letters the job
(`DEAD`, with an explanation in `lastError`) instead of returning it to `PENDING`. The same holds
for a handler that simply outruns the visibility timeout on its last attempt: with no heartbeat
(see [limitations](limitations.md)), the engine cannot tell it from a crash.

Set `visibility-timeout` comfortably above your slowest handler. Too short and healthy jobs get
run twice; too long and crash recovery crawls.

## Retries and backoff

The attempt counter is a signed 32-bit integer. The first claim uses one attempt, so a new
job can request at most 2,147,483,646 retries. Older rows keep their stored budget.
`Job.maxAttempts()` caps the total at 2,147,483,647 for both failures and expired leases.

On failure the attempt counter has already been incremented (that happened at claim time), so the
only decision left is whether any budget remains. If yes: `FAILED`, with `scheduled_at` set to
`now + backoff`. If no: `DEAD`. `JobStore.fail` makes that decision on the row it holds under the
lease, in the same step as the write, and asks the retry policy for a backoff only when a retry is
left, so a policy never has to answer for the attempt after the last. The rule lives in
`Job.attemptFailed`, next to
`Job.reclaimed`, which makes the same decision for an expired lease. A handler can also throw
`PermanentJobFailureException` to skip the budget entirely. A malformed payload does not get better
on the fourth attempt.

Retry delays must be nonnegative. A zero delay makes the retry due at the next sweep.
A fixed policy rejects a null or negative delay on construction. If a custom policy
returns either, the store rejects the write and leaves the lease intact. The worker
logs the failure and the sweep can reclaim the job after expiry. Delayed submissions and
retries share the same four-digit year range for `scheduledAt`. A backoff that exceeds
the last microsecond of year 9999 also leaves the lease intact.

The default policy uses this formula for exponential backoff with jitter.

```text
delay = min(base * multiplier^(attempt-1), maxDelay) * (1 - jitter + jitter * random[0,1))
```

`jitterFactor = 0` is pure exponential backoff, `1.0` is AWS-style full jitter, and the default
`0.5` keeps at least half the nominal delay. Jitter affects recovery time. Jobs usually fail in
batches because the same downstream service was down for all of them. Without
jitter that batch retries in lockstep forever and every retry wave arrives at the recovering
service simultaneously.

The policy rounds growth and jitter to the nearest nanosecond. A base delay of 500
microseconds with no jitter doubles to one millisecond on the second failure. A zero
base stays immediate. The store rounds the resulting [deadline](#time-precision) up
to a whole microsecond. The next sweep still determines when the job becomes claimable.

The knobs are in the [configuration reference](../reference/configuration.md#retry-settings-dispatchretry).

## Background waits

Only one caller can start a given maintenance sweeper at a time. Closing it signals
the loop to stop without waiting for a store call already in progress.

A local submission wakes an idle dispatcher. If the submission arrives during an empty
claim, the dispatcher checks again without waiting for the poll interval. A wait inside
the store cannot consume this signal.

Promotion and lease recovery commit separately. Each batch that makes work claimable
wakes the dispatcher. A failed reclaim cannot undo a promotion. If promotion reports
a storage failure, the sweeper still tries to reclaim expired leases unless interrupted.
The sweep reports the first storage failure and attaches a second as a suppressed exception.

After a failed cycle, the dispatcher waits one poll interval and the sweeper waits one
maintenance interval. Submissions cannot shorten that backoff. Shutdown interrupts both
kinds of wait.

## Graceful shutdown

The shutdown sequence on `SIGTERM` or `JobQueue.close()` has three steps:

1. Stop claiming. Interrupt the dispatcher and wake manual callers waiting for capacity.
   A caller stopped while waiting returns an empty cycle with a zero claim budget.
2. Let in-flight handlers finish, up to `shutdown-drain-timeout`.
3. Interrupt whatever is still running past the deadline.

Both `JobQueue.shutdown` and `WorkerPool.shutdown` reject a null or negative duration
before stopping any work. A zero duration skips the wait for handlers to finish.

Batch and shutdown waits keep sub-millisecond precision. Durations beyond the nanosecond
range of a Java `long` use the longest representable wait (about 292 years).

Interruption is cooperative. A handler that throws `InterruptedException` follows the normal
failure path. A job claimed during shutdown can also miss dispatch if the executor rejects it.
The claim counts in `claimed`. Only jobs the executor accepted appear in
`DispatchResult.dispatched()`. The sweep can reclaim a rejected job on expiry, subject to
the same budget as any other claim.

Under Spring, `server.shutdown: graceful` drains HTTP first, then the `JobQueue` bean is
destroyed and drains the workers. A real `SIGTERM` under load logs it plainly:

```text
GracefulShutdown : Commencing graceful shutdown. Waiting for active requests to complete
WorkerPool       : Worker pool worker-e59ff4c1 shutting down: no longer claiming,
                   draining 8 in-flight job(s), deadline PT30S
WorkerPool       : Worker pool worker-e59ff4c1 stopped (clean drain: true)
```

## Schema creation is a race

`IF NOT EXISTS` does not fix the race. It looks safe, but it is not:
PostgreSQL's `CREATE TABLE IF NOT EXISTS` is not atomic against concurrent DDL. Two instances
starting together both find the table missing, both create it, and the loser dies at startup with
a unique violation on the `pg_type` catalog, not with anything as readable as "table already
exists".

Two replicas rolling out simultaneously is the normal case, so `JobSchema` treats already-exists
errors (a small set of SQL states, including that catalog-level unique violation) as success and
then verifies the table has every column `JdbcJobRows` uses. `JobSchemaTest` reproduces the race
directly: ten rounds of twelve threads racing from an empty schema, which fails on the first round
without that handling.

The script also carries one additive change, `ALTER TABLE jobs ADD COLUMN IF NOT EXISTS lease_id`,
for tables created before the column existed. `ADD COLUMN` takes an ACCESS EXCLUSIVE lock before it
checks `IF NOT EXISTS`, so `JobSchema` looks the column up in the catalog first, which locks
nothing, and runs the statement only when the column is missing. A normal startup therefore never
waits behind an open transaction on `jobs`, such as a backup. Two instances that both find the
column missing are safe too: PostgreSQL checks again under the lock, so the second waits, then
skips. `JobSchemaTest` covers both: twelve instances upgrading one table at once, and a restart
with a one-second `lock_timeout` while a reader holds the table open.

## Ordering

Claims use `priority DESC, scheduled_at, created_at, id`. All three stores compare the
UUID bytes as unsigned values. Listings use descending ID to break creation time ties.
The [claim index](../../dispatch-postgres/src/main/resources/db/jobs-schema.sql) covers the state
and all but the final ID. The planner can still choose a sort. See
[known limitations](limitations.md). Ordering applies to available rows within a selection.
Handlers can start and finish in a different order. A steady stream of higher priority work
can starve lower priorities.
