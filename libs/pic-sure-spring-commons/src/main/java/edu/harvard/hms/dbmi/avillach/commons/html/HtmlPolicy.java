package edu.harvard.hms.dbmi.avillach.commons.html;

import java.util.function.UnaryOperator;

/**
 * The named allowlists that HTML accepted from a request is reduced to before it is stored. Each one matches what the frontend renders for
 * that kind of content, so a stored value keeps what the editor produces and loses scripts, event handlers and scriptable URLs.
 */
public enum HtmlPolicy {

    /** Terms of service: block, inline and table markup, images, links, and theme colours as the only inline style. */
    TERMS_OF_SERVICE(TermsOfServicePolicy::sanitize),

    /** Banners: inline formatting, lists and {@code https} or {@code mailto} links, with no style, image or class. */
    BANNER(BannerPolicy::sanitize);

    private final UnaryOperator<String> cleaner;

    HtmlPolicy(UnaryOperator<String> cleaner) {
        this.cleaner = cleaner;
    }

    /**
     * Sanitizes HTML under this policy.
     *
     * @param html the submitted HTML, possibly null
     * @return the HTML with everything outside this policy's allowlist removed, or null when {@code html} is null
     */
    public String sanitize(String html) {
        return html == null ? null : cleaner.apply(html);
    }
}
