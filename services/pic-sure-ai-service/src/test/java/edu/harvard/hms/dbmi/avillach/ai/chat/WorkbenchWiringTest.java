package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import com.fasterxml.jackson.databind.ObjectMapper;

import edu.harvard.hms.dbmi.avillach.ai.audit.WorkbenchAudit;
import edu.harvard.hms.dbmi.avillach.ai.mcp.McpToolGateway;
import edu.harvard.hms.dbmi.avillach.ai.mcp.ToolDefinition;
import edu.harvard.hms.dbmi.avillach.ai.model.ConverseModelClient;
import edu.harvard.hms.dbmi.avillach.ai.model.ImageDescriber;
import edu.harvard.hms.dbmi.avillach.ai.model.ModelTurnResult;
import edu.harvard.hms.dbmi.avillach.ai.mcp.gateway.CohortLoader;
import edu.harvard.hms.dbmi.avillach.ai.mcp.gateway.VariantLoader;
import edu.harvard.hms.dbmi.avillach.ai.model.RequestedToolCall;
import edu.harvard.hms.dbmi.avillach.ai.workbench.AnalysisWorkbench;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellResult;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ModelView;
import edu.harvard.hms.dbmi.avillach.ai.workbench.PaperLimits;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ModelViewGate;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ReportOutputs;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ViewRenderer;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ViewSink;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The workbench pieces are wired by Spring's conditions, constructor choice and {@code @Value} injection, which the unit tests build by
 * hand. This boots them together with the properties a deployment sets.
 */
class WorkbenchWiringTest {

    private static final CallerContext CALLER = new CallerContext("Bearer test-jwt", "req-1", "user-1", "authorized");
    private static final ChatRequest REQUEST = new ChatRequest("analyse", "conv-1", "req-1", null, null, null);
    private static final String RUN = "{\"language\":\"python\",\"code\":\"print(1)\"}";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
        .withInitializer(context -> context.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance()))
        .withUserConfiguration(
            InMemoryConversationStore.class, ToolUseLoopService.class, WorkbenchTools.class, CellLogStore.class, PaperStore.class,
            CohortLoader.class, VariantLoader.class, ImageTools.class, ReportTools.class, Fakes.class
        ).withPropertyValues(
            "picsure.ai.conversation.idle-timeout=60m", "picsure.ai.conversation.max-turns=50",
            "picsure.ai.conversation.max-total-chars=1000000", "picsure.ai.conversation.max-conversations-per-owner=2",
            "picsure.ai.conversation.max-owners=10", "picsure.ai.workbench.max-runs-per-turn=3", "picsure.ai.workbench.cell-timeout=45s",
            "picsure.ai.mcp.gateway-url=http://localhost:1", "picsure.ai.workbench.load.max-loads-per-turn=1"
        );

    @Test
    void theVariantLimitFollowsItsSetting() {
        runner
            .withPropertyValues("picsure.ai.enabled=true", "picsure.ai.workbench.enabled=true", "picsure.ai.workbench.load.max-variants=0")
            .run(context -> assertTrue(context.getStartupFailure() != null, "0 is refused, so the setting reaches the loader"));
    }

    @Test
    void withBothFlagsOnTheWorkbenchTurnOffersTheToolsAndRunsCodeWithTheConfiguredLimits() {
        runner.withPropertyValues("picsure.ai.enabled=true", "picsure.ai.workbench.enabled=true").run(context -> {
            AnalysisWorkbench workbench = context.getBean(AnalysisWorkbench.class);
            when(workbench.run(anyString(), anyString(), anyString(), eq(Duration.ofSeconds(45)), anyInt()))
                .thenReturn(new CellResult("cell-1", new ModelView(new ObjectMapper().createObjectNode()), null, CellOutcome.SUCCEEDED));

            context.getBean(WorkbenchOrchestrator.class).handleWorkbench(REQUEST, CALLER);

            Fakes fakes = context.getBean(Fakes.class);
            assertTrue(fakes.offered.containsAll(List.of("run_code", "describe_data", "load_cohort")), fakes.offered.toString());
            verify(workbench).run(CALLER.owner(), "conv-1", "print(1)", Duration.ofSeconds(45), 2);

            context.close();
            verify(workbench).closeAll();
        });
    }

    @Test
    void springLinksThePaperStoreToTheConversationsAndTheChat() {
        runner.withPropertyValues("picsure.ai.enabled=true", "picsure.ai.workbench.enabled=true").run(context -> {
            ConversationStore.Key key = new ConversationStore.Key(CALLER.owner(), "conv-1");
            ConversationStore conversations = context.getBean(ConversationStore.class);
            PaperStore papers = context.getBean(PaperStore.class);
            conversations.open(key);
            papers.putIfAbsent(key, new Paper("paper-1", new edu.harvard.hms.dbmi.avillach.ai.workbench.PaperText(List.of("text"))));
            ChatRequest request = new ChatRequest("analyse", "conv-1", "req-1", null, null, null, null, "paper-1");

            context.getBean(WorkbenchOrchestrator.class).handleWorkbench(request, CALLER);
            assertTrue(papers.find(key).isPresent());

            conversations.open(new ConversationStore.Key(CALLER.owner(), "conv-2"));
            conversations.open(new ConversationStore.Key(CALLER.owner(), "conv-3"));
            assertTrue(papers.find(key).isEmpty());
        });
    }

    @Test
    void theImageToolsFollowTheirSettingAndAreOffWithoutIt() {
        ApplicationContextRunner on = runner.withPropertyValues("picsure.ai.enabled=true", "picsure.ai.workbench.enabled=true");
        on.run(context -> assertFalse(context.getBean(WorkbenchTools.class).imagesOn()));
        on.withPropertyValues("picsure.ai.workbench.gate.include-images=true")
            .run(context -> assertTrue(context.getBean(WorkbenchTools.class).imagesOn()));
    }

    @Test
    void theReportToolsFollowTheirSettingAndAreOffWithoutIt() {
        ApplicationContextRunner on = runner.withPropertyValues("picsure.ai.enabled=true", "picsure.ai.workbench.enabled=true");
        on.run(context -> assertFalse(context.getBean(WorkbenchTools.class).reportsOn()));
        on.withPropertyValues("picsure.ai.workbench.report.enabled=true")
            .run(context -> assertTrue(context.getBean(WorkbenchTools.class).reportsOn()));
    }

    @Test
    void withTheWorkbenchFlagOffThereIsNoWorkbenchAndTheTurnIsRefused() {
        runner.withPropertyValues("picsure.ai.enabled=true").run(context -> {
            assertFalse(context.containsBean("workbenchTools"));
            assertThrows(IllegalStateException.class, () -> context.getBean(WorkbenchOrchestrator.class).handleWorkbench(REQUEST, CALLER));
            context.getBean(ChatOrchestrator.class).handle(REQUEST, CALLER);
            assertFalse(context.getBean(Fakes.class).offered.contains("run_code"));
        });
    }

    @Test
    void withNothingSetTheAssistantAndTheWorkbenchAreOff() throws IOException {
        // Read the file, not the Environment, so an AI_ENABLED exported in the shell running the tests cannot change the answer.
        PropertySource<?> defaults = new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml")).get(0);
        assertEquals("${AI_ENABLED:false}", defaults.getProperty("picsure.ai.enabled"));
        assertEquals("${AI_WORKBENCH_ENABLED:false}", defaults.getProperty("picsure.ai.workbench.enabled"));
    }

    @Test
    void theWorkbenchFlagAloneRegistersNothing() {
        runner.withPropertyValues("picsure.ai.workbench.enabled=true").run(context -> assertFalse(context.containsBean("workbenchTools")));
    }

    @Configuration
    static class Fakes {

        final List<String> offered = new ArrayList<>();
        private final AtomicInteger calls = new AtomicInteger();

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean
        ProposeQueryTool proposeQueryTool(ObjectMapper json) {
            return new ProposeQueryTool(json);
        }

        @Bean
        WorkbenchAudit audit() {
            return WorkbenchAudit.none();
        }

        @Bean
        AnalysisWorkbench workbench() {
            return Mockito.mock(AnalysisWorkbench.class);
        }

        @Bean
        ViewSink views() {
            return Mockito.mock(ViewSink.class);
        }

        @Bean
        ReportOutputs reportOutputs() {
            return new ReportOutputs(new ViewRenderer(ViewRenderer.Limits.defaults()), new ModelViewGate(ModelViewGate.Limits.defaults()));
        }

        @Bean
        PaperLimits paperLimits() {
            return new PaperLimits(1, 1, 1, 1, Duration.ofSeconds(1));
        }

        @Bean
        ImageDescriber describer() {
            return Mockito.mock(ImageDescriber.class);
        }

        @Bean
        McpToolGateway gateway() {
            McpToolGateway gateway = Mockito.mock(McpToolGateway.class);
            when(gateway.listTools(Mockito.any())).thenReturn(List.<ToolDefinition>of());
            return gateway;
        }

        @Bean
        ConverseModelClient model() {
            return (systemPrompt, history, tools) -> {
                offered.clear();
                tools.forEach(tool -> offered.add(tool.name()));
                return calls.getAndIncrement() == 0 && offered.contains("run_code")
                    ? new ModelTurnResult(false, null, List.of(new RequestedToolCall("call-1", "run_code", RUN)), 1, 1)
                    : new ModelTurnResult(true, "ok", List.of(), 1, 1);
            };
        }
    }
}
