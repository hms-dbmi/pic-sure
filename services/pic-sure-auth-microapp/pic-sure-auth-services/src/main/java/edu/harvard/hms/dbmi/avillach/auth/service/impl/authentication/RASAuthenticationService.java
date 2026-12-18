package edu.harvard.hms.dbmi.avillach.auth.service.impl.authentication;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import edu.harvard.hms.dbmi.avillach.auth.entity.Connection;
import edu.harvard.hms.dbmi.avillach.auth.entity.User;
import edu.harvard.hms.dbmi.avillach.auth.entity.UserClaims;
import edu.harvard.hms.dbmi.avillach.auth.model.ras.Ga4ghPassportV1;
import edu.harvard.hms.dbmi.avillach.auth.model.ras.Passport;
import edu.harvard.hms.dbmi.avillach.auth.model.ras.RasDbgapPermission;
import edu.harvard.hms.dbmi.avillach.auth.service.AuthenticationService;
import edu.harvard.hms.dbmi.avillach.auth.service.impl.*;
import edu.harvard.hms.dbmi.avillach.auth.utils.JWTUtil;
import edu.harvard.hms.dbmi.avillach.auth.utils.RestClientUtil;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

@Service
public class RASAuthenticationService extends OktaAuthenticationService implements AuthenticationService {

    private final Logger logger = LoggerFactory.getLogger(this.getClass());

    private static final String ERA_COMMONS_SUFFIX = "@era.nih.gov";

    private final UserService userService;
    private final boolean isEnabled;
    private final RASPassPortService rasPassPortService;
    private final CacheEvictionService cacheEvictionService;
    private final SessionService sessionService;
    private Connection rasConnection;
    private final String rasPassportIssuer;

    /**
     * Constructor for the RASAuthenticationService
     *
     * @param userService The user service
     * @param idp_provider_uri The IDP provider URI
     * @param connectionId The connection ID
     * @param clientId The client ID
     * @param clientSecret The client secret
     */
    @Autowired
    public RASAuthenticationService(
        UserService userService, RestClientUtil restClientUtil, @Value("${ras.okta.idp.provider.is.enabled}") boolean isEnabled,
        @Value("${ras.okta.idp.provider.uri}") String idp_provider_uri, @Value("${ras.okta.connection.id}") String connectionId,
        @Value("${ras.okta.client.id}") String clientId, @Value("${ras.okta.client.secret}") String clientSecret,
        @Value("${ras.passport.issuer}") String rasPassportIssuer, RASPassPortService rasPassPortService,
        ConnectionWebService connectionService, CacheEvictionService cacheEvictionService, SessionService sessionService
    ) {
        super(idp_provider_uri, clientId, clientSecret, restClientUtil);

        this.userService = userService;
        this.isEnabled = isEnabled;
        this.rasPassPortService = rasPassPortService;
        this.rasPassportIssuer = rasPassportIssuer;

        logger.info("RASAuthenticationService is enabled: {}", isEnabled);
        logger.info("RASAuthenticationService initialized");
        logger.info("idp_provider_uri: {}", idp_provider_uri);
        logger.info("connectionId: {}", connectionId);

        this.rasConnection = connectionService.getConnectionByLabel("RAS");
        this.cacheEvictionService = cacheEvictionService;
        this.sessionService = sessionService;
    }

    /**
     * Authenticate the user using the code provided by the IDP. This code is exchanged for an access token. The access token is then used
     * to introspect the user. The user is then loaded from the database. If the user does not exist, we will reject their login attempt.
     *
     * @param host The host of the request
     * @param authRequest The request body
     * @return The response from the authentication attempt
     */
    @Override
    public HashMap<String, String> authenticate(Map<String, String> authRequest, String host) {
        logWithCode(Level.INFO, authRequest.get("code"), "RAS OKTA LOGIN ATTEMPT");

        JsonNode userToken = null;
        JsonNode introspectResponse = null;
        String idToken = null;
        if (authRequest.containsKey("code") && StringUtils.isNotBlank(authRequest.get("code"))) {
            userToken = handleCodeTokenExchange(host, authRequest.get("code"));
            introspectResponse = introspectToken(userToken);
            if (userToken != null && userToken.hasNonNull("id_token")) {
                idToken = userToken.get("id_token").asText();
            }
            logger.debug("RAS OKTA LOGIN ATTEMPT ___ INTROSPECTION RESPONSE {}", introspectResponse);
        }

        if (introspectResponse == null) {
            logWithCode(Level.INFO, authRequest.get("code"), "LOGIN FAILED ___ USER NOT AUTHENTICATED ___ NO INTROSPECTION RESPONSE");
            return null;
        }

        if (!isActiveIntrospectionResponse(introspectResponse, authRequest.get("code"))) {
            return null;
        }

        Optional<User> initializedUser = initializeUser(introspectResponse);
        if (initializedUser.isEmpty()) {
            logWithCode(Level.INFO, authRequest.get("code"), "LOGIN FAILED ___ COULD NOT CREATE USER FROM OKTA INTROSPECTION DATA");
            return null;
        }

        User user = initializedUser.get();
        synchronized (sessionService.sessionLock(user.getSubject())) {
            cacheEvictionService.evictCache(user);
            Optional<Passport> rasPassport = extractAndVerifyPassport(authRequest, introspectResponse, user);
            if (rasPassport.isEmpty()) return null;
            user = updateRasUserRoles(authRequest.get("code"), user, rasPassport.get());
            setUserPassport(authRequest, introspectResponse, user);
            UserClaims userClaims = buildUserClaims(user, introspectResponse, rasPassport.get());

            HashMap<String, String> responseMap = userService.getUserProfileResponse(userClaims);

            if (responseMap != null) {
                responseMap.put("oktaIdToken", idToken);
                logWithCode(
                    Level.INFO, authRequest.get("code"),
                    "LOGIN SUCCESS ___ USER {}:{} ___ WITH ROLES ___ {} ___ AUTHORIZATION WILL EXPIRE AT  ___ {}", user.getSubject(),
                    user.getUuid().toString(),
                    user.getRoles().stream().map(role -> role.getName().replace("MANAGED_", "")).collect(Collectors.joining(",")),
                    responseMap.get("expirationDate")
                );
            }

            return responseMap;
        }
    }

    private boolean isActiveIntrospectionResponse(JsonNode introspectResponse, String code) {
        if (!introspectResponse.has("active") || introspectResponse.get("active").isNull()) {
            logWithCode(Level.INFO, code, "LOGIN FAILED ___ OKTA INTROSPECTION RESPONSE IS MISSING ACTIVE CLAIM");
            return false;
        }

        JsonNode activeClaim = introspectResponse.get("active");
        if (!activeClaim.isBoolean()) {
            logWithCode(Level.INFO, code, "LOGIN FAILED ___ OKTA INTROSPECTION ACTIVE CLAIM IS NOT BOOLEAN ___ VALUE {}", activeClaim);
            return false;
        }

        if (!activeClaim.booleanValue()) {
            logWithCode(Level.INFO, code, "LOGIN FAILED ___ OKTA ACCESS TOKEN IS INACTIVE");
            return false;
        }

        return true;
    }

    private Optional<Passport> extractAndVerifyPassport(Map<String, String> authRequest, JsonNode introspectResponse, User user) {
        Optional<Passport> rasPassport = this.rasPassPortService.extractPassport(introspectResponse);
        if (rasPassport.isEmpty()) {
            logWithCode(Level.INFO, authRequest.get("code"), "LOGIN FAILED ___ NO RAS PASSPORT FOUND ___ USER: {}", user.getSubject());
            return Optional.empty();
        }

        if (rasPassPortService.isExpired(rasPassport.get())) {
            logWithCode(
                Level.ERROR, authRequest.get("code"), "validateRASPassport() LOGIN FAILED ___ PASSPORT IS EXPIRED ___ USER: {}",
                user.getSubject()
            );
            return Optional.empty();
        }

        if (!rasPassport.get().getIss().equals(this.rasPassportIssuer)) {
            logWithCode(
                Level.ERROR, authRequest.get("code"),
                "validateRASPassport() LOGIN FAILED ___ PASSPORT ISSUER IS NOT CORRECT ___ USER: {} ___ "
                    + "EXPECTED ISSUER {} ___ ACTUAL ISSUER {}",
                user.getSubject(), this.rasPassportIssuer, rasPassport.get().getIss()
            );
            return Optional.empty();
        }

        if (StringUtils.isBlank(rasPassport.get().getTxn())) {
            logWithCode(
                Level.ERROR, authRequest.get("code"), "validateRASPassport() LOGIN FAILED ___ PASSPORT HAS NO TRANSACTION ID ___ USER: {}",
                user.getSubject()
            );
            return Optional.empty();
        }
        return rasPassport;
    }

    protected User updateRasUserRoles(String code, User user, Passport rasPassport) {
        if (logger.isDebugEnabled()) {
            logger.debug("RAS PASSPORT FOUND ___ USER: {} ___ PASSPORT: {} ___ CODE {}", user.getSubject(), rasPassport, code);
        } else {
            logger.info("RAS PASSPORT FOUND ___ USER: {}", user.getSubject());
        }
        Set<Optional<Ga4ghPassportV1>> ga4ghPassports = rasPassport.getGa4ghPassportV1().stream().map(JWTUtil::parseGa4ghPassportV1)
            .filter(Optional::isPresent).collect(Collectors.toSet());
        Set<RasDbgapPermission> dbgapPermissions = this.rasPassPortService.ga4ghPassportToRasDbgapPermissions(ga4ghPassports);
        user = userService.ensureBaselineRoles(user);

        Set<String> userConsentStrings = dbgapPermissions.stream()
            .map(permission -> permission.getPhsId() + "." + permission.getConsentGroup()).collect(Collectors.toSet());
        user = userService.updateUserConsents(user, userConsentStrings);
        logger.debug(
            "USER {} ROLES UPDATED {} ___ CODE {}", user.getSubject(),
            user.getRoles().stream().map(role -> role.getName().replace("MANAGED_", "")).toArray(), code
        );
        return user;
    }

    private Optional<User> initializeUser(JsonNode introspectResponse) {
        Optional<User> user = userService.createRasUser(introspectResponse, this.rasConnection);
        if (user.isEmpty()) {
            logger.info("FAILED TO LOAD OR CREATE USER");
            return Optional.empty();
        }

        User currentUser = user.get();
        currentUser.setGeneralMetadata(generateRasUserMetadata(currentUser).toString());
        if (logger.isDebugEnabled()) {
            logger.debug("USER METADATA SUCCESSFULLY ADDED ___ USER DATA: {}", currentUser.getGeneralMetadata());
        } else {
            logger.info("USER METADATA SUCCESSFULLY ADDED ___ USER {}", currentUser.getSubject());
        }

        return Optional.of(currentUser);
    }

    /**
     * Create user claims to return to the client
     *
     * @param user The user
     * @param introspectResponse The OKTA introspect response
     * @param rasPassport The RAS passport
     * @return The user claims as a HashMap
     */
    private UserClaims buildUserClaims(User user, JsonNode introspectResponse, Passport rasPassport) {
        UserClaims userClaims = new UserClaims();
        userClaims.setUuid(user.getUuid().toString());
        userClaims.setSub(user.getSubject());
        userClaims.setEmail(user.getEmail());
        userClaims.setIdp(this.rasConnection.getLabel());
        userClaims.setName(user.getName());
        userClaims.setUserid(introspectResponse.get("userid").asText());
        JsonNode preferredUsername = introspectResponse.get("preferred_username");
        if (preferredUsername != null && preferredUsername.isTextual()) {
            userClaims.setPreferred_username(preferredUsername.textValue());
        }
        userClaims.setUser_permission_group(extractPermissionGroupFromPassport(rasPassport));
        userClaims.setRoles(userService.addRoleClaims(user));

        if (introspectResponse.has("user_mapping_id") && !introspectResponse.get("user_mapping_id").isNull()) {
            userClaims.setUser_mapping_id(introspectResponse.get("user_mapping_id").asText());
        }

        userClaims.setTxn(rasPassport.getTxn());
        userClaims.setEra_commons_id(
            eraCommonsIdFrom(introspectResponse.get("user_mapping_id"))
                .or(() -> eraCommonsIdFrom(introspectResponse.get("preferred_username"))).orElse(null)
        );

        return userClaims;
    }

    /**
     * Reads an eRA Commons id out of an identity claim of the form {@code id@era.nih.gov}. The suffix is matched without regard to ASCII
     * case only, so a letter outside ASCII that case-folds to an ASCII one does not match. Never throws, so an unusable claim cannot fail a
     * login.
     *
     * @param claim the claim node from the introspection response, or null when the response has no such claim
     * @return the text before the suffix, or empty when the claim is missing, a JSON null, not text, not an eRA identity, has nothing
     *         before the suffix, or has an {@code @} sign or whitespace before the suffix
     */
    private static Optional<String> eraCommonsIdFrom(JsonNode claim) {
        if (claim == null || !claim.isTextual()) {
            return Optional.empty();
        }
        String identity = claim.textValue().strip();
        int idLength = identity.length() - ERA_COMMONS_SUFFIX.length();
        if (idLength <= 0 || !endsWithEraCommonsSuffix(identity)) {
            return Optional.empty();
        }
        String eraCommonsId = identity.substring(0, idLength);
        return isPlainEraCommonsId(eraCommonsId) ? Optional.of(eraCommonsId) : Optional.empty();
    }

    /**
     * Tells whether a candidate eRA Commons id is a single token: not empty, with no {@code @} sign and no whitespace.
     *
     * @param candidate the text found before the eRA suffix
     * @return true when the candidate can stand as an eRA Commons id
     */
    private static boolean isPlainEraCommonsId(String candidate) {
        return !candidate.isEmpty() && candidate.chars().noneMatch(c -> c == '@' || Character.isWhitespace(c));
    }

    /**
     * Tells whether a value ends with {@code @era.nih.gov}, folding only the ASCII letters A to Z to lower case before comparing.
     *
     * @param identity the value to test
     * @return true when the tail of the value equals the suffix ignoring ASCII case
     */
    private static boolean endsWithEraCommonsSuffix(String identity) {
        int offset = identity.length() - ERA_COMMONS_SUFFIX.length();
        if (offset < 0) {
            return false;
        }
        for (int i = 0; i < ERA_COMMONS_SUFFIX.length(); i++) {
            char c = identity.charAt(offset + i);
            char asciiLowered = c >= 'A' && c <= 'Z' ? (char) (c + ('a' - 'A')) : c;
            if (asciiLowered != ERA_COMMONS_SUFFIX.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private String extractPermissionGroupFromPassport(Passport rasPassport) {
        try {
            List<String> ga4ghPassports = rasPassport.getGa4ghPassportV1();
            if (ga4ghPassports == null || ga4ghPassports.isEmpty()) {
                return null;
            }
            Optional<Ga4ghPassportV1> parsedPassport = JWTUtil.parseGa4ghPassportV1(ga4ghPassports.get(0));
            if (parsedPassport.isPresent() && parsedPassport.get().getGa4ghVisaV1() != null) {
                return parsedPassport.get().getGa4ghVisaV1().getSource();
            }
        } catch (Exception e) {
            logger.error("Failed to extract permission group from passport: {}", e.getMessage());
        }
        return null;
    }

    /**
     * Generate the user metadata that will be stored in the database. This metadata is used to determine the user's role and other
     * information.
     *
     * @param user The user
     * @return The user metadata as an ObjectNode
     */
    protected ObjectNode generateRasUserMetadata(User user) {
        // JsonNode is immutable, so we need to convert it to an ObjectNode
        ObjectNode objectNode = new ObjectMapper().createObjectNode();

        objectNode.put("role", "user");
        objectNode.put("sub", user.getSubject());
        objectNode.put("user_id", user.getUuid().toString());
        objectNode.put("username", user.getEmail());
        objectNode.put("email", user.getEmail());
        objectNode.put("idp", this.rasConnection.getLabel());

        return objectNode;
    }

    private void setUserPassport(Map<String, String> authRequest, JsonNode introspectResponse, User user) {
        String passport = introspectResponse.get("passport_jwt_v11").toString();
        user.setPassport(passport);
        userService.save(user);
        logWithCode(Level.INFO, authRequest.get("code"), "RAS PASSPORT SUCCESSFULLY ADDED TO USER: {}", user.getSubject());
    }

    /**
     * Writes one login-flow line at the given level. When DEBUG is enabled the OAuth authorization code is appended so a development
     * environment can follow a single login across lines. Otherwise the line is written without it, so a production log never carries the
     * code and no line is duplicated between levels.
     *
     * @param level the level the line is written at regardless of whether the code is appended
     * @param code the authorization code for this login attempt
     * @param message the message, with a {@code {}} placeholder for each entry of {@code args}
     * @param args the placeholder values, in order
     */
    private void logWithCode(Level level, String code, String message, Object... args) {
        if (logger.isDebugEnabled()) {
            Object[] withCode = Arrays.copyOf(args, args.length + 1);
            withCode[args.length] = code;
            logger.atLevel(level).log(message + " ___ CODE {}", withCode);
        } else {
            logger.atLevel(level).log(message, args);
        }
    }

    @Override
    public String getProvider() {
        return "ras";
    }

    @Override
    public boolean isEnabled() {
        return this.isEnabled;
    }

    public void setRasConnection(Connection rasConnection) {
        this.rasConnection = rasConnection;
    }


}
