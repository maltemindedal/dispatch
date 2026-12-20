package dev.dispatch.core.internal;

import java.util.regex.Pattern;

/** Text that must survive a round trip through every store. */
public final class JobText {

    // PostgreSQL text cannot hold NUL. The driver would replace an unpaired surrogate.
    private static final Pattern UNSTORABLE = Pattern.compile("[\\x00\\p{Cs}]");

    private JobText() {}

    /** A diagnostic must never prevent an outcome write. Keep valid pairs intact. */
    public static String error(String message) {
        return message == null ? null : UNSTORABLE.matcher(message).replaceAll("\uFFFD");
    }
}
