package edu.harvard.dbmi.avillach.logging.config;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Settings of the audit logging service, read once from the environment at startup.
 *
 * @param auditApiKey key callers present in {@code X-API-Key}
 * @param app application name written to every audit record
 * @param platform platform identifier written to every audit record
 * @param environment deployment environment written to every audit record
 * @param hostname host name written to every audit record
 * @param nihIco NIH institute or center that owns the deployment, written to every audit record as {@code nih_ico}, or null when
 *        {@code NIH_ICO} is unset or blank
 * @param cadrName name of the controlled-access data repository, written to every audit record as {@code cadr_name}, or null when
 *        {@code CADR_NAME} is unset or blank
 * @param port HTTP listen port
 * @param allowedOrigin CORS allowed origin, {@code *} for any
 * @param jwtClaimMapping token claim name to audit record field name
 */
public record AppConfig(
    String auditApiKey, String app, String platform, String environment, String hostname, String nihIco, String cadrName, int port,
    String allowedOrigin, Map<String, String> jwtClaimMapping
) {

    /**
     * Record fields the audit service fills from the event, the request, or its own settings. A token claim mapped onto one of them would
     * replace the real value, or stand in for it when the event leaves it empty, so a claim mapping may not target them.
     */
    public static final Set<String> RESERVED_FIELDS = Set.of(
        "_time", "event_type", "action", "client_type", "caller", "session_id", "app", "platform", "environment", "hostname", "request_id",
        "method", "url", "query_string", "src_ip", "dest_ip", "dest_port", "http_user_agent", "http_content_type", "status", "bytes",
        "duration", "referrer", "metadata", "error"
    );

    private static final Map<String, String> DEFAULT_JWT_CLAIM_MAPPING = Map.ofEntries(
        Map.entry("sub", "subject"), Map.entry("email", "user_email"), Map.entry("name", "user_name"), Map.entry("userid", "user_id"),
        Map.entry("preferred_username", "preferred_username"), Map.entry("org", "user_org"), Map.entry("country_name", "user_country_name"),
        Map.entry("nih_ico", "nih_ico"), Map.entry("eRA_commons_id", "eRA_commons_id"),
        Map.entry("user_permission_group", "user_permission_group"), Map.entry("uuid", "uuid"), Map.entry("roles", "roles"),
        Map.entry("idp", "user_id_provider"), Map.entry("cadr_name", "cadr_name")
    );

    /**
     * Validates the claim mapping.
     *
     * @throws IllegalStateException when the claim mapping maps a claim onto a field in {@link #RESERVED_FIELDS}
     */
    public AppConfig {
        rejectReservedTargets(jwtClaimMapping);
    }

    public static AppConfig fromEnvironment() {
        return fromEnvironment(System::getenv);
    }

    public static AppConfig fromEnvironment(Function<String, String> env) {
        String auditApiKey = env.apply("LOGGING_API_KEY");
        if (auditApiKey == null || auditApiKey.isBlank()) {
            throw new IllegalStateException("LOGGING_API_KEY environment variable is required");
        }

        String app = getOrDefault(env, "APP", "unknown");
        String platform = getOrDefault(env, "PLATFORM", "unknown");
        String environment = getOrDefault(env, "ENVIRONMENT", "unknown");
        String hostname = getOrDefault(env, "HOSTNAME", getSystemHostname());
        String nihIco = getOrDefault(env, "NIH_ICO", null);
        String cadrName = getOrDefault(env, "CADR_NAME", null);
        String allowedOrigin = getOrDefault(env, "ALLOWED_ORIGIN", "*");

        int port = parsePort(env.apply("PORT"));

        Map<String, String> jwtClaimMapping = parseJwtClaimMapping(env.apply("JWT_CLAIM_MAPPING"));

        return new AppConfig(auditApiKey, app, platform, environment, hostname, nihIco, cadrName, port, allowedOrigin, jwtClaimMapping);
    }

    private static String getOrDefault(Function<String, String> env, String key, String defaultValue) {
        String value = env.apply(key);
        return (value != null && !value.isBlank()) ? value : defaultValue;
    }

    private static int parsePort(String portStr) {
        if (portStr == null || portStr.isBlank()) {
            return 8080;
        }
        try {
            int port = Integer.parseInt(portStr.trim());
            if (port < 1 || port > 65535) {
                throw new IllegalStateException("PORT must be between 1 and 65535, got: " + port);
            }
            return port;
        } catch (NumberFormatException e) {
            throw new IllegalStateException("PORT must be a valid integer, got: " + portStr);
        }
    }

    private static Map<String, String> parseJwtClaimMapping(String json) {
        if (json == null || json.isBlank()) {
            return DEFAULT_JWT_CLAIM_MAPPING;
        }
        try {
            ObjectMapper mapper = new ObjectMapper();
            return mapper.readValue(json, new TypeReference<Map<String, String>>() {});
        } catch (Exception e) {
            throw new IllegalStateException("JWT_CLAIM_MAPPING must be valid JSON object, got: " + json, e);
        }
    }

    private static void rejectReservedTargets(Map<String, String> claimMapping) {
        if (claimMapping == null) {
            return;
        }
        List<String> clashes = claimMapping.entrySet().stream().filter(entry -> entry.getValue() != null)
            .filter(entry -> RESERVED_FIELDS.contains(entry.getValue())).map(entry -> entry.getKey() + " -> " + entry.getValue()).sorted()
            .toList();
        if (!clashes.isEmpty()) {
            throw new IllegalStateException("JWT_CLAIM_MAPPING must not map a claim onto a field the audit service sets: " + clashes);
        }
    }

    private static String getSystemHostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "unknown";
        }
    }
}
