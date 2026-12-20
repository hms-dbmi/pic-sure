package edu.harvard.hms.dbmi.avillach.conventions.htmlfixtures.rest;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import edu.harvard.hms.dbmi.avillach.commons.html.SanitizedHtml;
import edu.harvard.hms.dbmi.avillach.conventions.htmlfixtures.model.BannerBody;
import edu.harvard.hms.dbmi.avillach.conventions.htmlfixtures.model.PageView;
import edu.harvard.hms.dbmi.avillach.conventions.htmlfixtures.model.Section;

/** Handlers that take HTML, sanitized and not, as a String body and inside models. */
@RestController
public class HtmlBodyController {

    @PostMapping(path = "/terms", consumes = "text/html")
    public void unsanitizedTerms(@RequestBody String html) {}

    @PostMapping(path = "/terms/clean", consumes = "text/html; charset=UTF-8")
    public void sanitizedTerms(@RequestBody @SanitizedHtml String html) {}

    @PostMapping(path = "/notes", consumes = "text/plain")
    public void plainNote(@RequestBody String note) {}

    @PostMapping("/described")
    public void describedBody(
        @io.swagger.v3.oas.annotations.parameters.RequestBody(description = "The page as HTML.") @RequestBody String page
    ) {}

    @PostMapping("/banners")
    public void banner(@RequestBody BannerBody body) {}

    @PostMapping("/sections")
    public void sections(@RequestBody List<Section> sections) {}

    @GetMapping("/page")
    public PageView page() {
        return null;
    }
}
