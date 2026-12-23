package edu.harvard.hms.dbmi.avillach.mcp.gateway;

import java.util.List;
import java.util.Objects;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import edu.harvard.hms.dbmi.avillach.mcp.caller.CallerHeaders;
import edu.harvard.hms.dbmi.avillach.mcp.config.GatewayClientConfig;

/**
 * Looks up the names of the genes HPDS holds variants for, as the caller. It has one path and one annotation key, so it returns gene names
 * and never participant data. Failures surface as {@link org.springframework.web.client.RestClientException}s for the calling tool to map.
 */
@Component
public class GeneClient {

    /** Gateway path of the authorized channel's genomic value search, the only path this client calls. */
    public static final String GENE_SEARCH_PATH = "/hpds/auth/search/values";

    /** One page of this size holds every gene name, so an exact match is never on a later page. */
    public static final int PAGE_SIZE = 100_000;

    private final RestClient restClient;

    /** @param restClient the gateway client */
    public GeneClient(@Qualifier(GatewayClientConfig.GATEWAY_REST_CLIENT) RestClient restClient) {
        this.restClient = restClient;
    }

    /**
     * @param text the text a gene name must contain, in any case
     * @param caller the caller's headers to replay; its {@code Authorization} header is required
     * @return the gene names containing the text
     * @throws IllegalArgumentException if the caller has no {@code Authorization} header, before anything is sent
     */
    public List<String> genesContaining(String text, CallerHeaders caller) {
        if (caller == null || caller.authorization() == null || caller.authorization().isBlank()) {
            throw new IllegalArgumentException("A gene search needs the caller's Authorization header");
        }
        Page page = restClient.get()
            .uri(
                uri -> uri.path(GENE_SEARCH_PATH).queryParam("genomicConceptPath", "Gene_with_variant").queryParam("query", "{text}")
                    .queryParam("page", 1).queryParam("size", PAGE_SIZE).build(text)
            ).headers(caller::applyTo).accept(MediaType.APPLICATION_JSON).retrieve().body(Page.class);
        return page == null || page.results() == null ? List.of() : page.results().stream().filter(Objects::nonNull).toList();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Page(List<String> results) {
    }
}
