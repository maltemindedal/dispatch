# Configuration reference

All queue settings live under `dispatch.*` and bind to `QueueProperties`
(`dispatch-api/src/main/java/dev/dispatch/api/config/QueueProperties.java`). The annotated
defaults are in [`application.yml`](../../dispatch-api/src/main/resources/application.yml).

Engine settings left unset use the engine's own defaults (`QueueConfig.Builder` for the
queue, `ExponentialBackoffRetryPolicy` for retries). The values below are defined there, in
exactly one place, and `application.yml` restates them.

## Queue settings (`dispatch.*`)

| Key | Type | Default | Effect |
| --- | --- | --- | --- |
| `store` | `jdbc` \| `memory` | `jdbc` | Which `JobStore` backs the queue. `memory` is process-local, lost on restart, and logs a warning to that effect. |
| `worker-id` | string | `""` (generate) | This instance's identity in `locked_by`. Blank means "generate a unique one at startup" (hostname-ish plus random suffix), which is useful in containers. If set, keep it unique per process and within 255 UTF-16 code units. NUL and unpaired surrogates are invalid. `locked_by` and the logs cannot tell instances that share an id apart. Every lease has its own id, so instances of this version cannot record over each other's leases even then, but an instance from before lease ids, still running during a rolling deploy, can. |
| `concurrency` | int ≥ 1 | `16` | Maximum jobs in flight on this instance. Also sizes the claim-capacity gate, so the engine never claims work it has no room to run. |
| `claim-batch-size` | int ≥ 1 | `8` | Jobs claimed per database round trip. |
| `poll-interval` | duration | `250ms` | How long an idle dispatcher parks before polling again. Local submissions wake an idle poll. A failed claim waits the [full interval](../architecture/reliability.md#background-waits) before retrying. |
| `visibility-timeout` | duration | `5m` | Time from claim until a sweep can reclaim the lease. Allow for handler time and recording the outcome. Instances judge leases with their own clocks, so keep them [synchronised](../guides/running-multiple-instances.md#keep-the-clocks-in-sync). |
| `maintenance-interval` | duration | `1s` | How often the sweeper promotes due jobs and reclaims expired leases. |
| `maintenance-batch-size` | int ≥ 1 | `500` | Row limit applied separately to promotion and reclaim on each instance. JDBC omits payloads for both. Monitor how long due work waits. |
| `shutdown-drain-timeout` | duration | `30s` | How long shutdown waits for in-flight jobs before interrupting them. |
| `demo-handlers` | boolean | `true` | Register the bundled `send-email` and `resize-image` simulators. Turn off in a real deployment. |
| `max-payload-bytes` | int ≥ 1 | `1048576` (1 MiB) | The largest `POST /jobs` body the API parses, in bytes. A larger one is refused with `413` before it is turned into a tree in memory, which is several times the size of the bytes it came from. The JSON parser checks as it reads, in steps of its input buffer (about 8 KB), so a body can pass the limit by up to that much before it is refused. A request may also nest at most 64 levels (the payload 63), which is not configurable. Applies to requests only. Individual reads are independent of this limit. Listings have a [separate budget](api.md#get-jobs). This is an API setting; the engine itself accepts a payload of any size. |

Durations use Spring's syntax: `250ms`, `30s`, `5m`.

## Retry settings (`dispatch.retry.*`)

These four keys shape the exponential-backoff-with-jitter curve described in
[Reliability mechanics](../architecture/reliability.md#retries-and-backoff), which also explains
why the jitter is not optional decoration.

| Key | Type | Default | Effect |
| --- | --- | --- | --- |
| `retry.base-delay` | duration | `1s` | Nonnegative delay before the first retry. |
| `retry.multiplier` | finite double ≥ 1.0 | `2.0` | Growth factor per attempt. |
| `retry.max-delay` | duration | `1m` | Ceiling for growth, at least `base-delay`. |
| `retry.jitter-factor` | double in [0, 1] | `0.5` | `0` is pure exponential backoff; `1.0` is AWS-style full jitter; the default keeps at least half the nominal delay. |

## Profiles

The default profile is `dev` (set via `spring.profiles.default` in `application.yml`).

### The dev profile (local development)

[`application-dev.yml`](../../dispatch-api/src/main/resources/application-dev.yml). In-memory H2
(`jdbc:h2:mem:dispatch`), no Docker required, and `dev.dispatch` logging at DEBUG. The H2 web
console is off; start with `DISPATCH_H2_CONSOLE=true` to serve it at `/h2-console` (H2 answers
only peers on the local machine). It can run SQL and, through H2's own features, arbitrary code,
which is why it does not come on by itself.

The same `JdbcJobRows` adapter runs here as against PostgreSQL, with the same SQL and claim query. What H2
does not reproduce is contention behaviour: its locking is coarser, so a second instance pointed
at the same H2 database gets empty claims rather than the next unlocked rows. Single instance is
fine; for anything multi-instance, use the `postgres` profile.

H2 also cannot use an index to order a `FOR UPDATE` query, so a claim scans every `PENDING` row:
about 1 ms with a thousand pending jobs, 8 ms at ten thousand, 50 ms at fifty thousand. That is
plenty for development; use the `postgres` profile for large backlogs.

### The postgres profile

[`application-postgres.yml`](../../dispatch-api/src/main/resources/application-postgres.yml).
Connection settings come from environment variables, with defaults matching the repo's
[docker-compose.yml](../../docker-compose.yml):

| Variable | Default |
| --- | --- |
| `DISPATCH_DB_URL` | `jdbc:postgresql://localhost:5432/dispatch` |
| `DISPATCH_DB_USER` | `dispatch` |
| `DISPATCH_DB_PASSWORD` | `dispatch` |

Two tuning notes apply to that profile:

- Hikari's `maximum-pool-size` is `24`, above the default `concurrency` of 16,
  because the dispatcher, the maintenance sweeper, and every finishing handler all want a
  connection, and starving them stalls the queue. Raise `concurrency` and this needs to follow.
- Hikari's `connection-timeout` takes plain milliseconds (`10000`), not a Spring duration.
  `"10s"` fails to bind.

## Application-level settings

Both profiles use the following defaults. The HTTP API has no authentication.
Clients in other containers or on other hosts cannot reach the default loopback listener.
To change it, set `SERVER_ADDRESS` to the intended interface address. Restrict direct access
and enforce authentication and authorization before allowing remote clients.

| Setting | Value | Why |
| --- | --- | --- |
| `server.address` | `127.0.0.1` | Bind HTTP to IPv4 loopback. |
| `server.shutdown` | `graceful` | On SIGTERM, HTTP drains first; then the `JobQueue` bean is destroyed, which stops claiming and drains workers. |
| `spring.threads.virtual.enabled` | `true` | HTTP requests run on virtual threads too, matching the worker pool. Nothing in the engine depends on this. |

## Using the engine without Spring

`dispatch-core` has no configuration files. Programmatic equivalents of everything above:
`QueueConfig.builder()` for the queue knobs, `new ExponentialBackoffRetryPolicy(...)` for the
backoff curve, both handed to `JobQueue.builder()`.
