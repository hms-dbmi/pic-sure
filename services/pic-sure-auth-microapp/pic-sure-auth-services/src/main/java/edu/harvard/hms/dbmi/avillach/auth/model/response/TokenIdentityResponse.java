package edu.harvard.hms.dbmi.avillach.auth.model.response;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "The token's signed identity, independent of user permissions or session state.")
public record TokenIdentityResponse(
    @Schema(description = "Whether the token's signature could be verified.", example = "true") boolean verified,
    @Schema(description = "Whether a verified token has expired.", example = "false") boolean expired,
    @Schema(
        description = "The signed subject, or null when the token is not verified.", example = "fence|12345", nullable = true
    ) String sub
) {
}
