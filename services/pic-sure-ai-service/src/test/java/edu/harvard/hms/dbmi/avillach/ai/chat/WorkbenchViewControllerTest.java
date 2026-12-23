package edu.harvard.hms.dbmi.avillach.ai.chat;

import java.nio.ByteBuffer;
import java.util.Base64;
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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;

import edu.harvard.hms.dbmi.avillach.ai.config.WebSecurityConfig;
import edu.harvard.hms.dbmi.avillach.ai.workbench.InMemoryViewSink;
import edu.harvard.hms.dbmi.avillach.ai.workbench.SandboxMessage;
import edu.harvard.hms.dbmi.avillach.ai.workbench.UiView;
import edu.harvard.hms.dbmi.avillach.ai.workbench.ViewRenderer;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /workbench/view/{ref}}: the owner gets the cell's items, anyone else a 404, a caller without {@code ASSISTED_SEARCH} a 403,
 * and with the workbench off the route does not exist.
 */
class WorkbenchViewControllerTest {

    private static final String TOKEN = "Bearer jwt-a";

    private static MockHttpServletRequestBuilder fetch(String ref, String user, String privileges) {
        return get("/workbench/view/" + ref).header("Authorization", TOKEN).header("X-User-Id", user)
            .header("X-Picsure-Access-Type", "authorized").header("X-User-Privileges", privileges);
    }

    /** The base64 of a PNG signature and header declaring 20 x 10. Not a decodable image. */
    private static String png() {
        ByteBuffer header = ByteBuffer.allocate(24);
        header.put(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'}).putInt(13).put(new byte[] {'I', 'H', 'D', 'R'});
        header.putInt(20).putInt(10);
        return Base64.getEncoder().encodeToString(header.array());
    }

    @Nested
    @WebMvcTest(WorkbenchViewController.class)
    @TestPropertySource(properties = {"picsure.ai.enabled=true", "picsure.ai.workbench.enabled=true"})
    @Import({WebSecurityConfig.class, Config.class})
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
    class Enabled {

        @Autowired
        MockMvc mockMvc;
        @Autowired
        InMemoryViewSink sink;

        private String store(String user, SandboxMessage... messages) {
            return sink.put("user:" + user, "s1", new UiView(List.of(messages)));
        }

        @Test
        void theOwnerGetsTheItemsAsNonCacheableJson() throws Exception {
            String ref = store("user-a", new SandboxMessage.Result(ViewRenderer.TEXT_MIME, new TextNode("hi"), null));

            mockMvc.perform(fetch(ref, "user-a", "ASSISTED_SEARCH")).andExpect(status().isOk())
                .andExpect(header().string("Content-Type", startsWith("application/json")))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.items[0].kind").value("text")).andExpect(jsonPath("$.items[0].text").value("hi"));
        }

        @Test
        void aCellWithTextATableAndAFigureReturnsOneItemEachInOrder() throws Exception {
            ObjectMapper json = new ObjectMapper();
            String png = png();
            String ref = store(
                "user-a", new SandboxMessage.Stream("stdout", "mean age: 44.2"),
                new SandboxMessage.Result(
                    ViewRenderer.TABLE_MIME,
                    json.readTree("{\"columns\":[{\"name\":\"age\",\"dtype\":\"int64\"}],\"rows\":[[41],[52]],\"totalRows\":2}"), null
                ), new SandboxMessage.Result(ViewRenderer.PNG_MIME, new TextNode(png), json.readTree("{\"title\":\"Ages\"}")),
                new SandboxMessage.Result(ViewRenderer.TEXT_MIME, new TextNode("done"), null)
            );

            mockMvc.perform(fetch(ref, "user-a", "ASSISTED_SEARCH")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(4)).andExpect(jsonPath("$.items[0].kind").value("text"))
                .andExpect(jsonPath("$.items[0].stream").value("stdout")).andExpect(jsonPath("$.items[1].kind").value("table"))
                .andExpect(jsonPath("$.items[1].columns[0].name").value("age")).andExpect(jsonPath("$.items[1].rows[1][0]").value(52))
                .andExpect(jsonPath("$.items[1].truncated").value(false)).andExpect(jsonPath("$.items[2].kind").value("figure"))
                .andExpect(jsonPath("$.items[2].png").value(png)).andExpect(jsonPath("$.items[2].alt").value("Ages"))
                .andExpect(jsonPath("$.items[3].text").value("done"));
        }

        @Test
        void theBodyIsExactlyTheJsonTheBrowserParsesForEveryKind() throws Exception {
            String png = png();
            String ref = store(
                "user-a", new SandboxMessage.Stream("stderr", "w"),
                new SandboxMessage.Result(ViewRenderer.TEXT_MIME, new TextNode("t"), null),
                new SandboxMessage.Result(
                    ViewRenderer.TABLE_MIME,
                    new ObjectMapper().readTree(
                        "{\"columns\":[{\"name\":\"a\",\"dtype\":\"object\"}],"
                            + "\"rows\":[[1],[2.50],[12345678901234567890],[null],[true],[\"<b>\"]],\"totalRows\":9}"
                    ), null
                ), new SandboxMessage.Result(ViewRenderer.PNG_MIME, new TextNode(png), null),
                new SandboxMessage.Error("E", null, List.of("line")), new SandboxMessage.Unknown("widget")
            );

            mockMvc.perform(fetch(ref, "user-a", "ASSISTED_SEARCH")).andExpect(status().isOk()).andExpect(
                content().string(
                    "{\"items\":[{\"kind\":\"text\",\"stream\":\"stderr\",\"text\":\"w\"},{\"kind\":\"text\",\"text\":\"t\"},"
                        + "{\"kind\":\"table\",\"columns\":[{\"name\":\"a\",\"dtype\":\"object\"}],"
                        + "\"rows\":[[1],[2.5],[12345678901234567890],[null],[true],[\"<b>\"]],\"totalRows\":9,\"truncated\":true},"
                        + "{\"kind\":\"figure\",\"png\":\"" + png + "\"},"
                        + "{\"kind\":\"error\",\"ename\":\"E\",\"evalue\":\"\",\"traceback\":[\"line\"]},"
                        + "{\"kind\":\"withheld\",\"type\":\"widget\",\"reason\":\"This kind of output cannot be shown safely.\"}]}"
                )
            );
        }

        @Test
        void aFailedAnalysisReturnsItsErrorAndTraceback() throws Exception {
            String ref = store("user-a", new SandboxMessage.Error("KeyError", "'bmi'", List.of("Traceback", "KeyError: 'bmi'")));

            mockMvc.perform(fetch(ref, "user-a", "ASSISTED_SEARCH")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].kind").value("error"))
                .andExpect(jsonPath("$.items[0].traceback[1]").value("KeyError: 'bmi'"));
        }

        @Test
        void aMarkupResultIsWithheldAndItsContentIsNotInTheResponse() throws Exception {
            String ref = store("user-a", new SandboxMessage.Result("text/html", new TextNode("<script>x()</script>"), null));

            mockMvc.perform(fetch(ref, "user-a", "ASSISTED_SEARCH")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].kind").value("withheld")).andExpect(jsonPath("$.items[0].type").value("text/html"))
                .andExpect(content().string(not(containsString("script"))));
        }

        @Test
        void anotherUserAndAnUnknownReferenceBothGet404() throws Exception {
            String ref = store("user-a", new SandboxMessage.Stream("stdout", "x"));

            mockMvc.perform(fetch(ref, "user-b", "ASSISTED_SEARCH")).andExpect(status().isNotFound());
            mockMvc.perform(fetch("no-such-ref", "user-a", "ASSISTED_SEARCH")).andExpect(status().isNotFound());
        }

        @Test
        void aViewIsGoneAfterItsSessionEnds() throws Exception {
            String ref = store("user-a", new SandboxMessage.Stream("stdout", "x"));
            sink.dropAll("user:user-a", "s1");

            mockMvc.perform(fetch(ref, "user-a", "ASSISTED_SEARCH")).andExpect(status().isNotFound());
        }

        @Test
        void aCallerWithoutAssistedSearchGets403() throws Exception {
            String ref = store("user-a", new SandboxMessage.Stream("stdout", "x"));

            mockMvc.perform(fetch(ref, "user-a", "WORKBENCH")).andExpect(status().isForbidden());
        }

        @Test
        void noTokenIsRefusedAndAnOpenAccessCallerGet403() throws Exception {
            String ref = store("user-a", new SandboxMessage.Stream("stdout", "x"));

            mockMvc.perform(get("/workbench/view/" + ref)).andExpect(status().isUnauthorized());
            mockMvc.perform(
                get("/workbench/view/" + ref).header("Authorization", TOKEN).header("X-User-Id", "OPEN_ACCESS:localhost")
                    .header("X-Picsure-Access-Type", "open")
            ).andExpect(status().isForbidden());
        }
    }

    @Nested
    @WebMvcTest(WorkbenchViewController.class)
    @TestPropertySource(properties = {"picsure.ai.enabled=true"})
    @Import({WebSecurityConfig.class})
    class WorkbenchFlagUnset {

        @Autowired
        MockMvc mockMvc;

        @Test
        void theRouteAnswers404EvenForAFullyPrivilegedCaller() throws Exception {
            mockMvc.perform(fetch("any", "user-a", "ASSISTED_SEARCH")).andExpect(status().isNotFound());
        }
    }

    @TestConfiguration
    static class Config {

        @Bean
        InMemoryViewSink viewSink() {
            return new InMemoryViewSink(10);
        }

        @Bean
        ViewRenderer viewRenderer() {
            return new ViewRenderer(ViewRenderer.Limits.defaults());
        }
    }
}
