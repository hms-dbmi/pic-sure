package edu.harvard.hms.dbmi.avillach.ai.workbench;

import java.time.Duration;
import java.util.Objects;

/**
 * What a paper may be before it is refused. A paper over a limit is never cut.
 *
 * @param maxBytes the largest PDF
 * @param maxPages the most pages
 * @param maxTextChars the most text, in Unicode characters as the parse script counts them
 * @param minTextChars the least text, without white space, before a PDF counts as a scan
 * @param parseTimeout how long reading it may take, in whole seconds
 */
public record PaperLimits(int maxBytes, int maxPages, int maxTextChars, int minTextChars, Duration parseTimeout) {

    public PaperLimits {
        Objects.requireNonNull(parseTimeout);
        if (maxBytes < 1 || maxPages < 1 || maxTextChars < 1 || minTextChars < 0) {
            throw new IllegalArgumentException("The paper limits (picsure.ai.workbench.paper) must be positive.");
        }
        if (parseTimeout.toSeconds() < 1) { // the script takes whole seconds, and 0 would switch its limit off
            throw new IllegalArgumentException("picsure.ai.workbench.paper.parse-timeout must be at least one second.");
        }
    }
}
