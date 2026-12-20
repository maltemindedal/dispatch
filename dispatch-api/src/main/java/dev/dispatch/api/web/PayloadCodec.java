package dev.dispatch.api.web;

import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.StringNode;

/**
 * Converts job payloads between the JSON the API speaks and the opaque string the engine stores.
 *
 * <p>The engine deliberately treats payloads as bytes it never looks inside, which keeps
 * {@code dispatch-core} free of a JSON dependency and lets handlers pick their own format. The API
 * speaks JSON and translates at the boundary, which keeps this class small instead of spreading
 * the concern across the controllers.
 */
@Component
public class PayloadCodec {

    private final ObjectMapper objectMapper;
    private final ObjectMapper storedReader;

    public PayloadCodec(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        // A stored row can predate the request limits. Reserve two levels in the response
        // for the job and the list so both endpoints can return the same representation.
        int responseDepth = objectMapper.tokenStreamFactory().streamWriteConstraints().getMaxNestingDepth();
        int depth = Math.min(StreamReadConstraints.defaults().getMaxNestingDepth(), responseDepth - 2);
        JsonFactory factory = JsonFactory.builderWithJackson2Defaults()
                .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(depth).build())
                .build();
        storedReader = JsonMapper.builder(factory).configureForJackson2()
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .build();
    }

    /** JSON from a request body to the string that gets stored. Null becomes {@code {}}. */
    public String toStoredPayload(JsonNode payload) {
        if (payload == null || payload.isNull()) {
            return "{}";
        }
        if (!hasFiniteNumbers(payload)) {
            throw new IllegalArgumentException("Payload numbers must be finite");
        }
        try {
            return escapeUnpairedSurrogates(objectMapper.writeValueAsString(payload));
        } catch (JacksonException e) {
            // Jackson round-tripping a JsonNode it just parsed should not fail.
            throw new IllegalArgumentException("Payload could not be serialized", e);
        }
    }

    // Jackson would write a number that overflowed a double as a quoted string.
    // Both parsers bound the depth before this walk.
    private static boolean hasFiniteNumbers(JsonNode node) {
        if (node.isFloatingPointNumber()) {
            return Double.isFinite(node.doubleValue());
        }
        if (node.isContainer()) {
            for (JsonNode child : node) {
                if (!hasFiniteNumbers(child)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * An unpaired surrogate has no UTF-8 encoding, so the PostgreSQL driver would store it as
     * {@code ?}. In Jackson's output a non-ASCII char can only sit inside a string literal, where
     * the escape denotes the same JSON value.
     */
    private static String escapeUnpairedSurrogates(String json) {
        StringBuilder out = null;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (Character.isHighSurrogate(c)
                    && i + 1 < json.length()
                    && Character.isLowSurrogate(json.charAt(i + 1))) {
                if (out != null) {
                    out.append(c).append(json.charAt(i + 1));
                }
                i++;
            } else if (Character.isSurrogate(c)) {
                if (out == null) {
                    out = new StringBuilder(json.length() + 6).append(json, 0, i);
                }
                out.append(String.format("\\u%04X", (int) c));
            } else if (out != null) {
                out.append(c);
            }
        }
        return out == null ? json : out.toString();
    }

    /**
     * Stored string back to JSON for a response.
     *
     * <p>Keep the original text if it does not yield one value that fits both responses.
     * A hand-written or older row should still be readable.
     */
    public JsonNode fromStoredPayload(String payload) {
        if (payload == null) {
            return NullNode.getInstance();
        }
        try {
            JsonNode value = storedReader.readTree(payload);
            if (value.isMissingNode() || !hasFiniteNumbers(value)) {
                return StringNode.valueOf(payload);
            }
            return value;
        } catch (JacksonException e) {
            return StringNode.valueOf(payload);
        }
    }
}
