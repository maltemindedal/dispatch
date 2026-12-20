# Known limitations

These limits apply to the teaching build. See [engineering readiness](readiness.md) for
the proposed order of work.

1. **No lease heartbeat.** Once a sweep reclaims a job, a second attempt can start while
   the first handler is still running. A final expired attempt goes to `DEAD` instead.
   Allow enough time for execution and the outcome write. A future extension would have
   to verify the current lease and bound how long it may renew. Even then, external actions
   need to be idempotent.
2. **`InMemoryJobRows` scans and sorts the whole map to answer a selection.** O(n log n) per
   claim. A priority index would be the first optimisation if it were
   ever used for more than tests and demos.
3. **Completed jobs are kept forever.** Nothing sweeps them away. A real deployment wants
   `DELETE FROM jobs WHERE state = 'COMPLETED' AND updated_at < now() - interval '7 days'` on a
   schedule, or partitioning by month. It also bounds the cost of `GET /stats`, which counts every
   retained row (tens of milliseconds at a million rows) on every call.
4. **Schema is applied by an idempotent DDL script**, not a migration tool. The script now
   carries one additive, idempotent change: `ALTER TABLE jobs ADD COLUMN IF NOT EXISTS lease_id`,
   which upgrades a table created before the column existed and does nothing to one that has it.
   That is as far as an idempotent script should go. The next schema change is the point to bring
   in a migration tool such as Flyway.
5. **`payload` is `TEXT`, not `jsonb`.** Portable to H2, but it gives up indexing and querying
   inside payloads on PostgreSQL.
6. **The claim index is a portable composite** `(state, priority DESC, scheduled_at, created_at)`.
   On PostgreSQL alone, a partial index `WHERE state = 'PENDING'` would be strictly better. It
   keeps every completed job out of the index entirely. H2 has no partial indexes.

   The index also leaves out the `id` tiebreak that ends the claim order. A claim took 0.31 ms
   without it and 0.14 ms with it on 200k rows, against 1.4 to 3.6 ms of planning either way,
   so it is not worth a second `ALTER`. It goes into the first migration once a migration tool
   lands. `ClaimIndexMatchesClaimOrderTest` fails if the index and the claim order drift apart in
   any other column.

   One consequence to know about: PostgreSQL chooses the claim plan from table statistics, and
   right after a large batch of jobs becomes `PENDING` at once (a mass retry, a burst of scheduled
   jobs coming due) its estimate can say "no pending rows", so it sorts the whole backlog for each
   claim (tens of milliseconds instead of a fraction of one) until autovacuum next analyzes the
   table. A deployment that sees such bursts should make that happen sooner:

   ```sql
   ALTER TABLE jobs SET (autovacuum_analyze_scale_factor = 0.01, autovacuum_analyze_threshold = 500);
   ```

   and keep `dispatch.maintenance-batch-size` modest so a promotion is not one huge step.
7. **No authentication on the API**, and `GET /jobs` has no cursor pagination, so deep `offset`
   paging degrades. Every endpoint, including cancel and retry, is open to anyone who can reach the
   port; payloads and `lastError` are readable and can carry personal data; and the server
   listens on loopback by default. Review the
   [conditions for shared use](readiness.md#before-shared-or-consequential-use) before opening
   access. The `dev` profile can also serve the H2 web console at `/h2-console`, but only
   when started with `DISPATCH_H2_CONSOLE=true`; it is meant for local use only, so leave it off
   (and use the `postgres` profile) for anything that is not on your own machine. `POST /jobs` bodies are capped
   (`dispatch.max-payload-bytes`, 1 MiB). Listings also have a
   [page budget](#payload-size-and-memory).
8. **`GET /stats` counters are per-process** and reset on restart. Cluster-wide throughput
   numbers would need to come from the database or a metrics backend.

## Store differences

The same `JobStoreContract` runs on all three stores. The in-memory adapter restores
changed rows on failure while holding the lock. A process exit still loses the whole map.
JDBC attempts rollback and requests abort if that fails.
See [rollback safety](readiness.md#jdbc-rollback-safety).

For contention, use PostgreSQL. H2 can return an empty claim where PostgreSQL skips a busy
row and claims the next available one. Ordinary JDBC reads and listings do not take exclusive
row locks. An operator decision uses `Scope.byId` to wait for the row.

## Payload size and memory

The HTTP input limit applies to a single incoming request. JDBC omits payloads from promotion
and reclaim. Claims still read the full payload for each handler. Ordinary worker errors are
truncated to 2,000 characters, but the store can hold larger errors from other writers.

A [listing](../reference/api.md#get-jobs) has a separate budget for stored payload and error
text. The store checks each row before adding it. JDBC requests eight rows per fetch so a
PostgreSQL cursor can stop early. Fetch size is a driver hint. H2 can buffer more.

This bounds the text collected per page. Heap use also depends on individual row size,
driver buffers, the shape of the JSON trees and concurrent requests. Use small pages for
large jobs. Measure heap use with realistic payloads before raising limits.
