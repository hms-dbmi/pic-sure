package edu.harvard.hms.dbmi.avillach.auth.model.request;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * The body of the leaked-token lookup and revoke endpoints: the token exactly as it was found.
 *
 * @param token the leaked token in plaintext
 */
@Schema(description = "A token found leaked. Any other member is ignored.")
@JsonIgnoreProperties(ignoreUnknown = true)
public record LeakedTokenRequest(
    @Schema(
        description = "The leaked token, exactly as it was found.", example = "picsure_u_00000000000000000000000000000000000000000003tr27S",
        requiredMode = Schema.RequiredMode.REQUIRED
    ) String token
) {

    /**
     * Leaves the token out, because the default record text would put it one log statement away from a second leak.
     *
     * @return a description of the request without the token
     */
    @Override
    public String toString() {
        return "LeakedTokenRequest[token=REDACTED]";
    }
}
