package edu.harvard.hms.dbmi.avillach.auth.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import edu.harvard.hms.dbmi.avillach.auth.entity.Application;
import edu.harvard.hms.dbmi.avillach.auth.entity.Privilege;
import edu.harvard.hms.dbmi.avillach.auth.entity.Role;
import edu.harvard.hms.dbmi.avillach.auth.entity.User;
import edu.harvard.hms.dbmi.avillach.auth.exceptions.NotAuthorizedException;
import edu.harvard.hms.dbmi.avillach.auth.model.*;
import edu.harvard.hms.dbmi.avillach.auth.model.response.TokenInspectionResponse.TokenStatus;
import edu.harvard.hms.dbmi.avillach.auth.repository.UserRepository;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.authorization.AuthorizationService;
import edu.harvard.hms.dbmi.avillach.auth.utils.AuthNaming;
import edu.harvard.hms.dbmi.avillach.auth.utils.JWTUtil;
import edu.harvard.hms.dbmi.avillach.auth.model.response.TokenIdentityResponse;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.stream.Collectors;


@Service
public class TokenService {

    private final static Logger logger = LoggerFactory.getLogger(TokenService.class);

    private final AuthorizationService authorizationService;

    private final UserRepository userRepository;

    private final long tokenExpirationTime;

    // Default token expiration time set to 1 hour
    private static final long defaultTokenExpirationTime = 1000L * 60 * 60;
    private final JWTUtil jwtUtil;
    private final SessionService sessionService;
    private final UserService userService;

    @Autowired
    public TokenService(
        AuthorizationService authorizationService, UserRepository userRepository,
        @Value("${application.token.expiration.time}") long tokenExpirationTime, JWTUtil jwtUtil, SessionService sessionService,
        UserService userService
    ) {
        this.authorizationService = authorizationService;
        this.userRepository = userRepository;
        this.tokenExpirationTime = tokenExpirationTime > 0 ? tokenExpirationTime : defaultTokenExpirationTime;
        this.jwtUtil = jwtUtil;
        this.sessionService = sessionService;
        this.userService = userService;
    }

    public Map<String, Object> inspectToken(Map<String, Object> inputMap) {
        logger.info("TokenInspect starting...");
        TokenInspection tokenInspection;
        try {
            tokenInspection = validateToken(inputMap);
        } catch (IllegalAccessException e) {
            throw new RuntimeException(e);
        }
        if (tokenInspection.getMessage() != null) {
            tokenInspection.addField("message", tokenInspection.getMessage());
        }

        logger.info("Finished token introspection.");
        return tokenInspection.getResponseMap();
    }

    /**
     * Inspects a user token for the authenticated application's request, including session or stored long-term token checks and access
     * rules. Missing or rejected tokens and authorization failures produce an inactive result; an authorized regular token may be
     * refreshed. Removes {@code token} from the input after successful parsing.
     *
     * @param inputMap mutable introspection input containing {@code token} and optional {@code request} details
     * @throws IllegalAccessException if the authenticated principal is not an application principal
     * @throws NullPointerException if the application principal has no associated application
     * @throws io.jsonwebtoken.security.WeakKeyException if the application signing key is shorter than 32 bytes
     */
    private TokenInspection validateToken(Map<String, Object> inputMap) throws IllegalAccessException {
        // the token is a live credential, and a rejected one may be an open-access session sent as a bearer by mistake: never log it
        logger.debug(
            "_inspectToken, the incoming token map is: {}",
            inputMap.entrySet().stream()
                .map(entry -> entry.getKey() + " - " + ("token".equals(entry.getKey()) ? "REDACTED" : entry.getValue()))
                .collect(Collectors.joining(", "))
        );

        TokenInspection tokenInspection = new TokenInspection();
        String token = (String) inputMap.get("token");
        if (token == null || token.isEmpty()) {
            logger.error("Token - {} is blank", token);
            tokenInspection.setMessage("Token not found");
            tokenInspection.addField("active", false);
            return tokenInspection;
        }

        // Parse token using client secret and verify signature
        Jws<Claims> jws;
        try {
            jws = this.jwtUtil.parseToken(token);

            // Remove token from inputMap to prevent accidental logging
            inputMap.remove("token");
        } catch (NotAuthorizedException ex) {
            logger.error("_inspectToken() the token is invalid with exception: {}", ex.getMessage());
            tokenInspection.setMessage(ex.getMessage());
            tokenInspection.addField("active", false);
            // An expired token still parses once expiry is ignored, which tells the gateway's audit an expired token from a forged one
            tokenInspection.addField(
                "tokenStatus",
                jwtUtil.parseTokenAllowingExpiration(token).isPresent() ? TokenStatus.EXPIRED : TokenStatus.INVALID
            );
            return tokenInspection;
        }
        tokenInspection.addField("tokenStatus", TokenStatus.SIGNED);

        Application application;
        try {
            CustomApplicationDetails customApplicationDetails =
                (CustomApplicationDetails) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
            application = customApplicationDetails.getApplication();
        } catch (ClassCastException ex) {
            SecurityContext securityContext = SecurityContextHolder.getContext();
            String principalName = securityContext.getAuthentication().getName();
            logger.error(
                "{} - {} - is trying to use token introspection endpoint, but it is not an application", principalName, principalName
            );
            throw new IllegalAccessException("The application token does not associate with an application but " + principalName);
        }

        // Verify application exists after JWT authentication
        if (application == null) {
            logger.error("_inspectToken() There is no application in securityContext, which shall not be.");
            throw new NullPointerException("Inner application error, please ask admin to check the log.");
        }

        String subject = jws.getPayload().getSubject();

        // Extract user from token subject
        User user;

        // Check for long-term token type
        // Long-term tokens:
        // - One per user stored in database
        // - Must match database token exactly
        // - Previous token invalidated on refresh
        // Regular tokens remain valid after refresh
        boolean isLongTermToken = false;
        if (subject.startsWith(AuthNaming.LONG_TERM_TOKEN_PREFIX)) {
            subject = subject.substring(AuthNaming.LONG_TERM_TOKEN_PREFIX.length() + 1);
            isLongTermToken = true;
        }

        user = this.userRepository.findBySubject(subject);
        logger.info("_inspectToken() does user with subject - {} - exists in database", subject);
        if (user == null) {
            logger.error("_inspectToken() could not find user with subject {}", subject);
            tokenInspection.setMessage("user doesn't exist");
            tokenInspection.addField("active", false);
            return tokenInspection;
        }

        // Authorization below checks session expiry but cannot check which session issued the token.
        if (!isLongTermToken && !sessionService.isTokenValidForCurrentSession(subject, jws.getPayload().get("sid"))) {
            logger.error("_inspectToken() token for subject {} does not belong to a live session", subject);
            tokenInspection.setMessage("Your session has expired. Please log in again.");
            tokenInspection.addField("active", false);
            return tokenInspection;
        }

        // Verify token is active and authorized
        boolean isAuthorizationPassed = false;
        String errorMsg = null;

        // Verify long-term token matches database
        boolean isLongTermTokenCompromised = false;
        if (isLongTermToken && !token.equals(user.getToken())) {
            isLongTermTokenCompromised = true;
            logger.error(
                "_inspectToken User {}|{}is sending a long term token that is not matching the record in database user table.",
                user.getUuid(), user.getSubject()
            );
            errorMsg = "Cannot find matched long term token, your token might have been refreshed.";
        }

        // Authorize token based on application privileges
        if (!isLongTermTokenCompromised && user.getRoles() != null) {
            EvaluateAccessRuleResult evaluateAccessRuleResult =
                authorizationService.isAuthorized(application, inputMap.get("request"), user, isLongTermToken);
            isAuthorizationPassed = evaluateAccessRuleResult.result();
            errorMsg = evaluateAccessRuleResult.denialReason().orElse(null);
        } else if (!isLongTermTokenCompromised) {
            errorMsg = "User doesn't have enough privileges.";
        }

        if (isLongTermToken && isAuthorizationPassed) {
            tokenInspection.addField("active", true);
        } else if (isAuthorizationPassed) {
            tokenInspection.addField("active", true);

            // Refresh token if expiring soon
            Date expiration = jws.getPayload().getExpiration();
            if (jwtUtil.shouldRefreshToken(expiration, tokenExpirationTime)) {
                logger.info("_inspectToken() Token is about to expire, refreshing token...");
                RefreshToken refreshResponse = refreshToken(token);
                if (refreshResponse instanceof ValidRefreshToken validRefreshToken) {
                    tokenInspection.addField("token", validRefreshToken.token());
                    tokenInspection.addField("tokenRefreshed", true);
                } else if (refreshResponse instanceof InvalidRefreshToken invalidRefreshToken) {
                    tokenInspection.setMessage(invalidRefreshToken.error());
                    tokenInspection.addField("active", false);
                }
            } else {
                tokenInspection.addField("tokenRefreshed", false);
            }
        } else {
            tokenInspection.setMessage(errorMsg);
            tokenInspection.addField("active", false);
        }

        // Include token payload and privileges
        tokenInspection.addAllFields(jws.getPayload());
        tokenInspection.addField("roles", user.getRoleString());
        Set<String> userPrivileges = user.getPrivilegeNameSetByApplication(application);
        userPrivileges.addAll(user.getPrivilegeNameSet());
        tokenInspection.addField("privileges", userPrivileges);

        logger.debug(
            "_inspectToken() Successfully inspect and return response map: {}",
            tokenInspection.getResponseMap().entrySet().stream().map(entry -> entry.getKey() + " - " + entry.getValue())
                .collect(Collectors.joining(", "))
        );

        return tokenInspection;
    }

    public RefreshToken refreshToken(String authorizationHeader) {
        logger.debug("RefreshToken starting...");

        String subject;
        Jws<Claims> jws;
        try {
            String token = JWTUtil.getTokenFromAuthorizationHeader(authorizationHeader)
                .orElseThrow(() -> new NotAuthorizedException("Token not found"));
            jws = this.jwtUtil.parseToken(token);
        } catch (NotAuthorizedException ex) {
            return new InvalidRefreshToken("Cannot parse original token.");
        }

        Claims claims = jws.getPayload();
        subject = claims.getSubject();
        if (subject == null || subject.isEmpty()) {
            logger.error("refreshToken() subject doesn't exist in the user.");
            return new InvalidRefreshToken("Inner application error, please contact admin.");
        }

        User loadUser = this.userRepository.findBySubject(subject);
        if (loadUser == null) {
            logger.error("refreshToken() When retrieving current user, it returned null, the user might be removed from database");
            return new InvalidRefreshToken("User doesn't exist anymore.");
        }

        if (!loadUser.isActive()) {
            logger.error("refreshToken() The user has just been deactivated.");
            return new InvalidRefreshToken("User has been deactivated.");
        }

        if (!JWTUtil.isLongTermToken(subject) && !sessionService.isTokenValidForCurrentSession(subject, claims.get("sid"))) {
            logger.info("refreshToken() The token presented for refresh belongs to a session that has ended.");
            return new InvalidRefreshToken("Your session has expired. Please log in again.");
        }

        // Preserve the incoming sid even if another login replaces the session during refresh.
        Map<String, Object> claimsMap = new HashMap<>(claims);
        claimsMap.put("roles", userService.addRoleClaims(loadUser));

        Date expirationDate = new Date(Calendar.getInstance().getTimeInMillis() + this.tokenExpirationTime);
        String refreshedToken =
            this.jwtUtil.createJwtToken(claims.getId(), claims.getIssuer(), claimsMap, subject, this.tokenExpirationTime);

        logger.debug("Finished RefreshToken and new token has been generated.");
        return new ValidRefreshToken(refreshedToken, ZonedDateTime.ofInstant(expirationDate.toInstant(), ZoneOffset.UTC).toString());
    }

    /**
     * Checks a token's signature only, so an expired token still names its subject. Long-term and application tokens are refused: the
     * browser only ever holds a user's session token, so either one here is a token used somewhere it was never meant to be.
     *
     * @return the signed subject, or an unverified verdict when the signature does not check out or the token is not a user session token
     */
    public TokenIdentityResponse verifyIdentity(String token) {
        return jwtUtil.parseTokenAllowingExpiration(token).map(Claims::getSubject)
            .filter(sub -> !sub.isBlank() && !JWTUtil.isLongTermToken(sub) && !JWTUtil.isApplicationToken(sub))
            .map(sub -> new TokenIdentityResponse(true, sub)).orElseGet(() -> new TokenIdentityResponse(false, null));
    }
}
