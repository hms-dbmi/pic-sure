package edu.harvard.hms.dbmi.avillach.mcp.gateway;

import java.util.List;

/**
 * The request body the dictionary's search and facet endpoints take.
 *
 * @param facets the facets to narrow by, empty for none
 * @param search the free-text search, or an empty string for none
 * @param consents the consents to limit the search to. The dictionary reads an empty list as no limit, which is the open view
 */
public record DictionaryFilter(List<FacetFilter> facets, String search, List<String> consents) {

    /**
     * Replaces a missing search or facet list with an empty one.
     *
     * @param facets the facets to narrow by, or null for none
     * @param search the free-text search, or null for none
     * @param consents the consents to limit the search to, empty for the open view
     */
    public DictionaryFilter {
        facets = facets == null ? List.of() : List.copyOf(facets);
        search = search == null ? "" : search;
        consents = List.copyOf(consents);
    }
}
