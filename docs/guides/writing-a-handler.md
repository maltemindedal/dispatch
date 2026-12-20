# Writing a handler

A handler is a `JobHandler` with one method, `handle(JobContext)`, paired with the job type it
serves. This guide covers registering one under Spring and its runtime behavior.

## Register the handler

Declare a `JobHandlerRegistration` bean; `QueueConfiguration` collects every such bean at startup
and registers it with the engine:

```java
@Bean
JobHandlerRegistration generateReport(ReportService reports) {
    return new JobHandlerRegistration("generate-report", context -> {
        // HTTP submissions supply the stored JSON string.
        reports.generate(context.payload());
    });
}
```

That is the complete integration point. Handlers stay plain `JobHandler` lambdas with no Spring in
them. The registration record keeps the framework out of `dispatch-core`.

Use a nonblank type of at most 255 UTF-16 code units. The registry and `JobSubmission`
reject NUL and unpaired surrogates in a type. Java callers can pass a null payload or
a string. The engine stores the string as supplied, so escape NUL and unpaired surrogates
in JSON first. The [HTTP API](../reference/api.md#post-jobs) handles this for you.

An unknown type at submission gets `422`. A worker that claims a type it lacks spends an
attempt and follows normal retry rules. Register new types on all workers before enabling
submissions. See [ADR 0001](../adr/0001-unknown-job-type-policy.md).

## The contract

- **Return normally to succeed; throw anything to fail the attempt.** A failed attempt is retried
  with backoff until the retry budget (`maxRetries`, default 3) runs out, then dead-lettered.
- **Throw `PermanentJobFailureException` to skip retries entirely.** A malformed payload does not
  get better on the fourth attempt; send it straight to `DEAD`.
- **Count claims separately from handler calls.** A claim spends an attempt. A crash on
  the final claim can leave a dead letter even if the handler never ran.
- **Be idempotent.** A worker can finish an external action and die before recording success.
  Have the receiver recognize a stable operation ID across retries. A job ID survives manual
  retry, but a second submission gets a new ID. Use a business key if callers can resubmit.
  See [delivery and attempts](../architecture/reliability.md#delivery-and-attempts).
- **Allow for CPU cost.** Each job runs on a virtual thread. Most blocking I/O frees the
  carrier for other work. CPU-intensive handlers still share the available cores.
  See [threading and pinning](../architecture/overview.md#the-threading-model).
- **Allow time to record the outcome.** Set timeouts on downstream calls. Once the visibility
  timeout passes (`5m` by default), a sweep can reclaim the job even while your handler runs.
  After reclaim the old attempt cannot record an outcome.

## What the context gives you

| Method | Meaning |
| --- | --- |
| `payload()` | The stored string. HTTP submissions pass through [JSON conversion](../reference/api.md#post-jobs). The engine treats the string as opaque. |
| `jobId()`, `type()`, `job()` | Identity and, if you need it, the full job snapshot. |
| `attempt()` | Claim number in this budget, starting at 1. Earlier claims may have missed execution. |
| `maxRetries()`, `isFinalAttempt()` | The budget, and whether a failure here dead-letters instead of retrying. |
| `workerId()` | Which instance is running this attempt. |
| `leaseExpiresAt()`, `leaseExpired(now)` | The visibility deadline. Long-running handlers should check this and bail out rather than plough on past their lease. |
| `isCancelled()` | Reports whether graceful shutdown has interrupted this thread. Poll it in tight non-blocking loops; blocking calls get the interrupt directly. |

The worker logs a failure description and tries to store it in `lastError`. The description
fits in 2,000 UTF-16 code units, including the exception name. Truncation keeps surrogate
pairs intact. A NUL or unpaired surrogate becomes the replacement character (U+FFFD).
If `getMessage()` throws, the worker uses the exception class name. It clears interrupts
from the handler or its message while recording the outcome and restores them afterwards.

Clients can read `lastError` even after a later success. Keep secrets and personal data out
of exception messages and logs.

## The bundled simulators

Spring registers two simulators from `dispatch-core` by default.

- **`send-email`** requires a nonblank string in the top-level `to` field. The API supplies
  the JSON check to the simulator. A nested `to` or `{"subject":"to"}` fails permanently.
  The demo does not validate address syntax or send mail. With a recipient, it simulates
  a transient failure on about 30% of attempts.
- **`resize-image`** takes a variable amount of time, useful for watching in-flight counts and
  drain behaviour.

Turn them off in anything real:

```yaml
dispatch:
  demo-handlers: false
```
