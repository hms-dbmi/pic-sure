package edu.harvard.hms.dbmi.avillach.auth.rest;

import com.fasterxml.jackson.databind.ObjectMapper;
import edu.harvard.hms.dbmi.avillach.auth.exceptions.PicSureResponseException;
import edu.harvard.hms.dbmi.avillach.openapi.PublicEndpoint;
import edu.harvard.hms.dbmi.avillach.openapi.PublicEndpoint.Access;
import edu.harvard.hms.dbmi.avillach.auth.model.InvalidRefreshToken;
import edu.harvard.hms.dbmi.avillach.auth.model.ValidRefreshToken;
import edu.harvard.hms.dbmi.avillach.auth.model.request.TokenIdentityRequest;
import edu.harvard.hms.dbmi.avillach.auth.model.request.TokenInspectionRequest;
import edu.harvard.hms.dbmi.avillach.auth.model.response.PICSUREResponse;
import edu.harvard.hms.dbmi.avillach.auth.model.response.RefreshedTokenResponse;
import edu.harvard.hms.dbmi.avillach.auth.model.response.TokenIdentityResponse;
import edu.harvard.hms.dbmi.avillach.auth.model.response.TokenInspectionResponse;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.authorization.AuthorizationService;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.TokenService;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditAttributes;
import edu.harvard.dbmi.avillach.logging.AuditEvent;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * <p>Token introspection endpoint called by an application to validate a user's token and permissions by request.</p>
 *
 * <p>Here, a registered application asks if the user behind a token is allowed to perform certain activities by showing this endpoint the
 * token and where the user wants to go.</p> <p>To accomplish this, this endpoint validates the incoming token, then checks if the user
 * behind the token is authorized to access the URLs they queried and send data along with them. The AuthorizationService class handles
 * authorization {@link AuthorizationService} at the access rule level, but this endpoint handles token validation and pre-check at the
 * privilege level.</p>
 */
@Tag(name = "Token Management", description = "Token introspection and refresh.")
@Controller
@RequestMapping("/token")
public class TokenController {

    private final static Logger logger = LoggerFactory.getLogger(TokenController.class);

    private final TokenService tokenService;
    private final ObjectMapper objectMapper;

    @Autowired
    public TokenController(TokenService tokenService, ObjectMapper objectMapper) {
        this.tokenService = tokenService;
        this.objectMapper = objectMapper;
    }

    /**
     * Introspects a user's token for the registered application calling this endpoint. The real gate is "application token only":
     * {@code JWTFilter} admits an application token here and the service rejects any other caller. No authority names that today, since an
     * application's granted authorities are empty, so the handler is marked {@link Access#AUTHENTICATED} rather than guarded.
     *
     * @param inputMap the token to introspect and the request it wants to make
     * @param request the current request, used for audit attributes
     * @return the introspection result, including whether the token is active
     */
    @Operation(
        summary = "Introspect a token on behalf of an application",
        description = "Reports whether a token is active and returns the claims it carries, checked against the request it is used for."
    )
    @ApiResponse(responseCode = "200", description = "The introspection result, including whether the token is active.")
    @AuditEvent(type = "ACCESS", action = "token.introspect")
    @PostMapping(path = "/inspect", produces = "application/json")
    @PublicEndpoint(Access.AUTHENTICATED)
    public ResponseEntity<TokenInspectionResponse> inspectToken(
        @Parameter(
            required = true, description = "The token to introspect and a description of the request it is used for."
        ) @RequestBody TokenInspectionRequest inspection, HttpServletRequest request
    ) {
        Map<String, Object> inputMap = inspection.toMap(objectMapper);
        Map<String, Object> resultMap = this.tokenService.inspectToken(inputMap);

        boolean active = Boolean.TRUE.equals(resultMap.getOrDefault("active", false));
        AuditAttributes.putMetadata(request, "authz_result", active ? "granted" : "denied");
        AuditAttributes.putMetadata(request, "authz_user_sub", String.valueOf(resultMap.getOrDefault("sub", "")));
        if (resultMap.containsKey("message")) {
            AuditAttributes.putMetadata(request, "authz_message", String.valueOf(resultMap.get("message")));
        }
        if (resultMap.containsKey("tokenRefreshed")) {
            AuditAttributes.putMetadata(request, "authz_token_refreshed", String.valueOf(resultMap.get("tokenRefreshed")));
        }

        Object requestObj = inputMap.get("request");
        if (requestObj instanceof Map<?, ?> requestDetails) {
            Object targetService = requestDetails.get("Target Service");
            if (targetService != null) {
                AuditAttributes.putMetadata(request, "target_service", targetService.toString());
            }
            Object query = requestDetails.get("query");
            if (query instanceof Map<?, ?> queryMap) {
                Object resourceUUID = queryMap.get("resourceUUID");
                if (resourceUUID != null) {
                    AuditAttributes.putMetadata(request, "resource_id", resourceUUID.toString());
                }
            }
        }

        return PICSUREResponse.success(TokenInspectionResponse.from(resultMap));
    }

    @Operation(
        summary = "Refresh the caller's token", description = "Issues a refreshed token for the caller when the caller is an active user."
    )
    @ApiResponse(responseCode = "200", description = "A refreshed token and its expiration date.")
    @ApiResponse(responseCode = "400", description = "The user no longer exists or is deactivated.")
    @ApiResponse(responseCode = "401", description = "The token's session has ended, expired, or been replaced by a newer login.")
    @AuditEvent(type = "ACCESS", action = "token.refresh")
    @GetMapping(path = "/refresh", produces = "application/json")
    @PublicEndpoint(Access.AUTHENTICATED)
    public ResponseEntity<RefreshedTokenResponse> refreshToken(
        @RequestHeader("Authorization") String authorizationHeader, HttpServletRequest request
    ) {
        return switch (this.tokenService.refreshToken(authorizationHeader)) {
            case InvalidRefreshToken invalidRefreshToken -> {
                AuditAttributes.putMetadata(request, "token_refresh_result", "failure");
                AuditAttributes.putMetadata(request, "token_refresh_error", invalidRefreshToken.error());
                throw new PicSureResponseException(HttpStatus.BAD_REQUEST, "Invalid request", invalidRefreshToken.error());
            }
            case ValidRefreshToken validRefreshToken -> {
                AuditAttributes.putMetadata(request, "token_refresh_result", "success");
                yield PICSUREResponse.success(RefreshedTokenResponse.from(validRefreshToken));
            }
        };
    }

    /**
     * Reports which subject a token names without deciding what that subject may do. Callers use it to attribute audit events to a real
     * token, so it checks only the signature: no expiry, user lookup, session check, access rules or refresh. The verdict goes in this
     * request's own audit event, so real checks can be told apart from probes.
     */
    @Operation(
        summary = "Check a token's signed identity",
        description = "Checks that PSAMA signed the token for a user session and reports the subject, even after the token expires. "
            + "Refuses long-term and application tokens. Does not check users, sessions or permissions, and does not refresh the token."
    )
    @ApiResponse(responseCode = "200", description = "The identity verdict. A token that cannot be verified has verified=false and no sub.")
    @AuditEvent(type = "ACCESS", action = "token.verify_identity")
    @PostMapping(path = "/identity", produces = "application/json")
    @SecurityRequirements
    @PublicEndpoint(Access.ANONYMOUS)
    public ResponseEntity<TokenIdentityResponse> identity(@RequestBody TokenIdentityRequest identityRequest, HttpServletRequest request) {
        TokenIdentityResponse verdict = tokenService.verifyIdentity(identityRequest.token());
        AuditAttributes.putMetadata(request, "token_identity_verified", verdict.verified());
        return ResponseEntity.ok(verdict);
    }

}
