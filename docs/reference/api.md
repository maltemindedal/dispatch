# REST API reference

Base URL: `http://localhost:8080` by default. All bodies are JSON. Errors come back as
[RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem documents (see
[Errors](#errors) below).

| Method | Path | Purpose |
| --- | --- | --- |
| `POST` | `/jobs` | Submit a job |
| `GET` | `/jobs/{id}` | Fetch one job |
| `GET` | `/jobs` | List jobs, newest first |
| `POST` | `/jobs/{id}/retry` | Manually retry a dead-lettered job |
| `DELETE` | `/jobs/{id}` | Delete a `PENDING` or `SCHEDULED` job |
| `GET` | `/stats` | Queue depth plus this instance's counters |

---

## POST /jobs

Submits a job. Types with no registered handler are rejected here rather than being allowed to
retry their way to the dead-letter state. The API reports a typo in a job type as a client error.

```bash
curl -X POST localhost:8080/jobs -H 'Content-Type: application/json' -d '{
  "type": "resize-image",
  "payload": {"url": "s3://bucket/cat.png", "width": 800},
  "priority": 10,
  "maxRetries": 3,
  "scheduledAt": "2026-12-24T09:00:00Z"
}'
```

Each accepted `POST /jobs` creates a new ID. If the response is lost, sending the same request again
can create a second job. A `201` confirms submission. See
[delivery and attempts](../architecture/reliability.md#delivery-and-attempts) for execution.

The bundled `send-email` handler checks for a nonblank string at `payload.to` when it runs.
A missing or invalid recipient still gets `201` on a valid submission. The handler then
reports a permanent failure. See the [demo handlers](../guides/writing-a-handler.md#the-bundled-simulators).

**Request body**

Send one JSON object. Names must be unique within each object, including objects inside
`payload`. Repeated names or extra content after the object return `400` before submission.
Whitespace around the document is allowed.

| Field | Type | Required | Meaning |
| --- | --- | --- | --- |
| `type` | string, ≤ 255 UTF-16 code units | yes | Nonblank handler routing key. NUL and unpaired surrogates are invalid. |
| `payload` | any JSON | no | Parsed and serialized again. Missing or `null` becomes `{}`. Unpaired UTF-16 surrogates use `\uXXXX` escapes. The default request limit is 1 MiB. |
| `priority` | signed 32-bit integer | no | Higher runs first; omit for the normal band (`0`). |
| `maxRetries` | integer, 0 to 2147483646 | no | Retries beyond the first attempt. Default `3`. |
| `scheduledAt` | ISO-8601 string | no | Include `Z` or a UTC offset. Schedules round up to a whole microsecond unless that would postpone an already due job. Omit or send `null` to run as soon as possible. A future instant submits the job as `SCHEDULED`. Must lie between `0001-01-01T00:00:00Z` and `9999-12-31T23:59:59.999999Z`; anything outside is a `400`. |

Send `type` as a JSON string. Numeric and boolean values return `400` before handler lookup.
For `scheduledAt`, epoch timestamps are rejected even when quoted.

For `priority` and `maxRetries`, use JSON integers. Strings, decimals and exponent notation
return `400`. Omitting either field or sending `null` selects its default.

Floating-point payload numbers use double precision. Values can round or underflow to zero.
Overflow such as `1e400` anywhere in the payload returns `400` with the detail
`Payload numbers must be finite`. Send exact decimals as strings.

For a schedule shared across instances,
[synchronize clocks](../guides/running-multiple-instances.md#keep-the-clocks-in-sync).

**Responses**

- `201 Created`: the [job](#the-job-resource), with a `Location: /jobs/{id}` header.
- `400 Bad Request`: validation failure (the problem document carries a per-field `errors` map),
  a type containing NUL or an unpaired surrogate (the detail names the problem),
  or a body that is missing, is not JSON, or is JSON of the wrong shape (for example,
  an instant that does not parse). The latter has a fixed detail and does not quote the
  body.
- `413 Content Too Large`: the parser detects a body over [`dispatch.max-payload-bytes`](configuration.md)
  (1 MiB by default) or nesting deeper than 64 levels. It checks size in buffer increments,
  so a request can pass by about 8 KiB.
- `415 Unsupported Media Type`: the `Content-Type` is not `application/json`.
- `422 Unprocessable Entity`: no handler is registered for `type`. The message lists the types
  that exist.

## GET /jobs/{id}

- `200 OK`: the [job](#the-job-resource).
- `404 Not Found`.

## GET /jobs

Lists jobs, newest first.

```bash
curl 'localhost:8080/jobs?status=DEAD&limit=20'
```

| Query param | Default | Meaning |
| --- | --- | --- |
| `status` | any | Restrict to one lifecycle state (`PENDING`, `SCHEDULED`, `RUNNING`, `COMPLETED`, `FAILED`, `DEAD`). |
| `type` | any | Restrict to one job type. NUL and unpaired surrogates are invalid. |
| `limit` | `100` | Page size, 1–1000. |
| `offset` | `0` | Rows to skip. |

Out-of-range values return `400`. A successful response is an array of [jobs](#the-job-resource)
with full payloads. The page can contain up to 8,388,608 UTF-16 code units of stored payload
and `lastError` text combined. This is the sum of the Java string lengths after paging.
If the page exceeds that budget, the whole request returns `400` with the detail
`Page exceeds the payload and error text budget. Request a smaller limit.`
Try a smaller `limit` or read an individual job by ID. The budget does not apply to
`GET /jobs/{id}`.

## POST /jobs/{id}/retry

A manual retry: sends a dead-lettered job back to `PENDING` with a fresh retry budget.

- `200 OK`: the retried job, back in `PENDING` with `attempt` reset.
- `404 Not Found`: no such job.
- `409 Conflict`: the job exists but is not `DEAD`.

## DELETE /jobs/{id}

Deletes a `PENDING` or `SCHEDULED` row. This prevents future claims. A job can return to
`PENDING` after a failed attempt, an expired lease or a manual retry. A successful DELETE
neither interrupts an earlier handler nor reverses its effects.

- `204 No Content`: cancelled (deleted).
- `404 Not Found`: no such job.
- `409 Conflict`: the job is in another state, including `FAILED`.

## GET /stats

```bash
curl -s localhost:8080/stats | jq
```

```json
{
  "workerId": "worker-3f2a91bc",
  "queueDepth": { "PENDING": 12, "SCHEDULED": 3, "RUNNING": 4,
                  "COMPLETED": 981, "FAILED": 2, "DEAD": 7 },
  "totalJobs": 1009,
  "backlog": 17,
  "thisInstance": {
    "submitted": 1009, "claimed": 604, "succeeded": 573,
    "failedAttempts": 31, "retriesScheduled": 24, "deadLettered": 7,
    "leasesReclaimed": 0, "leasesLost": 0, "inFlight": 4,
    "failureRate": 0.0513, "averageExecutionMs": 143.7
  }
}
```

The response separates cluster-wide facts from process-local ones:

- **`queueDepth`**, **`totalJobs`**, and **`backlog`** come from the shared store and describe the
  whole cluster right now. `backlog` is jobs still owed execution:
  `PENDING + SCHEDULED + FAILED`.
- **`thisInstance`** counts what this process has done since it started, and resets on restart.
  The report samples each counter once. Workers can make progress between samples.
  The failure rate uses the two counts shown in the same response.

| `thisInstance` field | Meaning |
| --- | --- |
| `submitted` | Jobs enqueued via this instance. |
| `claimed` | Jobs this instance's dispatcher claimed. |
| `succeeded` | Attempts this worker recorded as `COMPLETED`. |
| `failedAttempts` | Attempts that threw here. |
| `retriesScheduled` | Failures put back on the queue with a backoff. |
| `deadLettered` | Jobs this instance moved to `DEAD`. A final lease expiry also counts under `leasesReclaimed`. A manual retry leaves both counters unchanged. |
| `leasesReclaimed` | Abandoned leases this instance's sweeper took back: the job went to `PENDING`, or to `DEAD` if that was its last permitted attempt. |
| `leasesLost` | Results that could not be recorded because the lease was gone. |
| `inFlight` | Attempts currently executing on this instance, including outcome recording. |
| `failureRate` | `failedAttempts / (failedAttempts + succeeded)`, or zero when both are zero. A job that fails twice then succeeds contributes two failures and one success. |
| `averageExecutionMs` | Running mean in milliseconds, including fractions. Each finished run contributes once, including time spent recording the outcome even if the write failed or the lease was lost. |

## The job resource

```json
{
  "id": "5f0c9a3e-...",
  "type": "send-email",
  "payload": { "to": "someone@example.com", "subject": "Hi" },
  "priority": 0,
  "maxRetries": 5,
  "attempt": 2,
  "retriesRemaining": 4,
  "state": "FAILED",
  "scheduledAt": "2026-08-14T10:15:32.417Z",
  "createdAt": "2026-08-14T10:15:30.002Z",
  "updatedAt": "2026-08-14T10:15:32.417Z",
  "lockedUntil": null,
  "lockedBy": null,
  "lastError": "SMTP server refused the message (simulated transient failure), attempt 2"
}
```

Notes:

- `payload` comes back as JSON. For older rows and Java submissions, both reads return the
  original text as a JSON string if the payload is blank, malformed, contains duplicate names
  or extra values, overflows double precision or exceeds the response depth limit. The current
  writer allows 500 levels. The list and job use two, leaving 498 for the payload.
- `retriesRemaining` is computed so callers don't do the `maxRetries`/`attempt` arithmetic.
- `attempt` counts claims in the current budget. A manual retry resets it to `0`.
- `lastError` can survive manual retry and later success. Read `state` for the current outcome.
  [Handler diagnostics](../guides/writing-a-handler.md) replace NUL and unpaired surrogates
  with U+FFFD so a message cannot block storage of the outcome.
- Null fields (`lockedUntil`, `lockedBy`, `lastError` on a healthy job) are omitted from the JSON
  (`non_null` serialization). The example shows them for completeness.
- `state` is one of the six [lifecycle states](../architecture/job-lifecycle.md).

## Errors

Problem documents per RFC 9457, `Content-Type: application/problem+json`:

```json
{
  "type": "about:blank",
  "title": "Job is in the wrong state",
  "status": 409,
  "detail": "Job 5f0c9a3e-... is RUNNING and can only be retried from [DEAD]",
  "instance": "/jobs/5f0c9a3e-.../retry"
}
```

When a query or path parameter cannot be converted, the detail names the parameter.
For example, an unknown `status` returns `400` with `Invalid value for parameter status`.
This also applies to malformed `id`, `limit` and `offset` values.

Field validation failures (`400`) also carry an `errors` object mapping field names to messages. A
request body the server cannot read at all is a `400` with the title `Invalid request` and the fixed
detail `The request body is missing or is not valid JSON of the expected shape`; what exactly was
wrong is in the server's debug log. When the job store itself fails (a lost database connection, an
exhausted pool) the answer is `500` with the title `Job store unavailable` and a fixed detail; the
cause is in the server log, not in the response.

Requests the framework rejects before they reach the API (an unknown path, an unsupported method or
media type) are not problem documents. They get Spring Boot's default error object,
`{"timestamp": ..., "status": 404, "error": "Not Found", "path": "/nope"}`, with
`Content-Type: application/json` and no `message`.
