package dev.dispatch.core.demo;

import dev.dispatch.core.handler.JobContext;
import dev.dispatch.core.handler.JobHandler;
import dev.dispatch.core.handler.PermanentJobFailureException;
import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Pretends to send an email and fails a configurable share of the time. This simulates a flaky
 * downstream dependency that makes retries and backoff worth watching.
 *
 * <p>The caller supplies the recipient check because it knows the payload format. A missing
 * recipient fails permanently before the simulated network call.
 */
public final class SendEmailJobHandler implements JobHandler {

    public static final String TYPE = "send-email";

    private static final Logger log = LoggerFactory.getLogger(SendEmailJobHandler.class);

    private final Predicate<String> hasRecipient;
    private final double failureRate;
    private final DurationRange latency;
    private final LongAdder sent = new LongAdder();
    private final LongAdder attempted = new LongAdder();

    /** 30% transient failures, 20-120ms of simulated latency. */
    public SendEmailJobHandler(Predicate<String> hasRecipient) {
        this(hasRecipient, 0.3, Duration.ofMillis(20), Duration.ofMillis(120));
    }

    /** Use a zero failure rate and zero latency for deterministic examples. */
    public SendEmailJobHandler(Predicate<String> hasRecipient, double failureRate,
            Duration minLatency, Duration maxLatency) {
        this.hasRecipient = Objects.requireNonNull(hasRecipient, "hasRecipient");
        if (failureRate < 0.0 || failureRate > 1.0) {
            throw new IllegalArgumentException("failureRate must be within [0, 1]: " + failureRate);
        }
        this.failureRate = failureRate;
        this.latency = new DurationRange(minLatency, maxLatency);
    }

    @Override
    public void handle(JobContext context) throws Exception {
        attempted.increment();
        String payload = context.payload();
        if (payload == null || !hasRecipient.test(payload)) {
            // The message is stored, logged and returned by the API. Keep the payload out of it.
            throw new PermanentJobFailureException("Missing email recipient");
        }

        // Blocking sleep on a virtual thread: cheap, and it yields the carrier thread.
        Thread.sleep(latency.randomMillis());

        if (ThreadLocalRandom.current().nextDouble() < failureRate) {
            throw new IOException(
                    "SMTP server refused the message (simulated transient failure), attempt "
                            + context.attempt());
        }

        sent.increment();
        log.info("Email sent for job {} on attempt {}", context.jobId(), context.attempt());
    }

    public long sentCount() {
        return sent.sum();
    }

    public long attemptCount() {
        return attempted.sum();
    }
}
