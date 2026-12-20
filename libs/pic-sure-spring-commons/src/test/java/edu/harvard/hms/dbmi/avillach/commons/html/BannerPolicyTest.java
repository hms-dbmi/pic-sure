package edu.harvard.hms.dbmi.avillach.commons.html;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * Pins what the banner policy keeps and removes. It keeps the inline formatting, lists and links the banner editor produces and the
 * frontend renders, and drops everything else, styles included.
 */
class BannerPolicyTest {

    private static String sanitize(String html) {
        return HtmlPolicy.BANNER.sanitize(html);
    }

    @Test
    void keepsTheFormattingTheEditorProduces() {
        String html = "<p>Down <strong>Saturday</strong>, <b>8</b> to <em>10</em> <i>PM</i>, <u>ET</u>. <s>Was</s> <strike>Friday</strike>"
            + "<br></p><ul><li>One</li></ul><ol><li>Two</li></ol>";

        assertThat(sanitize(html)).isEqualTo(
            "<p>Down <strong>Saturday</strong>, <b>8</b> to <em>10</em> <i>PM</i>, <u>ET</u>. <s>Was</s> <strike>Friday</strike>"
                + "<br /></p><ul><li>One</li></ul><ol><li>Two</li></ol>"
        );
    }

    @Test
    void keepsHttpsAndMailtoLinksWithTheirTitle() {
        assertThat(sanitize("<a href=\"https://example.org/status\" title=\"Status\">status</a>"))
            .contains("href=\"https://example.org/status\"", "title=\"Status\"", ">status</a>");
        assertThat(sanitize("<a href=\"mailto:help@example.org\">help</a>")).contains("href=\"mailto:help&#64;example.org\"");
    }

    @Test
    void keepsANewTabTargetAndGivesEveryLinkSafeRels() {
        String sanitized = sanitize("<a href=\"https://example.org\" target=\"_blank\">x</a>");

        assertThat(sanitized).contains("target=\"_blank\"", "rel=\"noopener noreferrer\"");
        assertThat(sanitize("<a href=\"https://example.org\" target=\"_parent\">x</a>")).doesNotContain("target");
    }

    @Test
    void dropsLinksToEveryOtherScheme() {
        assertThat(sanitize("<a href=\"javascript:alert(1)\">x</a>")).doesNotContain("javascript").doesNotContain("href");
        assertThat(sanitize("<a href=\"http://example.org\">x</a>")).doesNotContain("href");
        assertThat(sanitize("<a href=\"data:text/html;base64,AAAA\">x</a>")).doesNotContain("data:");
    }

    @Test
    void removesScriptsAndTheirContent() {
        assertThat(sanitize("<p>ok</p><script>alert(1)</script>")).isEqualTo("<p>ok</p>");
    }

    @Test
    void removesEventHandlersStylesClassesAndIds() {
        assertThat(sanitize("<p onclick=\"alert(1)\" style=\"position: fixed\" class=\"x\" id=\"y\">ok</p>")).isEqualTo("<p>ok</p>");
    }

    @Test
    void removesElementsOutsideTheAllowlistAndKeepsTheirText() {
        assertThat(sanitize("<h1>Title</h1><img src=\"https://example.org/a.png\" onerror=\"alert(1)\"><span>text</span>"))
            .isEqualTo("Titletext");
        assertThat(sanitize("<iframe src=\"https://example.org\"></iframe><svg onload=\"alert(1)\"></svg>")).isEmpty();
    }

    @Test
    void passesNullThrough() {
        assertThat(sanitize(null)).isNull();
    }
}
