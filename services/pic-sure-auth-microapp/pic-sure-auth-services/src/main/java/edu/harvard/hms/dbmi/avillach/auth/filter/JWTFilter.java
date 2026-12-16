package edu.harvard.hms.dbmi.avillach.auth.filter;

import edu.harvard.hms.dbmi.avillach.auth.entity.Application;
import edu.harvard.hms.dbmi.avillach.auth.entity.Privilege;
import edu.harvard.hms.dbmi.avillach.auth.entity.Role;
import edu.harvard.hms.dbmi.avillach.auth.exceptions.NotAuthorizedException;
import edu.harvard.hms.dbmi.avillach.auth.model.CustomApplicationDetails;
import edu.harvard.hms.dbmi.avillach.auth.model.CustomUserDetails;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.CustomUserDetailService;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.SessionService;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.TOSService;
import edu.harvard.hms.dbmi.avillach.commons.audit.AuditAttributes;
import edu.harvard.hms.dbmi.avillach.auth.utils.AuthNaming;
import edu.harvard.hms.dbmi.avillach.auth.utils.JWTUtil;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Date;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;


/**
 * The main gate for PSAMA that filters all incoming requests against PSAMA. <h3>Design Logic</h3> <ul> <li>All incoming requests pass
 * through this filter.</li> <li>To pass this filter, the incoming request needs a valid bearer token in its HTTP Authorization Header to
 * represent a valid identity behind the token. </li> <li>In some cases, the incoming request doesn't need to hold a token. For example,
 * when the request is to the <code>authentication</code> endpoint, <code>swagger.json</code>, or <code>swagger.html</code>.</li> </ul>
 */

@Component
@Order(1)
public class JWTFilter extends OncePerRequestFilter {

    private final static Logger logger = LoggerFactory.getLogger(JWTFilter.class);

    /**
     * Response header naming why PSAMA refused an application token on {@code token/inspect} or {@code open/validate}:
     * {@code application_token_expired}, {@code token_mismatch} or {@code application_not_found}. The gateway's {@code PsamaClient} reads
     * it under the same name, so a rename has to change both. The secret scanning application gets {@code token_mismatch} the same way on
     * the leaked-token endpoints when its token has been replaced.
     */
    public static final String APPLICATION_TOKEN_REJECTED_HEADER = "X-Application-Token-Rejected";

    private final TOSService tosService;

    private final String userClaimId;

    private final JWTUtil jwtUtil;
    private final CustomUserDetailService customUserDetailService;
    private final SessionService sessionService;

    @Autowired
    public JWTFilter(
        TOSService tosService, @Value("${application.user.id.claim}") String userClaimId, JWTUtil jwtUtil,
        CustomUserDetailService customUserDetailService, SessionService sessionService
    ) {
        this.tosService = tosService;
        this.userClaimId = userClaimId;
        this.jwtUtil = jwtUtil;
        this.customUserDetailService = customUserDetailService;
        this.sessionService = sessionService;
    }

    /**
     * Filter that performs authentication and authorization checks based on the provided request headers. The filter checks for the
     * presence of the "Authorization" header and validates the token. It sets the appropriate security context based on the type of token
     * (long-term token or PSAMA application token) and performs the necessary checks to ensure that the user or application is authorized
     * to access the requested resource. This filter is called by the configured security filter chain in the SecurityConfig class.
     *
     * @param request the HttpServletRequest object
     * @param response the HttpServletResponse object
     * @param filterChain the FilterChain object
     * @throws IOException if an I/O error occurs during the execution of the filter
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull FilterChain filterChain)
        throws IOException, ServletException {
        // Get headers from the request
        String authorizationHeader = request.getHeader("Authorization");

        if (!StringUtils.isNotBlank(authorizationHeader)) {
            // If the header is not present, we allow the request to pass through
            // without any authentication or authorization checks
            filterChain.doFilter(request, response);
        } else {
            String token = authorizationHeader.substring(6).trim();
            Jws<Claims> jws;
            try {
                jws = this.jwtUtil.parseToken(token);
            } catch (Exception e) {
                if (isIntrospectionEndpoint(request)) {
                    Optional<Claims> expiredApplicationClaims = expiredApplicationTokenClaims(token);
                    if (expiredApplicationClaims.isPresent()) {
                        rejectExpiredApplicationToken(request, response, expiredApplicationClaims.get());
                        return;
                    }
                }
                logger.error("Failed to parse JWT token.", e);
                sendAuthFailure(request, "invalid_token", e.getMessage());
                response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Invalid token.");
                return;
            }
            String userId = jws.getPayload().get(this.userClaimId, String.class);

            if (userId.startsWith(AuthNaming.LONG_TERM_TOKEN_PREFIX)) {
                // For profile information, we do indeed allow a long-term token to be a valid token.
                if (request.getRequestURI().startsWith("/auth/user/me")) {
                    String realClaimsSubject = jws.getPayload().getSubject().substring(AuthNaming.LONG_TERM_TOKEN_PREFIX.length() + 1);

                    if (!setSecurityContextForUser(request, response, realClaimsSubject)) {
                        return;
                    }
                } else {
                    logger.error("the long term token with subject, {}, cannot access to PSAMA.", userId);
                    sendAuthFailure(request, "long_term_token_rejected", "Long term token on non-/me endpoint");
                    response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Long term tokens cannot be used to access to PSAMA.");
                    return;
                }
            } else if (JWTUtil.isApplicationToken(userId)) {
                logger.info("User Authentication Starts with {}", AuthNaming.PSAMA_APPLICATION_TOKEN_PREFIX);

                // An application token belongs on the introspection endpoints, or on the leaked-token endpoints when it is the
                // secret scanning application's. Anywhere else reject the request and log an error indicating the token may be
                // being used by a malicious actor.
                boolean leakedTokenEndpoint = isLeakedTokenEndpoint(request);
                if (!isIntrospectionEndpoint(request) && !leakedTokenEndpoint) {
                    rejectMisplacedApplicationToken(request, response, userId);
                    return;
                }

                String applicationId = userId.split("\\|")[1];
                logger.info("Application ID: {}", applicationId);

                // Create custom application details. Will be used to set the correct security context.
                CustomApplicationDetails customApplicationDetails =
                    (CustomApplicationDetails) this.customUserDetailService.loadUserByUsername("application:" + applicationId);
                if (leakedTokenEndpoint && !customApplicationDetails.isLeakedTokenRevoker()) {
                    rejectMisplacedApplicationToken(request, response, userId);
                    return;
                }
                if (customApplicationDetails.getApplication() == null) {
                    logger.error("Cannot find an application by userId: {}", applicationId);
                    rejectApplicationToken(
                        request, response, "application_not_found", "No application for ID: " + applicationId,
                        "Your token doesn't contain valid identical information, please contact admin."
                    );
                    return;
                }

                Application application = customApplicationDetails.getApplication();

                if (!application.getToken().equals(token)) {
                    logger.error(
                        "filter() incoming application token - {} - is not the same as record, might because the token has been refreshed. Subject: {}",
                        token, userId
                    );
                    rejectApplicationToken(
                        request, response, "token_mismatch", "Application token does not match record",
                        "Your token has been inactivated, please contact admin to grab you the latest one."
                    );
                    return;
                }

                // This is the application token that is being used to authenticate the user by other applications
                // Set the security context for the application
                setSecurityContextForApplication(request, customApplicationDetails);
            } else {
                logger.info("UserID: {} is not a long term token and not a PSAMA application token.", userId);
                String realClaimsSubject = jws.getPayload().getSubject();

                Object sessionId = jws.getPayload().get("sid");
                if (!this.sessionService.isTokenValidForCurrentSession(realClaimsSubject, sessionId)) {
                    String reason;
                    String message;
                    if (sessionId == null) {
                        reason = "missing_session_id";
                        message = "Token has no session ID claim";
                    } else if (!(sessionId instanceof String id) || id.isBlank()) {
                        reason = "invalid_session_id";
                        message = "Token has an invalid session ID claim";
                    } else {
                        reason = "session_ended";
                        message = "Token is not valid for the current session";
                    }
                    logger.warn("Rejecting a token for subject {}: {}.", realClaimsSubject, message);
                    sendAuthFailure(request, reason, message + " for subject: " + realClaimsSubject);
                    response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Your session has expired. Please log in again.");
                    return;
                }

                // Authenticate as User
                if (!setSecurityContextForUser(request, response, realClaimsSubject)) {
                    return;
                }
            }

            filterChain.doFilter(request, response);
        }
    }

    private static boolean isIntrospectionEndpoint(HttpServletRequest request) {
        return request.getRequestURI().endsWith("token/inspect") || request.getRequestURI().endsWith("open/validate");
    }

    /**
     * Tells whether the request is for a leaked-token endpoint, the one place besides the introspection endpoints where an application
     * token is accepted, and there only from the secret scanning application.
     *
     * @param request the incoming request
     * @return true when the path within the context starts with {@code /leaked-tokens/}
     */
    private static boolean isLeakedTokenEndpoint(HttpServletRequest request) {
        return request.getRequestURI().startsWith(request.getContextPath() + "/leaked-tokens/");
    }

    /**
     * Sends the 401 for an application token presented where it has no business: any endpoint other than the introspection ones, or a
     * leaked-token endpoint when the token is not the secret scanning application's. The response is deliberately generic, because naming
     * the endpoints an application token does work on would map them out for whoever is probing with it. The log line carries the detail
     * for operators.
     *
     * @param request the rejected request, which receives the audit failure attributes
     * @param response the response the 401 is sent on
     * @param userId the token's user id claim, naming the application
     * @throws IOException if sending the error response fails
     */
    private void rejectMisplacedApplicationToken(HttpServletRequest request, HttpServletResponse response, String userId)
        throws IOException {
        logger.error("{} attempted to perform request {} token may be compromised.", userId, request.getRequestURI());
        sendAuthFailure(request, "compromised_token", "App token on wrong endpoint");
        response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Unauthorized");
    }

    /**
     * Returns the claims of {@code token} if it is a PSAMA application token whose signature checks out but whose expiration has passed.
     * JJWT verifies the signature before it checks the expiration, so these claims are trustworthy enough to name the application.
     *
     * @param token a token that {@link JWTUtil#parseToken} has already rejected
     * @return the expired application token's claims, or empty for any other token
     */
    private Optional<Claims> expiredApplicationTokenClaims(String token) {
        Date now = new Date();
        return this.jwtUtil.parseTokenAllowingExpiration(token)
            .filter(claims -> JWTUtil.isApplicationToken(claims.get(this.userClaimId, String.class)))
            .filter(claims -> claims.getExpiration() != null && claims.getExpiration().before(now));
    }

    /**
     * Rejects an expired PSAMA application token and logs how to replace it. The gateway sends its token introspection token to this
     * endpoint on every request, so if that is the token that expired, no user request can be authenticated until it is replaced.
     *
     * @param request the rejected request, which receives the audit failure attributes
     * @param response the response the 401 is sent on
     * @param claims the verified claims of the expired token
     * @throws IOException if sending the error response fails
     */
    private void rejectExpiredApplicationToken(HttpServletRequest request, HttpServletResponse response, Claims claims) throws IOException {
        String userId = claims.get(this.userClaimId, String.class);
        logger.error(
            "The PSAMA application token for {} expired at {}. If this is the gateway's TOKEN_INTROSPECTION_TOKEN, users cannot log in or "
                + "query until it is replaced. To fix it, run the 'Configure PIC-SURE Token Introspection Token' Jenkins job, which issues "
                + "a new token valid for one year and saves it to auth.application and to TOKEN_INTROSPECTION_TOKEN in the gateway's "
                + "environment. Then start PIC-SURE again so the gateway picks up the new token.",
            userId, claims.getExpiration()
        );
        rejectApplicationToken(
            request, response, "application_token_expired", "Application token expired at " + claims.getExpiration(), "Invalid token."
        );
    }

    /**
     * Sends a 401 for an application token presented on an introspection endpoint, naming the reason in
     * {@link #APPLICATION_TOKEN_REJECTED_HEADER}. The gateway relies on that header to tell its own token being refused apart from any
     * other 401, so every rejection of a well-formed application token on these endpoints must go through here.
     *
     * @param request the rejected request, which receives the audit failure attributes
     * @param response the response the 401 is sent on
     * @param reason the audit failure reason, also sent as the header value
     * @param auditMessage the audit failure message
     * @param errorMessage the error message sent to the caller
     * @throws IOException if sending the error response fails
     */
    private void rejectApplicationToken(
        HttpServletRequest request, HttpServletResponse response, String reason, String auditMessage, String errorMessage
    ) throws IOException {
        sendAuthFailure(request, reason, auditMessage);
        response.setHeader(APPLICATION_TOKEN_REJECTED_HEADER, reason);
        response.sendError(HttpServletResponse.SC_UNAUTHORIZED, errorMessage);
    }

    private void setSecurityContextForApplication(HttpServletRequest request, CustomApplicationDetails authenticatedApplication) {
        logger.debug("Setting security context for application: {}", authenticatedApplication.getApplication().getName());
        UsernamePasswordAuthenticationToken authentication =
            new UsernamePasswordAuthenticationToken(authenticatedApplication, null, authenticatedApplication.getAuthorities());
        authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
        logger.debug(
            "Created authenticationToken object {} for application: {}", authentication, authenticatedApplication.getApplication().getName()
        );
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    /**
     * Sets the security context for the given user. This method is responsible for validating the user claims. It checks if the user is
     * active, ensuring the user has accepted the terms of service (if enabled), validating user roles and privileges, and setting the user
     * object as an attribute in the security context.
     *
     * @param request the HttpServletRequest object
     * @param response the HttpServletResponse object
     * @param realClaimsSubject the subject of the user's claims in the JWT token
     * @return true when the user was authenticated. False means an error response has already been sent and the caller must not continue
     *         the filter chain. Note this is not the only rejection signal: an unknown or deactivated subject still propagates an exception
     *         out of the filter rather than returning false.
     */
    private boolean setSecurityContextForUser(HttpServletRequest request, HttpServletResponse response, String realClaimsSubject)
        throws IOException {
        logger.debug("Setting security context for user: {}", realClaimsSubject);

        CustomUserDetails authenticatedUser = (CustomUserDetails) this.customUserDetailService.loadUserByUsername(realClaimsSubject);

        if (authenticatedUser == null) {
            logger.error("Cannot validate user claims, based on information stored in the JWT token.");
            sendAuthFailure(request, "invalid_token", "Cannot validate user claims");
            throw new IllegalArgumentException("Cannot validate user claims, based on information stored in the JWT token.");
        }

        logger.debug("User with email: {} is found.", authenticatedUser.getUser().getEmail());

        if (!authenticatedUser.getUser().isActive()) {
            logger.warn("User with ID: {} is deactivated.", authenticatedUser.getUser().getUuid());
            sendAuthFailure(request, "user_deactivated", "User is deactivated");
            throw new NotAuthorizedException("User is deactivated");
        }

        logger.debug("User with ID: {} is active.", authenticatedUser.getUser().getUuid());
        logger.debug("Checking if user has accepted the latest terms of service.");

        if (
            !request.getRequestURI().endsWith("/tos/accept") && !tosService.hasUserAcceptedLatest(authenticatedUser.getUser().getSubject())
        ) {
            logger.info("User with ID: {} has not accepted the latest terms of service.", authenticatedUser.getUser().getUuid());
            sendAuthFailure(request, "tos_not_accepted", "User must accept terms of service");
            // If user has not accepted terms of service and is attempted to get information other than the terms of service, don't
            // authenticate
            response.sendError(HttpServletResponse.SC_FORBIDDEN, "User must accept terms of service");
            return false;
        }

        Set<Role> userRoles = authenticatedUser.getUser().getRoles();
        if (
            userRoles == null || userRoles.isEmpty() || userRoles.stream().allMatch(role -> CollectionUtils.isEmpty(role.getPrivileges()))
        ) {
            logger.error("User doesn't have any roles or privileges.");
            sendAuthFailure(request, "no_roles_or_privileges", "User has no roles or privileges");
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "User doesn't have any roles or privileges.");
            return false;
        }

        logger.debug(
            "User with email {} has privileges {}.", authenticatedUser.getUser().getEmail(),
            authenticatedUser.getUser().getTotalPrivilege().stream().map(Privilege::getName).collect(Collectors.joining(","))
        );
        UsernamePasswordAuthenticationToken authentication =
            new UsernamePasswordAuthenticationToken(authenticatedUser, null, authenticatedUser.getAuthorities());
        authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
        SecurityContextHolder.getContext().setAuthentication(authentication);

        // Populate AuditAttributes for the AuditLoggingFilter to include in its event.
        // user_id and user_email are read from SecurityContext by the filter directly.
        AuditAttributes.putMetadata(request, "auth_result", "success");
        return true;
    }

    private void sendAuthFailure(HttpServletRequest request, String reason, String message) {
        AuditAttributes.putMetadata(request, "auth_result", "failure");
        AuditAttributes.putMetadata(request, "auth_failure_reason", reason);
        if (message != null) {
            AuditAttributes.putMetadata(request, "auth_failure_message", message);
        }
    }

}
