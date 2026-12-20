# The job lifecycle

Six states, with every legal move named as a constant of `Transition`
(`dispatch-core/src/main/java/dev/dispatch/core/job/Transition.java`) and validated on every
change. The database enforces the same set with a `CHECK` constraint, so a stray hand-written
`UPDATE` cannot invent a seventh state.

```mermaid
stateDiagram-v2
    [*] --> PENDING : submit(now)
    [*] --> SCHEDULED : submit(future)

    SCHEDULED --> PENDING : due (sweeper)
    PENDING --> RUNNING : claim
    RUNNING --> COMPLETED : success
    RUNNING --> FAILED : failure, retries left
    RUNNING --> DEAD : retries exhausted or permanent failure
    RUNNING --> PENDING : visibility timeout
    FAILED --> PENDING : backoff elapsed (sweeper)
    DEAD --> PENDING : manual retry

    COMPLETED --> [*]
```

The diagram is the whole of the `Transition` enum plus submission: every arrow is a move the
engine makes, and nothing else is legal. `LifecycleDocTest` fails when the arrows and the enum
disagree, and prints the block to paste. The only way into `DEAD` is from `RUNNING`, since only an
attempt can exhaust the retry budget or fail permanently. Cancellation deletes a `PENDING` or
`SCHEDULED` row outside the transition table. A future operator action
that needs a new transition adds a `Transition` constant together with the code path that performs it.

| State | Meaning |
| --- | --- |
| `PENDING` | Claimable right now (subject to `scheduled_at <= now`). |
| `SCHEDULED` | Submitted with a future `scheduledAt`; not yet attempted. |
| `RUNNING` | Claimed by a worker. Eligible for reclaim at `lockedUntil`. The handler may still be waiting to start. |
| `COMPLETED` | Finished successfully. Terminal. |
| `FAILED` | An attempt failed; a retry is pending once the backoff at `scheduledAt` elapses. |
| `DEAD` | Retries exhausted (including a last attempt whose worker vanished), or permanently failed. The dead-letter state; only a manual retry takes it back to `PENDING`. |

## Three distinctions worth remembering

These are what the six states are *for*:

- **`SCHEDULED` vs `FAILED`.** Both hold a future `scheduled_at` and both are invisible to
  claiming until it passes. `SCHEDULED` means "delayed, never attempted"; `FAILED` means
  "attempted, waiting out a backoff". Collapsing them would make `GET /stats` unable to
  distinguish a healthy backlog from a retry storm.
- **`FAILED` vs `DEAD`.** `FAILED` is transient. A sweeper will promote it. `DEAD` is the
  dead-letter state, and only an operator (`POST /jobs/{id}/retry`) gets a job out of it.
- **There is no `CANCELLED`.** Cancellation removes the row and prevents further claims.
  A `PENDING` job can have a history. A sweep can return it there after failure or expiry,
  and a manual retry resets its attempt count. An earlier handler may still be running.

`COMPLETED` is a one-way door. Re-running finished work is a new job, not a resurrection.

## Who moves jobs, and when

- **Submission** creates `PENDING` (due now) or `SCHEDULED` (future `scheduledAt`).
- **The dispatcher** moves `PENDING → RUNNING` by claiming, stamping `locked_by`,
  `locked_until` and a fresh `lease_id`.
- **The handler outcome** moves `RUNNING` to `COMPLETED`, `FAILED` (retries left, backoff
  scheduled), or `DEAD` (budget exhausted, or `PermanentJobFailureException`).
- **The maintenance sweeper**, on any instance, promotes due `SCHEDULED` and `FAILED` rows to
  `PENDING`, and returns `RUNNING` rows with expired leases to `PENDING`, or to `DEAD` when the
  lost attempt was the last the budget allowed ([crash recovery](reliability.md#visibility-timeout)).
- **Operators** move `DEAD → PENDING` with a fresh budget via the API: a manual retry. The
  attempt count starts again from 0, so the next claim is attempt 1 again, under a new lease id
  that keeps a stalled earlier attempt from recording over it.

Every one of these paths names its move as a `Transition` constant, which refuses any source
state that move does not name, so an illegal move throws rather than corrupting the record.
