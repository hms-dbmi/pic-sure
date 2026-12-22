package edu.harvard.hms.dbmi.avillach.ai.chat;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * The answer to an accepted paper.
 *
 * @param paperId sent back as {@code paperId} with each message of the conversation
 * @param pages how many pages were read
 */
@Schema(description = "A paper that was read and attached to the conversation.")
public record PaperUpload(
    @Schema(
        description = "Names the paper. Send it as paperId with each message of this conversation.",
        example = "5d0c8b1e-7f43-4c2a-9a56-1be2f0c9d7a4"
    ) String paperId, @Schema(description = "How many pages were read.", example = "25") int pages
) {
}
