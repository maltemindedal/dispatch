package dev.dispatch.api.web.dto;

import dev.dispatch.core.job.JobSubmission;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * Body of {@code POST /jobs}.
 *
 * <pre>{@code
 * {
 *   "type": "send-email",
 *   "payload": { "to": "someone@example.com", "subject": "Hello" },
 *   "priority": 10,
 *   "maxRetries": 5,
 *   "scheduledAt": "2026-01-01T09:00:00Z"
 * }
 * }</pre>
 *
 * @param payload     JSON serialized for the handler, with an empty object for missing or null
 * @param priority    higher runs first; omit for the normal band
 * @param maxRetries  retries beyond the first attempt; omit for 3
 * @param scheduledAt run no earlier than this instant; omit to run as soon as possible. Must fall
 *                    in years 0001 to 9999 (see {@code JobSubmission.EARLIEST_SCHEDULED_AT});
 *                    anything else is a 400
 */
public record SubmitJobRequest(
        @NotBlank(message = "type is required")
        @Size(max = JobSubmission.MAX_TYPE_LENGTH, message = "type must be at most {max} characters")
        @JsonDeserialize(using = JobTypeReader.class)
        String type,

        JsonNode payload,

        Integer priority,

        @Min(value = 0, message = "maxRetries must not be negative")
        @Max(value = JobSubmission.MAX_RETRIES, message = "maxRetries must be at most {value}")
        Integer maxRetries,

        @JsonDeserialize(using = ScheduleReader.class)
        Instant scheduledAt) {

    // Jackson can turn numbers into routing keys or interpret them as epoch timestamps.
    private static String readString(JsonParser parser, DeserializationContext context) {
        if (!parser.hasToken(JsonToken.VALUE_STRING)) {
            return context.reportInputMismatch(String.class, "Expected a JSON string");
        }
        return parser.getString();
    }

    private static final class JobTypeReader extends ValueDeserializer<String> {
        @Override
        public String deserialize(JsonParser parser, DeserializationContext context) {
            return readString(parser, context);
        }
    }

    private static final class ScheduleReader extends ValueDeserializer<Instant> {
        @Override
        public Instant deserialize(JsonParser parser, DeserializationContext context) {
            try {
                return Instant.parse(readString(parser, context));
            } catch (DateTimeParseException invalid) {
                return context.reportInputMismatch(Instant.class, "Expected an ISO-8601 instant");
            }
        }
    }
}
