package edu.harvard.hms.dbmi.avillach.auth.model.request;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "A token whose signature and identity should be checked. The JSON body is limited to 16384 bytes.")
public record TokenIdentityRequest(
    @Schema(
        description = "A compact signed JWT, without a Bearer prefix.",
        example = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJmZW5jZXwxMjM0NSJ9.signature", requiredMode = Schema.RequiredMode.REQUIRED
    ) String token
) {
    @Override
    public String toString() {
        return "TokenIdentityRequest[token=REDACTED]";
    }
}
