package edu.harvard.hms.dbmi.avillach.auth.service.impl.authentication;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Describes identity provider responses for log lines without their values. Token responses carry access, ID and refresh tokens, and
 * introspection responses carry the RAS passport, so a login log line names the fields a response had, or the OAuth error code it returned,
 * and never prints the response.
 */
final class LoggableJson {

    private static final Pattern SAFE_FIELD_NAME = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
    private static final Pattern OAUTH_ERROR_CODE = Pattern.compile("[a-z_]{1,64}");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private LoggableJson() {}

    /**
     * Lists the top-level field names of a JSON object.
     *
     * @param node the response; may be null
     * @return each field name in response order, with any name that is not a short identifier replaced by {@code ?}; empty for null or a
     *         node that is not an object
     */
    static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        if (node == null || !node.isObject()) {
            return names;
        }
        node.fieldNames().forEachRemaining(name -> names.add(SAFE_FIELD_NAME.matcher(name).matches() ? name : "?"));
        return names;
    }

    /**
     * Summarises an error response body from an identity provider.
     *
     * @param body the raw response body; may be null
     * @return {@code error=<code>} when the body is a JSON object whose {@code error} is an OAuth error code such as {@code invalid_grant},
     *         otherwise the body's field names or its length
     */
    static String errorSummary(String body) {
        if (body == null || body.isBlank()) {
            return "empty body";
        }
        try {
            JsonNode node = MAPPER.readTree(body);
            if (node != null && node.isObject()) {
                JsonNode error = node.get("error");
                if (error != null && error.isTextual() && OAUTH_ERROR_CODE.matcher(error.asText()).matches()) {
                    return "error=" + error.asText();
                }
                return "fields " + fieldNames(node);
            }
        } catch (JsonProcessingException e) {
            return "non-JSON body of " + body.length() + " characters";
        }
        return "body of " + body.length() + " characters";
    }
}
