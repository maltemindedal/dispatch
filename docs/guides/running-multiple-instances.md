# Running multiple instances

Two application instances can share one PostgreSQL table. This guide demonstrates exclusive
claims and what happens to unfinished attempts when one process stops.

## Prerequisites

Docker, and the PostgreSQL container from the repo's compose file:

```bash
docker compose up -d
```

> **Why not H2?** The dev profile's H2 accepts the same SQL but does not reproduce PostgreSQL's
> contention behaviour. See
> [the dev profile](../reference/configuration.md#the-dev-profile-local-development). Anything
> multi-instance needs PostgreSQL.

## Start two instances

Build the jar once and run it twice. Two `bootRun` invocations would contend on the same Gradle
project lock, and separate processes are closer to a real deployment:

```bash
./gradlew :dispatch-api:bootJar
JAR=dispatch-api/build/libs/dispatch-api-0.1.0-SNAPSHOT.jar

java -jar $JAR --spring.profiles.active=postgres --server.address=127.0.0.1 --server.port=8080 &
java -jar $JAR --spring.profiles.active=postgres --server.address=127.0.0.1 --server.port=8081 &
```

Each instance generates its own worker id at startup (`worker-` plus a random suffix). That id is
what `locked_by` shows and what the logs name. If you set `dispatch.worker-id` explicitly, keep it
unique per process, or no row or log line can tell you which instance holds a job. Every lease has
its own id, so instances of this version cannot record over each other's leases even with a shared
id, but an instance from before lease ids, still running during a rolling deploy, can.

## Feed them and watch the split

```bash
for i in $(seq 1 200); do
  curl -s -X POST localhost:$((8080 + i % 2))/jobs -H 'Content-Type: application/json' \
    -d '{"type":"resize-image","payload":{"n":'"$i"'}}' > /dev/null
done

curl -s localhost:8080/stats | jq '{worker: .workerId, claimed: .thisInstance.claimed, depth: .queueDepth}'
curl -s localhost:8081/stats | jq '{worker: .workerId, claimed: .thisInstance.claimed}'
```

With a fresh database and no failures, expect 200 claims in total for 200 completed jobs.
The split depends on timing. `ConcurrentInstancesIntegrationTest` checks this happy path
with 300 jobs. [Exclusive claiming](../architecture/reliability.md#claiming-across-several-instances)
still permits repeated execution after a failure.

Both instances read `queueDepth` from the shared table. Samples taken at different times can
differ. The `thisInstance` counters belong to each process and reset on restart.

## Kill one, two ways

**Gracefully.** Send SIGTERM with `kill <pid>`. Look for a clean drain in the log.
If the deadline passes, the pool interrupts remaining handlers. They may need another attempt.

```text
WorkerPool : Worker pool worker-e59ff4c1 shutting down: no longer claiming,
             draining 8 in-flight job(s), deadline PT30S
WorkerPool : Worker pool worker-e59ff4c1 stopped (clean drain: true)
```

**Abruptly.** Use `kill -9 <pid>` on one demo process during a burst. Its unfinished claims
stay `RUNNING` until a sweep finds their leases expired. The default timeout is `5m`.
For a shorter demo, set `--dispatch.visibility-timeout=30s` on both processes. The survivor
returns jobs with budget left to `PENDING` and sends exhausted jobs to `DEAD`.
Watch `leasesReclaimed` and `queueDepth` in the survivor's `/stats`.

## Pointing at a real database

The `postgres` profile reads its connection from environment variables, defaulting to the local
compose container:

```bash
export DISPATCH_DB_URL='jdbc:postgresql://db.example.com:5432/dispatch?sslmode=verify-full&sslrootcert=/etc/ssl/certs/db-ca.pem'
export DISPATCH_DB_USER=dispatch
export DISPATCH_DB_PASSWORD=...
```

Two things to know about that connection. The PostgreSQL driver's default is `sslmode=prefer`,
which tries TLS but neither verifies the server's certificate nor refuses to fall back to plain
text, so a remote database wants `verify-full` as above. (`verify-ca` and `verify-full` read the
CA certificate from `sslrootcert`, or from `~/.postgresql/root.crt`, not from the JVM truststore,
and fail if it is missing.) And the `dispatch`/`dispatch` credentials that `docker-compose.yml` and
the profile's defaults use exist only for the local demo container; never point them at a real
database.

Schema creation at startup is safe to run from several instances simultaneously. The concurrent
bootstrap race is handled deliberately
([details](../architecture/reliability.md#schema-creation-is-a-race)).

## Keep the clocks in sync

Each instance stamps and judges leases with its own clock: a claim sets
`locked_until = now + visibility-timeout` using the claimer's time, and whichever instance's
sweeper runs next compares it with its own. Run NTP (or chrony) on every host.
A sweeper 10 seconds ahead of the claimer can reclaim a five-minute lease after four minutes
and 50 seconds. A slow sweeper can delay recovery. Handlers must be idempotent even though
the store rejects a result recorded under a superseded lease.
