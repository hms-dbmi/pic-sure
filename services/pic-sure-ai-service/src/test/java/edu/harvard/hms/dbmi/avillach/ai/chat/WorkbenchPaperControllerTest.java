package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.jayway.jsonpath.JsonPath;

import edu.harvard.hms.dbmi.avillach.ai.audit.AuditCapture;
import edu.harvard.hms.dbmi.avillach.ai.audit.WorkbenchAudit;
import edu.harvard.hms.dbmi.avillach.ai.config.WebSecurityConfig;
import edu.harvard.hms.dbmi.avillach.ai.workbench.AnalysisWorkbench;
import edu.harvard.hms.dbmi.avillach.ai.workbench.PaperException;
import edu.harvard.hms.dbmi.avillach.ai.workbench.PaperLimits;
import edu.harvard.hms.dbmi.avillach.ai.workbench.PaperText;
import edu.harvard.hms.dbmi.avillach.ai.workbench.WorkbenchException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code POST /workbench/paper}: reads a PDF in the caller's sandbox and keeps its text with the conversation. Each refusal has its own
 * error type and a message for the researcher, whose numbers come from the settings.
 */
class WorkbenchPaperControllerTest {

    private static final String TOKEN = "Bearer jwt-a";
    private static final byte[] PDF = "%PDF-1.4 PDF-CANARY".getBytes(StandardCharsets.UTF_8);
    private static final PaperText TEXT = new PaperText(List.of("PAPER-CANARY one", "PAPER-CANARY two"));
    private static final PaperLimits LIMITS = new PaperLimits(2 * 1024 * 1024, 40, 90_000, 500, Duration.ofSeconds(30));
    private static final ConversationStore.Key KEY = new ConversationStore.Key("user:user-a", "conv-1");

    /** How far the conversation store's clock is ahead. */
    private static Duration ahead = Duration.ZERO;

    private static MockHttpServletRequestBuilder upload(String conversation, byte[] body, String user, String privileges) {
        MockHttpServletRequestBuilder request =
            post("/workbench/paper").contentType("application/pdf").content(body).header("Authorization", TOKEN).header("X-User-Id", user)
                .header("X-Picsure-Access-Type", "authorized").header("X-User-Privileges", privileges);
        return conversation == null ? request : request.param("conversationId", conversation);
    }

    private static MockHttpServletRequestBuilder asOwner(String conversation) {
        return upload(conversation, PDF, "user-a", "ASSISTED_SEARCH");
    }

    @Nested
    @WebMvcTest(WorkbenchPaperController.class)
    @TestPropertySource(properties = {"picsure.ai.enabled=true", "picsure.ai.workbench.enabled=true"})
    @Import({WebSecurityConfig.class, Config.class})
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
    class Enabled {

        @Autowired
        MockMvc mockMvc;
        @Autowired
        AnalysisWorkbench workbench;
        @Autowired
        ConversationStore conversations;
        @Autowired
        PaperStore papers;
        @Autowired
        AuditCapture capture;

        private void refuses(ResultActions result, int status, String errorType, String message) throws Exception {
            result.andExpect(status().is(status)).andExpect(jsonPath("$.errorType").value(errorType))
                .andExpect(jsonPath("$.message").value(message));
        }

        @Test
        void aReadablePaperIsKeptWithItsConversation() throws Exception {
            when(workbench.readPaper("user:user-a", PDF, LIMITS)).thenReturn(TEXT);

            String body = mockMvc.perform(asOwner("conv-1")).andExpect(status().isOk()).andExpect(jsonPath("$.pages").value(2)).andReturn()
                .getResponse().getContentAsString();

            Paper kept = papers.find(KEY).orElseThrow();
            assertThat(kept.text()).isEqualTo(TEXT);
            assertThat(JsonPath.<String>read(body, "$.paperId")).isEqualTo(kept.id());
            assertThat(body).doesNotContain("CANARY");
        }

        @Test
        void withImagesOffThePdfIsNotKeptAndTheAnswerSaysOnlyTheTextWasRead() throws Exception {
            when(workbench.readPaper("user:user-a", PDF, LIMITS)).thenReturn(TEXT);

            mockMvc.perform(asOwner("conv-1")).andExpect(status().isOk()).andExpect(jsonPath("$.figuresReadable").value(false));

            assertThat(papers.find(KEY).orElseThrow().pdf()).isNull();
        }

        @Test
        void anUploadGivesOneAuditEventWithTheUserPagesSizeAndOutcome() throws Exception {
            when(workbench.readPaper("user:user-a", PDF, LIMITS)).thenReturn(TEXT)
                .thenThrow(new PaperException(PaperException.Reason.DAMAGED));

            mockMvc.perform(asOwner("conv-1")).andExpect(status().isOk());
            mockMvc.perform(asOwner("conv-2")).andExpect(status().is(422));

            assertThat(capture.of("workbench.paper.upload")).extracting(event -> event.getMetadata()).containsExactly(
                Map.of("user_id", "user-a", "page_count", 2, "byte_size", (long) PDF.length, "outcome", "attached"),
                Map.of("user_id", "user-a", "page_count", 0, "byte_size", (long) PDF.length, "outcome", "paper_damaged")
            );
            assertThat(capture.json()).doesNotContain("CANARY");
        }

        @Test
        void attachingRegistersTheConversationSoAnotherOnesDropCannotTakeThePaper() throws Exception {
            when(workbench.readPaper(any(), any(), any())).thenReturn(TEXT);
            mockMvc.perform(asOwner("conv-1")).andExpect(status().isOk());

            conversations.append(new ConversationStore.Key("user:user-a", "conv-2"), new ConversationTurn("m", "r", List.of(), null));

            assertThat(papers.find(KEY)).isPresent();
        }

        @Test
        void eachReasonHasItsOwnErrorTypeAndMessage() throws Exception {
            Map<PaperException.Reason, List<String>> expected = new LinkedHashMap<>();
            expected.put(PaperException.Reason.NOT_PDF, List.of("paper_not_pdf", "Only PDF files are accepted."));
            expected.put(PaperException.Reason.DAMAGED, List.of("paper_damaged", "This PDF could not be read. It may be damaged."));
            expected.put(PaperException.Reason.LOCKED, List.of("paper_locked", "This PDF is password-protected or locked."));
            expected.put(PaperException.Reason.NO_TEXT, List.of("paper_no_text", "This PDF has no readable text. It may be a scan."));
            expected.put(PaperException.Reason.TOO_MANY_PAGES, List.of("paper_too_many_pages", "This PDF is over the 40 page limit."));
            expected.put(
                PaperException.Reason.TOO_MUCH_TEXT,
                List.of("paper_too_much_text", "This PDF has more text than the 90,000 character limit.")
            );
            expected.put(PaperException.Reason.TIMEOUT, List.of("paper_timeout", "This PDF took too long to read."));
            assertThat(expected.keySet()).containsExactlyInAnyOrder(PaperException.Reason.values());

            for (var entry : expected.entrySet()) {
                org.mockito.Mockito.reset(workbench);
                when(workbench.readPaper(any(), any(), any())).thenThrow(new PaperException(entry.getKey()));
                refuses(mockMvc.perform(asOwner("conv-1")), 422, entry.getValue().get(0), entry.getValue().get(1));
            }
            assertThat(papers.find(KEY)).isEmpty();
        }

        @Test
        void aRefusedPaperDoesNotPushOutAnotherConversation() throws Exception {
            ConversationTurn turn = new ConversationTurn("m", "r", List.of(), null);
            conversations.append(new ConversationStore.Key("user:user-a", "old-1"), turn);
            conversations.append(new ConversationStore.Key("user:user-a", "old-2"), turn);
            when(workbench.readPaper(any(), any(), any())).thenThrow(new PaperException(PaperException.Reason.LOCKED));

            mockMvc.perform(asOwner("conv-1")).andExpect(status().isUnprocessableEntity());

            assertThat(conversations.turns(new ConversationStore.Key("user:user-a", "old-1"))).hasSize(1);
        }

        @Test
        void aPaperOverTheSizeLimitIs413AndIsNotParsed() throws Exception {
            byte[] big = Arrays.copyOf(PDF, LIMITS.maxBytes() + 1);

            refuses(
                mockMvc.perform(upload("conv-1", big, "user-a", "ASSISTED_SEARCH")), 413, "paper_too_large",
                "This PDF is over the 2 MB limit."
            );

            verify(workbench, never()).readPaper(any(), any(), any());
        }

        @Test
        void aPaperOfExactlyTheSizeLimitIsParsed() throws Exception {
            when(workbench.readPaper(any(), any(), any())).thenReturn(TEXT);

            mockMvc.perform(upload("conv-1", Arrays.copyOf(PDF, LIMITS.maxBytes()), "user-a", "ASSISTED_SEARCH"))
                .andExpect(status().isOk());
        }

        @Test
        void anotherContentTypeIs415() throws Exception {
            refuses(mockMvc.perform(asOwner("conv-1").contentType("text/plain")), 415, "paper_not_pdf", "Only PDF files are accepted.");
            MockHttpServletRequestBuilder untyped = post("/workbench/paper").param("conversationId", "conv-1").content(PDF)
                .header("Authorization", TOKEN).header("X-User-Id", "user-a").header("X-Picsure-Access-Type", "authorized")
                .header("X-User-Privileges", "ASSISTED_SEARCH");
            refuses(mockMvc.perform(untyped), 415, "paper_not_pdf", "Only PDF files are accepted.");

            verify(workbench, never()).readPaper(any(), any(), any());
        }

        @Test
        void aSecondPaperIsRefusedBeforeItIsParsed() throws Exception {
            when(workbench.readPaper(any(), any(), any())).thenReturn(TEXT);
            mockMvc.perform(asOwner("conv-1")).andExpect(status().isOk());

            refuses(
                mockMvc.perform(asOwner("conv-1")), 422, "paper_already_attached",
                "This conversation already has a paper. Start a new conversation to use a different one."
            );

            verify(workbench, times(1)).readPaper(any(), any(), any());
        }

        @Test
        void aPaperWhoseConversationIdledOutDoesNotRefuseANewOne() throws Exception {
            when(workbench.readPaper(any(), any(), any())).thenReturn(TEXT);
            mockMvc.perform(asOwner("conv-1")).andExpect(status().isOk());
            String old = papers.find(KEY).orElseThrow().id();
            try {
                ahead = Duration.ofMinutes(61);
                mockMvc.perform(asOwner("conv-1")).andExpect(status().isOk());
            } finally {
                ahead = Duration.ZERO;
            }

            assertThat(papers.find(KEY).orElseThrow().id()).isNotEqualTo(old);
        }

        @Test
        void aPaperAttachedWhileAnotherIsParsedIsKeptAndTheSlowerOneRefused() throws Exception {
            when(workbench.readPaper(any(), any(), any())).thenAnswer(call -> {
                conversations.open(KEY);
                papers.putIfAbsent(KEY, new Paper("faster", TEXT));
                return TEXT;
            });

            mockMvc.perform(asOwner("conv-1")).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.errorType").value("paper_already_attached"));

            assertThat(papers.find(KEY).orElseThrow().id()).isEqualTo("faster");
        }

        @Test
        void aWorkbenchFailureIs503AndDoesNotShowTheCause() throws Exception {
            when(workbench.readPaper(any(), any(), any())).thenThrow(new WorkbenchException("docker exec failed"));

            refuses(
                mockMvc.perform(asOwner("conv-1")), 503, "paper_unavailable", "The paper could not be read right now. Please try again."
            );
        }

        @Test
        void aConversationIdThatCannotNameAConversationIs400() throws Exception {
            for (String id : new String[] {null, "", "a b", "x".repeat(129), "../x"}) {
                mockMvc.perform(asOwner(id)).andExpect(status().isBadRequest());
            }

            verify(workbench, never()).readPaper(any(), any(), any());
        }

        @Test
        void aCallerWithoutAssistedSearchOrOnOpenAccessGets403() throws Exception {
            mockMvc.perform(upload("conv-1", PDF, "user-a", "WORKBENCH")).andExpect(status().isForbidden());
            mockMvc.perform(
                post("/workbench/paper").contentType("application/pdf").content(PDF).param("conversationId", "conv-1")
                    .header("Authorization", TOKEN).header("X-User-Id", "OPEN_ACCESS:localhost").header("X-Picsure-Access-Type", "open")
            ).andExpect(status().isForbidden());

            verify(workbench, never()).readPaper(any(), any(), any());
        }

        @Test
        void anotherUserWithTheSameConversationIdHasTheirOwnPaper() throws Exception {
            when(workbench.readPaper(any(), any(), any())).thenReturn(TEXT);
            mockMvc.perform(asOwner("conv-1")).andExpect(status().isOk());

            mockMvc.perform(upload("conv-1", PDF, "user-b", "ASSISTED_SEARCH")).andExpect(status().isOk());

            verify(workbench).readPaper(eq("user:user-b"), any(), any());
        }

        @Test
        void noLogLineHoldsTheFileOrItsText() throws Exception {
            Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
            Logger ours = (Logger) LoggerFactory.getLogger("edu.harvard.hms.dbmi.avillach");
            Level before = ours.getLevel();
            ListAppender<ILoggingEvent> lines = new ListAppender<>();
            lines.start();
            root.addAppender(lines);
            ours.setLevel(Level.DEBUG);
            try {
                when(workbench.readPaper(any(), any(), any())).thenReturn(TEXT).thenThrow(new PaperException(PaperException.Reason.DAMAGED))
                    .thenThrow(new WorkbenchException("failed"));
                mockMvc.perform(asOwner("conv-1")).andExpect(status().isOk());
                mockMvc.perform(asOwner("conv-2")).andExpect(status().isUnprocessableEntity());
                mockMvc.perform(asOwner("conv-3")).andExpect(status().isServiceUnavailable());
            } finally {
                ours.setLevel(before);
                root.detachAppender(lines);
            }

            assertThat(lines.list).extracting(ILoggingEvent::getFormattedMessage).noneMatch(line -> line.contains("CANARY"))
                .anyMatch(line -> line.contains("2 pages"));
        }
    }

    @Nested
    @WebMvcTest(WorkbenchPaperController.class)
    @TestPropertySource(properties = {"picsure.ai.enabled=true"})
    @Import({WebSecurityConfig.class, Config.class})
    class WorkbenchFlagUnset {

        @Autowired
        MockMvc mockMvc;

        @Test
        void theRouteAnswers404EvenForAFullyPrivilegedCaller() throws Exception {
            mockMvc.perform(asOwner("conv-1")).andExpect(status().isNotFound());
        }
    }

    @Nested
    @WebMvcTest(WorkbenchPaperController.class)
    @TestPropertySource(
        properties = {"picsure.ai.enabled=true", "picsure.ai.workbench.enabled=true", "picsure.ai.workbench.gate.include-images=true"}
    )
    @Import({WebSecurityConfig.class, Config.class})
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
    class ImagesOn {

        @Autowired
        MockMvc mockMvc;
        @Autowired
        AnalysisWorkbench workbench;
        @Autowired
        PaperStore papers;

        @Test
        void thePdfIsKeptAndTheAnswerSaysFiguresCanBeRead() throws Exception {
            when(workbench.readPaper("user:user-a", PDF, LIMITS)).thenReturn(TEXT);

            mockMvc.perform(asOwner("conv-1")).andExpect(status().isOk()).andExpect(jsonPath("$.figuresReadable").value(true));

            assertThat(papers.find(KEY).orElseThrow().pdf()).isEqualTo(PDF);
        }
    }

    @Nested
    @WebMvcTest(WorkbenchPaperController.class)
    @TestPropertySource(properties = {"picsure.ai.workbench.enabled=true"})
    @Import({WebSecurityConfig.class, Config.class})
    class AssistantFlagUnset {

        @Autowired
        MockMvc mockMvc;

        @Test
        void theRouteAnswers404EvenForAFullyPrivilegedCaller() throws Exception {
            mockMvc.perform(asOwner("conv-1")).andExpect(status().isNotFound());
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
            return mock(AnalysisWorkbench.class);
        }

        @Bean
        WorkbenchTools workbenchTools(
            AnalysisWorkbench workbench, @Value("${picsure.ai.workbench.gate.include-images:false}") boolean images
        ) {
            com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
            return new WorkbenchTools(
                workbench, json, 5, Duration.ofSeconds(30), 2, new CellLogStore(Duration.ofHours(1), 10),
                new ImageTools(null, null, json, LIMITS, images, 1_000)
            );
        }

        @Bean
        PaperLimits paperLimits() {
            return LIMITS;
        }

        @Bean
        ConversationStore conversationStore() {
            return new InMemoryConversationStore(Duration.ofMinutes(60), 50, 1_000_000, 2, 1000, () -> System.nanoTime() + ahead.toNanos());
        }

        @Bean
        PaperStore paperStore(ConversationStore conversations) {
            return new PaperStore(conversations);
        }
    }
}
