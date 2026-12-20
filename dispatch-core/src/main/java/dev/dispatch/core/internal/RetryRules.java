package dev.dispatch.core.internal;

import java.time.Duration;
import java.util.Objects;

/** Built-in policies check their inputs. The job checks results from any policy. */
public final class RetryRules {

    private RetryRules() {}

    /** Zero means an immediate retry. A negative delay would backdate the job. */
    public static Duration requireDelay(String name, Duration delay) {
        Objects.requireNonNull(delay, name);
        if (delay.isNegative()) {
            throw new IllegalArgumentException(name + " must not be negative: " + delay);
        }
        return delay;
    }
}
