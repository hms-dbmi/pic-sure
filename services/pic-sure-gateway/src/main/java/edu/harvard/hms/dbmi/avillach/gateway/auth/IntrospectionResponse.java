package edu.harvard.hms.dbmi.avillach.gateway.auth;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/**
 * The gateway's reader of the PSAMA token introspection verdict. PSAMA's {@code TokenInspectionResponse} is the writer of these members.
 * {@code tokenStatus} is null from a PSAMA that predates it, and when no token was presented.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record IntrospectionResponse(
    boolean active,
    // PSAMA's inspect response carries the user UUID as "uuid" (UserService#responseMap / UserClaims#toMap); it never
    // sends a "userId" field. Without this alias X-User-Id is never propagated and the query/operations services'
    // header-based authn rejects every request.
    @JsonAlias("uuid") String userId, String sub, String email, String roles, List<String> privileges, Boolean tokenRefreshed, String token,
    String message, String tokenStatus
) {

    /** The signature held and the token has not expired. */
    public static final String TOKEN_SIGNED = "signed";

    /** The signature held but the token has expired. */
    public static final String TOKEN_EXPIRED = "expired";

    /** The signature or structure could not be verified. */
    public static final String TOKEN_INVALID = "invalid";
}
