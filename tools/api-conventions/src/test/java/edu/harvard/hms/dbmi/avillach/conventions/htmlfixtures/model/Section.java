package edu.harvard.hms.dbmi.avillach.conventions.htmlfixtures.model;

import edu.harvard.hms.dbmi.avillach.commons.html.SanitizedHtml;

/** A request body element reached through a list, with a sanitized field of its own. */
public class Section extends SectionBase {

    @SanitizedHtml
    public String bodyHtml;
}
