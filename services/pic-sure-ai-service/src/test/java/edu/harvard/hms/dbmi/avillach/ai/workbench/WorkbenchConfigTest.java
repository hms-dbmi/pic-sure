package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import edu.harvard.hms.dbmi.avillach.ai.audit.WorkbenchAudit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkbenchConfigTest {

    private static final String IMAGE = "sha256:" + "a".repeat(64);

    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(WorkbenchConfig.class)
        .withBean(WorkbenchAudit.class, WorkbenchAudit::none)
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
        new ApplicationContextRunner().withUserConfiguration(WorkbenchConfig.class).withBean(WorkbenchAudit.class, WorkbenchAudit::none)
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
    void theViewSettingsBindFromTheirYamlKeysIntoTheRendererAndTheSink() {
        runner.withPropertyValues(
            "picsure.ai.workbench.sandbox-image=" + IMAGE, "picsure.ai.workbench.view.max-text-chars=5",
            "picsure.ai.workbench.view.max-table-rows=7", "picsure.ai.workbench.view.max-image-pixels=9",
            "picsure.ai.workbench.view.max-image-bytes=1000", "picsure.ai.workbench.view.bytes-per-owner=100",
            "picsure.ai.workbench.views-per-owner=3"
        ).run(context -> {
            ViewRenderer.Limits limits = context.getBean(WorkbenchProperties.class).view().limits();
            assertEquals(new ViewRenderer.Limits(1000, 7, 5, 9), limits);

            assertEquals(
                List.of(new CellOutput.TextItem("stdout", "abcde\n... truncated", true)),
                context.getBean(ViewRenderer.class).render(new UiView(List.of(new SandboxMessage.Stream("stdout", "abcdefgh")))).items()
            );
            ViewSink sink = context.getBean(ViewSink.class);
            UiView sixty = new UiView(List.of(new SandboxMessage.Stream("stdout", "x".repeat(60))));
            String first = sink.put("u", "s", sixty);
            sink.put("u", "s", sixty);
            assertTrue(sink.get("u", first).isEmpty(), "the 100-character budget evicts the first of two 60-character views");
        });
    }

    @Test
    void thePaperSettingsHaveTheirDefaultsAndBindFromTheirYamlKeys() {
        runner.withPropertyValues("picsure.ai.workbench.sandbox-image=" + IMAGE).run(
            context -> assertEquals(
                new PaperLimits(10_485_760, 50, 100_000, 500, Duration.ofSeconds(30)), context.getBean(PaperLimits.class)
            )
        );
        runner.withPropertyValues(
            "picsure.ai.workbench.sandbox-image=" + IMAGE, "picsure.ai.workbench.paper.max-bytes=1",
            "picsure.ai.workbench.paper.max-pages=2", "picsure.ai.workbench.paper.max-text-chars=3",
            "picsure.ai.workbench.paper.min-text-chars=4", "picsure.ai.workbench.paper.parse-timeout=5s"
        ).run(context -> assertEquals(new PaperLimits(1, 2, 3, 4, Duration.ofSeconds(5)), context.getBean(PaperLimits.class)));
    }

    @Test
    void aLineLimitTooSmallForTheLargestFigureFailsStartup() {
        // 5 MiB of PNG is about 6.7 MB as base64, so a 4 MiB line would end the session on a large figure.
        runner.withPropertyValues("picsure.ai.workbench.sandbox-image=" + IMAGE, "picsure.ai.workbench.max-line-bytes=4194304")
            .run(context -> {
                assertNotNull(context.getStartupFailure());
                assertTrue(rootMessage(context.getStartupFailure()).contains("max-line-bytes"));
            });
    }

    @Test
    void theLineLimitMayBeExactlyTheLargestFigureAsBase64PlusHeadroomButNotOneLess() {
        // 3000 bytes of PNG is 4000 as base64, plus 64 KiB of headroom.
        long needed = 4000 + 64 * 1024;
        runner.withPropertyValues(
            "picsure.ai.workbench.sandbox-image=" + IMAGE, "picsure.ai.workbench.view.max-image-bytes=3000",
            "picsure.ai.workbench.max-line-bytes=" + needed
        ).run(context -> assertNull(context.getStartupFailure()));
        runner.withPropertyValues(
            "picsure.ai.workbench.sandbox-image=" + IMAGE, "picsure.ai.workbench.view.max-image-bytes=3000",
            "picsure.ai.workbench.max-line-bytes=" + (needed - 1)
        ).run(context -> assertNotNull(context.getStartupFailure()));
    }

    @Test
    void theDefaultsPassTheLineLimitCheck() {
        runner.withPropertyValues("picsure.ai.workbench.sandbox-image=" + IMAGE).run(context -> assertNull(context.getStartupFailure()));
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

    @Test
    void thePaperScriptsMayPrintTheLargestPageImageAndTheLongestText() {
        PaperLimits limits = new PaperLimits(1_000_000, 50, 100_000, 5, Duration.ofSeconds(30));

        assertTrue(WorkbenchConfig.paperStdoutBytes(limits, 2_000_000) > 2_000_000 * 4 / 3 + 1_000, "a 2 MB page as base64");
        assertTrue(WorkbenchConfig.paperStdoutBytes(new PaperLimits(1, 1, 1_000_000, 1, Duration.ofSeconds(1)), 1) > 12_000_000);
    }
}
