package edu.harvard.hms.dbmi.avillach.auth.model.response;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "The token's signed identity, independent of expiry, user state, session state or permissions.")
public record TokenIdentityResponse(
    @Schema(
        description = "Whether PSAMA signed this token for a user session. False for long-term and application tokens.", example = "true"
    ) boolean verified,
    @Schema(
        description = "The signed subject, or null when the token is not verified.", example = "fence|12345", nullable = true
    ) String sub
) {
}
