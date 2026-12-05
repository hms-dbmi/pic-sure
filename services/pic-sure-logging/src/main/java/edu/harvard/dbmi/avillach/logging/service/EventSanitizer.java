package edu.harvard.dbmi.avillach.logging.service;

import java.net.Inet6Address;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks the fields of one audit event. A value that fails its check is replaced or dropped and the event is still written: senders pass
 * through client-controlled headers, so one bad value must not cost the whole event. Each failure records the output field name in
 * {@code invalid_fields} and, for scalar values, the original (truncated) in {@code invalid_values}, with the characters free-text cleaning
 * strips written as backslash-u escapes so the original can't reintroduce them. Null or blank optional values count as absent and are not
 * flagged.
 *
 * <p>Not thread-safe: create one per event.
 */
final class EventSanitizer {

    private static final int MAX_STRING_LENGTH = 2000;
    private static final int MAX_NESTED_STRING_LENGTH = 10_240;
    private static final int MAX_INVALID_VALUE_LENGTH = 256;

    static final Pattern EVENT_TYPE = Pattern.compile("[A-Z][A-Z0-9_]{0,31}");
    static final Pattern ACTION = Pattern.compile("(?=.{1,64}$)[A-Za-z][A-Za-z0-9_-]*(\\.[A-Za-z0-9_-]+)*");
    static final Pattern CLIENT_TYPE = Pattern.compile("[a-z][a-z0-9-]{0,31}");
    static final Pattern CALLER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:-]{0,63}");
    static final Pattern SESSION_ID = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");
    static final Pattern METHOD = Pattern.compile("[A-Z]{3,10}");

    private static final String OCTET = "(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)";
    private static final Pattern IPV4 = Pattern.compile("(" + OCTET + "\\.){3}" + OCTET);
    private static final Pattern IPV6_CHARS = Pattern.compile("[0-9A-Fa-f:.]+");
    private static final Pattern UNSAFE_TEXT =
        Pattern.compile("[\\x00-\\x1F\\x7F-\\x9F\\u2028\\u2029\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]");

    private final Set<String> invalidFields = new LinkedHashSet<>();
    private final Map<String, String> invalidValues = new LinkedHashMap<>();

    /** Missing or blank becomes {@code UNKNOWN}; anything else that fails the pattern becomes {@code INVALID}. */
    String eventType(String value) {
        if (value == null || value.isBlank()) {
            flag("event_type", value);
            return "UNKNOWN";
        }
        if (!EVENT_TYPE.matcher(value).matches()) {
            flag("event_type", value);
            return "INVALID";
        }
        return value;
    }

    String matching(String field, String value, Pattern pattern) {
        if (isAbsent(value)) {
            return null;
        }
        if (pattern.matcher(value).matches()) {
            return value;
        }
        flag(field, value);
        return null;
    }

    /** Accepts a dotted-quad IPv4 or an IPv6 literal, without zone IDs or brackets. Never resolves names. */
    String ipLiteral(String field, String value) {
        if (isAbsent(value)) {
            return null;
        }
        if (IPV4.matcher(value).matches() || isIpv6Literal(value)) {
            return value;
        }
        flag(field, value);
        return null;
    }

    <N extends Number> N inRange(String field, N value, long min, long max) {
        if (value == null) {
            return null;
        }
        if (value.longValue() >= min && value.longValue() <= max) {
            return value;
        }
        flag(field, String.valueOf(value));
        return null;
    }

    /** Strips control, line-separator and bidi characters, then truncates. Only stripping is flagged; truncation alone is expected. */
    String freeText(String field, String value) {
        if (isAbsent(value)) {
            return null;
        }
        String cleaned = UNSAFE_TEXT.matcher(value).replaceAll("");
        if (cleaned.length() != value.length()) {
            flag(field, value);
        }
        return truncate(cleaned, MAX_STRING_LENGTH);
    }

    /** Keeps the first {@code maxKeys} entries and truncates strings at any depth. Either change flags the field. */
    Map<String, Object> nested(String field, Map<String, Object> map, int maxKeys) {
        if (map == null || map.isEmpty()) {
            return null;
        }
        if (map.size() > maxKeys) {
            flag(field, null);
        }
        LinkedHashMap<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            if (result.size() == maxKeys) {
                break;
            }
            result.put(entry.getKey(), truncateNested(field, entry.getValue()));
        }
        return result;
    }

    void flag(String field, String original) {
        invalidFields.add(field);
        if (original != null) {
            invalidValues.putIfAbsent(field, escapeUnsafe(truncate(original, MAX_INVALID_VALUE_LENGTH)));
        }
    }

    void putFindings(Map<String, Object> fields) {
        if (!invalidFields.isEmpty()) {
            fields.put("invalid_fields", List.copyOf(invalidFields));
        }
        if (!invalidValues.isEmpty()) {
            fields.put("invalid_values", invalidValues);
        }
    }

    private static String escapeUnsafe(String value) {
        return UNSAFE_TEXT.matcher(value).replaceAll(m -> Matcher.quoteReplacement("\\u%04X".formatted((int) m.group().charAt(0))));
    }

    private static String truncate(String value, int maxLength) {
        return value.length() > maxLength ? value.substring(0, maxLength) : value;
    }

    private Object truncateNested(String field, Object value) {
        if (value instanceof String s && s.length() > MAX_NESTED_STRING_LENGTH) {
            flag(field, null);
            return truncate(s, MAX_NESTED_STRING_LENGTH);
        }
        if (value instanceof Map<?, ?> map) {
            LinkedHashMap<Object, Object> result = new LinkedHashMap<>();
            map.forEach((k, v) -> result.put(k, truncateNested(field, v)));
            return result;
        }
        if (value instanceof List<?> list) {
            List<Object> result = new ArrayList<>(list.size());
            list.forEach(v -> result.add(truncateNested(field, v)));
            return result;
        }
        return value;
    }

    private static boolean isIpv6Literal(String value) {
        if (!value.contains(":") || !IPV6_CHARS.matcher(value).matches()) {
            return false;
        }
        try {
            Inet6Address.ofLiteral(value);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isAbsent(String value) {
        return value == null || value.isBlank();
    }
}
