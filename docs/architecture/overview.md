# Architecture overview

dispatch has three runtime modules with a strict dependency direction, a small set of long-lived
components inside the engine, and separate roles for platform and virtual threads.

## Modules

| Module | Depends on | What lives there |
| --- | --- | --- |
| `dispatch-core` | JDK + SLF4J | The engine. Domain model, state machine, handler registry, retry policy, `JobStore` and the `JobRows` seam beneath it, in-memory rows, virtual-thread worker pool, maintenance sweeper. No Spring, no JDBC. |
| `dispatch-postgres` | `dispatch-core` | `JdbcJobRows`, the same engine backed by PostgreSQL or H2 and using `SELECT ... FOR UPDATE SKIP LOCKED`. Still no Spring. |
| `dispatch-api` | both | Spring Boot: REST controllers, configuration properties, profile wiring. |

Dependencies point inward. The core module descriptor requires only SLF4J, so
`javac` rejects JDBC and Spring imports there. The [JobQueue example](../../dispatch-core/src/main/java/dev/dispatch/core/engine/JobQueue.java)
runs one batch in plain Java. It waits for the worker and reads the stored result before
closing. Calling `close()` stops new claims, so pending work can remain in the queue.

## Components and data flow

```mermaid
flowchart LR
    client([HTTP client])

    subgraph api [dispatch-api]
        controllers["JobController / StatsController"]
        codec[PayloadCodec]
    end

    subgraph core [dispatch-core]
        queue[JobQueue]
        pool["WorkerPool<br/>1 dispatcher thread<br/>N virtual threads"]
        sweeper[QueueMaintenance]
        registry[JobHandlerRegistry]
        handlers["JobHandlers"]
    end

    subgraph storage [store]
        jobstore["JobStore<br/>(InMemoryJobRows | JdbcJobRows)"]
        db[("PostgreSQL / H2")]
    end

    client --> controllers --> codec --> queue
    queue --> jobstore
    pool -- "claim / record result" --> jobstore
    sweeper -- "promote due, reclaim leases" --> jobstore
    pool --> registry --> handlers
    jobstore --- db
```

- **`JobQueue`** is the engine's entry point. It wires together a store, a handler registry, a worker pool, and a
  maintenance sweeper. Submitting inserts a row and wakes the dispatcher, so
  locally produced work skips the poll interval.
- **`WorkerPool`** loops in a single dispatcher thread. It reserves capacity, claims up to a batch of
  jobs, and hands each to its own virtual thread. Results are written back conditionally on still
  holding the lease. That one cycle is also a public operation, `dispatchOnce()`, so a caller can
  drive the pool a batch at a time and be told what it claimed, instead of starting a thread and
  watching the store. A pool driven by `dispatchOnce()` cannot also run a background dispatcher.
- **`QueueMaintenance`** sweeps on a timer with two idempotent jobs. It promotes `SCHEDULED`/`FAILED`
  rows whose time has come. On expiry it returns a job to `PENDING` if it has budget left.
  Otherwise it goes to `DEAD`. Every instance sweeps the shared store.
- **`JobStore`** owns every rule about jobs in storage: which rows are claimable and in what order
  (`JobSelection`), when a cancel or a manual retry is refused, and the check that a worker still
  holds its lease. It is one class, not an interface. Those rules have one home so two adapters
  cannot drift apart on them, which is precisely what had happened before.
- **`JobRows`** provides ordinary reads for queries and exclusive access for updates.
  `byId` and `matching` hold the returned rows until the scope ends. `read`, `list` and
  `countsByState` can observe changes between calls. The in-memory adapter holds a lock
  across the whole scope. JDBC uses a transaction and takes row locks for updates.
  Both run the same `JobStoreContract`. See [store differences](limitations.md#store-differences).
- **`PayloadCodec`** converts between the JSON the API speaks and the opaque string the engine
  stores. The engine never looks inside payloads. That keeps `dispatch-core` free of a JSON
  dependency and lets handlers pick their own format.

## The threading model

Each handler runs on a **virtual thread**. Most blocking I/O lets the JVM unmount the
virtual thread and use its carrier for another task. CPU-intensive work keeps the carrier
busy while it runs. More virtual threads cannot increase CPU capacity.

On Java 21, [pinning](https://docs.oracle.com/en/java/javase/21/core/virtual-threads.html)
prevents unmounting during a blocking operation, for example inside a `synchronized`
block or a native method. A pinned thread that blocks also blocks its carrier.

Each running queue has one **platform thread** for dispatch and one for maintenance.
A caller can also drive the queue by hand with `dispatchOnce()` and `sweep()` without
starting those background threads.

The dispatcher reserves a permit for each job before claiming. The pool returns spare permits
immediately and releases the rest as work finishes. This bounds claims by available capacity.
A worker that claims too much would leave its peers idle until reclaim.

## The Spring edge

`dispatch-api` wires rather than implements: `QueueConfiguration` picks a store
(`dispatch.store`), collects every `JobHandlerRegistration` bean into the registry, translates
`QueueProperties` into the engine's `QueueConfig` (unset knobs keep the engine's own defaults, so
the numbers live in one place), and exposes `JobQueue` as a bean whose `destroyMethod = "close"`
is what makes [graceful shutdown](reliability.md#graceful-shutdown) work under Spring.

## Related

- [Job lifecycle](job-lifecycle.md). The state machine the whole system revolves around.
- [Reliability mechanics](reliability.md). Claiming, leases, delivery guarantees, and shutdown.
- [Known limitations](limitations.md). What the system deliberately does not include.
