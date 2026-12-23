package edu.harvard.hms.dbmi.avillach.conventions;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

/**
 * The gateway's audit labelling as its {@code application.yml} ships it: the label table under
 * {@code picsure.gateway.audit.routes}, the event skip list under {@code picsure.gateway.audit.skip-contains}, and the
 * proxy routes under {@code spring.cloud.gateway.server.webmvc.routes}. The lookups mirror the gateway's
 * {@code AuditLoggingFilter}: the first table entry whose pattern matches the whole path and whose method is blank or
 * equal to the request's wins, and a request that matches none is recorded as {@code OTHER} with its HTTP method as the
 * action.
 *
 * @param routes the label table in declared order
 * @param skipContains path fragments whose requests get no event
 * @param proxyRoutes the gateway's proxy routes by id
 */
public record GatewayAuditTable(List<Entry> routes, List<String> skipContains, Map<String, ProxyRoute> proxyRoutes) {

    /** The gateway module, relative to the reactor root. */
    public static final String GATEWAY_MODULE = "services/pic-sure-gateway";

    private static final String APPLICATION_YML = "src/main/resources/application.yml";
    private static final List<String> SKIPPED_SUFFIXES = List.of("/system/status", "/openapi.json");
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    /**
     * Reads the gateway's shipped configuration.
     *
     * @param reactorRoot the repository root
     * @return the parsed table
     * @throws UncheckedIOException when the file cannot be read
     */
    public static GatewayAuditTable load(Path reactorRoot) {
        try (Reader reader = Files.newBufferedReader(reactorRoot.resolve(GATEWAY_MODULE).resolve(APPLICATION_YML), StandardCharsets.UTF_8)) {
            return parse(reader);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Parses gateway configuration text.
     *
     * @param yaml the content of the gateway's {@code application.yml}
     * @return the parsed table
     * @throws IllegalArgumentException when an entry has no pattern, event type or action
     */
    public static GatewayAuditTable parse(Reader yaml) {
        JsonNode root = read(yaml);
        JsonNode audit = root.path("picsure").path("gateway").path("audit");
        List<Entry> routes = new ArrayList<>();
        for (JsonNode route : audit.path("routes")) {
            routes.add(new Entry(
                routes.size(),
                Pattern.compile(required(route, "pattern")),
                route.path("method").asText("").isBlank() ? null : route.path("method").asText().trim().toUpperCase(Locale.ROOT),
                required(route, "event-type"),
                required(route, "action")
            ));
        }
        List<String> skipContains = new ArrayList<>();
        audit.path("skip-contains").forEach(fragment -> skipContains.add(fragment.asText()));
        Map<String, ProxyRoute> proxyRoutes = new LinkedHashMap<>();
        for (JsonNode route : root.path("spring").path("cloud").path("gateway").path("server").path("webmvc").path("routes")) {
            String id = route.path("id").asText();
            proxyRoutes.put(id, new ProxyRoute(id, shortcut(route.path("predicates"), "Path"), shortcut(route.path("filters"), "StripPrefix") != null));
        }
        return new GatewayAuditTable(List.copyOf(routes), List.copyOf(skipContains), proxyRoutes);
    }

    /**
     * Reads {@code server.servlet.context-path} from a module's shipped {@code application.yml}.
     *
     * @param reactorRoot the repository root
     * @param module the module path relative to the root
     * @return the context path, empty when the module ships no {@code application.yml} or sets none
     * @throws UncheckedIOException when the file exists and cannot be read
     */
    public static String contextPath(Path reactorRoot, String module) {
        Path file = reactorRoot.resolve(module).resolve(APPLICATION_YML);
        if (!Files.isRegularFile(file)) {
            return "";
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            return contextPath(reader);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * @param yaml the content of a module's {@code application.yml}
     * @return its {@code server.servlet.context-path}, empty when unset
     */
    public static String contextPath(Reader yaml) {
        return read(yaml).path("server").path("servlet").path("context-path").asText("");
    }

    /**
     * @param path the decoded request path
     * @param method the HTTP method
     * @return the entry the gateway labels the request with, empty when it is recorded as {@code OTHER}
     */
    public Optional<Entry> firstMatch(String path, String method) {
        return routes.stream().filter(entry -> entry.matches(path, method)).findFirst();
    }

    /**
     * @param path the decoded request path
     * @param method the HTTP method
     * @return whether the gateway drops the request's event, as {@code AuditLoggingFilter.skipsEvent} does
     */
    public boolean skipsEvent(String path, String method) {
        return "OPTIONS".equalsIgnoreCase(method)
            || SKIPPED_SUFFIXES.stream().anyMatch(path::endsWith)
            || skipContains.stream().anyMatch(path::contains);
    }

    private static JsonNode read(Reader yaml) {
        try {
            JsonNode root = YAML.readTree(yaml);
            return root == null ? YAML.createObjectNode() : root;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String required(JsonNode route, String field) {
        String value = route.path(field).asText("");
        if (value.isBlank()) {
            throw new IllegalArgumentException("gateway audit route " + route + " has no " + field);
        }
        return value;
    }

    private static String shortcut(JsonNode list, String name) {
        for (JsonNode item : list) {
            String text = item.asText("");
            if (text.startsWith(name + "=")) {
                String value = text.substring(name.length() + 1);
                int comma = value.indexOf(',');
                return (comma >= 0 ? value.substring(0, comma) : value).trim();
            }
        }
        return null;
    }

    /**
     * One entry of the gateway's label table.
     *
     * @param index the entry's position in the table, from 0
     * @param pattern the expression the whole path must match
     * @param method the method the entry applies to, null for any
     * @param eventType the event type it records
     * @param action the action it records
     */
    public record Entry(int index, Pattern pattern, String method, String eventType, String action) {

        /**
         * @param path the decoded request path
         * @param requestMethod the HTTP method
         * @return whether this entry labels the request, ignoring entries before it
         */
        public boolean matches(String path, String requestMethod) {
            return pattern.matcher(path).matches() && (method == null || method.equals(requestMethod));
        }

        /** @return the entry as {@code type/action} */
        public String label() {
            return eventType + "/" + action;
        }

        /** @return the entry as it reads in the table, for violation text */
        public String describe() {
            return "entry " + index + " (" + (method == null ? "any method" : method) + " " + pattern.pattern() + " -> " + label() + ")";
        }
    }

    /**
     * One of the gateway's proxy routes.
     *
     * @param id the route id
     * @param path its {@code Path} predicate, null when it has none
     * @param stripsPrefix whether it carries a {@code StripPrefix} filter, so the service sees a shorter path than the client sent
     */
    public record ProxyRoute(String id, String path, boolean stripsPrefix) {

        /**
         * @param requestPath a public request path
         * @return whether the route's {@code Path} predicate matches it, for the exact and trailing {@code /**} forms
         */
        public boolean forwards(String requestPath) {
            if (path == null) {
                return false;
            }
            if (path.endsWith("/**")) {
                String base = path.substring(0, path.length() - "/**".length());
                return requestPath.equals(base) || requestPath.startsWith(base + "/");
            }
            return requestPath.equals(path);
        }
    }
}
