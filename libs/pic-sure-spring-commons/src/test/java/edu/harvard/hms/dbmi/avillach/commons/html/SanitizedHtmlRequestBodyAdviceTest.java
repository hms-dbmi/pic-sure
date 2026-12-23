package edu.harvard.hms.dbmi.avillach.commons.html;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Checks that the advice sanitizes a {@code @RequestBody String} parameter carrying {@link SanitizedHtml} and passes every other String
 * body through as posted.
 */
class SanitizedHtmlRequestBodyAdviceTest {

    private static final String POSTED = "<p>Terms</p><script>alert(1)</script>";

    @RestController
    static class EchoController {

        @PostMapping(path = "/sanitized", consumes = "text/html", produces = "text/plain")
        public String sanitized(@RequestBody @SanitizedHtml(HtmlPolicy.TERMS_OF_SERVICE) String html) {
            return html;
        }

        @PostMapping(path = "/plain", consumes = "text/html", produces = "text/plain")
        public String plain(@RequestBody String html) {
            return html;
        }
    }

    private final MockMvc mockMvc =
        MockMvcBuilders.standaloneSetup(new EchoController()).setControllerAdvice(new SanitizedHtmlRequestBodyAdvice()).build();

    @Test
    void sanitizesAnAnnotatedStringBody() throws Exception {
        mockMvc.perform(post("/sanitized").contentType(MediaType.TEXT_HTML).content(POSTED)).andExpect(status().isOk())
            .andExpect(content().string("<p>Terms</p>"));
    }

    @Test
    void leavesAnUnannotatedStringBodyAlone() throws Exception {
        mockMvc.perform(post("/plain").contentType(MediaType.TEXT_HTML).content(POSTED)).andExpect(status().isOk())
            .andExpect(content().string(POSTED));
    }
}
