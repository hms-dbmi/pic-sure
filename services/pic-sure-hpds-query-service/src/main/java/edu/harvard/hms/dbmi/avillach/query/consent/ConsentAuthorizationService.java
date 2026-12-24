package edu.harvard.hms.dbmi.avillach.query.consent;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import edu.harvard.dbmi.avillach.domain.QueryRequest;
import edu.harvard.dbmi.avillach.domain.StoredQuery;
import edu.harvard.hms.dbmi.avillach.commons.error.PicsureException;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.Query;
import edu.harvard.hms.dbmi.avillach.hpds.data.query.v3.UserConsent;

/**
 * Scopes auth-backend queries to the caller's consents. The caller's own {@code userConsents} are never trusted: whatever the body carries
 * is replaced with the set PSAMA reports for the bearer token, which HPDS then uses to pick the phenotypic partitions it reads (see
 * {@code PartitionedPhenotypicObservationStore}). The deprecated {@code authorizationFilters} are left untouched — they no longer carry
 * authorization, so a client-supplied one can only narrow its own result.
 */
@Service
public class ConsentAuthorizationService {

    private static final Logger logger = LoggerFactory.getLogger(ConsentAuthorizationService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final PsamaConsentClient client;
    private final boolean enabled;

    public ConsentAuthorizationService(PsamaConsentClient client, @Value("${consent.based.authorization.enabled:true}") boolean enabled) {
        this.client = client;
        this.enabled = enabled;
        logger.info("Consent-based authorization enabled: {}", enabled);
    }

    public void scopeQuery(String backend, QueryRequest request, String authorizationHeader) {
        if (!enabled || !"auth".equals(backend)) {
            return;
        }
        requireAuthorizationHeader(authorizationHeader);
        request.setQuery(typed(request).setUserConsents(asUserConsents(client.fetch(authorizationHeader))));
    }

    /**
     * Returns the consents the caller holds right now, in the form a query row stores them.
     *
     * @param backend the ingress {@code {backend}} segment
     * @param authorizationHeader the caller's {@code Authorization} header
     * @return the consent values, sorted; empty, and read from nowhere, when consent authorization is off or the backend is not
     *         {@code auth}
     * @throws PicsureException 403 {@code consent_denied} when the caller holds no consents; 502 {@code consent_lookup_failed} when the
     *         header is missing or the lookup fails
     */
    public List<String> currentConsents(String backend, String authorizationHeader) {
        if (!enabled || !"auth".equals(backend)) {
            return List.of();
        }
        requireAuthorizationHeader(authorizationHeader);
        return asUserConsents(client.fetch(authorizationHeader)).stream().map(UserConsent::value).sorted().toList();
    }

    /**
     * Scopes the query of a request exactly as {@link #scopeQuery} does, with consents the caller of this method already fetched through
     * {@link #currentConsents}. A route that also stores the consents uses it so that the consents it sends and the consents it stores come
     * from one lookup.
     *
     * @param backend the ingress {@code {backend}} segment
     * @param request the envelope whose query is replaced by the scoped one; left as it is when consent authorization is off or the backend
     *        is not {@code auth}
     * @param consents the caller's consents as {@link #currentConsents} returned them
     */
    public void scopeWithConsents(String backend, QueryRequest request, List<String> consents) {
        if (!enabled || !"auth".equals(backend)) {
            return;
        }
        request.setQuery(typed(request).setUserConsents(asUserConsents(Set.copyOf(consents))));
    }

    private static Query typed(QueryRequest request) {
        return request.getQuery() instanceof Query typed ? typed : MAPPER.convertValue(request.getQuery(), Query.class);
    }

    public void verifyReadAccess(String backend, StoredQuery stored, String authorizationHeader) {
        if (!enabled || !"auth".equals(backend)) {
            return;
        }
        requireAuthorizationHeader(authorizationHeader);
        Set<String> savedConsents = savedConsents(stored);
        if (!client.fetch(authorizationHeader).containsAll(savedConsents)) {
            throw consentDenied();
        }
    }

    private static Set<UserConsent> asUserConsents(Set<String> consents) {
        Set<UserConsent> userConsents = consents.stream().filter(Objects::nonNull).filter(consent -> !consent.isBlank())
            .map(UserConsent::new).collect(Collectors.toSet());
        if (userConsents.isEmpty()) {
            throw new PicsureException(HttpStatus.FORBIDDEN, "consent_denied", "Consent does not permit this request");
        }
        return userConsents;
    }

    /**
     * The consents the query was scoped to when it was stored. A saved query with none of them predates consent scoping or was written by
     * something that bypassed it, so it is not readable rather than readable by anyone.
     */
    private static Set<String> savedConsents(StoredQuery stored) {
        try {
            JsonNode consents = MAPPER.readTree(stored.query()).path("query").path("userConsents");
            if (!consents.isArray() || consents.isEmpty()) {
                throw consentDenied();
            }
            Set<String> values = MAPPER.convertValue(consents, new TypeReference<Set<UserConsent>>() {}).stream().map(UserConsent::value)
                .filter(Objects::nonNull).collect(Collectors.toSet());
            if (values.isEmpty()) {
                throw consentDenied();
            }
            return values;
        } catch (PicsureException error) {
            throw error;
        } catch (Exception error) {
            throw consentDenied();
        }
    }

    private static void requireAuthorizationHeader(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.isBlank()) {
            throw new PicsureException(HttpStatus.BAD_GATEWAY, "consent_lookup_failed", "Unable to verify the caller's consents");
        }
    }

    private static PicsureException consentDenied() {
        return new PicsureException(HttpStatus.FORBIDDEN, "consent_denied", "You no longer have consent for this saved result");
    }
}
