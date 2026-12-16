package edu.harvard.hms.dbmi.avillach.auth.model.response;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Who a leaked token belongs to, as far as PSAMA recorded it. Every member is always written, the missing ones as {@code null}.
 *
 * @param name the owner's name, or {@code null} when none is stored
 * @param email the owner's email exactly as stored, which may be blank or {@code null}
 * @param connectionId the identity provider connection the owner logs in through, or {@code null} for a token with no login behind it
 */
@Schema(description = "Who a leaked token belongs to. Every member is always present, the missing ones as null.")
public record LeakedTokenOwner(
    @Schema(description = "The owner's name. Null when none is stored.", example = "Jane Doe") String name,
    @Schema(
        description = "The owner's email exactly as stored. Blank or null when the token has none.", example = "researcher@example.org"
    ) String email,
    @Schema(
        description = "The identity provider connection the owner logs in through. Null for an API key, which has no login behind it.",
        example = "fence"
    ) String connectionId
) {
}
