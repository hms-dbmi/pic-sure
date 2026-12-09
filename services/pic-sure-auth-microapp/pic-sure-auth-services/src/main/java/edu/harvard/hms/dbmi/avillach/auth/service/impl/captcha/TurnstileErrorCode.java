package edu.harvard.hms.dbmi.avillach.auth.service.impl.captcha;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

/**
 * The error codes Cloudflare Turnstile documents for its siteverify response, plus {@link #UNKNOWN} for anything else. Log lines use these
 * constants instead of the strings Cloudflare returned, so a log line can only ever contain one of the values listed here.
 */
enum TurnstileErrorCode {
    MISSING_INPUT_SECRET("missing-input-secret"), INVALID_INPUT_SECRET("invalid-input-secret"), MISSING_INPUT_RESPONSE(
        "missing-input-response"
    ), INVALID_INPUT_RESPONSE("invalid-input-response"), BAD_REQUEST("bad-request"), TIMEOUT_OR_DUPLICATE(
        "timeout-or-duplicate"
    ), INTERNAL_ERROR(
        "internal-error"
    ), INVALID_WIDGET_ID("invalid-widget-id"), INVALID_PARSED_SECRET("invalid-parsed-secret"), UNKNOWN("unknown");

    private static final Map<String, TurnstileErrorCode> BY_WIRE_VALUE = Arrays.stream(values()).filter(code -> code != UNKNOWN)
        .collect(Collectors.toUnmodifiableMap(code -> code.wireValue, Function.identity()));

    private final String wireValue;

    TurnstileErrorCode(String wireValue) {
        this.wireValue = wireValue;
    }

    /**
     * @return the code as Cloudflare documents it, for example {@code timeout-or-duplicate}
     */
    String wireValue() {
        return wireValue;
    }

    /**
     * Looks up the documented code that matches a value from the siteverify response.
     *
     * @param value one entry of the response's {@code error-codes} array; may be null
     * @return the matching code, or {@link #UNKNOWN} when the value is not a documented code
     */
    static TurnstileErrorCode fromWireValue(String value) {
        return value == null ? UNKNOWN : BY_WIRE_VALUE.getOrDefault(value, UNKNOWN);
    }

    /**
     * Maps every entry of a siteverify {@code error-codes} array to its documented code.
     *
     * @param errorCodes the {@code error-codes} node of the response; a missing or non-array node yields an empty list
     * @return the documented wire value of each entry, or {@code unknown} for entries that are not documented codes, in response order
     */
    static List<String> loggableValues(JsonNode errorCodes) {
        if (errorCodes == null || !errorCodes.isArray()) {
            return List.of();
        }
        return StreamSupport.stream(errorCodes.spliterator(), false).map(node -> fromWireValue(node.isTextual() ? node.asText() : null))
            .map(TurnstileErrorCode::wireValue).toList();
    }
}
