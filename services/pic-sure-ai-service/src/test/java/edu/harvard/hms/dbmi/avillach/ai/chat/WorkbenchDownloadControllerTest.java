package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import edu.harvard.hms.dbmi.avillach.ai.audit.AuditCapture;
import edu.harvard.hms.dbmi.avillach.ai.audit.WorkbenchAudit;
import edu.harvard.hms.dbmi.avillach.ai.config.WebSecurityConfig;
import edu.harvard.hms.dbmi.avillach.ai.workbench.AnalysisWorkbench;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ModelViewGate;
import edu.harvard.hms.dbmi.avillach.ai.workbench.OutputHashes;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ReportOutputs;
import edu.harvard.hms.dbmi.avillach.ai.workbench.SandboxMessage;
import edu.harvard.hms.dbmi.avillach.ai.workbench.UiView;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ViewRenderer;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ViewSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /workbench/download}: the caller's own conversation's kept code as {@code .ipynb} or {@code .py}, built from the cell log. It
 * needs {@code ASSISTED_SEARCH}, answers 400 for a bad format, 404 for a conversation the service does not hold (or someone else's), and
 * 422 with a plain message when nothing is kept. With the workbench off the route does not exist.
 */
class WorkbenchDownloadControllerTest {

    private static final String TOKEN = "Bearer jwt-a";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final OutputHashes CANARY_HASHES = new OutputHashes("CANARY-strict", "CANARY-figure");

    private static MockHttpServletRequestBuilder download(String conversation, String format, String user, String privileges) {
        MockHttpServletRequestBuilder request = get("/workbench/download").header("Authorization", TOKEN).header("X-User-Id", user)
            .header("X-Picsure-Access-Type", "authorized").header("X-User-Privileges", privileges);
        if (conversation != null) {
            request = request.param("conversationId", conversation);
        }
        return format == null ? request : request.param("format", format);
    }

    private static MockHttpServletRequestBuilder asOwner(String conversation, String format) {
        return download(conversation, format, "user-a", "ASSISTED_SEARCH");
    }

    @Nested
    @WebMvcTest(WorkbenchDownloadController.class)
    @TestPropertySource(properties = {"picsure.ai.enabled=true", "picsure.ai.workbench.enabled=true"})
    @Import({WebSecurityConfig.class, Config.class})
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
    class Enabled {

        @Autowired
        MockMvc mockMvc;
        @Autowired
        CellLogStore logs;
        @Autowired
        AuditCapture capture;
        @Autowired
        ConversationStore conversations;

        private CellLog hold(String user, String conversation) {
            ConversationStore.Key key = new ConversationStore.Key("user:" + user, conversation);
            conversations.append(key, new ConversationTurn("analyse", "done", List.of(), null));
            return logs.forKey(key);
        }

        private static LoggedCell cell(String id, String code, CellOutcome outcome, String... replaces) {
            return new LoggedCell(id, code, outcome, List.of(replaces), false, CANARY_HASHES, null);
        }

        @Test
        void theNotebookComesBackAsOctetStreamWithTheKeptCodeAndNoOutputs() throws Exception {
            CellLog log = hold("user-a", "conv-1");
            log.append(cell("c1", "x = 1", CellOutcome.SUCCEEDED));

            MvcResult result = mockMvc.perform(asOwner("conv-1", "ipynb")).andExpect(status().isOk())
                .andExpect(header().string("Content-Type", startsWith("application/octet-stream")))
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("X-Download-Reproduced", "false")).andReturn();

            String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
            JsonNode notebook = JSON.readTree(body);
            assertThat(notebook.path("nbformat").asInt()).isEqualTo(4);
            assertThat(body).contains("x = 1").doesNotContain("CANARY");
        }

        @Test
        void aDownloadGivesOneAuditEventWithTheUserSessionAndFormatAndARefusedOneGivesNone() throws Exception {
            hold("user-a", "conv-1").append(cell("c1", "CANARY = 1", CellOutcome.SUCCEEDED));

            mockMvc.perform(asOwner("conv-1", "py")).andExpect(status().isOk());
            mockMvc.perform(asOwner("conv-none", "py")).andExpect(status().isNotFound());

            assertThat(capture.actions()).containsExactly("workbench.code.download");
            assertThat(capture.events.getFirst().getMetadata())
                .isEqualTo(java.util.Map.of("user_id", "user-a", "workbench_session", "session-1", "format", "py"));
        }

        @Test
        void thePyFileComesBackAsOctetStream() throws Exception {
            hold("user-a", "conv-1").append(cell("c1", "x = 1", CellOutcome.SUCCEEDED));

            MvcResult result = mockMvc.perform(asOwner("conv-1", "py")).andExpect(status().isOk())
                .andExpect(header().string("Content-Type", startsWith("application/octet-stream"))).andReturn();

            String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(body).contains("# %%\nx = 1\n").doesNotContain("CANARY");
        }

        @Test
        void anyOtherFormatOrNoneIs400() throws Exception {
            hold("user-a", "conv-1").append(cell("c1", "x = 1", CellOutcome.SUCCEEDED));

            for (String format : new String[] {"report", "docx", "IPYNB", "", "ipynb,py", "../x"}) {
                mockMvc.perform(asOwner("conv-1", format)).andExpect(status().isBadRequest());
            }
            mockMvc.perform(asOwner("conv-1", null)).andExpect(status().isBadRequest());
            mockMvc.perform(asOwner(null, "py")).andExpect(status().isBadRequest());
        }

        @Test
        void aConversationTheServiceDoesNotHoldIs404() throws Exception {
            mockMvc.perform(asOwner("never-started", "py")).andExpect(status().isNotFound());
        }

        @Test
        void aLogWithNoStoredConversationIs404() throws Exception {
            logs.forKey(new ConversationStore.Key("user:user-a", "conv-1")).append(cell("c1", "x = 1", CellOutcome.SUCCEEDED));

            mockMvc.perform(asOwner("conv-1", "py")).andExpect(status().isNotFound());
        }

        @Test
        void anotherUsersConversationIs404AndTheirCodeIsNotInTheBody() throws Exception {
            hold("user-a", "conv-1").append(cell("c1", "SECRET = 1", CellOutcome.SUCCEEDED));

            MvcResult result =
                mockMvc.perform(download("conv-1", "py", "user-b", "ASSISTED_SEARCH")).andExpect(status().isNotFound()).andReturn();

            assertThat(result.getResponse().getContentAsString()).doesNotContain("SECRET");
        }

        @Test
        void aConversationIdThatIsNotAPlainIdIs404WithoutEchoingIt() throws Exception {
            MvcResult result = mockMvc.perform(asOwner("../../etc/passwd", "py")).andExpect(status().isNotFound()).andReturn();

            assertThat(result.getResponse().getContentAsString()).doesNotContain("passwd");
        }

        @Test
        void noKeptCellsIs422WithAPlainMessageAndNothingFromTheCode() throws Exception {
            CellLog log = hold("user-a", "conv-1");
            log.append(cell("c1", "SECRET_FAILED_CODE", CellOutcome.ERRORED));
            log.append(cell("c2", "SECRET_DROPPED_CODE", CellOutcome.SUCCEEDED));
            log.drop("c2");

            MvcResult result = mockMvc.perform(asOwner("conv-1", "ipynb")).andExpect(status().isUnprocessableEntity())
                .andExpect(header().string("Content-Type", startsWith("application/json"))).andReturn();

            JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
            assertThat(body.path("message").asText()).isNotBlank().doesNotContain("SECRET").doesNotContain("conv-1");
        }

        @Test
        void aCallerWithoutAssistedSearchGets403() throws Exception {
            hold("user-a", "conv-1").append(cell("c1", "x = 1", CellOutcome.SUCCEEDED));

            for (String privileges : new String[] {"WORKBENCH", "PIC_SURE_ANY_QUERY", ""}) {
                mockMvc.perform(download("conv-1", "py", "user-a", privileges)).andExpect(status().isForbidden());
            }
        }

        @Test
        void anOpenAccessCallerGets403() throws Exception {
            mockMvc.perform(
                get("/workbench/download").param("conversationId", "conv-1").param("format", "py").header("Authorization", TOKEN)
                    .header("X-User-Id", "OPEN_ACCESS:localhost").header("X-Picsure-Access-Type", "open")
            ).andExpect(status().isForbidden());
        }

        @Test
        void theReproducedHeaderIsTrueOnlyWhileTheLastReplayStillDescribesTheLog() throws Exception {
            CellLog log = hold("user-a", "conv-1");
            log.append(cell("c1", "x = 1", CellOutcome.SUCCEEDED));
            log.recordReplay(true);

            mockMvc.perform(asOwner("conv-1", "py")).andExpect(header().string("X-Download-Reproduced", "true"));

            log.append(cell("c2", "y = 2", CellOutcome.SUCCEEDED));
            mockMvc.perform(asOwner("conv-1", "py")).andExpect(header().string("X-Download-Reproduced", "false"));
        }

        @Test
        void aSavedLayoutIsWhatTheDownloadHolds() throws Exception {
            CellLog log = hold("user-a", "conv-1");
            log.append(cell("c1", "first = 1", CellOutcome.SUCCEEDED));
            log.append(cell("c2", "second = 2", CellOutcome.SUCCEEDED));
            log.saveLayout(List.of(new NotebookItem.Markdown("About the age"), new NotebookItem.CellRef("c2")));

            String body = mockMvc.perform(asOwner("conv-1", "py")).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

            assertThat(body).contains("About the age").contains("second = 2").doesNotContain("first = 1");
        }

        @Test
        void aSavedLayoutThatNamesACellNowDroppedFallsBackToEveryKeptCell() throws Exception {
            CellLog log = hold("user-a", "conv-1");
            log.append(cell("c1", "first = 1", CellOutcome.SUCCEEDED));
            log.append(cell("c2", "second = 2", CellOutcome.SUCCEEDED));
            log.saveLayout(List.of(new NotebookItem.CellRef("c2")));
            log.drop("c2");

            String body = mockMvc.perform(asOwner("conv-1", "py")).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

            assertThat(body).contains("first = 1").doesNotContain("second = 2");
        }

        @Test
        void theHeaderListsTheCohortFilesFromTheLogsRecords() throws Exception {
            CellLog log = hold("user-a", "conv-1");
            log.noteFile("11111111-2222.csv");
            log.append(cell("c1", "x = 1", CellOutcome.SUCCEEDED));

            String body = mockMvc.perform(asOwner("conv-1", "py")).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

            assertThat(body).contains("11111111-2222.csv");
        }
    }

    @Nested
    @WebMvcTest(WorkbenchDownloadController.class)
    @TestPropertySource(
        properties = {"picsure.ai.enabled=true", "picsure.ai.workbench.enabled=true", "picsure.ai.workbench.report.enabled=true"}
    )
    @Import({WebSecurityConfig.class, Config.class})
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
    class ReportsOn {

        @Autowired
        MockMvc mockMvc;
        @Autowired
        CellLogStore logs;
        @Autowired
        AuditCapture capture;
        @Autowired
        ConversationStore conversations;
        @Autowired
        ViewSink views;

        private CellLog log;

        /** A conversation with one cell and a finished report on it, whose results are held only when a text is given. */
        private void hold(String shown) {
            ConversationStore.Key key = new ConversationStore.Key("user:user-a", "conv-1");
            conversations.append(key, new ConversationTurn("analyse", "done", List.of(), null));
            log = logs.forKey(key);
            log.append(new LoggedCell("c1", "x = 1", CellOutcome.SUCCEEDED, List.of(), false, CANARY_HASHES, "view-1"));
            log.saveReport(
                new ReportDraft("T", java.util.Map.of(ReportDraft.Section.RESULTS, List.of(new ReportDraft.Cell("c1", null))), true, true)
            );
            java.util.Optional<UiView> view =
                java.util.Optional.ofNullable(shown).map(
                    text -> new UiView(
                        List.of(
                            new SandboxMessage.Result(
                                ModelViewGate.TEXT_MIME, com.fasterxml.jackson.databind.node.TextNode.valueOf(text), null
                            )
                        ), "Patient ID"
                    )
                );
            org.mockito.Mockito.when(views.get("user:user-a", "view-1")).thenReturn(view);
        }

        private void refusedWith(String message) throws Exception {
            String body = mockMvc.perform(asOwner("conv-1", "report")).andExpect(status().isUnprocessableEntity()).andReturn().getResponse()
                .getContentAsString();
            assertThat(JSON.readTree(body).path("message").asText()).isEqualTo(message);
            assertThat(capture.events).isEmpty();
        }

        @Test
        void aReadyReportDownloads() throws Exception {
            hold("mean 44.2");

            String body = mockMvc.perform(asOwner("conv-1", "report")).andExpect(status().isOk())
                .andExpect(header().string("Content-Type", startsWith("application/octet-stream")))
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("X-Content-Type-Options", "nosniff")).andExpect(header().string("X-Download-Reproduced", "true"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

            assertThat(body).contains("mean 44.2").contains("## Introduction").doesNotContain("CANARY");
            assertThat(capture.events).hasSize(1);
            assertThat(capture.events.getFirst().getMetadata()).containsEntry("format", "report");
        }

        @Test
        void withNoReadyReportTheMessageSaysWhatToDo() throws Exception {
            hold("mean 44.2");
            log.drop("c1");
            refusedWith("There is no draft report ready. Ask the assistant to write one.");
            log.append(new LoggedCell("c2", "x = 1", CellOutcome.SUCCEEDED, List.of(), false, CANARY_HASHES, "view-1"));
            refusedWith("There is no draft report ready. Ask the assistant to write one.");
        }

        @Test
        void withEveryResultGoneItIsRefused() throws Exception {
            hold(null);
            refusedWith("The results for this report are no longer in memory. Ask the assistant to run the analysis again.");
        }

        @Test
        void someoneElsesReportIsNotFound() throws Exception {
            hold("mean 44.2");
            mockMvc.perform(download("conv-1", "report", "user-b", "ASSISTED_SEARCH")).andExpect(status().isNotFound());
        }
    }

    @Nested
    @WebMvcTest(WorkbenchDownloadController.class)
    @TestPropertySource(properties = {"picsure.ai.enabled=true"})
    @Import({WebSecurityConfig.class})
    class WorkbenchFlagUnset {

        @Autowired
        MockMvc mockMvc;

        @Test
        void theRouteDoesNotExistEvenForAFullyPrivilegedCaller() throws Exception {
            mockMvc.perform(asOwner("conv-1", "py")).andExpect(status().isNotFound());
        }
    }

    @TestConfiguration
    static class Config {

        @Bean
        AuditCapture auditCapture() {
            return new AuditCapture();
        }

        @Bean
        WorkbenchAudit workbenchAudit(AuditCapture capture) {
            return capture.audit;
        }

        @Bean
        AnalysisWorkbench analysisWorkbench() {
            AnalysisWorkbench workbench = org.mockito.Mockito.mock(AnalysisWorkbench.class);
            org.mockito.Mockito.when(workbench.sessionId("user:user-a")).thenReturn(java.util.Optional.of("session-1"));
            return workbench;
        }

        @Bean
        ConversationStore conversations() {
            return ToolUseLoopService.newConversationStore();
        }

        @Bean
        ViewSink views() {
            return org.mockito.Mockito.mock(ViewSink.class);
        }

        @Bean
        ReportTools reportTools(
            ViewSink views, @org.springframework.beans.factory.annotation.Value("${picsure.ai.workbench.report.enabled:false}") boolean on
        ) {
            ReportOutputs outputs =
                new ReportOutputs(new ViewRenderer(ViewRenderer.Limits.defaults()), new ModelViewGate(ModelViewGate.Limits.defaults()));
            return new ReportTools(views, outputs, JSON, on);
        }

        @Bean
        CellLogStore cellLogStore() {
            return new CellLogStore(Duration.ofHours(1), 100);
        }
    }
}
