package edu.harvard.hms.dbmi.avillach.commons.html;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * Pins what the terms of service policy keeps and removes. It keeps the markup the editor produces and the frontend renders, and drops
 * scripts, event handlers, scriptable links and styles outside the allowlist.
 */
class TermsOfServicePolicyTest {

    @Test
    void keepsOrdinaryEditorMarkup() {
        String html = "<h2>Terms</h2><p>Read <strong>all</strong> of it, then <a href=\"https://example.org/policy\">the policy</a>.</p>"
            + "<ul><li>One</li><li>Two</li></ul>";

        assertThat(HtmlPolicy.TERMS_OF_SERVICE.sanitize(html)).contains("<h2>Terms</h2>", "<strong>all</strong>", "<li>Two</li>")
            .contains("href=\"https://example.org/policy\"");
    }

    @Test
    void removesScriptElementsAndTheirContent() {
        assertThat(HtmlPolicy.TERMS_OF_SERVICE.sanitize("<p>ok</p><script>alert(1)</script>")).isEqualTo("<p>ok</p>");
    }

    @Test
    void removesEventHandlerAttributes() {
        assertThat(HtmlPolicy.TERMS_OF_SERVICE.sanitize("<img src=\"https://example.org/a.png\" onerror=\"alert(1)\">"))
            .doesNotContain("onerror").contains("src=\"https://example.org/a.png\"");
    }

    @Test
    void removesScriptableLinkSchemes() {
        assertThat(HtmlPolicy.TERMS_OF_SERVICE.sanitize("<a href=\"javascript:alert(1)\">x</a>")).doesNotContain("javascript");
        assertThat(HtmlPolicy.TERMS_OF_SERVICE.sanitize("<img src=\"data:text/html;base64,AAAA\">")).doesNotContain("data:");
    }

    @Test
    void removesIframeAndObjectElements() {
        assertThat(HtmlPolicy.TERMS_OF_SERVICE.sanitize("<iframe src=\"https://example.org\"></iframe><object data=\"x\"></object>"))
            .doesNotContain("iframe").doesNotContain("object");
    }

    @Test
    void keepsThemeColorsAndDropsEveryOtherStyle() {
        String html = "<span style=\"color: var(--color-primary-500); background: url(javascript:alert(1)); position: fixed\">x</span>";

        assertThat(HtmlPolicy.TERMS_OF_SERVICE.sanitize(html)).contains("color:var(--color-primary-500)").doesNotContain("url(")
            .doesNotContain("position");
    }

    @Test
    void dropsColorVariablesOutsideTheTheme() {
        assertThat(HtmlPolicy.TERMS_OF_SERVICE.sanitize("<p style=\"color: var(--evil)\">x</p>")).doesNotContain("--evil");
    }

    @Test
    void dropsTheStyleAttributeWhenNothingInItIsAllowed() {
        assertThat(HtmlPolicy.TERMS_OF_SERVICE.sanitize("<p style=\"position: fixed\">x</p>")).isEqualTo("<p>x</p>");
    }

    @Test
    void passesNullThrough() {
        assertThat(HtmlPolicy.TERMS_OF_SERVICE.sanitize(null)).isNull();
    }
}
