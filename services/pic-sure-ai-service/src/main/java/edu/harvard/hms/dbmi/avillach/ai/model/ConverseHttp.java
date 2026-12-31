package edu.harvard.hms.dbmi.avillach.ai.model;

import java.net.http.HttpClient;
import java.time.Duration;

import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.fasterxml.jackson.databind.JsonNode;

/** Posts one Converse body to the configured {@code base-url} with its bearer token: the setup both HTTP model classes share. */
final class ConverseHttp {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(120);

    private final RestClient restClient;
    private final String apiToken;
    private final String modelId;

    ConverseHttp(String baseUrl, String apiToken, String modelId) {
        requireNonBlank(baseUrl, "picsure.ai.model.http.base-url");
        requireNonBlank(apiToken, "picsure.ai.model.http.api-token");
        requireNonBlank(modelId, "picsure.ai.model.http.model-id");
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(CONNECT_TIMEOUT).build()
        );
        requestFactory.setReadTimeout(READ_TIMEOUT);
        this.restClient = RestClient.builder().baseUrl(baseUrl).requestFactory(requestFactory).build();
        this.apiToken = apiToken;
        this.modelId = modelId;
    }

    private static void requireNonBlank(String value, String property) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(property + " is required when picsure.ai.model.provider=http");
        }
    }

    /** @throws ModelUnavailableException when the call fails or has no body */
    JsonNode converse(JsonNode body) {
        JsonNode response;
        try {
            response = restClient.post().uri("/model/{modelId}/converse", modelId).contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + apiToken).body(body).retrieve().body(JsonNode.class);
        } catch (RestClientException e) {
            throw new ModelUnavailableException("Converse-over-HTTP call failed", e);
        }
        if (response == null) {
            throw new ModelUnavailableException("Converse-over-HTTP call returned an empty body", null);
        }
        return response;
    }
}
