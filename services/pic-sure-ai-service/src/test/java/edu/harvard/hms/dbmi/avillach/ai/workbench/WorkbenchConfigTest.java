package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkbenchConfigTest {

    private static final String IMAGE = "sha256:" + "a".repeat(64);

    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(WorkbenchConfig.class)
        // The application's conversions (SpringApplication sets them; the test runner does not): "60m" to a Duration.
        .withInitializer(context -> context.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance()))
        .withPropertyValues("picsure.ai.enabled=true", "picsure.ai.workbench.enabled=true", "picsure.ai.workbench.sweep-on-start=false");

    @Test
    void theRealRunnerIsTheWorkbenchWhenEnabledWithAnImage() {
        runner.withPropertyValues("picsure.ai.workbench.sandbox-image=" + IMAGE).run(context -> {
            assertInstanceOf(SandboxRunner.class, context.getBean(AnalysisWorkbench.class));
            assertNotNull(context.getBean(ViewSink.class));
        });
    }

    @Test
    void aBlankImageFailsStartupNamingTheSetting() {
        runner.run(context -> {
            assertTrue(context.getStartupFailure() != null);
            assertTrue(rootMessage(context.getStartupFailure()).contains("sandbox-image"), rootMessage(context.getStartupFailure()));
        });
    }

    @Test
    void onlyDockerAndPodmanAreAcceptedAsTheRuntime() {
        runner.withPropertyValues("picsure.ai.workbench.sandbox-image=" + IMAGE, "picsure.ai.workbench.runtime=rkt").run(context -> {
            assertTrue(context.getStartupFailure() != null);
            assertTrue(rootMessage(context.getStartupFailure()).contains("runtime"));
        });
        runner.withPropertyValues("picsure.ai.workbench.sandbox-image=" + IMAGE, "picsure.ai.workbench.runtime=podman")
            .run(context -> assertNull(context.getStartupFailure()));
    }

    @Test
    void aWorkbenchSuppliedByTheApplicationIsLeftAlone() {
        runner.withBean(AnalysisWorkbench.class, () -> Mockito.mock(AnalysisWorkbench.class)).run(context -> {
            assertNull(context.getStartupFailure());
            assertTrue(context.getBeansOfType(SandboxRunner.class).isEmpty());
        });
    }

    @Test
    void withTheFlagOffThereIsNoWorkbench() {
        new ApplicationContextRunner().withUserConfiguration(WorkbenchConfig.class)
            .withPropertyValues(
                "picsure.ai.enabled=true", "picsure.ai.workbench.enabled=false", "picsure.ai.workbench.sandbox-image=" + IMAGE
            ).run(context -> assertTrue(context.getBeansOfType(AnalysisWorkbench.class).isEmpty()));
    }

    @Test
    void closingTheContextEndsSessionsAndStopsTheReaper() {
        AtomicReference<SandboxRunner> seen = new AtomicReference<>();
        runner.withPropertyValues("picsure.ai.workbench.sandbox-image=" + IMAGE).run(context -> {
            seen.set(context.getBean(SandboxRunner.class));
            assertTrue(seen.get().reaperRunning());
        });
        assertFalse(seen.get().reaperRunning());
    }

    @Test
    void settingsReachTheRunnerConfig() {
        runner.withPropertyValues(
            "picsure.ai.workbench.sandbox-image=" + IMAGE, "picsure.ai.workbench.memory=2g", "picsure.ai.workbench.pids-limit=64",
            "picsure.ai.workbench.kill-grace=7s", "picsure.ai.workbench.gate.table-row-limit=40",
            "picsure.ai.workbench.seccomp-profile=/etc/s.json"
        ).run(context -> {
            RunnerConfig config = WorkbenchConfig.runnerConfig(context.getBean(WorkbenchProperties.class), Duration.ofMinutes(60));
            assertEquals(IMAGE, config.image());
            assertEquals("2g", config.memory());
            assertEquals(64, config.pidsLimit());
            assertEquals(Duration.ofSeconds(7), config.killGrace());
            assertEquals(40, config.gateLimits().tableRowLimit());
            assertEquals("/etc/s.json", config.seccompProfile());
            assertEquals("10001:10001", config.helperUser());
        });
    }

    @Test
    void theIdleTimeoutIsNeverShorterThanTheConversationIdleTimeout() {
        Duration conversation = Duration.ofMinutes(60);
        assertEquals(conversation, WorkbenchConfig.effectiveIdle(Duration.ZERO, conversation));
        assertEquals(conversation, WorkbenchConfig.effectiveIdle(Duration.ofMinutes(10), conversation));
        assertEquals(Duration.ofMinutes(90), WorkbenchConfig.effectiveIdle(Duration.ofMinutes(90), conversation));
    }

    private static String rootMessage(Throwable t) {
        while (t.getCause() != null) {
            t = t.getCause();
        }
        return String.valueOf(t.getMessage());
    }
}
