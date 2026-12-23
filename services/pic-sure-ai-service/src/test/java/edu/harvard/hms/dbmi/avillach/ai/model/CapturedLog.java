package edu.harvard.hms.dbmi.avillach.ai.model;

import java.util.List;

import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/** What this service logs while something runs, with debug logging on. */
final class CapturedLog {

    private CapturedLog() {}

    static List<String> during(Runnable action) {
        Logger ours = (Logger) LoggerFactory.getLogger("edu.harvard.hms.dbmi.avillach");
        Level before = ours.getLevel();
        ListAppender<ILoggingEvent> lines = new ListAppender<>();
        lines.start();
        ours.addAppender(lines);
        ours.setLevel(Level.DEBUG);
        try {
            action.run();
        } finally {
            ours.setLevel(before);
            ours.detachAppender(lines);
        }
        return lines.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }
}
