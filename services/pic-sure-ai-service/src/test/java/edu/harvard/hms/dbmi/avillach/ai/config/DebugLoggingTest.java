package edu.harvard.hms.dbmi.avillach.ai.config;

import java.io.IOException;
import java.util.List;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The switch as a deployment sets it: through application.yml and AI_DEBUG_LOGGING. */
class DebugLoggingTest {

    private static final Logger ROOT = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    private static final Logger SERVICE = (Logger) LoggerFactory.getLogger("edu.harvard.hms.dbmi.avillach.ai.chat.SomeClass");
    private static final Logger LIBRARY = (Logger) LoggerFactory.getLogger("org.springframework.ai.bedrock.SomeClass");

    private final ListAppender<ILoggingEvent> captured = new ListAppender<>();
    private final Level rootBefore = ROOT.getLevel();
    private final ApplicationContextRunner runner =
        new ApplicationContextRunner().withUserConfiguration(DebugLogging.class).withInitializer(context -> {
            try {
                new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))
                    .forEach(context.getEnvironment().getPropertySources()::addLast);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });

    @BeforeEach
    void capture() {
        captured.start();
        ROOT.addAppender(captured);
    }

    @AfterEach
    void restore() {
        ROOT.detachAppender(captured);
        ROOT.setLevel(rootBefore);
        LIBRARY.setLevel(null);
        ROOT.getLoggerContext().resetTurboFilterList();
        ROOT.getLoggerContext().getLogger("edu.harvard.hms.dbmi.avillach.ai").setLevel(null);
    }

    @Test
    void unsetIsOffAndNoLogLevelBringsDebugLinesBack() {
        runner.run(context -> {
            assertTrue(context.isRunning());
            ROOT.setLevel(Level.TRACE);
            LIBRARY.setLevel(Level.TRACE);
            captured.list.clear();

            SERVICE.debug("d");
            SERVICE.trace("t");
            LIBRARY.debug("d");
            LIBRARY.trace("t");
            SERVICE.info("kept");
            LIBRARY.warn("kept too");

            assertEquals(List.of("kept", "kept too"), messages());
            assertFalse(SERVICE.isDebugEnabled());
        });
    }

    @Test
    void offStillDropsDebugLinesWhileTheServiceShutsDown() {
        runner.run(context -> {
        });
        ROOT.setLevel(Level.TRACE);
        captured.list.clear();

        SERVICE.debug("closing");

        assertEquals(List.of(), messages());
    }

    @Test
    void onTurnsOnTheServicesDebugLinesByItselfAndLeavesLibrariesToTheirOwnLevel() {
        runner.withPropertyValues("AI_DEBUG_LOGGING=true").run(context -> {
            captured.list.clear();

            SERVICE.debug("service");
            LIBRARY.setLevel(Level.INFO);
            LIBRARY.debug("not asked for");
            LIBRARY.setLevel(Level.DEBUG);
            LIBRARY.debug("asked for");

            assertEquals(List.of("service", "asked for"), messages());
        });
    }

    @Test
    void theStartUpWarningIsLoggedWhenOn() {
        runner.withPropertyValues("AI_DEBUG_LOGGING=true").run(context -> assertEquals(1, warnings(), messages().toString()));
    }

    @Test
    void theStartUpWarningIsNotLoggedWhenOff() {
        runner.run(context -> assertEquals(0, warnings(), messages().toString()));
        runner.withPropertyValues("AI_DEBUG_LOGGING=false").run(context -> assertEquals(0, warnings(), messages().toString()));
    }

    private long warnings() {
        return captured.list.stream().filter(e -> e.getLevel() == Level.WARN && e.getFormattedMessage().contains("patient data")).count();
    }

    private List<String> messages() {
        return captured.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }
}
