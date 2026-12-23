package edu.harvard.hms.dbmi.avillach.commons.html;

import org.owasp.html.HtmlPolicyBuilder;
import org.owasp.html.PolicyFactory;

/**
 * Reduces banner HTML to the inline formatting the frontend's {@code sanitizeBannerHTML} keeps: paragraphs, line breaks, bold, italic,
 * underline, strike-through, lists and links. A link keeps its {@code href} when it is {@code https} or {@code mailto}, its {@code title},
 * and a {@code target} only when that is {@code _blank}, and every link is given {@code rel="noopener noreferrer"}. Banners render for
 * signed-out visitors, so no style, class, id, image or event handler survives.
 */
final class BannerPolicy {

    private static final PolicyFactory POLICY =
        new HtmlPolicyBuilder().allowElements("p", "br", "strong", "b", "em", "i", "u", "s", "strike", "ol", "ul", "li", "a")
            .allowAttributes("href", "title").onElements("a").allowAttributes("target").matching(true, "_blank").onElements("a")
            .allowUrlProtocols("https", "mailto").requireRelsOnLinks("noopener", "noreferrer").toFactory();

    private BannerPolicy() {}

    /**
     * Sanitizes banner HTML.
     *
     * @param html the submitted HTML, not null
     * @return the HTML with every element, attribute and link scheme outside the allowlist removed
     */
    static String sanitize(String html) {
        return POLICY.sanitize(html);
    }
}
