package edu.harvard.dbmi.avillach.secretscanning.web;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The matches in a delivery body, read leniently: unknown fields are ignored, a URL, source or type that isn't a string counts as absent,
 * an element without a non-blank string token is skipped and counted, and a repeated token keeps its first element.
 */
record ParsedDelivery(List<Match> matches, int skipped) {

    private static final ObjectReader JSON = new ObjectMapper().reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** Empty when the body is not a JSON array of objects. */
    static Optional<ParsedDelivery> parse(byte[] body) {
        JsonNode root;
        try {
            root = JSON.readTree(body);
        } catch (IOException e) {
            return Optional.empty();
        }
        if (root == null || !root.isArray()) {
            return Optional.empty();
        }
        Map<String, Match> byToken = new LinkedHashMap<>();
        int skipped = 0;
        for (JsonNode element : root) {
            if (!element.isObject()) {
                return Optional.empty();
            }
            String token = text(element, "token");
            if (!StringUtils.hasText(token)) {
                skipped++;
                continue;
            }
            byToken.putIfAbsent(token, new Match(token, text(element, "url"), text(element, "source"), text(element, "type")));
        }
        return Optional.of(new ParsedDelivery(List.copyOf(byToken.values()), skipped));
    }

    private static String text(JsonNode element, String field) {
        JsonNode value = element.get(field);
        return value != null && value.isTextual() ? value.textValue() : null;
    }
}
