package edu.harvard.hms.dbmi.avillach.testsupport.logging;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.lang.reflect.Method;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Fails any test whose run logs a credential: a bearer token, a JWT, a PIC-SURE API key or an OAuth token pair, at any level. Every reactor
 * module runs its tests under it, because the root pom adds this artifact as a test dependency and turns on JUnit extension autodetection.
 *
 * <p> The failure names the logger, the level and the kind of credential, never the logged text, so the test report does not repeat the
 * leak. A test that logs credential-shaped text on purpose carries {@link AllowsCredentialsInLogs} with a reason. In a module whose SLF4J
 * binding is not Logback the extension does nothing.
 */
public class NoCredentialsInLogsExtension implements BeforeEachCallback, AfterEachCallback {

    private static final int MAX_REPORTED = 10;

    private static final boolean LOGBACK_PRESENT = isPresent("ch.qos.logback.classic.turbo.TurboFilter")
        && isPresent("ch.qos.logback.core.spi.FilterReply") && isPresent("org.slf4j.LoggerFactory");

    @Override
    public void beforeEach(ExtensionContext context) {
        if (LOGBACK_PRESENT) {
            CredentialLogFilter.startTest();
        }
    }

    /**
     * Fails the test when any log call since {@link #beforeEach} carried a credential, unless the test method carries
     * {@link AllowsCredentialsInLogs} with a non-blank reason.
     *
     * @throws AssertionError naming each logger, level and credential kind seen, or when the opt-out annotation has a blank reason
     */
    @Override
    public void afterEach(ExtensionContext context) {
        if (!LOGBACK_PRESENT) {
            return;
        }
        List<CredentialSighting> sightings = CredentialLogFilter.drainSightings();
        Optional<AllowsCredentialsInLogs> optOut =
            context.getTestMethod().map(method -> method.getAnnotation(AllowsCredentialsInLogs.class));
        if (optOut.isPresent()) {
            if (optOut.get().reason().isBlank()) {
                throw new AssertionError(
                    "no-credentials-in-logs: @AllowsCredentialsInLogs on " + testName(context)
                        + " needs a reason that says why the test logs one"
                );
            }
            return;
        }
        if (!sightings.isEmpty()) {
            throw new AssertionError(failureMessage(testName(context), sightings));
        }
    }

    /**
     * Builds the failure text for a test that logged credentials.
     *
     * @param testName the test's display name
     * @param sightings every sighting recorded during the test, in order
     * @return a message listing each distinct logger, level and credential kind, capped at ten lines
     */
    static String failureMessage(String testName, List<CredentialSighting> sightings) {
        Set<String> distinct = sightings.stream().map(CredentialSighting::describe).collect(Collectors.toCollection(LinkedHashSet::new));
        String listed = distinct.stream().limit(MAX_REPORTED).map(line -> "  - " + line).collect(Collectors.joining("\n"));
        String more = distinct.size() > MAX_REPORTED ? "\n  - and " + (distinct.size() - MAX_REPORTED) + " more" : "";
        return "no-credentials-in-logs: " + testName + " logged a credential " + sightings.size() + " time(s):\n" + listed + more
            + "\nTake the value out of the log call. Log an identifier, a field name or a size instead. A test that logs credential-shaped"
            + " text on purpose carries @AllowsCredentialsInLogs(reason = \"...\").";
    }

    private static String testName(ExtensionContext context) {
        return context.getTestMethod().map(Method::getName).map(name -> context.getRequiredTestClass().getSimpleName() + "." + name)
            .orElse(context.getDisplayName());
    }

    private static boolean isPresent(String className) {
        try {
            Class.forName(className, false, NoCredentialsInLogsExtension.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }
}
