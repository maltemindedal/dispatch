package dev.dispatch.core.internal;

import java.time.Duration;
import java.util.Objects;

/** The queue, store and job transition all accept claims directly. */
public final class ClaimRules {

    private ClaimRules() {}

    /** A new lease needs a usable owner and a deadline after the claim. */
    public static void validate(String workerId, Duration visibilityTimeout) {
        JobText.requireName("workerId", workerId);
        Objects.requireNonNull(visibilityTimeout, "visibilityTimeout");
        if (!visibilityTimeout.isPositive()) {
            throw new IllegalArgumentException("visibilityTimeout must be positive: " + visibilityTimeout);
        }
    }
}
