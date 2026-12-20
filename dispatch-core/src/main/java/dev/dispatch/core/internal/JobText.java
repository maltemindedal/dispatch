package dev.dispatch.core.internal;

import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Text that must survive a round trip through every store. */
public final class JobText {

    /** Both the type and the worker id have VARCHAR(255) columns. */
    public static final int MAX_NAME_LENGTH = 255;

    // PostgreSQL text cannot hold NUL. The driver would replace an unpaired surrogate.
    private static final Pattern UNSTORABLE = Pattern.compile("[\\x00\\p{Cs}]");

    private JobText() {}

    /** Identifiers must fit both databases without any substitution. */
    public static void requireName(String field, String value) {
        Objects.requireNonNull(value, field);
        if (value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        if (value.length() > MAX_NAME_LENGTH) {
            throw new IllegalArgumentException(field + " must be at most " + MAX_NAME_LENGTH + " characters");
        }
        requireStorable(field, value);
    }

    /** Reject invalid input without echoing it. Null payloads and absent query values are allowed. */
    public static void requireStorable(String field, String value) {
        if (value == null) {
            return;
        }
        Matcher invalid = UNSTORABLE.matcher(value);
        if (invalid.find()) {
            String reason = value.charAt(invalid.start()) == '\0' ? "NUL characters" : "unpaired surrogates";
            throw new IllegalArgumentException(field + " must not contain " + reason);
        }
    }

    /** A diagnostic must never prevent an outcome write. Keep valid pairs intact. */
    public static String error(String message) {
        return message == null ? null : UNSTORABLE.matcher(message).replaceAll("\uFFFD");
    }
}
