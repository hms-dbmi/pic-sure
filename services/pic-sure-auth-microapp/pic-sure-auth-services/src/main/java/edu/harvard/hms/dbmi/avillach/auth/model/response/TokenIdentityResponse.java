package edu.harvard.hms.dbmi.avillach.auth.model.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "The token's signed identity, independent of user permissions or session state.")
@JsonInclude(JsonInclude.Include.ALWAYS)
public record TokenIdentityResponse(
    @Schema(description = "Whether the token's signature and claims could be verified.", example = "true") boolean verified,
    @Schema(description = "Whether a verified token has expired.", example = "false") boolean expired,
    @Schema(description = "The signed subject, or null when unavailable.", example = "fence|12345", nullable = true) String sub
) {
    public static TokenIdentityResponse rejected() {
        return new TokenIdentityResponse(false, false, null);
    }
}
