package edu.harvard.hms.dbmi.avillach.auth.rest;

import java.io.IOException;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import edu.harvard.hms.dbmi.avillach.auth.model.request.TokenIdentityRequest;
import edu.harvard.hms.dbmi.avillach.auth.model.response.TokenIdentityResponse;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.TokenIdentityService;
import edu.harvard.hms.dbmi.avillach.openapi.PublicEndpoint;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Token Identity", description = "Signature and expiry checks without authorization or token refresh.")
@RestController
public class TokenIdentityController {
    private static final int MAX_BODY_BYTES = 16 * 1024;
    private final TokenIdentityService identityService;
    private final ObjectReader reader;

    public TokenIdentityController(TokenIdentityService identityService, ObjectMapper mapper) {
        this.identityService = identityService;
        this.reader = mapper.readerFor(TokenIdentityRequest.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    /**
     * This public check deliberately emits no audit event: it supports attribution without creating an event for every identity check. The
     * request is bounded before JSON parsing, including when Content-Length is absent.
     */
    @Operation(
        summary = "Check a token's signed identity",
        description = "Checks the signature and reports expiry, including expired and long-term tokens. "
            + "Does not check users, sessions or permissions, refresh tokens, or emit an audit event."
    )
    @RequestBody(required = true, content = @Content(schema = @Schema(implementation = TokenIdentityRequest.class)))
    @ApiResponse(
        responseCode = "200", description = "The identity verdict. Invalid JWTs return verified=false, expired=false and sub=null."
    )
    @ApiResponse(
        responseCode = "400",
        description = "Missing, blank or malformed input, or a body over 16384 bytes. Returns verified=false, expired=false and sub=null.",
        content = @Content(schema = @Schema(implementation = TokenIdentityResponse.class))
    )
    @PostMapping(path = "/token/identity", consumes = "application/json", produces = "application/json")
    @SecurityRequirements
    @PublicEndpoint(PublicEndpoint.Access.ANONYMOUS)
    public ResponseEntity<TokenIdentityResponse> identity(HttpServletRequest request) {
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            return ResponseEntity.badRequest().body(TokenIdentityResponse.rejected());
        }
        TokenIdentityRequest input;
        try {
            byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
            if (body.length > MAX_BODY_BYTES) {
                return ResponseEntity.badRequest().body(TokenIdentityResponse.rejected());
            }
            input = reader.readValue(body);
        } catch (IOException e) {
            return ResponseEntity.badRequest().body(TokenIdentityResponse.rejected());
        }
        if (input == null || input.token() == null || input.token().isBlank()) {
            return ResponseEntity.badRequest().body(TokenIdentityResponse.rejected());
        }
        return ResponseEntity.ok(identityService.verify(input.token()));
    }
}
