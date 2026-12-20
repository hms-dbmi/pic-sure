package edu.harvard.hms.dbmi.avillach.conventions.htmlfixtures.model;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnore;

import edu.harvard.hms.dbmi.avillach.commons.html.SanitizedHtml;
import io.swagger.v3.oas.annotations.media.Schema;

/** A request record with HTML components found by name and by description, sanitized and not. */
public record BannerBody(
    @SanitizedHtml String htmlContent,
    String bodyHtml,
    @Schema(description = "The footer, as HTML.") String footer,
    @Schema(description = "The plain text title.") String title,
    @Schema(description = "Shown in the HTML-free summary view.", hidden = true) String hiddenHtml,
    @JsonIgnore String cachedHtml,
    List<String> htmlParts,
    Callout callout
) {

    public static final String DEFAULT_HTML = "<p></p>";
}
