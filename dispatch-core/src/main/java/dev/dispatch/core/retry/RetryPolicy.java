package dev.dispatch.core.retry;

import dev.dispatch.core.internal.RetryRules;
import java.time.Duration;

/** Decides how long to wait before re-running a job that just failed. */
@FunctionalInterface
public interface RetryPolicy {

    /**
     * Asked only after an attempt that has a retry left. On the last permitted attempt the store
     * dead-letters the job without asking, so a policy need not answer for an attempt past a job's
     * retry budget. The resulting schedule must fit the supported years 0001 through 9999.
     *
     * @param attempt the attempt that just failed, 1-based
     * @return a nonnegative delay before the next attempt, zero for an immediate retry
     */
    Duration backoffAfter(int attempt);

    /** No waiting at all; handy in tests where you want the retry to land immediately. */
    static RetryPolicy immediate() {
        return attempt -> Duration.ZERO;
    }

    /** A flat delay between every attempt. */
    static RetryPolicy fixed(Duration delay) {
        RetryRules.requireDelay("delay", delay);
        return attempt -> delay;
    }
}
