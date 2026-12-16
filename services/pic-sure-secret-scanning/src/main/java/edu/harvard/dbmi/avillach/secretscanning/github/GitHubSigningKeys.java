package edu.harvard.dbmi.avillach.secretscanning.github;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.EllipticCurve;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GitHub's secret scanning signing keys, fetched from the configured key endpoint and held in memory. GitHub's list is authoritative: each
 * successful fetch replaces the held list, so a key GitHub stops publishing stops verifying. The list is refreshed when it is older than
 * {@code key-cache-ttl}, and when a caller names an identifier it does not hold. The identifier comes from the caller, so fetches are
 * throttled whatever the reason: one a minute, or one every ten seconds while the last one failed. A {@code key-cache-ttl} under a minute
 * therefore acts as a minute. A failed fetch keeps the held list. Concurrent callers share one fetch, and a caller whose key is in a
 * current list never waits for one.
 */
@Component
class GitHubSigningKeys {

    static final Duration FETCH_INTERVAL = Duration.ofMinutes(1);
    static final Duration FETCH_INTERVAL_AFTER_FAILURE = Duration.ofSeconds(10);

    private static final Logger log = LoggerFactory.getLogger(GitHubSigningKeys.class);
    private static final Pattern PEM_PUBLIC_KEY =
        Pattern.compile("-----BEGIN PUBLIC KEY-----(.*?)-----END PUBLIC KEY-----", Pattern.DOTALL);
    private static final EllipticCurve P256 = p256();

    private final RestClient restClient;
    private final URI keysUrl;
    private final String token;
    private final Duration keyCacheTtl;
    private final Clock clock;

    private volatile HeldKeys held;
    private Instant lastAttempt;
    private boolean lastAttemptFailed;

    GitHubSigningKeys(SecretScanningProperties properties, RestClient.Builder restClientBuilder, Clock clock) {
        this.restClient = restClientBuilder.build();
        this.keysUrl = properties.github().keysUrl();
        this.token = properties.github().token();
        this.keyCacheTtl = properties.github().keyCacheTtl();
        this.clock = clock;
    }

    /** Finds the key GitHub publishes under this identifier, fetching GitHub's list first when that is due and allowed. */
    KeyLookup find(String keyIdentifier) {
        HeldKeys keys = held;
        if (fetchWanted(keys, keyIdentifier, clock.instant())) {
            return findAfterFetchingIfAllowed(keyIdentifier);
        }
        return new KeyLookup.Found(keys.byIdentifier().get(keyIdentifier));
    }

    private boolean fetchWanted(HeldKeys keys, String keyIdentifier, Instant now) {
        return keys == null || !now.isBefore(keys.refreshedAt().plus(keyCacheTtl)) || !keys.byIdentifier().containsKey(keyIdentifier);
    }

    /**
     * Callers that arrive while a fetch is running wait here, then find it answered their question or used up the interval. An identifier
     * missing from the held list is only unknown when GitHub's last answer was good: after a failed fetch the key may be genuine.
     */
    private synchronized KeyLookup findAfterFetchingIfAllowed(String keyIdentifier) {
        Instant now = clock.instant();
        if (fetchWanted(held, keyIdentifier, now) && fetchAllowed(now)) {
            lastAttempt = now;
            lastAttemptFailed = !fetch(now);
        }
        HeldKeys keys = held;
        PublicKey key = keys == null ? null : keys.byIdentifier().get(keyIdentifier);
        if (key != null) {
            return new KeyLookup.Found(key);
        }
        return lastAttemptFailed ? new KeyLookup.Unavailable() : new KeyLookup.Unknown();
    }

    private boolean fetchAllowed(Instant now) {
        Duration interval = lastAttemptFailed ? FETCH_INTERVAL_AFTER_FAILURE : FETCH_INTERVAL;
        return lastAttempt == null || !now.isBefore(lastAttempt.plus(interval));
    }

    /**
     * Returns whether GitHub gave a usable list. Whatever goes wrong is a failed fetch, never the caller's exception. The warning names the
     * failure's type and leaves out its message, which can quote the token.
     */
    private boolean fetch(Instant now) {
        HeldKeys current = held;
        try {
            ResponseEntity<KeyList> response = restClient.get().uri(keysUrl).headers(headers -> {
                headers.set(HttpHeaders.ACCEPT, "application/vnd.github+json");
                if (StringUtils.hasText(token)) {
                    headers.setBearerAuth(token);
                }
                if (current != null && current.etag() != null) {
                    headers.set(HttpHeaders.IF_NONE_MATCH, current.etag());
                }
            }).retrieve().toEntity(KeyList.class);
            if (current != null && response.getStatusCode().isSameCodeAs(HttpStatus.NOT_MODIFIED)) {
                held = new HeldKeys(current.byIdentifier(), current.etag(), now);
                return true;
            }
            Map<String, PublicKey> usable = usableKeys(response.getBody());
            if (usable.isEmpty()) {
                log.warn("GitHub's signing key list has no usable key (status {}); {}", response.getStatusCode().value(), consequence());
                return false;
            }
            held = new HeldKeys(usable, response.getHeaders().getETag(), now);
            return true;
        } catch (RuntimeException e) {
            String failure = NestedExceptionUtils.getMostSpecificCause(e).getClass().getName();
            log.warn("GitHub's signing keys could not be fetched; {}: {}", consequence(), failure);
            return false;
        }
    }

    private String consequence() {
        return held != null ? "the held list stays in use" : "no list is held, so no request can be verified";
    }

    private static Map<String, PublicKey> usableKeys(KeyList list) {
        Map<String, PublicKey> usable = new HashMap<>();
        if (list == null || list.publicKeys() == null) {
            return usable;
        }
        for (PublishedKey published : list.publicKeys()) {
            PublicKey key = parseP256(published.key());
            if (key != null && StringUtils.hasText(published.keyIdentifier())) {
                usable.put(published.keyIdentifier(), key);
            } else {
                log.warn(
                    "Skipping a GitHub signing key that has no identifier or is not a P-256 public key in PEM: {}",
                    published.keyIdentifier()
                );
            }
        }
        return usable;
    }

    /** Returns the key when the text is a PEM {@code PUBLIC KEY} holding an EC key on P-256, and null otherwise. */
    private static PublicKey parseP256(String pem) {
        Matcher block = PEM_PUBLIC_KEY.matcher(pem == null ? "" : pem);
        if (!block.find()) {
            return null;
        }
        try {
            byte[] der = Base64.getMimeDecoder().decode(block.group(1));
            PublicKey key = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(der));
            return key instanceof ECPublicKey ec && P256.equals(ec.getParams().getCurve()) ? key : null;
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return null;
        }
    }

    private static EllipticCurve p256() {
        try {
            AlgorithmParameters parameters = AlgorithmParameters.getInstance("EC");
            parameters.init(new ECGenParameterSpec("secp256r1"));
            return parameters.getParameterSpec(ECParameterSpec.class).getCurve();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("The JDK has no P-256 curve", e);
        }
    }

    /** The outcome of looking a key identifier up. */
    sealed interface KeyLookup {

        record Found(PublicKey key) implements KeyLookup {
        }

        /** GitHub's list, as of its last good answer, has no key with this identifier. */
        record Unknown() implements KeyLookup {
        }

        /** The last fetch from GitHub failed, and either no list is held or the held one lacks this identifier. */
        record Unavailable() implements KeyLookup {
        }
    }

    private record HeldKeys(Map<String, PublicKey> byIdentifier, String etag, Instant refreshedAt) {
    }

    /** The body of GitHub's key endpoint. {@code is_current} is left unread: any listed key may sign. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record KeyList(@JsonProperty("public_keys") List<PublishedKey> publicKeys) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PublishedKey(@JsonProperty("key_identifier") String keyIdentifier, String key) {
    }
}
