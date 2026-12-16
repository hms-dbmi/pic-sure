package edu.harvard.dbmi.avillach.secretscanning.psama;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import edu.harvard.dbmi.avillach.secretscanning.config.SecretScanningProperties;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Found;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Inactive;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.LookupResult;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Owner;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.RevokeResult;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Revoked;
import edu.harvard.dbmi.avillach.secretscanning.psama.PsamaResult.Unknown;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.Optional;

/**
 * Calls the local PSAMA's leaked-token endpoints, {@code POST {base-url}/leaked-tokens/{psamaType}/lookup|revoke}, with the
 * {@code SECRET_SCANNING} application token. Timeouts come from Spring Boot's {@code spring.http.client.*} settings through the injected
 * builder. Every way PSAMA can fail to give a usable answer throws {@link PsamaUnavailableException}; nothing is retried or logged here, so
 * the caller decides how loud to be.
 */
@Component
public class PsamaClient {

    private static final String LOOKUP = "lookup";
    private static final String REVOKE = "revoke";

    private final RestClient restClient;

    public PsamaClient(SecretScanningProperties properties, RestClient.Builder restClientBuilder) {
        this.restClient = restClientBuilder.baseUrl(properties.psama().baseUrl())
            .defaultHeaders(headers -> headers.setBearerAuth(properties.psama().applicationToken())).build();
    }

    /** Asks PSAMA whether it issued the token and whether the token still works. Changes nothing. */
    public LookupResult lookup(String psamaType, String token) {
        Answer answer = call(psamaType, LOOKUP, token);
        return switch (answer.status()) {
            case "found" -> new Found(answer.tokenId(), answer.displayPrefix(), answer.owner().toOwner());
            case "inactive" -> new Inactive(answer.tokenId(), answer.displayPrefix(), answer.owner().toOwner());
            case "unknown" -> new Unknown();
            default -> throw unexpectedStatus(psamaType, LOOKUP);
        };
    }

    /** Asks PSAMA to revoke the token. Safe to repeat: a token that is already revoked or expired comes back {@link Inactive}. */
    public RevokeResult revoke(String psamaType, String token) {
        Answer answer = call(psamaType, REVOKE, token);
        return switch (answer.status()) {
            case "revoked" -> new Revoked(answer.tokenId(), answer.displayPrefix(), answer.owner().toOwner());
            case "inactive" -> new Inactive(answer.tokenId(), answer.displayPrefix(), answer.owner().toOwner());
            case "unknown" -> new Unknown();
            default -> throw unexpectedStatus(psamaType, REVOKE);
        };
    }

    private Answer call(String psamaType, String action, String token) {
        Answer answer;
        try {
            answer = restClient.post().uri("/leaked-tokens/{type}/{action}", psamaType, action).contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON).body(new TokenRequest(token)).retrieve()
                .onStatus(status -> !status.is2xxSuccessful(), (request, response) -> {
                    throw errorStatus(psamaType, action, response.getStatusCode());
                }).body(Answer.class);
        } catch (ResourceAccessException e) {
            throw new PsamaUnavailableException("PSAMA could not be reached for " + psamaType + " " + action, e);
        } catch (RestClientException e) {
            throw unreadable(psamaType, action);
        } catch (IllegalArgumentException e) {
            throw new PsamaUnavailableException(
                "The request to PSAMA for " + psamaType + " " + action
                    + " could not be built: check secret-scanning.psama.base-url and application-token"
            );
        }
        if (answer == null || answer.status() == null || (!"unknown".equals(answer.status()) && !answer.identifiesAToken())) {
            throw unreadable(psamaType, action);
        }
        return answer;
    }

    private static PsamaUnavailableException errorStatus(String psamaType, String action, HttpStatusCode status) {
        String suffix = " (HTTP " + status.value() + " to " + psamaType + " " + action + ")";
        if (status.isSameCodeAs(HttpStatus.NOT_FOUND)) {
            return new PsamaUnavailableException(
                "PSAMA does not register the token type " + psamaType + ", or secret-scanning.psama.base-url is wrong" + suffix
            );
        }
        if (status.isSameCodeAs(HttpStatus.UNAUTHORIZED) || status.isSameCodeAs(HttpStatus.FORBIDDEN)) {
            return new PsamaUnavailableException("PSAMA rejected the application token" + suffix);
        }
        return new PsamaUnavailableException("PSAMA answered with an error" + suffix);
    }

    /** Leaves out the parser's exception, whose message can quote the response body. */
    private static PsamaUnavailableException unreadable(String psamaType, String action) {
        return new PsamaUnavailableException("PSAMA's answer to " + psamaType + " " + action + " could not be read");
    }

    private static PsamaUnavailableException unexpectedStatus(String psamaType, String action) {
        return new PsamaUnavailableException("PSAMA answered " + psamaType + " " + action + " with a status " + action + " cannot return");
    }

    /** Spring's RestClient logs the request body at DEBUG through {@code toString()}, so it must not print the token. */
    private record TokenRequest(String token) {

        @Override
        public String toString() {
            return "TokenRequest[token=REDACTED]";
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Answer(String status, String tokenId, String displayPrefix, AnswerOwner owner) {

        boolean identifiesAToken() {
            return tokenId != null && displayPrefix != null && owner != null;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record AnswerOwner(String name, String email, String connectionId) {

        Owner toOwner() {
            return new Owner(present(name), present(email), present(connectionId));
        }

        private static Optional<String> present(String value) {
            return Optional.ofNullable(value).filter(v -> !v.isBlank());
        }
    }
}
