package edu.harvard.hms.dbmi.avillach.auth.enums;

import com.fasterxml.jackson.annotation.JsonValue;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.Locale;

/**
 * What PSAMA reports about a token the secret scanning service found leaked. It is written in lower case on the wire and in audit metadata.
 */
@Schema(description = "What PSAMA knows about a leaked token, or what a revoke did to it. Written in lower case.")
public enum LeakedTokenStatus {

    @Schema(description = "The token is one PSAMA issued and it still works. Only a lookup answers this.")
    FOUND,

    @Schema(description = "The token still worked and this call revoked it. Only a revoke answers this.")
    REVOKED,

    @Schema(description = "The token is one PSAMA issued, but it was already revoked or has expired.")
    INACTIVE,

    @Schema(description = "PSAMA never issued this token, or it is not a token of this type at all.")
    UNKNOWN;

    /**
     * Returns the status as it is written in a response body and in audit metadata.
     *
     * @return the constant's name in lower case
     */
    @JsonValue
    public String wireValue() {
        return name().toLowerCase(Locale.ROOT);
    }
}
