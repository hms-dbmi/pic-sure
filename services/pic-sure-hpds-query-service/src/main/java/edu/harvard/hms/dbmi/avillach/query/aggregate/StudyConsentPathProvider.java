package edu.harvard.hms.dbmi.avillach.query.aggregate;

import java.util.LinkedHashMap;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import edu.harvard.dbmi.avillach.domain.GeneralQueryRequest;
import edu.harvard.dbmi.avillach.domain.SearchResults;

/**
 * Supplies the open backend's study-consents concept paths. The list is dataset-static, so it is cached (Spring {@code @Cacheable}, backed
 * by the default {@code ConcurrentMapCacheManager}) to spare one HPDS {@code /search} per open count. The cache lives for the process
 * lifetime and is cleared on restart; set {@code spring.cache.type=none} to disable it.
 */
@Component
public class StudyConsentPathProvider {

    static final String CACHE = "studyConsentPaths";
    private static final String STUDIES_CONSENTS_PATH = "\\_studies_consents\\";

    private static final Logger logger = LoggerFactory.getLogger(StudyConsentPathProvider.class);

    private final AggregateBackendClient backend;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public StudyConsentPathProvider(AggregateBackendClient backend) {
        this.backend = backend;
    }

    /**
     * Lists the study-consents concept paths on the open backend, in the order HPDS returns them. Cached between requests, except an empty
     * list, so a backend that had no data when first asked is asked again.
     */
    @Cacheable(cacheNames = CACHE, unless = "#result.isEmpty()")
    public List<String> studyConsentPaths() {
        SearchResults consentResults = backend.search(new GeneralQueryRequest().setQuery(STUDIES_CONSENTS_PATH));
        LinkedHashMap<String, Object> resultsMap =
            consentResults == null ? null : objectMapper.convertValue(consentResults.getResults(), new TypeReference<>() {});
        LinkedHashMap<String, Object> phenotypes =
            resultsMap == null ? null : objectMapper.convertValue(resultsMap.get("phenotypes"), new TypeReference<>() {});
        if (phenotypes == null || phenotypes.isEmpty()) {
            logger.warn(
                "Open HPDS search for {} returned no phenotype concepts; open cross counts will be empty. Search results keys: {}",
                STUDIES_CONSENTS_PATH, resultsMap == null ? null : resultsMap.keySet()
            );
            return List.of();
        }
        List<String> paths = List.copyOf(phenotypes.keySet());
        if (!paths.contains(STUDIES_CONSENTS_PATH)) {
            logger.warn(
                "Open HPDS search found {} study-consents paths but not the root {}; total-only cross counts will be empty. First paths: {}",
                paths.size(), STUDIES_CONSENTS_PATH, paths.subList(0, Math.min(5, paths.size()))
            );
        } else {
            logger.info("Open HPDS search found {} study-consents paths", paths.size());
        }
        return paths;
    }
}
