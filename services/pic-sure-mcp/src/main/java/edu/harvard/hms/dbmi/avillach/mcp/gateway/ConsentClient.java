package edu.harvard.hms.dbmi.avillach.mcp.gateway;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import edu.harvard.hms.dbmi.avillach.mcp.caller.CallerHeaders;
import edu.harvard.hms.dbmi.avillach.mcp.config.GatewayClientConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;

/**
 * Reads the caller's consents from PSAMA, once per login. An answer is remembered for {@link #CACHE_TTL} under a hash of the caller's
 * {@code Authorization} header, so one user's consents are never given to another, a new login is always looked up, and no token is kept in
 * memory. A failed lookup is not remembered.
 */
@Component
public class ConsentClient {

    /** PSAMA path of the caller's own consents. */
    public static final String CONSENTS_PATH = "/auth/user/me/consents";

    /** How long a login's consents are used before PSAMA is asked again. */
    public static final Duration CACHE_TTL = Duration.ofHours(1);

    /** The most logins remembered at once. */
    static final int MAX_LOGINS = 10_000;

    /** Marks the lookup as one a service makes, which PSAMA leaves out of the user's audit trail. */
    private static final String CLIENT_TYPE_HEADER = "X-Client-Type";

    private static final Logger log = LoggerFactory.getLogger(ConsentClient.class);

    private final RestClient restClient;
    private final Cache<String, List<String>> byLogin;

    /**
     * Creates the client.
     *
     * @param restClient the PSAMA client
     */
    @Autowired
    public ConsentClient(@Qualifier(GatewayClientConfig.PSAMA_REST_CLIENT) RestClient restClient) {
        this(restClient, Ticker.systemTicker());
    }

    ConsentClient(RestClient restClient, Ticker ticker) {
        this.restClient = restClient;
        this.byLogin = Caffeine.newBuilder().expireAfterWrite(CACHE_TTL).maximumSize(MAX_LOGINS).ticker(ticker).build();
    }

    /**
     * The consents the caller holds, such as {@code phs000007.c1}. An empty list is PSAMA's answer that no consents are stored for the
     * caller, which is every caller on a deployment without a consent model. Calls for one login at the same time share one lookup.
     *
     * @param caller the caller's headers
     * @return the consents, possibly empty
     * @throws ConsentLookupException if the caller has no login, or PSAMA fails or gives no consents list
     */
    public List<String> consents(CallerHeaders caller) {
        String authorization = caller.authorization();
        if (authorization == null || authorization.isBlank()) {
            throw new ConsentLookupException("The caller has no login to look up consents for");
        }
        return byLogin.get(sha256(authorization), login -> fetch(caller));
    }

    private List<String> fetch(CallerHeaders caller) {
        UserConsents answer;
        try {
            answer = restClient.get().uri(CONSENTS_PATH).header(HttpHeaders.AUTHORIZATION, caller.authorization())
                .header(CLIENT_TYPE_HEADER, "service").headers(headers -> {
                    if (caller.requestId() != null && !caller.requestId().isBlank()) {
                        headers.set(CallerHeaders.REQUEST_ID_HEADER, caller.requestId());
                    }
                }).retrieve().body(UserConsents.class);
        } catch (RestClientException e) {
            log.warn("Consent lookup failed: {}", e.getClass().getSimpleName());
            throw new ConsentLookupException("The consent lookup failed");
        }
        if (answer == null || answer.consents() == null) {
            log.warn("Consent lookup returned no consents list");
            throw new ConsentLookupException("The consent lookup returned no consents list");
        }
        log.info("Looked up {} consents", answer.consents().size());
        return List.copyOf(answer.consents());
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required of every JVM", e);
        }
    }

    /** The one field read from PSAMA's answer. */
    record UserConsents(List<String> consents) {
    }
}
