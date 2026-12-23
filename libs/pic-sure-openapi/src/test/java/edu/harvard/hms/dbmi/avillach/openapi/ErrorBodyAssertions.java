package edu.harvard.hms.dbmi.avillach.openapi;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultMatcher;

/**
 * Checks that an error response tells the caller what failed without handing over how the service reaches what failed. Any response with a
 * status of 400 or above must not carry a URL ({@code http://} or {@code https://}), a fully qualified class name under {@code java.},
 * {@code javax.}, {@code jakarta.}, {@code org.}, {@code com.} or {@code edu.}, or the value of a configuration property whose key ends in
 * {@code url}, {@code uri}, {@code host}, {@code token}, {@code secret} or {@code password}. Responses below 400 are not checked.
 *
 * <p>Framework-free on purpose (plain {@link AssertionError}), so a consuming module keeps its own assertion library. Use
 * {@link #hidesUpstreamDetail(Environment)} as a MockMvc expectation, or import {@link ErrorBodiesHideUpstreamDetail} to have every request
 * a full-context test sends through MockMvc checked.
 */
public final class ErrorBodyAssertions {

    /**
     * Property values shorter than this are not looked for, because a short test value such as {@code test} or {@code secret} also occurs
     * in ordinary error text.
     */
    static final int MIN_SENSITIVE_VALUE_LENGTH = 8;

    private static final int FIRST_ERROR_STATUS = 400;
    private static final Pattern URL = Pattern.compile("https?://", Pattern.CASE_INSENSITIVE);
    private static final Pattern CLASS_NAME =
        Pattern.compile("(?<![\\w.$])(?:java|javax|jakarta|org|com|edu)\\.(?:[a-z_][\\w]*\\.)*[A-Z][\\w$]*");
    private static final List<String> SENSITIVE_KEY_SUFFIXES = List.of("url", "uri", "host", "token", "secret", "password");
    private static final Set<String> MACHINE_SOURCES =
        Set.of(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);

    private ErrorBodyAssertions() {}

    /**
     * Asserts that an error body carries no upstream detail. Does nothing when {@code status} is below 400.
     *
     * @param status the response status
     * @param body the response body as text
     * @param sensitiveValues configuration values the body must not contain, as {@link #sensitiveValues(Environment)} collects them
     * @throws AssertionError naming every URL, class name and configuration value found in the body
     */
    public static void assertHidesUpstreamDetail(int status, String body, Collection<String> sensitiveValues) {
        if (status < FIRST_ERROR_STATUS || body == null || body.isEmpty()) {
            return;
        }
        List<String> problems = new ArrayList<>();
        if (URL.matcher(body).find()) {
            problems.add("a URL");
        }
        Matcher className = CLASS_NAME.matcher(body);
        while (className.find()) {
            problems.add("the class name " + className.group());
        }
        for (String value : sensitiveValues) {
            if (value.length() >= MIN_SENSITIVE_VALUE_LENGTH && body.contains(value)) {
                problems.add("the configured value " + value);
            }
        }
        if (!problems.isEmpty()) {
            throw new AssertionError("A " + status + " body carries upstream detail: " + String.join(", ", problems) + "\nBody: " + body);
        }
    }

    /**
     * Collects the values of the configuration properties an error body must never repeat: every property whose key ends in {@code url},
     * {@code uri}, {@code host}, {@code token}, {@code secret} or {@code password}, case ignored. The process environment and JVM system
     * properties are skipped, because what they hold depends on the machine running the test rather than on the service's configuration. A
     * value that cannot be resolved, or is shorter than eight characters, is left out.
     *
     * @param environment the application context's environment
     * @return the values, empty when the environment does not expose its property sources
     */
    public static Set<String> sensitiveValues(Environment environment) {
        Set<String> values = new TreeSet<>();
        if (!(environment instanceof ConfigurableEnvironment configurable)) {
            return values;
        }
        for (PropertySource<?> source : configurable.getPropertySources()) {
            if (MACHINE_SOURCES.contains(source.getName()) || !(source instanceof EnumerablePropertySource<?> enumerable)) {
                continue;
            }
            for (String key : enumerable.getPropertyNames()) {
                if (isSensitiveKey(key)) {
                    String value = resolve(environment, key);
                    if (value != null && value.strip().length() >= MIN_SENSITIVE_VALUE_LENGTH) {
                        values.add(value.strip());
                    }
                }
            }
        }
        return values;
    }

    /**
     * A MockMvc expectation that applies {@link #assertHidesUpstreamDetail(int, String, Collection)} to the response, reading the sensitive
     * values from {@code environment} when the response arrives, so properties registered by a {@code @DynamicPropertySource} are included.
     *
     * @param environment the application context's environment
     * @return the expectation
     */
    public static ResultMatcher hidesUpstreamDetail(Environment environment) {
        return (MvcResult result) -> assertHidesUpstreamDetail(
            result.getResponse().getStatus(), result.getResponse().getContentAsString(), sensitiveValues(environment)
        );
    }

    private static boolean isSensitiveKey(String key) {
        String lower = key.toLowerCase(Locale.ROOT);
        return SENSITIVE_KEY_SUFFIXES.stream().anyMatch(lower::endsWith);
    }

    private static String resolve(Environment environment, String key) {
        try {
            return environment.getProperty(key);
        } catch (IllegalArgumentException unresolvable) {
            return null;
        }
    }
}
