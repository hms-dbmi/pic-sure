package edu.harvard.hms.dbmi.avillach.auth.model.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import edu.harvard.hms.dbmi.avillach.auth.enums.LeakedTokenStatus;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * The answer to a leaked-token lookup or revoke. An unknown token is the status alone; every other answer also identifies the token and its
 * owner. The token itself is never repeated.
 *
 * @param status what PSAMA knows about the token, or what the revoke did to it
 * @param tokenId PSAMA's identifier for the token, or {@code null} when the token is unknown
 * @param displayPrefix the characters PSAMA stores for recognizing the token, or {@code null} when the token is unknown
 * @param owner who the token belongs to, or {@code null} when the token is unknown
 */
@Schema(description = "The answer to a leaked-token lookup or revoke. An unknown token has the status alone.")
@JsonInclude(JsonInclude.Include.NON_NULL)
public record LeakedTokenResponse(
    @Schema(
        description = "What PSAMA knows about the token, or what the revoke did to it.", requiredMode = Schema.RequiredMode.REQUIRED
    ) LeakedTokenStatus status,
    @Schema(
        description = "PSAMA's identifier for the token. Absent when the token is unknown.",
        example = "8694e3d4-5cb4-410f-8431-993445e6d3f6"
    ) String tokenId,
    @Schema(
        description = "The characters PSAMA stores for recognizing the token. Absent when the token is unknown.", example = "00000000"
    ) String displayPrefix, @Schema(description = "Who the token belongs to. Absent when the token is unknown.") LeakedTokenOwner owner
) {

    /**
     * Builds the answer for a token PSAMA never issued.
     *
     * @return an answer holding only the {@link LeakedTokenStatus#UNKNOWN} status
     */
    public static LeakedTokenResponse unknown() {
        return new LeakedTokenResponse(LeakedTokenStatus.UNKNOWN, null, null, null);
    }
}
