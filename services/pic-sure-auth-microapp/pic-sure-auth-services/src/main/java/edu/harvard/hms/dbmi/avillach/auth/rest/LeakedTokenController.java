package edu.harvard.hms.dbmi.avillach.auth.rest;

import edu.harvard.dbmi.avillach.logging.AuditEvent;
import edu.harvard.hms.dbmi.avillach.auth.exceptions.PicSureResponseException;
import edu.harvard.hms.dbmi.avillach.auth.model.request.LeakedTokenRequest;
import edu.harvard.hms.dbmi.avillach.auth.model.response.LeakedTokenResponse;
import edu.harvard.hms.dbmi.avillach.auth.model.response.PICSUREResponse;
import edu.harvard.hms.dbmi.avillach.auth.service.LeakedTokenRevoker;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditAttributes;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;

import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * <p>Endpoints the secret scanning service calls when a PSAMA-issued token turns up in public: one to ask whose token it is, one to revoke
 * it. The path names the kind of token, and each kind is served by its own {@link LeakedTokenRevoker}.</p> <br>Only the secret scanning
 * application's token gets here: {@code JWTFilter} turns every other application token away, and the guard asks for an authority that
 * application alone is granted. The audit event of every call carries the token type, the result and PSAMA's identifier for the token.
 * The token itself is never logged, recorded or returned.
 */
@Tag(name = "Leaked Tokens", description = "Lookup and revocation of tokens found leaked, for the secret scanning service.")
@Controller
@RequestMapping("/leaked-tokens/{type}")
public class LeakedTokenController {

    private final Map<String, LeakedTokenRevoker> revokers;

    @Autowired
    public LeakedTokenController(List<LeakedTokenRevoker> revokers) {
        this.revokers = revokers.stream().collect(Collectors.toUnmodifiableMap(LeakedTokenRevoker::type, Function.identity()));
    }

    @Operation(
        summary = "Look up a leaked token",
        description = "Reports whether this deployment issued the token and whether it still works, with the token's identifier and "
            + "owner. Nothing is changed. A token that is malformed or was never issued here is answered as unknown, not as an error."
    )
    @ApiResponse(responseCode = "200", description = "The token's status: found, inactive or unknown.")
    @ApiResponse(responseCode = "400", description = "The token is missing or blank.")
    @ApiResponse(responseCode = "404", description = "No token type has that name.")
    @AuditEvent(type = "OTHER", action = "leaked_token.lookup")
    @PreAuthorize("hasAuthority('LEAKED_TOKEN_REVOKER')")
    @PostMapping(path = "/lookup", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<LeakedTokenResponse> lookup(
        @Parameter(description = "The kind of token, such as api-key.") @PathVariable("type") String type,
        @Parameter(required = true, description = "The leaked token.") @RequestBody LeakedTokenRequest leakedToken,
        HttpServletRequest request
    ) {
        return answer(type, leakedToken, request, LeakedTokenRevoker::lookup);
    }

    @Operation(
        summary = "Revoke a leaked token",
        description = "Revokes the token if this deployment issued it and it still works. Revocation is permanent, and repeating the "
            + "call is safe: a token that is already revoked or expired is answered as inactive."
    )
    @ApiResponse(responseCode = "200", description = "What the call did: revoked, inactive or unknown.")
    @ApiResponse(responseCode = "400", description = "The token is missing or blank.")
    @ApiResponse(responseCode = "404", description = "No token type has that name.")
    @AuditEvent(type = "ADMIN", action = "leaked_token.revoke")
    @PreAuthorize("hasAuthority('LEAKED_TOKEN_REVOKER')")
    @PostMapping(path = "/revoke", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<LeakedTokenResponse> revoke(
        @Parameter(description = "The kind of token, such as api-key.") @PathVariable("type") String type,
        @Parameter(required = true, description = "The leaked token.") @RequestBody LeakedTokenRequest leakedToken,
        HttpServletRequest request
    ) {
        return answer(type, leakedToken, request, LeakedTokenRevoker::revoke);
    }

    /**
     * Runs one revoker action and records its outcome on the audit event. The type recorded is the revoker's own name, never the path value
     * the caller sent, and the token is not recorded at all.
     *
     * @param type the token type from the path
     * @param leakedToken the request body
     * @param request the current request, which receives the audit metadata
     * @param action the revoker method to run
     * @return the revoker's answer
     */
    private ResponseEntity<LeakedTokenResponse> answer(
        String type, LeakedTokenRequest leakedToken, HttpServletRequest request,
        BiFunction<LeakedTokenRevoker, String, LeakedTokenResponse> action
    ) {
        LeakedTokenRevoker revoker = revokers.get(type);
        if (revoker == null) {
            throw new PicSureResponseException(HttpStatus.NOT_FOUND, "Unknown token type.", null);
        }
        if (StringUtils.isBlank(leakedToken.token())) {
            throw new PicSureResponseException(HttpStatus.BAD_REQUEST, "A token is required.", null);
        }
        AuditAttributes.putMetadata(request, "leaked_token_type", revoker.type());
        LeakedTokenResponse result = action.apply(revoker, leakedToken.token());
        AuditAttributes.putMetadata(request, "leaked_token_result", result.status().wireValue());
        AuditAttributes.putMetadata(request, "leaked_token_id", result.tokenId());
        return PICSUREResponse.success(result);
    }
}
