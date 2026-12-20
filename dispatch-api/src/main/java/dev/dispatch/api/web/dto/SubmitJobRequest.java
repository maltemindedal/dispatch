package dev.dispatch.api.web.dto;

import dev.dispatch.core.job.JobSubmission;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import tools.jackson.databind.JsonNode;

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
        String type,

        JsonNode payload,

        Integer priority,

        @Min(value = 0, message = "maxRetries must not be negative")
        @Max(value = JobSubmission.MAX_RETRIES, message = "maxRetries must be at most {value}")
        Integer maxRetries,

        Instant scheduledAt) {
}
