package edu.harvard.hms.dbmi.avillach.ai.chat;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * A message the assistant sent while its turn was still running.
 *
 * @param text plain text, or the markdown a reply allows
 */
@Schema(description = "A message the assistant sent while still working on the turn.")
public record TurnUpdate(
    @Schema(description = "The message, as plain text or the markdown a reply allows.", example = "Loading 1,204 participants.") String text
) {
}
