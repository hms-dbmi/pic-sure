package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.time.Duration;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import edu.harvard.hms.dbmi.avillach.ai.audit.WorkbenchAudit;

/**
 * With the workbench switched on, the real {@link SandboxRunner} is the {@link AnalysisWorkbench} unless the application supplies its own.
 * It starts only with a sandbox image configured: a switched-on workbench with no image is a deployment mistake, so startup fails and says
 * so.
 */
@Configuration
@EnableConfigurationProperties(WorkbenchProperties.class)
@ConditionalOnProperty(name = {"picsure.ai.enabled", "picsure.ai.workbench.enabled"}, havingValue = "true")
class WorkbenchConfig {

    private static final Set<String> RUNTIMES = Set.of("docker", "podman");
    /** What a figure's line carries besides the base64 PNG: the description, message framing and the rest of the JSON. */
    private static final long FIGURE_LINE_HEADROOM = 64 * 1024;
    /** The least the parse script may print; a higher text limit raises it. */
    private static final long PAPER_STDOUT_BYTES = 2_000_000;

    @Bean
    @ConditionalOnMissingBean(ViewSink.class)
    ViewSink viewSink(WorkbenchProperties properties) {
        return new InMemoryViewSink(properties.viewsPerOwner(), properties.view().bytesPerOwner());
    }

    @Bean
    @ConditionalOnMissingBean(ViewRenderer.class)
    ViewRenderer viewRenderer(WorkbenchProperties properties) {
        return new ViewRenderer(properties.view().limits());
    }

    @Bean
    ModelViewGate modelViewGate(WorkbenchProperties properties) {
        return new ModelViewGate(limits(properties.gate()));
    }

    @Bean
    ReportOutputs reportOutputs(ViewRenderer renderer, ModelViewGate gate) {
        return new ReportOutputs(renderer, gate);
    }

    @Bean
    PaperLimits paperLimits(WorkbenchProperties properties) {
        return properties.paper().limits();
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(AnalysisWorkbench.class)
    SandboxRunner sandboxRunner(
        WorkbenchProperties properties, ViewSink views, @Value("${picsure.ai.conversation.idle-timeout:60m}") Duration conversationIdle,
        WorkbenchAudit audit, ModelViewGate gate
    ) {
        if (!RUNTIMES.contains(properties.runtime())) {
            throw new IllegalStateException("picsure.ai.workbench.runtime (AI_WORKBENCH_RUNTIME) must be docker or podman.");
        }
        RunnerConfig config = runnerConfig(properties, conversationIdle);
        RuntimeCommands runtime = RuntimeCommands.cli(properties.runtime());
        ScratchStorage scratch = new ScratchStorage(runtime, config.image(), config.helperUser());
        SandboxRunner runner = new SandboxRunner(
            scratch, runtime, paperRuntime(properties.runtime(), properties.paper().limits(), properties.gate().maxImageBytes()),
            SandboxLauncher.cli(properties.runtime()), config, gate, views, audit
        );
        runner.startBackground(properties.reapInterval(), properties.sweepOnStart());
        return runner;
    }

    /** The scripts' own limit fires first, so a slow paper is a refusal and not a failure. */
    static RuntimeCommands paperRuntime(String binary, PaperLimits limits, int maxImageBytes) {
        return RuntimeCommands.cli(binary, limits.parseTimeout().plusSeconds(5), paperStdoutBytes(limits, maxImageBytes));
    }

    /** @return the most a paper script may print: a paper's text, or one page as a base64 PNG */
    static int paperStdoutBytes(PaperLimits limits, int maxImageBytes) {
        // The script prints ASCII, where one character outside the basic plane takes 12 bytes.
        long stdout = Math.max(PAPER_STDOUT_BYTES, Math.max(limits.maxTextChars() * 12L, maxImageBytes * 4L / 3) + FIGURE_LINE_HEADROOM);
        return (int) Math.min(stdout, Integer.MAX_VALUE);
    }

    static RunnerConfig runnerConfig(WorkbenchProperties p, Duration conversationIdle) {
        if (p.sandboxImage() == null || p.sandboxImage().isBlank()) {
            throw new IllegalStateException(
                "picsure.ai.workbench.sandbox-image (AI_WORKBENCH_SANDBOX_IMAGE) must be set when the workbench is enabled."
            );
        }
        long figureLine = (long) p.view().maxImageBytes() * 4 / 3 + FIGURE_LINE_HEADROOM;
        if (p.maxLineBytes() < figureLine) {
            throw new IllegalStateException(
                "picsure.ai.workbench.max-line-bytes (AI_WORKBENCH_MAX_LINE_BYTES) must be at least " + figureLine
                    + ", the base64 of the largest figure (view.max-image-bytes) plus headroom. A longer line ends the session."
            );
        }
        return new RunnerConfig(
            p.sandboxImage().strip(), p.sandboxUser(), p.readyTimeout(), p.restartTimeout(), p.killGrace(),
            effectiveIdle(p.idleTimeout(), conversationIdle), p.maxLineBytes(), p.pidsLimit(), p.memory(), p.cpus(),
            p.seccompProfile() == null || p.seccompProfile().isBlank() ? null : p.seccompProfile().strip(), limits(p.gate()),
            p.maxOutputBytes()
        );
    }

    /** A session must outlive the conversations that use it, so the idle timeout is never shorter than the conversation one. */
    static Duration effectiveIdle(Duration configured, Duration conversationIdle) {
        if (configured == null || configured.compareTo(conversationIdle) < 0) {
            return conversationIdle;
        }
        return configured;
    }

    private static ModelViewGate.Limits limits(WorkbenchProperties.Gate g) {
        return new ModelViewGate.Limits(
            g.tableRowLimit(), g.tableEdgeRows(), g.maxColumns(), g.maxCellChars(), g.maxOutputChars(), g.maxErrorChars(), g.maxResults(),
            g.maxImageBytes(), g.includeImages()
        );
    }
}
