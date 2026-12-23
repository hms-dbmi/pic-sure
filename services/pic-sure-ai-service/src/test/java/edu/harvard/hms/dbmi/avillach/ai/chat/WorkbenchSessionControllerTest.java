package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.util.ArrayList;
import java.util.Collections;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import edu.harvard.hms.dbmi.avillach.ai.config.WebSecurityConfig;
import edu.harvard.hms.dbmi.avillach.ai.workbench.AnalysisWorkbench;
import edu.harvard.hms.dbmi.avillach.ai.workbench.PaperText;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code DELETE /workbench/session}: the caller's own session is closed, whether or not one exists, and a failed close does not show.
 * Another user's session is never touched, a caller without {@code ASSISTED_SEARCH} gets a 403, and with the workbench off the route does
 * not exist.
 */
class WorkbenchSessionControllerTest {

    private static final String TOKEN = "Bearer jwt-a";

    private static MockHttpServletRequestBuilder close(String user, String privileges) {
        return delete("/workbench/session").header("Authorization", TOKEN).header("X-User-Id", user)
            .header("X-Picsure-Access-Type", "authorized").header("X-User-Privileges", privileges);
    }

    @Nested
    @WebMvcTest(WorkbenchSessionController.class)
    @TestPropertySource(properties = {"picsure.ai.enabled=true", "picsure.ai.workbench.enabled=true"})
    @Import({WebSecurityConfig.class, Config.class})
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
    class Enabled {

        @Autowired
        MockMvc mockMvc;
        @Autowired
        AnalysisWorkbench workbench;
        @Autowired
        List<String> closed;
        @Autowired
        PaperStore papers;

        @Test
        void closingAnswers204WithNoBodyAndClosesTheCallersOwnSession() throws Exception {
            mockMvc.perform(close("user-a", "ASSISTED_SEARCH")).andExpect(status().isNoContent()).andExpect(content().string(""))
                .andExpect(header().string("Cache-Control", containsString("no-store")));

            assertThat(closed).containsExactly("user:user-a");
        }

        @Test
        void aRequestThatNamesAnotherOwnerStillClosesOnlyTheCallersOwn() throws Exception {
            mockMvc.perform(close("user-a", "ASSISTED_SEARCH").param("owner", "user:user-b").param("userId", "user-b").content("user-b"))
                .andExpect(status().isNoContent());

            assertThat(closed).containsExactly("user:user-a");
        }

        @Test
        void closingTheSessionDropsTheCallersPapersOnly() throws Exception {
            ConversationStore.Key mine = new ConversationStore.Key("user:user-a", "c1");
            ConversationStore.Key theirs = new ConversationStore.Key("user:user-b", "c1");
            Paper paper = new Paper("p1", new PaperText(List.of("text")));
            papers.putIfAbsent(mine, paper);
            papers.putIfAbsent(theirs, paper);
            doThrow(new IllegalStateException("even when the close fails")).when(workbench).close("user:user-a");

            mockMvc.perform(close("user-a", "ASSISTED_SEARCH")).andExpect(status().isNoContent());

            assertThat(papers.find(mine)).isEmpty();
            assertThat(papers.find(theirs)).isPresent();
        }

        @Test
        void aSecondCloseAlsoAnswers204() throws Exception {
            mockMvc.perform(close("user-a", "ASSISTED_SEARCH")).andExpect(status().isNoContent());
            mockMvc.perform(close("user-a", "ASSISTED_SEARCH")).andExpect(status().isNoContent());

            assertThat(closed).hasSize(2);
        }

        @Test
        void aCloseThatFailsInsideTheWorkbenchStillAnswers204AndDoesNotShowTheCause() throws Exception {
            doThrow(new IllegalStateException("docker rm failed for /var/run/secret")).when(workbench).close("user:user-a");

            mockMvc.perform(close("user-a", "ASSISTED_SEARCH")).andExpect(status().isNoContent())
                .andExpect(content().string(not(containsString("docker"))));
        }

        @Test
        void aCallerWithoutAssistedSearchGets403AndNothingIsClosed() throws Exception {
            mockMvc.perform(close("user-a", "WORKBENCH")).andExpect(status().isForbidden());

            assertThat(closed).isEmpty();
        }

        @Test
        void noTokenIsRefusedAndAnOpenAccessCallerGets403() throws Exception {
            mockMvc.perform(delete("/workbench/session")).andExpect(status().isUnauthorized());
            mockMvc.perform(
                delete("/workbench/session").header("Authorization", TOKEN).header("X-User-Id", "OPEN_ACCESS:localhost")
                    .header("X-Picsure-Access-Type", "open")
            ).andExpect(status().isForbidden());

            assertThat(closed).isEmpty();
        }
    }

    @Nested
    @WebMvcTest(WorkbenchSessionController.class)
    @TestPropertySource(properties = {"picsure.ai.enabled=true"})
    @Import({WebSecurityConfig.class, Config.class})
    class WorkbenchFlagUnset {

        @Autowired
        MockMvc mockMvc;

        @Test
        void theRouteAnswers404EvenForAFullyPrivilegedCaller() throws Exception {
            mockMvc.perform(close("user-a", "ASSISTED_SEARCH")).andExpect(status().isNotFound());
        }
    }

    @Nested
    @WebMvcTest(WorkbenchSessionController.class)
    @TestPropertySource(properties = {"picsure.ai.workbench.enabled=true"})
    @Import({WebSecurityConfig.class, Config.class})
    class AssistantFlagUnset {

        @Autowired
        MockMvc mockMvc;

        @Test
        void theRouteAnswers404EvenForAFullyPrivilegedCaller() throws Exception {
            mockMvc.perform(close("user-a", "ASSISTED_SEARCH")).andExpect(status().isNotFound());
        }
    }

    @TestConfiguration
    static class Config {

        @Bean
        List<String> closedOwners() {
            return Collections.synchronizedList(new ArrayList<>());
        }

        @Bean
        PaperStore paperStore() {
            return new PaperStore(mock(ConversationStore.class));
        }

        @Bean
        AnalysisWorkbench analysisWorkbench(List<String> closedOwners) {
            AnalysisWorkbench workbench = mock(AnalysisWorkbench.class);
            org.mockito.Mockito.doAnswer(call -> closedOwners.add(call.getArgument(0))).when(workbench)
                .close(org.mockito.ArgumentMatchers.anyString());
            return workbench;
        }
    }
}
