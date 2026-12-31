package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import edu.harvard.hms.dbmi.avillach.ai.config.WebSecurityConfig;
import edu.harvard.hms.dbmi.avillach.ai.error.ValidationExceptionAdvice;
import edu.harvard.hms.dbmi.avillach.ai.workbench.CellOutcome;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code POST /workbench/chat} exists only with both {@code picsure.ai.enabled} and {@code picsure.ai.workbench.enabled}, and needs the
 * assisted-search privilege (a workbench privilege alone is not enough). The orchestrator is never reached on a refusal.
 */
class WorkbenchChatControllerTest {

    private static final String BODY = "{\"message\":\"hi\",\"conversationId\":\"c1\",\"requestId\":\"r1\"}";
    private static final String TOKEN = "Bearer jwt-a";

    private static MockHttpServletRequestBuilder chat() {
        return post("/workbench/chat").contentType(MediaType.APPLICATION_JSON).content(BODY).header("Authorization", TOKEN);
    }

    private static MockHttpServletRequestBuilder asUser(MockHttpServletRequestBuilder request, String privileges) {
        return request.header("X-User-Id", "user-a").header("X-Picsure-Access-Type", "authorized").header("X-User-Privileges", privileges);
    }

    @Nested
    @WebMvcTest(WorkbenchChatController.class)
    @TestPropertySource(properties = {"picsure.ai.enabled=true", "picsure.ai.workbench.enabled=true"})
    @Import({ValidationExceptionAdvice.class, WebSecurityConfig.class, InMemoryTurnResultStore.class, Config.class})
    // The result store and the call counter are beans that keep state, and every test uses the same requestId: a fresh context per test
    // keeps one test's stored reply from being replayed to the next, whatever order the tests run in.
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
    class Enabled {

        @Autowired
        MockMvc mockMvc;
        @Autowired
        AtomicInteger calls;
        @Autowired
        TurnResultStore results;

        @BeforeEach
        void resetCalls() {
            calls.set(0);
        }

        @Test
        void anAssistedSearchCallerGetsTheReplyAndItsViews() throws Exception {
            mockMvc.perform(asUser(chat(), "ASSISTED_SEARCH")).andExpect(status().isOk()).andExpect(jsonPath("$.response").value("ok"))
                .andExpect(jsonPath("$.views[0]").value("view-1"));
            assertThat(calls.get()).isEqualTo(1);
        }

        @ParameterizedTest
        @ValueSource(strings = {"WORKBENCH", "PIC_SURE_ANY_QUERY", ""})
        void aCallerWithoutAssistedSearchGets403(String privileges) throws Exception {
            mockMvc.perform(asUser(chat(), privileges)).andExpect(status().isForbidden());
            assertThat(calls.get()).isZero();
        }

        @Test
        void anOpenAccessCallerAndAnAnonymousOneGet403() throws Exception {
            mockMvc.perform(chat().header("X-User-Id", "OPEN_ACCESS:localhost").header("X-Picsure-Access-Type", "open"))
                .andExpect(status().isForbidden());
            mockMvc.perform(chat()).andExpect(status().isForbidden());
            assertThat(calls.get()).isZero();
        }

        @Test
        void fetchingAReplyNeedsAssistedSearchToo() throws Exception {
            mockMvc.perform(asUser(chat(), "ASSISTED_SEARCH")).andExpect(status().isOk());

            mockMvc.perform(asUser(get("/workbench/chat/r1").header("Authorization", TOKEN), "ASSISTED_SEARCH")).andExpect(status().isOk());
            mockMvc.perform(asUser(get("/workbench/chat/r1").header("Authorization", TOKEN), "WORKBENCH"))
                .andExpect(status().isForbidden());
        }

        @Test
        void theTurnsOwnCallerGetsItsProgressWhileItRuns() throws Exception {
            TurnProgress progress = startTurnOf("user-a");
            int first = progress.cellStarted("df.shape");
            progress.cellFinished(first, new CellEntry("cell-1", "python", "df.shape", CellOutcome.SUCCEEDED, "view-1"));
            progress.cellStarted("df.age.mean()");
            progress.update("Matched 3 of 4 variables");
            progress.update("Loading the cohort");

            mockMvc.perform(asUser(get("/workbench/chat/r1").header("Authorization", TOKEN), "ASSISTED_SEARCH"))
                .andExpect(status().isAccepted()).andExpect(content().json("""
                    {"cells":[
                      {"cellId":"cell-1","language":"python","code":"df.shape","status":"done","outcome":"SUCCEEDED","viewRef":"view-1"},
                      {"language":"python","code":"df.age.mean()","status":"running"}],
                     "updates":[{"text":"Matched 3 of 4 variables"},{"text":"Loading the cohort"}]}""", JsonCompareMode.STRICT));
        }

        @Test
        void anotherCallerGets404ForARunningTurn() throws Exception {
            startTurnOf("user-b").cellStarted("df.shape");

            mockMvc.perform(asUser(get("/workbench/chat/r1").header("Authorization", TOKEN), "ASSISTED_SEARCH"))
                .andExpect(status().isNotFound());
        }

        @Test
        void aRunningTurnsProgressNeedsAssistedSearchToo() throws Exception {
            startTurnOf("user-a").cellStarted("df.shape");

            mockMvc.perform(asUser(get("/workbench/chat/r1").header("Authorization", TOKEN), "WORKBENCH"))
                .andExpect(status().isForbidden());
        }

        /** Claims the turn as the endpoint does, and leaves it running. */
        private TurnProgress startTurnOf(String user) {
            String owner = new CallerContext(TOKEN, null, user, "authorized").owner();
            TurnResultStore.Claim claim = results.claim(TurnGate.keyFor("/workbench/chat", owner, "r1"), "fingerprint");
            return assertInstanceOf(TurnResultStore.Claim.Granted.class, claim).progress();
        }

        @Test
        void thePlainChatEndpointDoesNotExistHere() throws Exception {
            mockMvc.perform(
                asUser(
                    post("/chat").contentType(MediaType.APPLICATION_JSON).content(BODY).header("Authorization", TOKEN), "ASSISTED_SEARCH"
                )
            ).andExpect(status().isNotFound());
        }
    }

    @Nested
    @WebMvcTest(WorkbenchChatController.class)
    @TestPropertySource(properties = {"picsure.ai.enabled=true"})
    @Import({ValidationExceptionAdvice.class, WebSecurityConfig.class})
    class WorkbenchFlagUnset {

        @Autowired
        MockMvc mockMvc;

        @Test
        void bothRoutesAnswer404EvenForAFullyPrivilegedCaller() throws Exception {
            mockMvc.perform(asUser(chat(), "ASSISTED_SEARCH")).andExpect(status().isNotFound());
            mockMvc.perform(asUser(get("/workbench/chat/r1").header("Authorization", TOKEN), "ASSISTED_SEARCH"))
                .andExpect(status().isNotFound());
        }
    }

    @Nested
    @WebMvcTest(WorkbenchChatController.class)
    @TestPropertySource(properties = {"picsure.ai.enabled=false", "picsure.ai.workbench.enabled=true"})
    @Import({ValidationExceptionAdvice.class, WebSecurityConfig.class})
    class AssistantOff {

        @Autowired
        MockMvc mockMvc;

        @Test
        void theWorkbenchFlagAloneServesNothing() throws Exception {
            mockMvc.perform(asUser(chat(), "ASSISTED_SEARCH")).andExpect(status().isNotFound());
        }
    }

    @TestConfiguration
    static class Config {

        @Bean
        AtomicInteger calls() {
            return new AtomicInteger();
        }

        @Bean
        WorkbenchOrchestrator workbenchOrchestrator(AtomicInteger calls) {
            return (request, caller, progress) -> {
                calls.incrementAndGet();
                return ChatResponse.textOnly("ok").withViews(List.of("view-1"));
            };
        }
    }
}
