package edu.harvard.hms.dbmi.avillach.commons.html;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.exc.InvalidDefinitionException;

/**
 * Checks that a request body member carrying {@link SanitizedHtml} reaches the service already sanitized, on a record component and on a
 * plain field, and that the annotation leaves other members alone.
 */
class SanitizedHtmlDeserializerTest {

    private static final String POSTED = "<p onclick=\"alert(1)\">Hello</p><script>alert(1)</script>";

    private final ObjectMapper mapper = new ObjectMapper();

    record BannerBody(@SanitizedHtml(HtmlPolicy.BANNER) String htmlContent, String title) {
    }

    static class TermsBody {

        @SanitizedHtml(HtmlPolicy.TERMS_OF_SERVICE)
        public String content;
    }

    static class UnboundBody {

        @JsonDeserialize(using = SanitizedHtmlDeserializer.class)
        public String content;
    }

    @Test
    void sanitizesARecordComponent() throws Exception {
        BannerBody body = mapper.readValue(mapper.writeValueAsString(new BannerBody(POSTED, "<b>title</b>")), BannerBody.class);

        assertThat(body.htmlContent()).isEqualTo("<p>Hello</p>");
        assertThat(body.title()).isEqualTo("<b>title</b>");
    }

    @Test
    void sanitizesAFieldUnderItsOwnPolicy() throws Exception {
        TermsBody body = mapper
            .readValue("{\"content\":\"<h2 style=\\\"color: var(--color-primary-500)\\\">T</h2><script>x</script>\"}", TermsBody.class);

        assertThat(body.content).isEqualTo("<h2 style=\"color:var(--color-primary-500)\">T</h2>");
    }

    @Test
    void keepsAJsonNullNull() throws Exception {
        assertThat(mapper.readValue("{\"htmlContent\":null}", BannerBody.class).htmlContent()).isNull();
    }

    @Test
    void refusesToRunWithoutAPolicy() {
        assertThatThrownBy(() -> mapper.readValue("{\"content\":\"<p>x</p>\"}", UnboundBody.class))
            .isInstanceOf(InvalidDefinitionException.class).hasMessageContaining("@SanitizedHtml");
    }
}
