package edu.harvard.hms.dbmi.avillach.mcp.gateway;

import edu.harvard.hms.dbmi.avillach.mcp.caller.CallerHeaders;
import edu.harvard.hms.dbmi.avillach.mcp.config.GatewayClientConfig;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.List;

/**
 * Calls the PIC-SURE data dictionary through the gateway, replaying the caller's headers on every request. The search and facet requests
 * send an empty consents list, the same open view the public UI gets, unless the caller's search is limited to their studies
 * ({@link CallerHeaders#consentedSearch()}); then they send the caller's consents, as Explorer does. The concept lookups send only concept
 * paths and carry no consents field. A limited search whose consents cannot be read is not sent and throws {@link ConsentLookupException}.
 * Other failures surface as {@link org.springframework.web.client.RestClientException}s for the calling tool to map, and a response with no
 * body comes back as null.
 */
@Component
public class DictionaryClient {

    /** Gateway path of the concept search. */
    public static final String CONCEPTS_PATH = "/dictionary/concepts";

    /** Gateway path of the facet listing. */
    public static final String FACETS_PATH = "/dictionary/facets";

    /** Gateway path of the single-concept lookup, without the dataset, and of the lookup of several concept paths at once. */
    public static final String DETAIL_PATH = "/dictionary/concepts/detail";

    private final RestClient restClient;
    private final ConsentClient consents;

    /**
     * Creates the client.
     *
     * @param restClient the gateway client
     * @param consents looks up the consents of a caller whose search is limited to their studies
     */
    public DictionaryClient(@Qualifier(GatewayClientConfig.GATEWAY_REST_CLIENT) RestClient restClient, ConsentClient consents) {
        this.restClient = restClient;
        this.consents = consents;
    }

    /**
     * Searches concepts by free text.
     *
     * @param search the free-text search
     * @param facets the facets to narrow by, or null for none
     * @param pageNumber the zero-based page
     * @param pageSize the page size
     * @param caller the caller's headers to replay
     * @return the page of concepts, or null when the response had no body
     */
    public DictionaryPage searchConcepts(String search, List<FacetFilter> facets, int pageNumber, int pageSize, CallerHeaders caller) {
        return restClient.post().uri(CONCEPTS_PATH + "?page_number={p}&page_size={s}", pageNumber, pageSize).headers(caller::applyTo)
            .contentType(MediaType.APPLICATION_JSON).body(filter(search, facets, caller)).retrieve().body(DictionaryPage.class);
    }

    /**
     * Searches concepts for any of several terms in one request, and asks the dictionary to say which terms match each concept and how many
     * concepts each term matches alone.
     *
     * @param terms the terms, each already free of {@code |}
     * @param facets the facets to narrow by, or null for none
     * @param pageNumber the zero-based page
     * @param pageSize the page size
     * @param caller the caller's headers to replay
     * @return the page of concepts with its term breakdown, or null when the response had no body
     */
    public DictionaryPage searchConceptTerms(
        List<String> terms, List<FacetFilter> facets, int pageNumber, int pageSize, CallerHeaders caller
    ) {
        return restClient.post().uri(CONCEPTS_PATH + "?page_number={p}&page_size={s}&term_breakdown=true", pageNumber, pageSize)
            .headers(caller::applyTo).contentType(MediaType.APPLICATION_JSON).body(filter(String.join("|", terms), facets, caller))
            .retrieve().body(DictionaryPage.class);
    }

    /**
     * Lists the facet categories that match a search.
     *
     * @param search the free-text search, possibly empty
     * @param caller the caller's headers to replay
     * @return the facet categories, or null when the response had no body
     */
    public List<FacetCategory> listFacets(String search, CallerHeaders caller) {
        return restClient.post().uri(FACETS_PATH).headers(caller::applyTo).contentType(MediaType.APPLICATION_JSON)
            .body(filter(search, List.of(), caller)).retrieve().body(new ParameterizedTypeReference<List<FacetCategory>>() {});
    }

    /**
     * Looks up one concept.
     *
     * @param dataset the dataset the concept belongs to
     * @param conceptPath the raw concept path, sent as the request body
     * @param caller the caller's headers to replay
     * @return the concept, or null when the response had no body
     */
    public DictionaryConcept conceptDetail(String dataset, String conceptPath, CallerHeaders caller) {
        return restClient.post().uri(DETAIL_PATH + "/{dataset}", dataset).headers(caller::applyTo).contentType(MediaType.TEXT_PLAIN)
            .body(conceptPath).retrieve().body(DictionaryConcept.class);
    }

    /**
     * Looks up several concepts by path at once. The dictionary returns the concepts it found and leaves out the paths it does not know.
     *
     * @param conceptPaths the raw concept paths, sent as a JSON array
     * @param caller the caller's headers to replay
     * @return the concepts found, or null when the response had no body
     */
    public List<DictionaryConcept> conceptsDetail(List<String> conceptPaths, CallerHeaders caller) {
        return restClient.post().uri(DETAIL_PATH).headers(caller::applyTo).contentType(MediaType.APPLICATION_JSON).body(conceptPaths)
            .retrieve().body(new ParameterizedTypeReference<List<DictionaryConcept>>() {});
    }

    private DictionaryFilter filter(String search, List<FacetFilter> facets, CallerHeaders caller) {
        return new DictionaryFilter(facets, search, caller.consentedSearch() ? consents.consents(caller) : List.of());
    }
}
