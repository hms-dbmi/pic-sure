package edu.harvard.hms.dbmi.avillach.testsupport.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import org.slf4j.ILoggerFactory;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import org.slf4j.helpers.FormattingTuple;
import org.slf4j.helpers.MessageFormatter;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * A Logback turbo filter that inspects every log call made through the context, at every level, and records each one whose formatted
 * message or throwable message matches a {@link CredentialPattern}. A turbo filter runs before the level check, so a DEBUG call made while
 * the logger sits at INFO is still inspected. A call guarded by an explicit {@code isDebugEnabled()} check is inspected only when the test
 * enables that level. It never changes whether an event is logged.
 */
final class CredentialLogFilter extends TurboFilter {

    private static final int MAX_CAUSE_DEPTH = 10;

    private static final CredentialLogFilter INSTANCE = new CredentialLogFilter();

    private final Queue<CredentialSighting> sightings = new ConcurrentLinkedQueue<>();

    private final ThreadLocal<Boolean> inspecting = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private CredentialLogFilter() {
        setName("no-credentials-in-logs");
        start();
    }

    /**
     * Adds the filter to the SLF4J logger context when that context is Logback's and the filter is not already on it, then forgets every
     * sighting recorded so far. A Spring Boot context start resets the Logback context and drops every turbo filter, so this runs before
     * each test rather than once.
     */
    static void startTest() {
        ILoggerFactory factory = LoggerFactory.getILoggerFactory();
        if (factory instanceof LoggerContext context && !context.getTurboFilterList().contains(INSTANCE)) {
            context.addTurboFilter(INSTANCE);
        }
        INSTANCE.sightings.clear();
    }

    /**
     * Removes and returns every sighting recorded since the last {@link #startTest()}.
     *
     * @return the sightings in the order they were recorded; empty when SLF4J is bound to something other than Logback
     */
    static List<CredentialSighting> drainSightings() {
        List<CredentialSighting> drained = new ArrayList<>();
        CredentialSighting next;
        while ((next = INSTANCE.sightings.poll()) != null) {
            drained.add(next);
        }
        return drained;
    }

    @Override
    public FilterReply decide(Marker marker, Logger logger, Level level, String format, Object[] params, Throwable t) {
        if (format == null || inspecting.get()) {
            return FilterReply.NEUTRAL;
        }
        inspecting.set(Boolean.TRUE);
        try {
            FormattingTuple formatted = MessageFormatter.arrayFormat(format, params);
            Throwable throwable = t != null ? t : formatted.getThrowable();
            Optional<CredentialPattern> match = CredentialPattern.firstMatch(formatted.getMessage());
            if (match.isEmpty()) {
                match = firstMatchInThrowable(throwable);
            }
            match.ifPresent(pattern -> sightings.add(new CredentialSighting(logger.getName(), level.toString(), pattern)));
        } catch (RuntimeException ignored) {
            return FilterReply.NEUTRAL;
        } finally {
            inspecting.set(Boolean.FALSE);
        }
        return FilterReply.NEUTRAL;
    }

    private static Optional<CredentialPattern> firstMatchInThrowable(Throwable throwable) {
        Throwable current = throwable;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            Optional<CredentialPattern> match = CredentialPattern.firstMatch(current.getMessage());
            if (match.isPresent()) {
                return match;
            }
            current = current.getCause();
        }
        return Optional.empty();
    }
}
