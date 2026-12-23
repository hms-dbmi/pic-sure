package edu.harvard.hms.dbmi.avillach.ai.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The service-wide debug switch, off by default. Debug lines quote prompts, model replies, code and tool results, which can hold patient
 * data. Off drops every DEBUG and TRACE line, libraries included, so no log level setting can bring them back. On logs this service's own
 * debug lines; a library's still need its log level set.
 */
@Component
public class DebugLogging {

    private static final String SERVICE_PACKAGE = "edu.harvard.hms.dbmi.avillach.ai";
    private static final org.slf4j.Logger log = LoggerFactory.getLogger(DebugLogging.class);

    /**
     * Applies the switch as the service starts, before it takes requests. It holds until the process ends, shutdown included.
     *
     * @param on whether debug lines may be logged
     */
    public DebugLogging(@Value("${picsure.ai.debug-logging}") boolean on) {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        if (on) {
            context.getLogger(SERVICE_PACKAGE).setLevel(Level.DEBUG);
            log.warn(
                "DEBUG LOGGING IS ON (AI_DEBUG_LOGGING): the log may hold patient data. Never use it where the service reaches real data."
            );
        } else {
            context.addTurboFilter(new DropDebug());
        }
    }

    private static final class DropDebug extends TurboFilter {

        @Override
        public FilterReply decide(Marker marker, Logger logger, Level level, String format, Object[] params, Throwable t) {
            return level.isGreaterOrEqual(Level.INFO) ? FilterReply.NEUTRAL : FilterReply.DENY;
        }
    }
}
